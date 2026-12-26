package com.localskydive.agent.ocr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DeepSeekUploadResult(
    val ok: Boolean,
    val fileId: String = "",
    val filename: String = "",
    val purpose: String = "",
    val bytes: Long = 0L,
    val httpCode: Int = 0,
    val error: String = ""
)

data class DeepSeekFileQaResult(
    val ok: Boolean,
    val answer: String = "",
    val fileId: String = "",
    val purpose: String = "",
    val elapsedMs: Long = 0L,
    val error: String = ""
)

/**
 * Direct DeepSeek Files API + File Parsing client (api.deepseek.com):
 *  Step 1: POST /files (multipart with `purpose` field BEFORE `file` field per DeepSeek API spec).
 *    - `text_recognition` / `rich_layout_recognition` for PDF, DOC/DOCX, PPT/PPTX, PNG/JPEG/WebP/GIF/BMP/TIFF (<= 100 MiB)
 *    - `user_data` for TXT/MD/CSV/JSON/code/XLSX/XLS/EPUB/MOBI (<= 32 MiB, unbilled upload)
 *  Step 2: POST /chat/completions referencing `{"type":"file","file_id":"..."}` alongside the prompt.
 *
 * Pure JVM/OkHttp (fully unit-testable with a local StubServer).
 */
class DeepSeekFilesClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(130, TimeUnit.SECONDS)
        .readTimeout(150, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetMediaType = "application/octet-stream".toMediaType()

    suspend fun uploadAndQuery(
        baseUrl: String,
        apiKey: String,
        modelName: String,
        file: File,
        question: String,
        richLayout: Boolean = false
    ): DeepSeekFileQaResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (apiKey.isBlank()) {
            return@withContext DeepSeekFileQaResult(ok = false, error = "مفتاح DeepSeek API غير مضبوط.")
        }
        if (!file.exists() || !file.isFile) {
            return@withContext DeepSeekFileQaResult(ok = false, error = "الملف غير موجود: ${file.name}")
        }
        val purpose = selectPurpose(file.name, richLayout)
        val maxBytes = if (purpose == PURPOSE_USER_DATA) MAX_USER_DATA_BYTES else MAX_PARSED_BYTES
        if (file.length() > maxBytes) {
            val limitMb = maxBytes / (1024 * 1024)
            return@withContext DeepSeekFileQaResult(
                ok = false,
                error = "حجم الملف يتجاوز حد DeepSeek Files API ($limitMb MB)."
            )
        }
        val up = uploadFile(baseUrl, apiKey, file, purpose)
        if (!up.ok || up.fileId.isBlank()) {
            return@withContext DeepSeekFileQaResult(
                ok = false,
                purpose = purpose,
                elapsedMs = System.currentTimeMillis() - started,
                error = up.error.ifBlank { "فشل رفع وتحليل الملف (HTTP ${up.httpCode})" }
            )
        }
        val chatEndpoint = chatCompletionsEndpoint(baseUrl)
        val prompt = question.trim().ifBlank {
            "Extract the full text of this document accurately in its original language (Arabic/English), preserving tables as Markdown."
        }
        val userContent = JSONArray()
            .put(JSONObject().put("type", "file").put("file_id", up.fileId))
            .put(JSONObject().put("type", "text").put("text", prompt))
        val payload = JSONObject()
            .put("model", modelName.ifBlank { "deepseek-flash" })
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", userContent)
                )
            )
        val req = Request.Builder()
            .url(chatEndpoint)
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val elapsed = System.currentTimeMillis() - started
                if (!resp.isSuccessful) {
                    return@withContext DeepSeekFileQaResult(
                        ok = false,
                        fileId = up.fileId,
                        purpose = purpose,
                        elapsedMs = elapsed,
                        error = "فشل قراءة الملف من DeepSeek (HTTP ${resp.code}): ${raw.take(220)}"
                    )
                }
                val root = JSONObject(raw)
                val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                val answer = msg?.optString("content", "")?.trim().orEmpty()
                if (answer.isBlank()) {
                    DeepSeekFileQaResult(
                        ok = false,
                        fileId = up.fileId,
                        purpose = purpose,
                        elapsedMs = elapsed,
                        error = "أرجع DeepSeek رداً فارغاً بعد تحليل الملف."
                    )
                } else {
                    DeepSeekFileQaResult(
                        ok = true,
                        answer = answer,
                        fileId = up.fileId,
                        purpose = purpose,
                        elapsedMs = elapsed
                    )
                }
            }
        } catch (e: Exception) {
            DeepSeekFileQaResult(
                ok = false,
                fileId = up.fileId,
                purpose = purpose,
                elapsedMs = System.currentTimeMillis() - started,
                error = "خطأ اتصال بـ DeepSeek: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    fun uploadFile(
        baseUrl: String,
        apiKey: String,
        file: File,
        purpose: String
    ): DeepSeekUploadResult {
        val endpoint = filesEndpoint(baseUrl)
        // DeepSeek API explicitly requires `purpose` form field BEFORE `file` part!
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("purpose", purpose)
            .addFormDataPart("file", file.name, file.asRequestBody(octetMediaType))
            .build()
        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiKey")
            .post(multipart)
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return DeepSeekUploadResult(
                        ok = false,
                        httpCode = resp.code,
                        error = friendlyUploadError(resp.code, raw)
                    )
                }
                val obj = JSONObject(raw)
                DeepSeekUploadResult(
                    ok = true,
                    fileId = obj.optString("id", ""),
                    filename = obj.optString("filename", file.name),
                    purpose = obj.optString("purpose", purpose),
                    bytes = obj.optLong("bytes", file.length()),
                    httpCode = resp.code
                )
            }
        } catch (e: Exception) {
            DeepSeekUploadResult(
                ok = false,
                error = "فشل رفع الملف إلى DeepSeek: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    companion object {
        const val PURPOSE_TEXT = "text_recognition"
        const val PURPOSE_RICH_LAYOUT = "rich_layout_recognition"
        const val PURPOSE_USER_DATA = "user_data"
        const val MAX_PARSED_BYTES = 100L * 1024L * 1024L
        const val MAX_USER_DATA_BYTES = 32L * 1024L * 1024L

        private val USER_DATA_EXTS = setOf(
            "txt", "md", "csv", "json", "xml", "yaml", "yml", "log", "html", "htm",
            "kt", "java", "py", "js", "ts", "sql", "xlsx", "xls", "epub", "mobi"
        )
        private val PARSED_DOC_EXTS = setOf(
            "pdf", "doc", "docx", "ppt", "pptx", "png", "jpg", "jpeg", "webp", "gif", "bmp", "tiff", "tif"
        )

        fun isDirectDeepSeekBase(baseUrl: String): Boolean {
            val u = baseUrl.trim().lowercase(Locale.US)
            return u.contains("api.deepseek.com")
        }

        fun isSupportedExtension(filename: String): Boolean {
            val ext = filename.substringAfterLast('.', "").lowercase(Locale.US)
            return ext in USER_DATA_EXTS || ext in PARSED_DOC_EXTS
        }

        fun selectPurpose(filename: String, richLayout: Boolean): String {
            val ext = filename.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext in USER_DATA_EXTS) return PURPOSE_USER_DATA
            return if (richLayout) PURPOSE_RICH_LAYOUT else PURPOSE_TEXT
        }

        fun filesEndpoint(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            return when {
                clean.endsWith("/files") -> clean
                clean.endsWith("/chat/completions") -> clean.removeSuffix("/chat/completions") + "/files"
                clean.endsWith("/v1") -> clean.removeSuffix("/v1") + "/files"
                else -> "$clean/files"
            }
        }

        fun chatCompletionsEndpoint(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            return when {
                clean.endsWith("/chat/completions") -> clean
                clean.endsWith("/v1") -> "$clean/chat/completions"
                else -> "$clean/chat/completions"
            }
        }

        fun friendlyUploadError(code: Int, rawBody: String): String = when (code) {
            400 -> "ملف غير مدعوم أو محمي بكلمة مرور أو تعذر تحليله (HTTP 400): ${rawBody.take(160)}"
            408 -> "انتهت مهلة رفع الملف (HTTP 408 — 120s)"
            413 -> "الملف أكبر من الحد المسموح 100MB (HTTP 413)"
            429 -> "عدد عمليات التحليل المتزامنة ممتلئ حالياً (HTTP 429)"
            504 -> "انتهت مهلة تحليل الملف على خادم DeepSeek (HTTP 504)"
            else -> "فشل DeepSeek Files API (HTTP $code): ${rawBody.take(160)}"
        }
    }
}
