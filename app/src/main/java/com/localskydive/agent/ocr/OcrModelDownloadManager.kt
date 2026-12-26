package com.localskydive.agent.ocr

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

data class OcrDownloadState(
    val isDownloading: Boolean = false,
    val packId: String = "",
    val stageText: String = "",
    val progressPercent: Int = 0,
    val detailText: String = "",
    val errorText: String = ""
)

/**
 * Resumable HuggingFace downloader for OCR packs (Nuqta-Arabic-OCR-0.8B GGUF & PP-OCRv5 Arabic ONNX).
 * Files live under `getExternalFilesDir(null)/ocr_models/` so they survive updates and stay private.
 */
object OcrModelDownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow(OcrDownloadState())
    val state: StateFlow<OcrDownloadState> = _state.asStateFlow()

    fun getOcrModelsDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "ocr_models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getFile(context: Context, fileName: String): File = File(getOcrModelsDir(context), fileName)

    fun isPackDownloaded(context: Context, pack: OcrEnginePack): Boolean =
        pack.files.all { spec ->
            val f = getFile(context, spec.fileName)
            f.exists() && f.isFile && f.length() >= spec.minBytes
        }

    fun deletePack(context: Context, pack: OcrEnginePack) {
        if (_state.value.isDownloading && _state.value.packId == pack.id) {
            cancelDownload()
        }
        val dir = getOcrModelsDir(context)
        for (spec in pack.files) {
            File(dir, spec.fileName).delete()
            File(dir, "${spec.fileName}.part").delete()
        }
        _state.value = OcrDownloadState(
            isDownloading = false,
            packId = pack.id,
            stageText = "تم حذف ملفات ${pack.displayName}."
        )
    }

    fun cancelDownload() {
        activeJob?.cancel()
        activeJob = null
        _state.value = _state.value.copy(
            isDownloading = false,
            stageText = "تم إيقاف التحميل مؤقتاً (يمكنك الاستكمال من نفس النقطة).",
            errorText = ""
        )
    }

    fun startDownload(context: Context, pack: OcrEnginePack, onFinished: (() -> Unit)? = null) {
        if (_state.value.isDownloading) return
        val appCtx = context.applicationContext
        activeJob = scope.launch {
            try {
                val total = pack.files.size
                pack.files.forEachIndexed { idx, spec ->
                    val dest = getFile(appCtx, spec.fileName)
                    if (!dest.exists() || dest.length() < spec.minBytes) {
                        downloadSingleFile(
                            url = spec.url,
                            destFile = dest,
                            packId = pack.id,
                            stageLabel = "${idx + 1}/$total تحميل ${spec.fileName}"
                        )
                    }
                }
                _state.value = OcrDownloadState(
                    isDownloading = false,
                    packId = pack.id,
                    stageText = "اكتمل تحميل ${pack.displayName} بنجاح ✅",
                    progressPercent = 100,
                    detailText = "المسار: ${getOcrModelsDir(appCtx).absolutePath}"
                )
                onFinished?.invoke()
            } catch (_: CancellationException) {
                _state.value = _state.value.copy(
                    isDownloading = false,
                    stageText = "تم إيقاف التحميل مؤقتاً."
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isDownloading = false,
                    errorText = "فشل تحميل ${pack.displayName}: ${e.message ?: e.javaClass.simpleName}"
                )
            }
        }
    }

    private fun downloadSingleFile(
        url: String,
        destFile: File,
        packId: String,
        stageLabel: String
    ) {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        var existingBytes = if (partFile.exists()) partFile.length() else 0L

        val reqBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        _state.value = OcrDownloadState(
            isDownloading = true,
            packId = packId,
            stageText = stageLabel,
            progressPercent = 0,
            detailText = "جاري الاتصال بـ HuggingFace..."
        )

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                if (partFile.exists()) partFile.renameTo(destFile)
                return
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} من السيرفر")
            }

            val isResume = resp.code == 206
            if (!isResume && existingBytes > 0L) existingBytes = 0L

            val body = resp.body ?: throw IllegalStateException("استجابة فارغة من السيرفر")
            val contentLength = body.contentLength()
            val totalBytes = if (contentLength > 0L) existingBytes + contentLength else -1L

            var downloaded = existingBytes
            val buffer = ByteArray(128 * 1024)
            var lastUiUpdate = 0L
            val speedStartTime = System.currentTimeMillis()
            val speedStartBytes = downloaded

            body.byteStream().use { input ->
                FileOutputStream(partFile, isResume).use { output ->
                    while (true) {
                        if (!scope.isActive || activeJob?.isCancelled == true) {
                            throw CancellationException("Cancelled")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdate >= 220L) {
                            lastUiUpdate = now
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else 0
                            val elapsedSec = ((now - speedStartTime).coerceAtLeast(1L)) / 1000.0
                            val mbPerSec = ((downloaded - speedStartBytes) / (1024.0 * 1024.0)) / elapsedSec
                            val dlMb = downloaded / (1024.0 * 1024.0)
                            val totMb = if (totalBytes > 0L) totalBytes / (1024.0 * 1024.0) else 0.0
                            val detail = if (totalBytes > 0L) {
                                String.format(Locale.US, "%.1f / %.1f MB · %.1f MB/s (%d%%)", dlMb, totMb, mbPerSec, pct)
                            } else {
                                String.format(Locale.US, "%.1f MB · %.1f MB/s", dlMb, mbPerSec)
                            }
                            _state.value = OcrDownloadState(
                                isDownloading = true,
                                packId = packId,
                                stageText = stageLabel,
                                progressPercent = pct,
                                detailText = detail
                            )
                        }
                    }
                    output.flush()
                }
            }
        }

        if (destFile.exists()) destFile.delete()
        if (!partFile.renameTo(destFile)) {
            throw IllegalStateException("تعذر حفظ الملف ${destFile.name}")
        }
    }
}
