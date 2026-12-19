package com.localskydive.agent.engine

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.localskydive.agent.models.ModelDownloadManager
import com.localskydive.agent.models.ModelPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class LocalServerState(
    val isStarting: Boolean = false,
    val isReady: Boolean = false,
    val backendLabel: String = "",
    val startupMs: Long = 0L,
    val statusMessage: String = "Local engine stopped",
    val lastLogs: List<String> = emptyList()
)

enum class LocalBackendMode(val id: String, val labelAr: String) {
    AUTO_NPU("auto_npu", "Auto (NPU → GPU → CPU)"),
    HEXAGON_NPU("hexagon_npu", "Hexagon NPU (HTP0)"),
    ADRENO_GPU("adreno_gpu", "Adreno GPU (OpenCL)"),
    ARM64_CPU("arm64_cpu", "Snapdragon ARM64 CPU");

    companion object {
        fun fromId(id: String?): LocalBackendMode =
            values().firstOrNull { it.id == id } ?: AUTO_NPU
    }
}

private enum class HardwareBackendTarget {
    HEXAGON,
    ADRENO_GPU,
    ARM64_CPU
}

object LocalServerManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverProcess: Process? = null
    private var monitorJob: Job? = null
    private var appContextRef: Context? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val healthClient = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(LocalServerState())
    val state: StateFlow<LocalServerState> = _state.asStateFlow()

    fun isRunning(): Boolean = serverProcess?.isAlive == true

    fun stopServer() {
        monitorJob?.cancel()
        monitorJob = null
        try {
            serverProcess?.destroy()
            if (serverProcess?.isAlive == true) {
                serverProcess?.destroyForcibly()
            }
        } catch (_: Exception) {
        }
        serverProcess = null
        appContextRef?.let { ctx ->
            try {
                ctx.stopService(Intent(ctx, LocalServerService::class.java))
            } catch (_: Exception) {
            }
        }
        appendLog("🛑 Local engine stopped.")
        _state.value = _state.value.copy(
            isStarting = false,
            isReady = false,
            statusMessage = "Local engine stopped."
        )
    }

    fun startServer(
        context: Context,
        preset: ModelPreset,
        preferHexagonNpu: Boolean = true,
        reasoningBudget: Int = 0
    ) {
        startServer(
            context = context,
            preset = preset,
            backendMode = if (preferHexagonNpu) LocalBackendMode.AUTO_NPU else LocalBackendMode.ARM64_CPU,
            reasoningBudget = reasoningBudget
        )
    }

    fun startServer(
        context: Context,
        preset: ModelPreset,
        backendMode: LocalBackendMode,
        reasoningBudget: Int = 0
    ) {
        val appCtx = context.applicationContext
        if (!ModelDownloadManager.isPresetDownloaded(appCtx, preset)) {
            val msg = "⚠️ Model not downloaded yet (${preset.modelFileName} + ${preset.mmprojFileName})."
            appendLog(msg)
            _state.value = _state.value.copy(statusMessage = msg)
            return
        }

        val nativeDir = appCtx.applicationInfo.nativeLibraryDir
        val serverBin = File(nativeDir, "libllama_server.so")
        if (!serverBin.exists()) {
            val msg = "❌ Binary not found: ${serverBin.absolutePath}"
            appendLog(msg)
            _state.value = _state.value.copy(statusMessage = msg)
            return
        }

        stopServer()
        appContextRef = appCtx
        try {
            ContextCompat.startForegroundService(appCtx, Intent(appCtx, LocalServerService::class.java))
        } catch (_: Exception) {
        }

        val modelFile = ModelDownloadManager.getModelFile(appCtx, preset)
        val mmprojFile = ModelDownloadManager.getMmprojFile(appCtx, preset)
        val workDir = appCtx.cacheDir

        val safeBudget = reasoningBudget.coerceIn(0, 32768)
        appendLog("=== Starting LocalServerManager (${backendMode.labelAr}) ===")
        appendLog("Binary: ${serverBin.absolutePath} (canExec=${serverBin.canExecute()})")
        appendLog("Model: ${modelFile.name} (${modelFile.length() / (1024 * 1024)} MB)")
        appendLog("MMProj: ${mmprojFile.name} (${mmprojFile.length() / (1024 * 1024)} MB)")
        appendLog("🧠 Thinking budget: $safeBudget (${if (safeBudget > 0) "thinking ON" else "thinking OFF"})")

        val plan: List<HardwareBackendTarget> = when (backendMode) {
            LocalBackendMode.AUTO_NPU -> listOf(
                HardwareBackendTarget.HEXAGON,
                HardwareBackendTarget.ADRENO_GPU,
                HardwareBackendTarget.ARM64_CPU
            )
            LocalBackendMode.HEXAGON_NPU -> listOf(HardwareBackendTarget.HEXAGON)
            LocalBackendMode.ADRENO_GPU -> listOf(HardwareBackendTarget.ADRENO_GPU)
            LocalBackendMode.ARM64_CPU -> listOf(HardwareBackendTarget.ARM64_CPU)
        }

        monitorJob = scope.launch {
            for ((idx, target) in plan.withIndex()) {
                if (!isActive) break
                val ok = launchInternal(nativeDir, workDir, serverBin, modelFile, mmprojFile, preset, target, safeBudget)
                if (ok) break
                if (idx + 1 < plan.size && isActive) {
                    val nextTarget = plan[idx + 1]
                    appendLog("🔄 ${target.name} failed — automatically falling back to ${nextTarget.name}...")
                }
            }
        }
    }

    private suspend fun launchInternal(
        nativeDir: String,
        workDir: File,
        serverBin: File,
        modelFile: File,
        mmprojFile: File,
        preset: ModelPreset,
        target: HardwareBackendTarget,
        reasoningBudget: Int
    ): Boolean {
        val backendName = when (target) {
            HardwareBackendTarget.HEXAGON -> "Hexagon NPU (HTP0)"
            HardwareBackendTarget.ADRENO_GPU -> "Adreno GPU (OpenCL)"
            HardwareBackendTarget.ARM64_CPU -> "Snapdragon ARM64 CPU"
        }
        val startTime = System.currentTimeMillis()
        _state.value = _state.value.copy(
            isStarting = true,
            isReady = false,
            backendLabel = backendName,
            statusMessage = "⏳ Starting $backendName and loading model..."
        )

        val cmd = mutableListOf(
            serverBin.absolutePath,
            "-m", modelFile.absolutePath,
            "--mmproj", mmprojFile.absolutePath,
            "--host", "127.0.0.1",
            "--port", "8080",
            "--ctx-size", "8192",
            "--parallel", "2",
            "--threads", "6",
            "--reasoning-budget", reasoningBudget.toString(),
            "--image-min-tokens", "512",
            "--image-max-tokens", "768",
            "--alias", preset.modelAlias
        )
        when (target) {
            HardwareBackendTarget.HEXAGON -> cmd.addAll(listOf("--device", "HTP0", "-ngl", "99"))
            HardwareBackendTarget.ADRENO_GPU -> cmd.addAll(listOf("--device", "GPU0", "-ngl", "99"))
            HardwareBackendTarget.ARM64_CPU -> cmd.addAll(listOf("-ngl", "0"))
        }

        appendLog("CMD [$backendName]: ${cmd.joinToString(" ")}")

        val pb = ProcessBuilder(cmd).apply {
            directory(workDir)
            redirectErrorStream(true)
            environment()["LD_LIBRARY_PATH"] = "$nativeDir:/system/lib64:/vendor/lib64"
            environment()["ADSP_LIBRARY_PATH"] = "$nativeDir;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp"
            environment()["GGML_HEXAGON_DEVICES"] = "0"
            environment()["TMPDIR"] = workDir.absolutePath
            environment()["HOME"] = workDir.absolutePath
        }

        val proc = try {
            pb.start()
        } catch (e: Exception) {
            val err = "❌ ProcessBuilder.start() failed: ${e.javaClass.simpleName}: ${e.message}"
            appendLog(err)
            _state.value = _state.value.copy(
                isStarting = false,
                isReady = false,
                statusMessage = err
            )
            return false
        }

        serverProcess = proc

        val logJob = scope.launch {
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        appendLog(line)
                        line = reader.readLine()
                    }
                }
            } catch (e: Exception) {
                appendLog("[stream closed] ${e.message}")
            }
        }

        for (tick in 1..90) {
            if (!proc.isAlive) {
                delay(200L) // allow final stderr lines to flush
                logJob.cancel()
                val exitCode = try { proc.exitValue() } catch (_: Exception) { -1 }
                val elapsed = System.currentTimeMillis() - startTime
                val errMsg = "❌ $backendName exited after ${elapsed}ms (exit=$exitCode) — check server logs below"
                appendLog(errMsg)
                _state.value = _state.value.copy(
                    isStarting = false,
                    isReady = false,
                    statusMessage = errMsg
                )
                return false
            }

            if (isServerHealthy()) {
                val startupMs = System.currentTimeMillis() - startTime
                val okMsg = "🟢 Engine running ($backendName · ${startupMs}ms · 127.0.0.1:8080)"
                appendLog("✅ $okMsg")
                _state.value = _state.value.copy(
                    isStarting = false,
                    isReady = true,
                    backendLabel = backendName,
                    startupMs = startupMs,
                    statusMessage = okMsg
                )
                proc.waitFor()
                val exitCode = try { proc.exitValue() } catch (_: Exception) { -1 }
                logJob.cancel()
                appendLog("⚠️ Engine stopped unexpectedly (exit=$exitCode)")
                _state.value = _state.value.copy(
                    isStarting = false,
                    isReady = false,
                    statusMessage = "Engine stopped (exit=$exitCode)."
                )
                return true
            }
            delay(1000L)
        }

        proc.destroyForcibly()
        logJob.cancel()
        val timeoutMsg = "❌ Startup timed out (90s) on $backendName — check server logs"
        appendLog(timeoutMsg)
        _state.value = _state.value.copy(
            isStarting = false,
            isReady = false,
            statusMessage = timeoutMsg
        )
        return false
    }

    private fun isServerHealthy(): Boolean {
        return try {
            val req = Request.Builder().url("http://127.0.0.1:8080/health").get().build()
            healthClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    private fun appendLog(line: String) {
        val clean = line.trim()
        if (clean.isBlank()) return
        val ts = timeFmt.format(Date())
        val cur = _state.value
        _state.value = cur.copy(lastLogs = (cur.lastLogs + "[$ts] $clean").takeLast(80))
    }
}
