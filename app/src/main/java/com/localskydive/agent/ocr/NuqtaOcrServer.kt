package com.localskydive.agent.ocr

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

data class NuqtaOcrResult(
    val ok: Boolean,
    val text: String = "",
    val elapsedMs: Long = 0L,
    val error: String = ""
)

/**
 * Dedicated on-demand local `llama-server` runner for **Nuqta-Arabic-OCR-0.8B** on port `8082`
 * (never collides with the main local LLM server on port `8080`).
 *
 * Uses bundled `libllama_server.so` + `libmtmd.so` (which natively supports `qwen35`), starts on
 * first OCR request (~1.5-3s on Snapdragon 8 Elite ARM64 CPU), stays warm for 3 minutes of
 * inactivity, and auto-stops so it never wastes RAM when idle.
 */
object NuqtaOcrServer {
    private const val PORT = OcrEngineCatalog.NUQTA_PORT
    private const val BASE_URL = "http://127.0.0.1:$PORT"
    private const val IDLE_SHUTDOWN_MS = 3 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var proc: Process? = null
    private var idleJob: Job? = null

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val healthClient = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()
    private val inferClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    fun isAvailable(context: Context): Boolean =
        OcrModelDownloadManager.isPackDownloaded(context, OcrEngineCatalog.NUQTA_0_8B)

    fun isRunning(): Boolean = proc?.isAlive == true

    fun stop() {
        idleJob?.cancel()
        idleJob = null
        try {
            proc?.destroy()
            if (proc?.isAlive == true) proc?.destroyForcibly()
        } catch (_: Exception) {
        }
        proc = null
    }

    private fun scheduleIdleStop() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_SHUTDOWN_MS)
            mutex.withLock { stop() }
        }
    }

    private fun isHealthy(): Boolean = try {
        val req = Request.Builder().url("$BASE_URL/health").get().build()
        healthClient.newCall(req).execute().use { it.isSuccessful }
    } catch (_: Exception) {
        false
    }

    private suspend fun ensureStarted(context: Context): String? {
        if (proc?.isAlive == true && isHealthy()) {
            scheduleIdleStop()
            return null
        }
        stop()
        val appCtx = context.applicationContext
        if (!isAvailable(appCtx)) {
            return "محرك Nuqta-Arabic-OCR-0.8B غير محمّل بعد — افتح مركز القراءة والـ OCR في تبويب الأدوات لتحميله."
        }
        val nativeDir = appCtx.applicationInfo.nativeLibraryDir
        val serverBin = File(nativeDir, "libllama_server.so")
        if (!serverBin.exists()) {
            return "ملف المحرك غير موجود: ${serverBin.absolutePath}"
        }
        val modelFile = OcrModelDownloadManager.getFile(appCtx, OcrEngineCatalog.NUQTA_MODEL_FILE)
        val mmprojFile = OcrModelDownloadManager.getFile(appCtx, OcrEngineCatalog.NUQTA_MMPROJ_FILE)
        val workDir = appCtx.cacheDir

        val cmd = listOf(
            serverBin.absolutePath,
            "-m", modelFile.absolutePath,
            "--mmproj", mmprojFile.absolutePath,
            "--host", "127.0.0.1",
            "--port", PORT.toString(),
            "--ctx-size", "8192",
            "--parallel", "1",
            "--threads", "6",
            "-ngl", "0",
            "--reasoning-budget", "0",
            "--image-max-tokens", "2048",
            "--alias", "nuqta-ocr-0.8b"
        )
        val pb = ProcessBuilder(cmd).apply {
            directory(workDir)
            redirectErrorStream(true)
            environment()["LD_LIBRARY_PATH"] = "$nativeDir:/system/lib64:/vendor/lib64"
            environment()["TMPDIR"] = workDir.absolutePath
            environment()["HOME"] = workDir.absolutePath
        }
        val startedProc = try {
            pb.start()
        } catch (e: Exception) {
            return "فشل تشغيل محرك Nuqta OCR: ${e.message}"
        }
        proc = startedProc
        // Drain stdout/stderr so the pipe never blocks
        scope.launch {
            runCatching { startedProc.inputStream.bufferedReader().forEachLine { } }
        }
        for (tick in 1..45) {
            if (!startedProc.isAlive) {
                val code = runCatching { startedProc.exitValue() }.getOrDefault(-1)
                proc = null
                return "توقف محرك Nuqta OCR أثناء الإقلاع (exit=$code)"
            }
            if (isHealthy()) {
                scheduleIdleStop()
                return null
            }
            delay(500L)
        }
        stop()
        return "انتهت مهلة تشغيل محرك Nuqta OCR المحلي."
    }

    suspend fun recognizeBitmap(
        context: Context,
        bitmap: Bitmap,
        mode: String = "document"
    ): NuqtaOcrResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        mutex.withLock {
            val startErr = ensureStarted(context)
            if (startErr != null) {
                return@withContext NuqtaOcrResult(ok = false, elapsedMs = System.currentTimeMillis() - started, error = startErr)
            }
            val jpegB64 = encodeBitmapForOcr(bitmap)
            val prompt = OcrEngineCatalog.nuqtaPromptForMode(mode)
            val userContent = JSONArray()
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegB64")))
                .put(JSONObject().put("type", "text").put("text", prompt))
            val payload = JSONObject()
                .put("model", "nuqta-ocr-0.8b")
                .put("temperature", 0.0)
                .put("max_tokens", 3072)
                .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject().put("role", "user").put("content", userContent)
                    )
                )
            val req = Request.Builder()
                .url("$BASE_URL/v1/chat/completions")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            try {
                inferClient.newCall(req).execute().use { resp ->
                    scheduleIdleStop()
                    val raw = resp.body?.string().orEmpty()
                    val elapsed = System.currentTimeMillis() - started
                    if (!resp.isSuccessful) {
                        return@withContext NuqtaOcrResult(
                            ok = false,
                            elapsedMs = elapsed,
                            error = "خطأ Nuqta OCR (HTTP ${resp.code}): ${raw.take(200)}"
                        )
                    }
                    val root = JSONObject(raw)
                    val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    val text = msg?.optString("content", "")?.trim().orEmpty()
                    if (text.isBlank()) {
                        NuqtaOcrResult(ok = false, elapsedMs = elapsed, error = "أرجع Nuqta OCR نصاً فارغاً.")
                    } else {
                        NuqtaOcrResult(ok = true, text = text, elapsedMs = elapsed)
                    }
                }
            } catch (e: Exception) {
                NuqtaOcrResult(
                    ok = false,
                    elapsedMs = System.currentTimeMillis() - started,
                    error = "فشل استدعاء Nuqta OCR: ${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }
    }

    private fun encodeBitmapForOcr(src: Bitmap): String {
        val maxSide = 1600
        val w = src.width
        val h = src.height
        val scaled = if (maxOf(w, h) > maxSide) {
            val scale = maxSide.toFloat() / maxOf(w, h).toFloat()
            Bitmap.createScaledBitmap(src, (w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), true)
        } else src
        val baos = ByteArrayOutputStream()
        try {
            scaled.compress(Bitmap.CompressFormat.JPEG, 90, baos)
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (scaled !== src) scaled.recycle()
        }
    }
}
