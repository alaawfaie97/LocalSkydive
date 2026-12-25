package com.localskydive.agent.auth

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Freedive Phase 6 — ناقل ChatGPT Responses API (`POST /v1/responses` · `store=false` · SSE).
 *
 * مستوحى من `ChatGptResponses.kt` + `ModelTransport.kt` في LarryWg/freedive (MIT) وأُعيد تكييفه
 * ليعيد النص الخام (ليُحلَّل بـ`LocalVlmClient.parseActionJson` بنفس صيغة أدوات LocalSkydive) مع
 * قراءة أحداث SSE (`response.output_text.delta` · `response.completed` · `response.failed` …
 * وما وراء البروكسي من JSON مكسور على عدة حقول `data:`)، ورفض الرد الناقص/المرفوض/المتناقض مع
 * نص البث. لا يطبع أي توكن ولا يُدرجه في أي رسالة خطأ.
 */
internal data class ListedChatGptModel(val id: String, val name: String, val effort: String? = null)

internal data class ResponsesReply(
    val text: String = "",
    val promptTokens: Int = 0,
    val outputTokens: Int = 0,
    val error: String = "",
    val httpCode: Int = 0,
    val elapsedMs: Long = 0,
    val notice: String = ""
)

internal data class ChatGptModelsResult(
    val models: List<ListedChatGptModel> = emptyList(),
    val error: String = "",
    val httpCode: Int = 0,
    val elapsedMs: Long = 0
)

internal class ResponsesStreamError(message: String) : Exception(message)

/** ثوابت ونقاء بروتوكول ChatGPT Responses (قابل للاختبار بدون أندرويد). */
internal object ChatGptResponses {
    const val BASE_URL = "https://api.openai.com/v1"
    const val RESPONSES_URL = "$BASE_URL/responses"
    const val MODELS_URL = "$BASE_URL/models"
    const val STREAM_LIMIT_BYTES = 16 * 1024 * 1024
    const val EVENT_LIMIT_BYTES = 256 * 1024
    const val LENIENT_EVENT_LIMIT_BYTES = 8 * 1024 * 1024
    const val REPLY_LIMIT_CHARS = 32 * 1024
    const val LENIENT_REPLY_LIMIT_CHARS = 512 * 1024
    const val MAX_MODELS = 4096
    val ALLOWED_EFFORTS: Set<String> = setOf("none", "minimal", "low")

    /** هل الرابط هو إرسال ChatGPT OAuth عبر Responses API؟ (المسار الكامل هو الذي يُميّز OAuth عن OpenAI API key العادي) */
    fun isResponsesBase(baseUrl: String): Boolean =
        baseUrl.trim().trimEnd('/').equals(RESPONSES_URL, ignoreCase = true)

    fun endpointFor(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return when {
            clean.equals(BASE_URL, ignoreCase = true) -> RESPONSES_URL
            clean.endsWith("/responses", ignoreCase = true) -> clean
            else -> "$clean/responses"
        }
    }

    fun modelsUrlFor(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        val base = if (clean.endsWith("/responses", ignoreCase = true)) clean.dropLast("/responses".length) else clean
        return "$base/models"
    }

    /** رسالة عربية واضحة من رمز خطأ المزود/HTTP — لا تتضمن أي محتوى حساس. */
    fun errorText(code: String?, status: Int = 0, message: String? = null): String {
        val safeMessage = message?.trim()?.takeIf { it.isNotBlank() }?.take(160)
        return when (code) {
            "subscription_sharing_usage_limit_exceeded", "rate_limit_exceeded", "insufficient_quota" ->
                "انتهت الحصة أو تجاوزت الحد المسموح للمزود — حاول لاحقاً"
            "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable",
            "server_error", "overloaded_error" -> "المزود مشغول مؤقتاً — أعد المحاولة"
            "subscription_sharing_invalid_user", "invalid_grant", "invalid_refresh_token",
            "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused" -> {
                val detail = listOfNotNull(code, safeMessage).joinToString(": ")
                "انتهت صلاحية جلسة تسجيل الدخول — أعد تسجيل الدخول بـ ChatGPT ($detail)"
            }
            "invalid_client", "unauthorized_client" ->
                "معرّف تسجيل التطبيق غير صالح ($code) — تم تصفير الربط، أعد تسجيل الدخول بـ ChatGPT"
            "access_denied" -> "تم رفض التفويض من ChatGPT (access_denied)"
            "invalid_scope" -> "هذا الحساب أو الجلسة لا يملك الصلاحية المطلوبة (invalid_scope)"
            "subscription_sharing_user_not_eligible", "subscription_sharing_route_not_supported",
            "subscription_sharing_unsupported_capability", "chatpass_v2_scope_not_authorized",
            "chatpass_v2_invalid_authorization_context" -> "هذا الحساب أو الموديل غير مؤهل للاستخدام عبر ChatGPT"
            "context_length_exceeded", "input_too_long", "prompt_too_long" -> "النص أطول من حد الموديل"
            "max_output_tokens", "length" -> "تجاوز الرد الحد الأقصى للتوكنز"
            "content_filter", "content_policy_violation" -> "رفض المزود المحتوى"
            "invalid_api_key", "missing_authorization" -> "التوكن غير صالح — أعد تسجيل الدخول بـ ChatGPT"
            else -> when (status) {
                401 -> "التوكن غير صالح — أعد تسجيل الدخول بـ ChatGPT"
                403 -> "الحساب لا يملك صلاحية استخدام هذا الموديل"
                408, 504 -> "انتهت مهلة المزود"
                413 -> "الطلب أكبر من حد الموديل"
                429 -> "تجاوزت الحد المسموح — حاول لاحقاً"
                500, 502, 503, 529 -> "المزود مشغول مؤقتاً — أعد المحاولة"
                else -> when {
                    code != null && !safeMessage.isNullOrBlank() -> "فشل المزود (${code.take(48)}): $safeMessage"
                    code != null -> "فشل المزود (${code.take(48)})"
                    !safeMessage.isNullOrBlank() -> safeMessage
                    status > 0 -> "HTTP $status"
                    else -> "فشل المزود"
                }
            }
        }
    }

    fun validModelId(id: String?): Boolean =
        id != null && id.length in 1..200 && id.isNotBlank() && id.all { it in '!'..'~' } && id.trim() == id

    /**
     * قائمة موديلات حساب ChatGPT: يدعم صيغة `{"models":[{slug, display_name, visibility,
     * supported_reasoning_efforts}]}` (كتالوج ChatGPT) أو صيغة OpenAI `{"data":[{id}]}`.
     */
    fun parseCatalog(bytes: ByteArray): List<ListedChatGptModel> {
        val root = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        val models = root.optJSONArray("models")
        if (models != null) {
            require(models.length() <= MAX_MODELS)
            return (0 until models.length()).mapNotNull { index ->
                val model = models.optJSONObject(index) ?: return@mapNotNull null
                if (model.optString("visibility") != "list") return@mapNotNull null
                val slug = model.opt("slug") as? String ?: return@mapNotNull null
                if (!validModelId(slug)) return@mapNotNull null
                val levels = model.optJSONArray("supported_reasoning_efforts")
                val efforts = if (levels == null) emptyList() else (0 until levels.length()).mapNotNull { i ->
                    levels.optJSONObject(i)?.optString("effort")?.takeIf { it.isNotBlank() }
                        ?: levels.optString(i).takeIf { it.isNotBlank() }
                }
                val name = model.optString("display_name").takeIf { validModelId(it) } ?: slug
                ListedChatGptModel(slug, name, listOf("none", "minimal", "low").firstOrNull { it in efforts })
            }.distinctBy { it.id }
        }
        val data = root.optJSONArray("data") ?: return emptyList()
        require(data.length() <= MAX_MODELS)
        return (0 until data.length()).mapNotNull { index ->
            val id = data.optJSONObject(index)?.optString("id")?.takeIf { validModelId(it) } ?: return@mapNotNull null
            if (id.contains("embedding", true) || id.contains("tts", true) || id.contains("whisper", true) ||
                id.contains("dall-e", true) || id.contains("moderation", true)
            ) return@mapNotNull null
            ListedChatGptModel(id, id)
        }.distinctBy { it.id }
    }

    fun errorTextOfEvent(event: JSONObject): String {
        val response = event.optJSONObject("response") ?: event
        val details = event.optJSONObject("error") ?: response.optJSONObject("error") ?: response.optJSONObject("incomplete_details")
        val code = details?.optString("code")?.takeIf { it.isNotBlank() }
            ?: details?.optString("reason")?.takeIf { it.isNotBlank() }
        val message = details?.optString("message")?.takeIf { it.isNotBlank() }
        return errorText(code, 0, message)
    }

    fun errorTextOfBody(httpCode: Int, raw: String): String {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
        val errObj = json?.optJSONObject("error")
        val errStr = (json?.opt("error") as? String)?.takeIf { it.isNotBlank() }
        val code = (errObj?.opt("code") as? String)?.takeIf { it.isNotBlank() }
            ?: (errObj?.opt("type") as? String)?.takeIf { it.isNotBlank() }
            ?: errStr
            ?: (json?.opt("code") as? String)?.takeIf { it.isNotBlank() }
        val message = errObj?.optString("message")?.takeIf { it.isNotBlank() }
            ?: (json?.opt("error_description") as? String)?.takeIf { it.isNotBlank() }
            ?: (json?.opt("message") as? String)?.takeIf { it.isNotBlank() }
        return errorText(code, httpCode, message)
    }
}

/**
 * يقرأ أحداث SSE خطاً بخط من `InputStream` (نفس منطق `events` المرجعي):
 * - يتجاهل الحقول غير `data:` (مثل `event:`/`id:`/التعليقات)؛
 * - يجمع حقول `data:` المتتالية إن كان JSON مفتوحاً على عدة حقول (بروكسي يقسّم الحدث)؛
 * - يُرسل كل كائن مكتمل فوراً؛ يعيد `true` عند `[DONE]`؛
 * - يرمي [ResponsesStreamError] عند بث أكبر من الحد أو JSON غير متوازن.
 */
internal fun InputStream.forEachSseEvent(
    eventLimitBytes: Int = ChatGptResponses.EVENT_LIMIT_BYTES,
    readEvent: (String) -> Boolean
) {
    val line = ByteArrayOutputStream()
    val pending = StringBuilder()
    val chunk = ByteArray(8192)
    var total = 0
    var eventBytes = 0
    var depth = 0
    var skipLF = false
    var first = true

    fun objectBalance(text: String): Int {
        var balance = 0
        var quoted = false
        var index = 0
        while (index < text.length) {
            when (text[index++]) {
                '"' -> quoted = !quoted
                '\\' -> if (quoted) index++
                '{' -> if (!quoted) balance++
                '}' -> if (!quoted) balance--
            }
        }
        if (quoted) throw ResponsesStreamError("بث غير صالح (نص غير مغلق)")
        return balance
    }

    fun finishLine(): Boolean {
        val bytes = line.size()
        val decoded = line.toByteArray().decodeToString(throwOnInvalidSequence = true)
        val text = if (first) decoded.removePrefix("\uFEFF") else decoded
        first = false
        line.reset()
        if (text.isEmpty()) {
            if (pending.isNotEmpty()) throw ResponsesStreamError("انقطع بث الرد قبل اكتماله")
            return false
        }
        if (text != "data" && !text.startsWith("data:")) return false
        eventBytes += bytes
        if (eventBytes > eventLimitBytes) throw ResponsesStreamError("حدث بث أكبر من الحد المسموح")
        val field = text.substringAfter(':', "").trim(' ', '\t')
        depth += objectBalance(field)
        if (depth < 0) throw ResponsesStreamError("بث غير صالح (أقواس زائدة)")
        if (depth > 0 || field.isEmpty()) {
            pending.append(field).append('\n')
            return false
        }
        val data = if (pending.isEmpty()) field else pending.append(field).toString().trimStart()
        pending.setLength(0)
        eventBytes = 0
        return readEvent(data)
    }

    while (true) {
        val count = try {
            read(chunk)
        } catch (_: SocketTimeoutException) {
            throw ResponsesStreamError("انتهت مهلة بث الرد")
        } catch (_: IOException) {
            throw ResponsesStreamError("انقطع الاتصال أثناء بث الرد")
        }
        if (count < 0) break
        total += count
        if (total > ChatGptResponses.STREAM_LIMIT_BYTES) throw ResponsesStreamError("بث الرد أكبر من الحد المسموح")
        var start = 0
        for (index in 0 until count) {
            val byte = chunk[index].toInt()
            if (skipLF) {
                skipLF = false
                if (byte == '\n'.code) {
                    start = index + 1
                    continue
                }
            }
            if (byte != '\n'.code && byte != '\r'.code) continue
            skipLF = byte == '\r'.code
            line.write(chunk, start, index - start)
            if (line.size() > eventLimitBytes) throw ResponsesStreamError("سطر بث أكبر من الحد المسموح")
            if (finishLine()) return
            start = index + 1
        }
        line.write(chunk, start, count - start)
        if (line.size() > eventLimitBytes) throw ResponsesStreamError("سطر بث أكبر من الحد المسموح")
    }
    if (line.size() > 0) finishLine()
    if (pending.isNotEmpty()) throw ResponsesStreamError("انقطع بث الرد قبل اكتماله")
}

internal class ChatGptResponsesTransport(private val http: OkHttpClient = defaultClient()) {

    /** جسم `POST /responses` — `store=false` دائماً + `instructions` + `input` (نص/صورة data URL). */
    fun buildBody(
        model: String,
        instructions: String,
        inputText: String,
        imageBase64: String? = null,
        stream: Boolean = true,
        effort: String? = null,
        maxOutputTokens: Int? = null
    ): JSONObject {
        val content: Any = if (imageBase64.isNullOrBlank()) {
            inputText
        } else {
            org.json.JSONArray()
                .put(JSONObject().put("type", "input_text").put("text", inputText))
                .put(JSONObject().put("type", "input_image").put("image_url", "data:image/jpeg;base64,$imageBase64"))
        }
        val input = org.json.JSONArray().put(JSONObject().put("role", "user").put("content", content))
        val body = JSONObject()
            .put("model", model)
            .put("instructions", instructions)
            .put("input", input)
            .put("store", false)
            .put("stream", stream)
        if (maxOutputTokens != null) body.put("max_output_tokens", maxOutputTokens)
        if (effort != null && effort in ChatGptResponses.ALLOWED_EFFORTS) {
            body.put("reasoning", JSONObject().put("effort", effort))
        }
        return body
    }

    /**
     * ينفّذ الطلب ويعيد النص النهائي/الاستخدام/الخطأ. عند `stream=true` يُقرأ SSE ويُستدعى
     * [onDelta] لكل جزء نص؛ إن أرجع المزود JSON عادياً (تجاهل stream) يُحلَّل كذلك.
     */
    fun execute(
        endpoint: String,
        bearer: String,
        body: JSONObject,
        onDelta: ((String) -> Unit)? = null,
        strictMode: Boolean = true
    ): ResponsesReply {
        val started = System.currentTimeMillis()
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "text/event-stream, application/json")
            .header("Authorization", "Bearer $bearer")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return try {
            http.newCall(request).execute().use { resp ->
                val code = resp.code
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (code !in 200..299) {
                    val errBody = try {
                        resp.body?.string().orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    return@use ResponsesReply(
                        httpCode = code,
                        error = ChatGptResponses.errorTextOfBody(code, errBody),
                        elapsedMs = System.currentTimeMillis() - started
                    )
                }
                val responseBody = resp.body
                if (responseBody == null) {
                    ResponsesReply(httpCode = code, error = "استجابة فارغة من المزود", elapsedMs = System.currentTimeMillis() - started)
                } else if (contentType.contains("event-stream")) {
                    readStream(responseBody.byteStream(), onDelta, strictMode).copy(httpCode = code)
                } else {
                    val raw = responseBody.string()
                    parseResponseJson(raw, started, strictMode, onDelta).copy(httpCode = code)
                }
            }
        } catch (_: SocketTimeoutException) {
            ResponsesReply(error = "انتهت مهلة الاتصال بـ ChatGPT — أعد المحاولة", elapsedMs = System.currentTimeMillis() - started)
        } catch (e: IOException) {
            ResponsesReply(error = "تعذّر الاتصال بـ ChatGPT (${e.javaClass.simpleName})", elapsedMs = System.currentTimeMillis() - started)
        } catch (e: Exception) {
            ResponsesReply(error = "استجابة غير صالحة من ChatGPT (${e.javaClass.simpleName})", elapsedMs = System.currentTimeMillis() - started)
        }
    }

    fun readStream(
        input: InputStream,
        onDelta: ((String) -> Unit)? = null,
        strictMode: Boolean = true
    ): ResponsesReply {
        val started = System.currentTimeMillis()
        var completed: JSONObject? = null
        val streamed = StringBuilder()
        var streamFailure: String? = null
        var lastUsage: JSONObject? = null
        try {
            val evtLimit = if (strictMode) ChatGptResponses.EVENT_LIMIT_BYTES else ChatGptResponses.LENIENT_EVENT_LIMIT_BYTES
            input.forEachSseEvent(eventLimitBytes = evtLimit) { data ->
                if (data == "[DONE]") {
                    if (completed == null) {
                        if (!strictMode && streamed.isNotEmpty()) return@forEachSseEvent true
                        throw ResponsesStreamError("انقطع بث الرد قبل اكتماله (بلا response.completed)")
                    }
                    return@forEachSseEvent true
                }
                if (completed != null) {
                    if (strictMode) throw ResponsesStreamError("أحداث بث إضافية بعد response.completed")
                    return@forEachSseEvent false
                }
                val event = try {
                    JSONObject(data)
                } catch (_: Exception) {
                    throw ResponsesStreamError("حدث بث غير صالح")
                }
                event.optJSONObject("usage")?.let { lastUsage = it }
                event.optJSONObject("response")?.optJSONObject("usage")?.let { lastUsage = it }
                when (event.optString("type")) {
                    "response.failed", "response.incomplete", "error" ->
                        throw ResponsesStreamError(ChatGptResponses.errorTextOfEvent(event))
                    "response.refusal.delta", "response.refusal.done" ->
                        throw ResponsesStreamError("رفض المزود تنفيذ الطلب (refusal)")
                    "response.output_text.delta" -> {
                        val part = event.optString("delta", "")
                        val maxChars = if (strictMode) ChatGptResponses.REPLY_LIMIT_CHARS else ChatGptResponses.LENIENT_REPLY_LIMIT_CHARS
                        if (streamed.length + part.length > maxChars) {
                            throw ResponsesStreamError("الرد أطول من الحد المسموح ($maxChars حرفاً)")
                        }
                        streamed.append(part)
                        if (part.isNotEmpty()) onDelta?.invoke(part)
                    }
                    "response.completed" -> completed = event.optJSONObject("response") ?: event
                    "response.done" -> if (!strictMode) completed = event.optJSONObject("response") ?: event
                }
                false
            }
        } catch (failure: ResponsesStreamError) {
            streamFailure = failure.message ?: "فشل بث الرد"
        } catch (_: SocketTimeoutException) {
            streamFailure = "انتهت مهلة بث الرد"
        } catch (_: IOException) {
            streamFailure = "انقطع الاتصال أثناء بث الرد"
        } catch (failure: Exception) {
            streamFailure = "استجابة بث غير صالحة (${failure.javaClass.simpleName})"
        }
        if (streamFailure != null) {
            return ResponsesReply(error = streamFailure, elapsedMs = System.currentTimeMillis() - started)
        }
        val response = completed
        if (response == null) {
            if (!strictMode && streamed.isNotEmpty()) {
                return ResponsesReply(
                    text = streamed.toString(),
                    promptTokens = lastUsage?.optInt("input_tokens", lastUsage?.optInt("prompt_tokens", 0) ?: 0) ?: 0,
                    outputTokens = lastUsage?.optInt("output_tokens", lastUsage?.optInt("completion_tokens", 0) ?: 0) ?: 0,
                    elapsedMs = System.currentTimeMillis() - started
                )
            }
            return ResponsesReply(
                error = "انقطع بث الرد قبل اكتماله (بلا response.completed)",
                elapsedMs = System.currentTimeMillis() - started
            )
        }
        val parsed = try {
            extractFinal(response, if (streamed.isEmpty()) null else streamed.toString(), strictMode)
        } catch (failure: ResponsesStreamError) {
            ResponsesReply(error = failure.message ?: "استجابة غير صالحة")
        } catch (failure: Exception) {
            ResponsesReply(error = "استجابة غير صالحة (${failure.javaClass.simpleName})")
        }
        return parsed.copy(elapsedMs = System.currentTimeMillis() - started)
    }

    fun parseResponseJson(
        raw: String,
        started: Long = System.currentTimeMillis(),
        strictMode: Boolean = true,
        onDelta: ((String) -> Unit)? = null
    ): ResponsesReply {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.startsWith("event:") || trimmed.startsWith("data:") || trimmed.startsWith(":")) {
            return readStream(trimmed.byteInputStream(Charsets.UTF_8), onDelta, strictMode)
        }
        val root = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            val preview = trimmed.replace(Regex("[\\r\\n\\t]+"), " ").take(80)
            val detail = if (preview.isBlank()) "empty" else "len=${raw.length}: $preview"
            return ResponsesReply(error = "استجابة غير صالحة (${e.javaClass.simpleName} · $detail)", elapsedMs = System.currentTimeMillis() - started)
        }
        if (!root.isNull("error") && root.optString("status") != "completed") {
            return ResponsesReply(error = ChatGptResponses.errorTextOfEvent(root), elapsedMs = System.currentTimeMillis() - started)
        }
        val parsed = try {
            extractFinal(root, null, strictMode)
        } catch (failure: ResponsesStreamError) {
            ResponsesReply(error = failure.message ?: "استجابة غير صالحة")
        } catch (failure: Exception) {
            ResponsesReply(error = "استجابة غير صالحة (${failure.javaClass.simpleName})")
        }
        return parsed.copy(elapsedMs = System.currentTimeMillis() - started)
    }

    private fun extractFinal(response: JSONObject, streamed: String?, strictMode: Boolean = true): ResponsesReply {
        if (!response.isNull("error")) {
            throw ResponsesStreamError(ChatGptResponses.errorTextOfEvent(JSONObject().put("response", response)))
        }
        val respStatus = response.optString("status")
        if (strictMode) {
            if (respStatus != "completed" || !response.isNull("incomplete_details")) {
                throw ResponsesStreamError(ChatGptResponses.errorTextOfEvent(JSONObject().put("response", response)))
            }
            val output = response.optJSONArray("output") ?: throw ResponsesStreamError("رد ChatGPT بلا مخرجات")
            var answer: String? = null
            for (index in 0 until output.length()) {
                val item = output.optJSONObject(index) ?: throw ResponsesStreamError("رد ChatGPT غير صالح")
                if (item.optString("type") == "reasoning") continue
                if (item.optString("type") != "message" || item.optString("role") != "assistant") {
                    throw ResponsesStreamError("رد ChatGPT غير صالح (مخرجات غير متوقعة)")
                }
                if (item.optString("status") != "completed" || answer != null) {
                    throw ResponsesStreamError("رد ChatGPT غير مكتمل")
                }
                val parts = item.optJSONArray("content") ?: throw ResponsesStreamError("رد ChatGPT بلا محتوى")
                if (parts.length() != 1) throw ResponsesStreamError("رد ChatGPT غير صالح (أجزاء متعددة)")
                val part = parts.optJSONObject(0) ?: throw ResponsesStreamError("رد ChatGPT غير صالح")
                val type = part.optString("type")
                if (type == "refusal") throw ResponsesStreamError("رفض المزود تنفيذ الطلب (refusal)")
                if (type != "output_text") throw ResponsesStreamError("رد ChatGPT غير صالح (نوع المحتوى $type)")
                answer = (part.opt("text") as? String) ?: throw ResponsesStreamError("رد ChatGPT بلا نص")
            }
            val text = answer ?: throw ResponsesStreamError("رد ChatGPT بلا نص")
            if (streamed != null && text != streamed) {
                throw ResponsesStreamError("اختلاف نص البث عن الرد النهائي — أعد المحاولة")
            }
            val usage = response.optJSONObject("usage")
            return ResponsesReply(
                text = text,
                promptTokens = usage?.optInt("input_tokens", 0) ?: 0,
                outputTokens = usage?.optInt("output_tokens", 0) ?: 0
            )
        }

        if (respStatus == "failed" || respStatus == "cancelled" || respStatus == "incomplete") {
            throw ResponsesStreamError(ChatGptResponses.errorTextOfEvent(JSONObject().put("response", response)))
        }
        val output = response.optJSONArray("output")
        val finalPhaseTexts = mutableListOf<String>()
        val assistantTexts = mutableListOf<String>()
        val commentaryTexts = mutableListOf<String>()
        if (output != null) {
            for (index in 0 until output.length()) {
                val item = output.optJSONObject(index) ?: continue
                val itemType = item.optString("type")
                if (itemType == "reasoning" || (itemType.isNotBlank() && itemType != "message")) continue
                val role = item.optString("role")
                if (role.isNotBlank() && role != "assistant") continue
                val itemStatus = item.optString("status")
                if (itemStatus == "failed" || itemStatus == "incomplete") {
                    throw ResponsesStreamError("رد ChatGPT غير مكتمل (status=$itemStatus)")
                }
                val itemText = StringBuilder()
                val rawContent = item.opt("content")
                when (rawContent) {
                    is String -> itemText.append(rawContent)
                    is org.json.JSONArray -> {
                        for (pIdx in 0 until rawContent.length()) {
                            val part = rawContent.optJSONObject(pIdx) ?: continue
                            val partType = part.optString("type")
                            if (partType == "refusal") throw ResponsesStreamError("رفض المزود تنفيذ الطلب (refusal)")
                            if (partType == "output_text" || partType == "text" || partType.isBlank()) {
                                val t = part.optString("text", "")
                                if (t.isNotEmpty()) itemText.append(t)
                            }
                        }
                    }
                }
                val cleaned = itemText.toString().trim()
                if (cleaned.isNotEmpty()) {
                    when (item.optString("phase").lowercase()) {
                        "final_answer", "final" -> finalPhaseTexts.add(cleaned)
                        "commentary" -> commentaryTexts.add(cleaned)
                        else -> assistantTexts.add(cleaned)
                    }
                }
            }
        }
        val text = when {
            finalPhaseTexts.isNotEmpty() -> finalPhaseTexts.joinToString("\n")
            assistantTexts.isNotEmpty() -> assistantTexts.joinToString("\n")
            response.optString("output_text").isNotBlank() -> response.optString("output_text").trim()
            !streamed.isNullOrBlank() -> streamed.trim()
            commentaryTexts.isNotEmpty() -> commentaryTexts.joinToString("\n")
            else -> throw ResponsesStreamError("رد ChatGPT بلا نص")
        }
        val usage = response.optJSONObject("usage")
        return ResponsesReply(
            text = text,
            promptTokens = usage?.optInt("input_tokens", 0)?.takeIf { it > 0 } ?: usage?.optInt("prompt_tokens", 0) ?: 0,
            outputTokens = usage?.optInt("output_tokens", 0)?.takeIf { it > 0 } ?: usage?.optInt("completion_tokens", 0) ?: 0
        )
    }

    fun listModels(bearer: String): ChatGptModelsResult {
        val started = System.currentTimeMillis()
        val request = Request.Builder()
            .url(ChatGptResponses.MODELS_URL)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $bearer")
            .get()
            .build()
        return try {
            http.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - started
                if (resp.code !in 200..299) {
                    ChatGptModelsResult(error = ChatGptResponses.errorTextOfBody(resp.code, raw), httpCode = resp.code, elapsedMs = ms)
                } else {
                    val models = try {
                        ChatGptResponses.parseCatalog(raw.toByteArray())
                    } catch (_: Exception) {
                        emptyList()
                    }
                    ChatGptModelsResult(models, if (models.isEmpty()) "لم تُرجع قائمة الموديلات أي موديل صالح" else "", resp.code, ms)
                }
            }
        } catch (_: SocketTimeoutException) {
            ChatGptModelsResult(error = "انتهت مهلة جلب موديلات ChatGPT", elapsedMs = System.currentTimeMillis() - started)
        } catch (e: Exception) {
            ChatGptModelsResult(error = "تعذّر جلب موديلات ChatGPT (${e.javaClass.simpleName})", elapsedMs = System.currentTimeMillis() - started)
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
