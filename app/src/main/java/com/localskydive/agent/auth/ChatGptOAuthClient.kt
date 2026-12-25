package com.localskydive.agent.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.localskydive.agent.config.AgentPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Freedive Phase 6 — تسجيل الدخول بحساب ChatGPT عبر المتصفح (OAuth PKCE + Loopback) واستعمال
 * ChatGPT Responses API.
 *
 * مستوحى من `ProviderLogin.kt` + `BrowserSignIn.kt` في LarryWg/freedive (MIT) وأُعيد تكييفه:
 * - التفويض عبر `https://auth.openai.com/api/accounts/authorize` (PKCE S256 · state · nonce ·
 *   resource=https://api.openai.com/v1 · scope يتضمن chatgpt.tokens.use.direct)؛
 * - تبادل الرمز على `…/oauth/token` والتحقق من توقيع `id_token` (RS256 عبر JWKS · iss/nonce/aud/
 *   azp/exp/nbf) وبصمة الحساب؛
 * - التوكنات (access/refresh/expires_at) تُحفظ **مشفّرة** عبر SecurePrefs ولا تُطبع في اللوج إطلاقاً؛
 * - تسجيل الخروج يُلغي التفويض لدى المزود (`…/oauth/revoke`) ثم يمسح الجلسة من الجهاز.
 */
internal sealed class AuthOutcome {
    data class Success(val message: String, val model: String = "") : AuthOutcome()
    data class Failure(val message: String) : AuthOutcome()
    object Cancelled : AuthOutcome()
}

internal class OAuthProtocolException(message: String) : Exception(message)

internal data class ChatGptTokenSet(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtSec: Long
) {
    fun isExpired(nowSec: Long): Boolean = nowSec >= expiresAtSec

    fun needsRefresh(nowSec: Long, skewSec: Long = REFRESH_SKEW_SEC): Boolean = nowSec + skewSec >= expiresAtSec

    companion object {
        const val REFRESH_SKEW_SEC = 30L
    }
}

/** ثوابت ونقاء بروتوكول OAuth الخاص بـChatGPT (قابل للاختبار بدون أندرويد). */
internal object ChatGptOAuth {
    const val ISSUER = "https://auth.openai.com"
    const val AUTHORIZE_ENDPOINT = "$ISSUER/api/accounts/authorize"
    const val TOKEN_ENDPOINT = "$ISSUER/api/accounts/oauth/token"
    const val REVOKE_ENDPOINT = "$ISSUER/api/accounts/oauth/revoke"
    const val JWKS_ENDPOINT = "$ISSUER/.well-known/jwks.json"
    const val RESOURCE = "https://api.openai.com/v1"
    const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
    const val SCOPE = "openid profile email offline_access resource.invoke $PLAN_SCOPE"
    const val DYNAMIC_CLIENT = "dynamic_agent_client"
    const val CLIENT_LABEL = "LocalSkydive"
    const val CALLBACK_TIMEOUT_MS = 140_000L
    const val LOGIN_PAGE_MESSAGE = "تم تسجيل الدخول بنجاح ✅ — يمكنك العودة إلى تطبيق LocalSkydive وإغلاق هذه الصفحة."
    const val MAX_REPLY_BYTES = 128 * 1024
    const val MAX_TOKEN_CHARS = 16384
    val TOKEN_MEDIA = "application/x-www-form-urlencoded".toMediaType()

    fun authorizeUri(
        verifier: String,
        state: String,
        nonce: String,
        callback: String,
        previousClient: String?,
        hostId: String
    ): String {
        val params = mutableListOf(
            "state" to state,
            "code_challenge" to OAuthPkce.challenge(verifier),
            "code_challenge_method" to "S256",
            "response_type" to "code",
            "redirect_uri" to callback,
            "nonce" to nonce,
            "scope" to SCOPE,
            "client_id" to (previousClient ?: DYNAMIC_CLIENT),
            "resource" to RESOURCE,
            "ext_agent_host_id" to hostId
        )
        if (previousClient == null) params.add("agent_name_hint" to CLIENT_LABEL)
        return AUTHORIZE_ENDPOINT + "?" + OAuthPkce.form(params)
    }

    /**
     * client_id الصادر من OpenAI في callback التفويض: يُقبل فقط client مسجّل جديد (غير
     * dynamic_agent_client) أو client مطابق للسابق؛ ولا يُعاد استخدام client سابق عند فشل التبادل
     * إلا بعد حفظه كـpending على الجهاز.
     */
    fun issuedClient(callbackClient: String?, previousClient: String?): String? {
        val client = callbackClient ?: return previousClient
        if (client == DYNAMIC_CLIENT) return null
        if (previousClient != null && client != previousClient) return null
        if (!Regex("[A-Za-z0-9_-]{1,256}").matches(client)) return null
        return client
    }

    /**
     * يحلل رد تبادل الرمز/التحديث: يتطلب `chatgpt.tokens.use.direct` داخل `scope` و
     * `token_type=Bearer` و`access_token` مرئي و`expires_in` في 1..86400. إن غاب
     * `refresh_token` يُعاد استخدام [previousRefresh] (كما يفعل المزود عند التدوير).
     */
    fun parseTokenReply(json: String, nowSec: Long, previousRefresh: String = ""): ChatGptTokenSet {
        val reply = try {
            JSONObject(json)
        } catch (_: Exception) {
            throw OAuthProtocolException("رد المزود ليس JSON صالحاً")
        }
        if (!reply.isNull("error")) throw OAuthProtocolException(providerErrorText(reply))
        val scope = reply.opt("scope") as? String ?: throw OAuthProtocolException("رد المزود بلا scope")
        if (PLAN_SCOPE !in scope.split(' ')) {
            throw OAuthProtocolException("هذا الحساب لا يملك صلاحية chatgpt.tokens.use.direct — استخدم حساب ChatGPT مؤهلاً")
        }
        if (!reply.optString("token_type", "").equals("Bearer", ignoreCase = true)) {
            throw OAuthProtocolException("نوع التوكن غير مدعوم")
        }
        val access = reply.opt("access_token") as? String ?: throw OAuthProtocolException("رد المزود بلا access_token")
        if (!OAuthPkce.isVisibleSecret(access, MAX_TOKEN_CHARS)) throw OAuthProtocolException("access_token غير صالح")
        val replacement = (reply.opt("refresh_token") as? String)
            ?.takeIf { OAuthPkce.isVisibleSecret(it, MAX_TOKEN_CHARS) }
            ?: previousRefresh
        val lifetime = try {
            reply.getLong("expires_in")
        } catch (_: Exception) {
            throw OAuthProtocolException("رد المزود بلا expires_in")
        }
        if (lifetime !in 1..86400) throw OAuthProtocolException("مدة صلاحية التوكن غير صالحة")
        return ChatGptTokenSet(access, replacement, nowSec + lifetime)
    }

    /**
     * يتحقق من `id_token` (JWT RS256) عبر JWKS: alg=RS256 · kid موجود · kty=RSA/use=sig ·
     * iss=ISSUER · nonce · aud/azp=client · exp>now · nbf<=now. يعيد بصمة SHA-256 للـsub.
     */
    fun verifyIdentity(jwt: String, keysJson: String, client: String, nonce: String, nowSec: Long): String {
        val parts = jwt.split('.')
        if (parts.size != 3) throw OAuthProtocolException("id_token غير صالح")
        val decoder = Base64.getUrlDecoder()
        fun decode(value: String): ByteArray = try {
            decoder.decode(value)
        } catch (_: Exception) {
            throw OAuthProtocolException("id_token غير صالح (base64)")
        }
        val header = try {
            JSONObject(decode(parts[0]).decodeToString(throwOnInvalidSequence = true))
        } catch (e: OAuthProtocolException) {
            throw e
        } catch (_: Exception) {
            throw OAuthProtocolException("id_token غير صالح (ترويسة)")
        }
        if (header.optString("alg") != "RS256") throw OAuthProtocolException("خوارزمية id_token غير مدعومة")
        val kid = header.optString("kid", "")
        val jwks = try {
            JSONObject(keysJson).getJSONArray("keys")
        } catch (_: Exception) {
            throw OAuthProtocolException("مفاتيح المزود (JWKS) غير صالحة")
        }
        var key: JSONObject? = null
        for (index in 0 until jwks.length()) {
            val candidate = jwks.optJSONObject(index) ?: continue
            if (candidate.optString("kid") == kid) {
                key = candidate
                break
            }
        }
        val jwk = key ?: throw OAuthProtocolException("مفتاح التوقيع (kid) غير موجود")
        if (jwk.optString("kty") != "RSA" || jwk.optString("use", "sig") != "sig") {
            throw OAuthProtocolException("مفتاح التوقيع غير صالح")
        }
        val modulus = try {
            BigInteger(1, decode(jwk.getString("n")))
        } catch (e: OAuthProtocolException) {
            throw e
        } catch (_: Exception) {
            throw OAuthProtocolException("مفتاح التوقيع غير صالح")
        }
        val exponent = try {
            BigInteger(1, decode(jwk.getString("e")))
        } catch (e: OAuthProtocolException) {
            throw e
        } catch (_: Exception) {
            throw OAuthProtocolException("مفتاح التوقيع غير صالح")
        }
        val verifier = try {
            Signature.getInstance("SHA256withRSA").apply {
                initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)))
                update("${parts[0]}.${parts[1]}".toByteArray())
            }
        } catch (_: Exception) {
            throw OAuthProtocolException("تعذّر تهيئة التحقق من التوقيع")
        }
        val valid = try {
            verifier.verify(decode(parts[2]))
        } catch (_: Exception) {
            false
        }
        if (!valid) throw OAuthProtocolException("توقيع id_token غير صالح")
        val claims = try {
            JSONObject(decode(parts[1]).decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            throw OAuthProtocolException("id_token غير صالح (مطالبات)")
        }
        if (claims.optString("iss") != ISSUER) throw OAuthProtocolException("مُصدِر id_token غير صالح")
        if (claims.optString("nonce", "") != nonce) throw OAuthProtocolException("nonce غير مطابق")
        val audience = claims.optJSONArray("aud")
        if (audience == null) {
            if (claims.optString("aud", "") != client) throw OAuthProtocolException("aud غير مطابق")
        } else {
            var found = false
            for (index in 0 until audience.length()) {
                if (audience.optString(index) == client) {
                    found = true
                    break
                }
            }
            if (!found) throw OAuthProtocolException("aud غير مطابق")
            if (audience.length() > 1 && claims.optString("azp", "") != client) {
                throw OAuthProtocolException("azp غير مطابق")
            }
        }
        if (claims.has("azp") && claims.optString("azp") != client) throw OAuthProtocolException("azp غير مطابق")
        if (claims.optLong("exp", 0L) <= nowSec) throw OAuthProtocolException("انتهت صلاحية id_token")
        if (claims.has("nbf") && claims.optLong("nbf", 0L) > nowSec) throw OAuthProtocolException("id_token غير فعّال بعد")
        val subject = claims.optString("sub", "")
        if (subject.isBlank()) throw OAuthProtocolException("id_token بلا sub")
        return OAuthPkce.base64Url(MessageDigest.getInstance("SHA-256").digest(subject.toByteArray()))
    }

    fun exchangeForm(code: String, verifier: String, callback: String, client: String): String =
        OAuthPkce.form(
            listOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "code_verifier" to verifier,
                "client_id" to client,
                "redirect_uri" to callback,
                "resource" to RESOURCE
            )
        )

    fun refreshForm(refreshToken: String, client: String): String =
        OAuthPkce.form(
            listOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
                "client_id" to client,
                "resource" to RESOURCE
            )
        )

    fun revokeForm(refreshToken: String, client: String): String =
        OAuthPkce.form(listOf("token" to refreshToken, "token_type_hint" to "refresh_token", "client_id" to client))

    fun providerErrorText(json: JSONObject): String {
        val errObj = json.optJSONObject("error")
        val errStr = (json.opt("error") as? String)?.takeIf { it.isNotBlank() }
        val code = (errObj?.opt("code") as? String)?.takeIf { it.isNotBlank() }
            ?: (errObj?.opt("type") as? String)?.takeIf { it.isNotBlank() }
            ?: errStr
        val message = errObj?.optString("message")?.takeIf { it.isNotBlank() }
            ?: (json.opt("error_description") as? String)?.takeIf { it.isNotBlank() }
        return ChatGptResponses.errorText(code, 0, message)
    }

    fun extractOAuthErrorCode(raw: String): String? {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        val errObj = json.optJSONObject("error")
        return (errObj?.opt("code") as? String)?.takeIf { it.isNotBlank() }
            ?: (errObj?.opt("type") as? String)?.takeIf { it.isNotBlank() }
            ?: (json.opt("error") as? String)?.takeIf { it.isNotBlank() }
            ?: (json.opt("code") as? String)?.takeIf { it.isNotBlank() }
    }

    fun isStaleClientError(raw: String): Boolean {
        val code = extractOAuthErrorCode(raw)?.lowercase() ?: return false
        return code == "invalid_client" || code == "unauthorized_client"
    }

    /** اختيار الموديل الافتراضي: السابق إن كان صالحاً وإلا أول موديل بـeffort متاح ثم الأول. */
    fun pickDefaultModel(catalog: List<ListedChatGptModel>, previous: String): String {
        if (previous.isNotBlank() && (catalog.isEmpty() || catalog.any { it.id == previous })) return previous
        return catalog.firstOrNull { it.effort != null }?.id ?: catalog.firstOrNull()?.id ?: ""
    }
}

internal class ChatGptOAuthClient(private val http: OkHttpClient = defaultHttp()) {

    private val transport: ChatGptResponsesTransport by lazy { ChatGptResponsesTransport(http) }

    suspend fun signIn(
        context: Context,
        prefs: AgentPreferences,
        newAccount: Boolean = false
    ): AuthOutcome = withContext(Dispatchers.IO) {
        if (newAccount) prefs.clearChatGptRegistration()
        val verifier = OAuthPkce.randomToken()
        val state = OAuthPkce.randomToken()
        val nonce = OAuthPkce.randomToken()
        val hostId = prefs.chatGptHostId.ifBlank { "urn:uuid:${UUID.randomUUID()}" }
        if (prefs.chatGptHostId.isBlank()) prefs.chatGptHostId = hostId
        val previousClient = if (newAccount) {
            null
        } else {
            prefs.chatGptPendingClientId.ifBlank { prefs.chatGptClientId }.takeIf { it.isNotBlank() }
        }
        if (!OAuthLoopbackService.start(context, CALLBACK_PATH)) {
            return@withContext AuthOutcome.Failure("تعذّر تشغيل خدمة استقبال تسجيل الدخول")
        }
        try {
            val callback = OAuthLoopbackService.awaitCallbackUrl(4000)
                ?: return@withContext AuthOutcome.Failure("تعذّر فتح منفذ استقبال تسجيل الدخول على 127.0.0.1")
            val uri = ChatGptOAuth.authorizeUri(verifier, state, nonce, callback, previousClient, hostId)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = withContext(Dispatchers.Main.immediate) {
                try {
                    context.startActivity(intent)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (!launched) return@withContext AuthOutcome.Failure("تعذّر فتح المتصفح لتسجيل الدخول — لا يوجد متصفح متاح")
            val result = OAuthLoopbackService.awaitCallback(state, ChatGptOAuth.LOGIN_PAGE_MESSAGE, ChatGptOAuth.CALLBACK_TIMEOUT_MS)
            val code = when (result.outcome) {
                OAuthLoopbackOutcome.CODE -> result.code
                OAuthLoopbackOutcome.CANCELLED -> return@withContext AuthOutcome.Cancelled
                OAuthLoopbackOutcome.TIMEOUT -> return@withContext AuthOutcome.Failure("انتهت مهلة تسجيل الدخول — أعد المحاولة")
                OAuthLoopbackOutcome.DENIED -> {
                    val detail = result.error.trim()
                    if (detail.contains("invalid_client", ignoreCase = true) ||
                        detail.contains("unauthorized_client", ignoreCase = true)
                    ) {
                        prefs.clearChatGptRegistration()
                    }
                    val msg = if (detail.isNotBlank()) "Sign-in denied in browser ($detail)" else "Sign-in denied in browser"
                    return@withContext AuthOutcome.Failure(msg)
                }
                else -> return@withContext AuthOutcome.Failure("تعذّر استقبال نتيجة تسجيل الدخول")
            } ?: return@withContext AuthOutcome.Failure("لم يصل رمز تسجيل الدخول من المتصفح")
            val client = ChatGptOAuth.issuedClient(code.client, previousClient)
                ?: return@withContext AuthOutcome.Failure("استجابة تسجيل الدخول بلا client_id صالح")
            if (previousClient == null) prefs.chatGptPendingClientId = client
            val nowSec = System.currentTimeMillis() / 1000
            val (httpCode, replyJson) = httpPostForm(
                ChatGptOAuth.TOKEN_ENDPOINT,
                ChatGptOAuth.exchangeForm(code.code, verifier, callback, client)
            )
            if (httpCode !in 200..299) {
                if (ChatGptOAuth.isStaleClientError(replyJson)) {
                    prefs.clearChatGptRegistration()
                }
                return@withContext AuthOutcome.Failure(ChatGptResponses.errorTextOfBody(httpCode, replyJson))
            }
            val tokens = try {
                ChatGptOAuth.parseTokenReply(replyJson, nowSec)
            } catch (e: OAuthProtocolException) {
                return@withContext AuthOutcome.Failure(e.message ?: "رد التوكن غير صالح")
            }
            val idToken = try {
                JSONObject(replyJson).optString("id_token", "")
            } catch (_: Exception) {
                ""
            }
            if (idToken.isBlank()) {
                return@withContext AuthOutcome.Failure("لم يُرجع المزود هوية الحساب (id_token) — أعد المحاولة")
            }
            val (jwksCode, jwks) = httpGetText(ChatGptOAuth.JWKS_ENDPOINT)
            if (jwksCode !in 200..299) {
                return@withContext AuthOutcome.Failure("تعذّر جلب مفاتيح التحقق من المزود (HTTP $jwksCode) — أعد المحاولة")
            }
            val subjectHash = try {
                ChatGptOAuth.verifyIdentity(idToken, jwks, client, nonce, nowSec)
            } catch (e: OAuthProtocolException) {
                return@withContext AuthOutcome.Failure("تعذّر التحقق من هوية الحساب: ${e.message}")
            }
            if (previousClient == client && prefs.chatGptSubjectHash.isNotBlank() && prefs.chatGptSubjectHash != subjectHash) {
                return@withContext AuthOutcome.Failure("This account differs from the saved registration — choose \"New sign-in (reset old link)\"")
            }
            prefs.chatGptAccessToken = tokens.accessToken
            prefs.chatGptRefreshToken = tokens.refreshToken
            prefs.chatGptExpiresAtSec = tokens.expiresAtSec
            prefs.chatGptClientId = client
            prefs.chatGptPendingClientId = ""
            prefs.chatGptSubjectHash = subjectHash
            val catalog = transport.listModels(tokens.accessToken).models
            val preferred = ChatGptOAuth.pickDefaultModel(catalog, prefs.chatGptModel)
            if (preferred.isNotBlank()) prefs.chatGptModel = preferred
            val message = if (catalog.isNotEmpty()) {
                "تم تسجيل الدخول بحساب ChatGPT ✅ (${catalog.size} موديل متاح · التوكنات مشفّرة على الجهاز)"
            } else {
                "تم تسجيل الدخول بحساب ChatGPT ✅ — تعذّر جلب قائمة الموديلات، اكتب اسم الموديل يدوياً (مثل gpt-5.1)"
            }
            AuthOutcome.Success(message, preferred)
        } catch (e: OAuthProtocolException) {
            AuthOutcome.Failure(e.message ?: "فشل تسجيل الدخول")
        } catch (e: Exception) {
            AuthOutcome.Failure("فشل تسجيل الدخول (${e.javaClass.simpleName})")
        } finally {
            OAuthLoopbackService.stop(context)
        }
    }

    /** يُلغي التفويض لدى المزود ثم يمسح التوكنات من الجهاز (يبقى client_id/بصمة الحساب للربط). */
    suspend fun signOut(prefs: AgentPreferences): String = withContext(Dispatchers.IO) {
        val refresh = prefs.chatGptRefreshToken
        val client = prefs.chatGptClientId
        prefs.clearChatGptTokens()
        if (refresh.isBlank()) return@withContext "تم تسجيل الخروج من ChatGPT وحُذفت الجلسة من الجهاز ✅"
        try {
            val (code, _) = httpPostForm(ChatGptOAuth.REVOKE_ENDPOINT, ChatGptOAuth.revokeForm(refresh, client))
            if (code in 200..299) {
                "تم تسجيل الخروج من ChatGPT وإلغاء التفويض لدى المزود ✅"
            } else {
                "حُذفت جلسة ChatGPT من الجهاز، لكن تعذّر إلغاء التفويض لدى المزود (HTTP $code) — يمكنك إلغاؤه من إعدادات حساب ChatGPT"
            }
        } catch (_: Exception) {
            "حُذفت جلسة ChatGPT من الجهاز، لكن تعذّر إلغاء التفويض لدى المزود (لا اتصال) — أعد المحاولة أو ألغِه من إعدادات حساب ChatGPT"
        }
    }

    /**
     * يعيد bearer صالحاً (يحدّث عبر refresh_token إن قارب الانتهاء — يكتب الجديد مشفّراً).
     * يجب استدعاؤه من خيط IO فقط. إن فشل التحديث يُرجع access القديم إن لم ينتهِ، وإلا null.
     */
    fun bearerBlocking(prefs: AgentPreferences, nowSec: Long = System.currentTimeMillis() / 1000): String? {
        val current = ChatGptTokenSet(prefs.chatGptAccessToken, prefs.chatGptRefreshToken, prefs.chatGptExpiresAtSec)
        if (current.accessToken.isBlank() && current.refreshToken.isBlank()) return null
        if (current.accessToken.isNotBlank() && !current.isExpired(nowSec) && !current.needsRefresh(nowSec)) {
            return current.accessToken
        }
        if (current.refreshToken.isBlank()) return current.accessToken.takeIf { !current.isExpired(nowSec) }
        return try {
            val (code, body) = httpPostForm(
                ChatGptOAuth.TOKEN_ENDPOINT,
                ChatGptOAuth.refreshForm(current.refreshToken, prefs.chatGptClientId)
            )
            if (code !in 200..299) {
                if (code == 400 || code == 401) {
                    if (ChatGptOAuth.isStaleClientError(body)) {
                        prefs.clearChatGptRegistration()
                    } else {
                        prefs.clearChatGptTokens()
                    }
                    null
                } else {
                    current.accessToken.takeIf { it.isNotBlank() }
                }
            } else {
                val fresh = ChatGptOAuth.parseTokenReply(body, nowSec, previousRefresh = current.refreshToken)
                prefs.chatGptAccessToken = fresh.accessToken
                prefs.chatGptRefreshToken = fresh.refreshToken
                prefs.chatGptExpiresAtSec = fresh.expiresAtSec
                fresh.accessToken
            }
        } catch (_: Exception) {
            current.accessToken.takeIf { it.isNotBlank() }
        }
    }

    private fun httpPostForm(url: String, form: String): Pair<Int, String> {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(form.toRequestBody(ChatGptOAuth.TOKEN_MEDIA))
            .build()
        return http.newCall(request).execute().use { response -> response.code to response.body?.string().orEmpty() }
    }

    private fun httpGetText(url: String): Pair<Int, String> {
        val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
        return http.newCall(request).execute().use { response -> response.code to response.body?.string().orEmpty() }
    }

    companion object {
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}

/**
 * حامل خفيف لعقدة التفضيلات يُهيّأ من [com.localskydive.agent.MainActivity] و
 * [com.localskydive.agent.overlay.FloatingOverlayService] كي يستطيع [LocalVlmClient] تحديث
 * توكن ChatGPT المنتهي أثناء الطلب (خيط IO) دون تغيير تواقيع الاستدعاء. لا يُخزَّن أي سر هنا؛
 * القراءة/الكتابة تمر عبر SecurePrefs داخل [AgentPreferences].
 */
object OAuthCredentialHolder {
    @Volatile
    private var prefs: AgentPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) prefs = AgentPreferences(context.applicationContext)
            }
        }
    }

    /**
     * يعيد bearer صالحاً لوضع ChatGPT Responses (يُجدَّد عند الحاجة). للاستدعاء من خيط IO فقط.
     * إن لم يُهيَّأ الحامل بعد يعيد [fallback] (توكن التفضيلات الحالي).
     */
    fun chatGptBearer(fallback: String = ""): String {
        val p = prefs ?: return fallback
        if (!p.useExternalApi || !ChatGptResponses.isResponsesBase(p.externalBaseUrl)) return fallback
        return try {
            // null يعني أن التوكنات انتهت/أُلغيت — نعيد فراغاً فتظهر رسالة «أعد تسجيل الدخول» بدل إرسال توكن ميت.
            ChatGptOAuthClient().bearerBlocking(p) ?: ""
        } catch (_: Exception) {
            fallback
        }
    }
}
