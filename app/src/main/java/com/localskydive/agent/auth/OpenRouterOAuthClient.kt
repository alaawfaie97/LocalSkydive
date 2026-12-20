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
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Freedive Phase 6 — تسجيل الدخول بحساب OpenRouter عبر المتصفح (OAuth PKCE) وإنشاء مفتاح مؤقت
 * (`expiration=1-hour` · `key_label=LocalSkydive`) تُحفظ مشفّرة في SecurePrefs، مع حذفه عند
 * تسجيل الخروج (محاولة حذفه من المزود ثم مسحه من الجهاز دائماً). مستوحى من `ProviderLogin.kt`
 * و`BrowserSignIn.kt` في LarryWg/freedive (MIT).
 */
internal object OpenRouterOAuth {
    const val AUTHORIZE_ENDPOINT = "https://openrouter.ai/auth"
    const val API_BASE = "https://openrouter.ai/api/v1"
    const val KEYS_ENDPOINT = "$API_BASE/auth/keys"
    const val DELETE_KEYS_ENDPOINT = "$API_BASE/keys"
    const val KEY_LABEL = "LocalSkydive"
    const val EXPIRATION = "1-hour"
    const val DEFAULT_MODEL = "qwen/qwen2.5-vl-72b-instruct"
    const val CALLBACK_TIMEOUT_MS = 140_000L
    const val LOGIN_PAGE_MESSAGE = "تم تسجيل الدخول إلى OpenRouter بنجاح ✅ — يمكنك العودة إلى تطبيق LocalSkydive وإغلاق هذه الصفحة."
    val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /** مسار callback فريد لكل محاولة (يسمح لـOpenRouter بإلغاء بلا state على صفحة الرفض). */
    fun oneTimeRoute(): String = "$CALLBACK_PATH/${UUID.randomUUID()}"

    fun authorizeUri(verifier: String, state: String, callbackUrl: String): String {
        val params = listOf(
            "state" to state,
            "code_challenge" to OAuthPkce.challenge(verifier),
            "code_challenge_method" to "S256",
            "callback_url" to callbackUrl,
            "key_label" to KEY_LABEL,
            "expiration" to EXPIRATION
        )
        return AUTHORIZE_ENDPOINT + "?" + OAuthPkce.form(params)
    }

    fun exchangeBody(code: String, verifier: String): String =
        JSONObject()
            .put("code", code)
            .put("code_verifier", verifier)
            .put("code_challenge_method", "S256")
            .toString()

    fun parseKeyReply(json: String): String {
        val reply = try {
            JSONObject(json)
        } catch (_: Exception) {
            throw OAuthProtocolException("رد OpenRouter ليس JSON صالحاً")
        }
        val key = reply.opt("key") as? String ?: throw OAuthProtocolException("رد OpenRouter بلا مفتاح")
        if (!OAuthPkce.isVisibleSecret(key, 4096)) throw OAuthProtocolException("مفتاح OpenRouter غير صالح")
        return key
    }

    /** بصمة المفتاح = SHA-256 lowercase hex (كما توثّق OpenRouter لروابط الإعدادات). */
    fun keyHashHex(key: String): String = OAuthPkce.sha256Hex(key)

    fun deleteUrlFor(key: String): String = "$DELETE_KEYS_ENDPOINT/${keyHashHex(key)}"
}

internal class OpenRouterOAuthClient(private val http: OkHttpClient = defaultHttp()) {

    suspend fun signIn(context: Context, prefs: AgentPreferences): AuthOutcome = withContext(Dispatchers.IO) {
        val verifier = OAuthPkce.randomToken()
        val state = OAuthPkce.randomToken()
        val route = OpenRouterOAuth.oneTimeRoute()
        if (!OAuthLoopbackService.start(context, route)) {
            return@withContext AuthOutcome.Failure("تعذّر تشغيل خدمة استقبال تسجيل الدخول")
        }
        try {
            val callback = OAuthLoopbackService.awaitCallbackUrl(4000)
                ?: return@withContext AuthOutcome.Failure("تعذّر فتح منفذ استقبال تسجيل الدخول على 127.0.0.1")
            val uri = OpenRouterOAuth.authorizeUri(verifier, state, callback)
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
            val result = OAuthLoopbackService.awaitCallback(state, OpenRouterOAuth.LOGIN_PAGE_MESSAGE, OpenRouterOAuth.CALLBACK_TIMEOUT_MS)
            val code = when (result.outcome) {
                OAuthLoopbackOutcome.CODE -> result.code
                OAuthLoopbackOutcome.CANCELLED -> return@withContext AuthOutcome.Cancelled
                OAuthLoopbackOutcome.TIMEOUT -> return@withContext AuthOutcome.Failure("انتهت مهلة تسجيل الدخول — أعد المحاولة")
                OAuthLoopbackOutcome.DENIED -> return@withContext AuthOutcome.Failure("تم رفض تسجيل الدخول من المتصفح")
                else -> return@withContext AuthOutcome.Failure("تعذّر استقبال نتيجة تسجيل الدخول")
            } ?: return@withContext AuthOutcome.Failure("لم يصل رمز تسجيل الدخول من المتصفح")
            val request = Request.Builder()
                .url(OpenRouterOAuth.KEYS_ENDPOINT)
                .header("Accept", "application/json")
                .post(OpenRouterOAuth.exchangeBody(code.code, verifier).toRequestBody(OpenRouterOAuth.JSON_MEDIA))
                .build()
            val (httpCode, body) = http.newCall(request).execute().use { response -> response.code to response.body?.string().orEmpty() }
            if (httpCode !in 200..299) {
                val message = try {
                    JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }?.take(120)
                } catch (_: Exception) {
                    null
                }
                return@withContext AuthOutcome.Failure(ChatGptResponses.errorText(null, httpCode, message))
            }
            val key = try {
                OpenRouterOAuth.parseKeyReply(body)
            } catch (e: OAuthProtocolException) {
                return@withContext AuthOutcome.Failure(e.message ?: "مفتاح OpenRouter غير صالح")
            }
            prefs.openRouterOAuthKey = key
            prefs.saveKeyForUrl(OpenRouterOAuth.API_BASE, key)
            val model = if (prefs.externalModelName.isBlank() || prefs.externalModelName == AgentPreferences.DEFAULT_GEMINI_MODEL) {
                OpenRouterOAuth.DEFAULT_MODEL
            } else {
                prefs.externalModelName
            }
            AuthOutcome.Success("تم تسجيل الدخول بحساب OpenRouter ✅ — أُنشئ مفتاح مؤقت (${OpenRouterOAuth.EXPIRATION}) محفوظ مشفّراً", model)
        } catch (e: OAuthProtocolException) {
            AuthOutcome.Failure(e.message ?: "فشل تسجيل الدخول")
        } catch (e: Exception) {
            AuthOutcome.Failure("فشل تسجيل الدخول (${e.javaClass.simpleName})")
        } finally {
            OAuthLoopbackService.stop(context)
        }
    }

    /** يحذف المفتاح المؤقت (محاولة لدى المزود) ثم يمسحه من الجهاز دائماً ويعيد رسالة عربية. */
    suspend fun signOut(prefs: AgentPreferences): String = withContext(Dispatchers.IO) {
        val key = prefs.openRouterOAuthKey.ifBlank { prefs.getKeyForUrl(OpenRouterOAuth.API_BASE) }
        prefs.openRouterOAuthKey = ""
        prefs.saveKeyForUrl(OpenRouterOAuth.API_BASE, "")
        if (key.isBlank()) return@withContext "تم تسجيل الخروج من OpenRouter (لا يوجد مفتاح محفوظ) ✅"
        try {
            val request = Request.Builder()
                .url(OpenRouterOAuth.deleteUrlFor(key))
                .header("Authorization", "Bearer $key")
                .delete()
                .build()
            val code = http.newCall(request).execute().use { it.code }
            if (code in 200..299) {
                "تم تسجيل الخروج من OpenRouter وحُذف المفتاح المؤقت ✅"
            } else {
                "حُذف مفتاح OpenRouter من الجهاز، لكن تعذّر حذفه من المزود (HTTP $code) — احذفه من openrouter.ai/settings/keys"
            }
        } catch (_: Exception) {
            "حُذف مفتاح OpenRouter من الجهاز، لكن تعذّر حذفه من المزود (لا اتصال) — احذفه من openrouter.ai/settings/keys"
        }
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
