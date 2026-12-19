package com.localskydive.agent.models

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
import java.util.concurrent.TimeUnit

data class DownloadState(
    val isDownloading: Boolean = false,
    val presetId: String = ModelCatalog.SICO_GUI_4B_Q4_0.id,
    val stageText: String = "",
    val progressPercent: Int = 0,
    val detailText: String = "",
    val errorText: String = ""
)

object ModelDownloadManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    fun getModelsDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getModelFile(context: Context, preset: ModelPreset): File =
        File(getModelsDir(context), preset.modelFileName)

    fun getMmprojFile(context: Context, preset: ModelPreset): File =
        File(getModelsDir(context), preset.mmprojFileName)

    fun isPresetDownloaded(context: Context, preset: ModelPreset): Boolean {
        val model = getModelFile(context, preset)
        val mmproj = getMmprojFile(context, preset)
        return model.exists() && model.length() > 10_000_000L &&
            mmproj.exists() && mmproj.length() > 1_000_000L
    }

    fun deletePreset(context: Context, preset: ModelPreset) {
        cancelDownload()
        val dir = getModelsDir(context)
        listOf(
            File(dir, preset.modelFileName),
            File(dir, "${preset.modelFileName}.part"),
            File(dir, preset.mmprojFileName),
            File(dir, "${preset.mmprojFileName}.part")
        ).forEach { if (it.exists()) it.delete() }

        _state.value = DownloadState(
            isDownloading = false,
            presetId = preset.id,
            stageText = "Deleted files for ${preset.displayName}."
        )
    }

    fun cancelDownload() {
        activeJob?.cancel()
        activeJob = null
        _state.value = _state.value.copy(
            isDownloading = false,
            stageText = "Download paused (you can resume later).",
            errorText = ""
        )
    }

    fun startDownload(context: Context, preset: ModelPreset) {
        if (_state.value.isDownloading) return
        val appCtx = context.applicationContext

        activeJob = scope.launch {
            try {
                val modelDest = getModelFile(appCtx, preset)
                val mmprojDest = getMmprojFile(appCtx, preset)

                // Step 1/2: Download Vision Projector (mmproj) first (smaller, quick feedback)
                if (!mmprojDest.exists() || mmprojDest.length() < 1_000_000L) {
                    downloadSingleFile(
                        url = preset.mmprojUrl,
                        destFile = mmprojDest,
                        presetId = preset.id,
                        stageLabel = "1/2 Downloading vision projector (${preset.mmprojFileName})"
                    )
                }

                // Step 2/2: Download Main GGUF Model
                if (!modelDest.exists() || modelDest.length() < 10_000_000L) {
                    downloadSingleFile(
                        url = preset.modelUrl,
                        destFile = modelDest,
                        presetId = preset.id,
                        stageLabel = "2/2 Downloading main model (${preset.modelFileName})"
                    )
                }

                _state.value = DownloadState(
                    isDownloading = false,
                    presetId = preset.id,
                    stageText = "Download complete ✅ (Model + Vision ready)",
                    progressPercent = 100,
                    detailText = "Path: ${getModelsDir(appCtx).absolutePath}"
                )
            } catch (_: CancellationException) {
                _state.value = _state.value.copy(
                    isDownloading = false,
                    stageText = "Download paused (can resume from here)."
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isDownloading = false,
                    errorText = "Download failed: ${e.message ?: "Check your internet connection and retry"}"
                )
            }
        }
    }

    private fun downloadSingleFile(
        url: String,
        destFile: File,
        presetId: String,
        stageLabel: String
    ) {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        var existingBytes = if (partFile.exists()) partFile.length() else 0L

        val reqBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        _state.value = DownloadState(
            isDownloading = true,
            presetId = presetId,
            stageText = stageLabel,
            progressPercent = 0,
            detailText = "Connecting to HuggingFace..."
        )

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                // Already fully downloaded in .part
                if (partFile.exists()) partFile.renameTo(destFile)
                return
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} from server")
            }

            val isResume = resp.code == 206
            if (!isResume && existingBytes > 0L) {
                existingBytes = 0L
            }

            val body = resp.body ?: throw IllegalStateException("Empty response from server")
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
                        if (now - lastUiUpdate >= 250L) {
                            lastUiUpdate = now
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else 0

                            val elapsedSec = ((now - speedStartTime).coerceAtLeast(1L)) / 1000.0
                            val mbPerSec = ((downloaded - speedStartBytes) / (1024.0 * 1024.0)) / elapsedSec
                            val dlMb = downloaded / (1024.0 * 1024.0)
                            val totMb = if (totalBytes > 0L) totalBytes / (1024.0 * 1024.0) else 0.0

                            val detail = if (totalBytes > 0L) {
                                String.format("%.1f / %.1f MB · %.1f MB/s (%d%%)", dlMb, totMb, mbPerSec, pct)
                            } else {
                                String.format("%.1f MB · %.1f MB/s", dlMb, mbPerSec)
                            }

                            _state.value = DownloadState(
                                isDownloading = true,
                                presetId = presetId,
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
            throw IllegalStateException("Could not save final file ${destFile.name}")
        }
    }
}
