package com.localskydive.agent.sandbox

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Thinking Brain v3 — Level 3 (5.1): غلاف Kotlin لـ`libpocketspawn.so` (JNI) — fork/execve/setsid/
 * أنبوبان stdout+stderr / قتل مجموعة العملية / waitpid بمهلة.
 *
 * - إن لم تكن المكتبة الأصلية موجودة (بناء تجريبي أو قبل تثبيت NDK) يسقط تلقائياً إلى
 *   `ProcessBuilder` مع destroy/destroyForcibly — نفس النتيجة العملية مع ضمان أقل (لا setpgid).
 * - كل القراءات بسقف [SandboxCommandPolicy.MAX_CAPTURE_BYTES] (256KB) لكل أنبوب.
 */
object PocketSpawn {

    private const val TAG = "PocketSpawn"
    private const val READ_CHUNK = 8192

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var nativeLoaded: Boolean = false

    data class Outcome(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val truncated: Boolean,
        val durationMs: Long,
        val usedNative: Boolean,
        val error: String = ""
    ) {
        val ok: Boolean get() = error.isEmpty()
        val killedBySignal: Int get() = if (exitCode > 128) exitCode - 128 else 0
    }

    @JvmStatic
    external fun nativeSpawn(
        argv: Array<String>,
        envp: Array<String>,
        cwd: String?,
        stdinFd: Int,
        outFds: IntArray
    ): Long

    @JvmStatic
    external fun nativeWaitFor(pid: Long, timeoutMs: Int, statusOut: IntArray): Int

    @JvmStatic
    external fun nativeReap(pid: Long, statusOut: IntArray): Int

    @JvmStatic
    external fun nativeKillGroup(pid: Long, sig: Int): Int

    @JvmStatic
    external fun nativeGroupExists(pid: Long): Int

    @JvmStatic
    external fun nativeRead(fd: Int, buf: ByteArray, off: Int, len: Int): Int

    @JvmStatic
    external fun nativeCloseFd(fd: Int)

    fun isNativeAvailable(): Boolean {
        if (loadAttempted) return nativeLoaded
        synchronized(this) {
            if (loadAttempted) return nativeLoaded
            nativeLoaded = try {
                System.loadLibrary("pocketspawn")
                true
            } catch (t: Throwable) {
                try {
                    Log.w(TAG, "libpocketspawn غير متاح — سقوط إلى ProcessBuilder (${t.javaClass.simpleName})")
                } catch (_: Throwable) {
                }
                false
            }
            loadAttempted = true
            return nativeLoaded
        }
    }

    /**
     * ينفّذ argv (مسارات مضيف حقيقية) مع بيئة صريحة، ويجمع stdout/stderr بسقف [maxCaptureBytes].
     * `hostCwd` مجلد عمل مضيف حقيقي (مثلاً cacheDir) — مجلد PRoot الداخلي يُمرَّر عبر وسيط `-w`.
     */
    fun run(
        argv: List<String>,
        env: Map<String, String>,
        hostCwd: File?,
        timeoutMs: Long,
        maxCaptureBytes: Int = SandboxCommandPolicy.MAX_CAPTURE_BYTES
    ): Outcome {
        if (argv.isEmpty()) {
            return Outcome(127, "", "", false, false, 0L, false, "argv فارغ")
        }
        return if (isNativeAvailable()) {
            runNative(argv, env, timeoutMs, maxCaptureBytes)
        } else {
            runFallback(argv, env, hostCwd, timeoutMs, maxCaptureBytes)
        }
    }

    // ==================== native path ====================

    private fun runNative(
        argv: List<String>,
        env: Map<String, String>,
        timeoutMs: Long,
        maxCaptureBytes: Int
    ): Outcome {
        val started = System.currentTimeMillis()
        val fds = IntArray(2)
        val pid = try {
            nativeSpawn(argv.toTypedArray(), SandboxCommandPolicy.toEnvpArray(env), null, -1, fds)
        } catch (t: Throwable) {
            return Outcome(127, "", "", false, false, 0L, false, "nativeSpawn فشل: ${t.message}")
        }
        if (pid <= 0) {
            return Outcome(127, "", "", false, false, 0L, true, "nativeSpawn أعاد pid=$pid (errno=${-pid})")
        }

        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val truncated = booleanArrayOf(false)

        val outThread = thread(name = "pocketspawn-out") {
            readFdLoop(fds[0], outBuf, maxCaptureBytes, truncated)
        }
        val errThread = thread(name = "pocketspawn-err") {
            readFdLoop(fds[1], errBuf, maxCaptureBytes, truncated)
        }

        val status = IntArray(1)
        var timedOut = false
        var exitCode: Int

        val r = nativeWaitFor(pid, timeoutMs.coerceAtLeast(1L).toInt(), status)
        when (r) {
            1 -> exitCode = status[0]
            2 -> exitCode = 128 + status[0]
            else -> {
                timedOut = true
                // 1) SIGTERM لمجموعة العملية كلها (-pgid) ثم انتظار 1.5s ثم 2) SIGKILL ثم انتظار حاجز
                nativeKillGroup(pid, SandboxCommandPolicy.SIGTERM)
                val afterTerm = nativeWaitFor(pid, SandboxCommandPolicy.TERM_WAIT_MS.toInt(), status)
                if (afterTerm == 1) {
                    exitCode = status[0]
                } else if (afterTerm == 2) {
                    exitCode = 128 + status[0]
                } else {
                    nativeKillGroup(pid, SandboxCommandPolicy.SIGKILL)
                    val afterKill = nativeReap(pid, status)
                    exitCode = when (afterKill) {
                        1 -> status[0]
                        2 -> 128 + status[0]
                        else -> 137
                    }
                }
            }
        }
        try {
            outThread.join(1_000)
            errThread.join(1_000)
        } catch (_: InterruptedException) {
        }
        // أغلق طرفي القراءة بعد انتهاء الابنة (يؤمّن EOF للخيوط)
        runCatching { nativeCloseFd(fds[0]) }
        runCatching { nativeCloseFd(fds[1]) }
        val duration = System.currentTimeMillis() - started
        return Outcome(
            exitCode = exitCode,
            stdout = outBuf.toString("UTF-8"),
            stderr = errBuf.toString("UTF-8"),
            timedOut = timedOut,
            truncated = truncated[0],
            durationMs = duration,
            usedNative = true
        )
    }

    private fun readFdLoop(fd: Int, sink: ByteArrayOutputStream, capBytes: Int, truncated: BooleanArray) {
        val buf = ByteArray(READ_CHUNK)
        try {
            while (true) {
                val n = nativeRead(fd, buf, 0, READ_CHUNK)
                if (n <= 0) break
                synchronized(sink) {
                    val remaining = capBytes - sink.size()
                    if (remaining <= 0) {
                        truncated[0] = true
                    } else {
                        val take = minOf(remaining, n)
                        sink.write(buf, 0, take)
                        if (take < n) truncated[0] = true
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ==================== fallback path ====================

    private fun runFallback(
        argv: List<String>,
        env: Map<String, String>,
        hostCwd: File?,
        timeoutMs: Long,
        maxCaptureBytes: Int
    ): Outcome {
        val started = System.currentTimeMillis()
        val pb = ProcessBuilder(argv)
        if (hostCwd != null && hostCwd.isDirectory) pb.directory(hostCwd)
        pb.environment().clear()
        pb.environment().putAll(env)
        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            return Outcome(127, "", "", false, false, System.currentTimeMillis() - started, false,
                "تعذّر تشغيل العملية: ${t.message}")
        }
        runCatching { proc.outputStream.close() }
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val truncated = booleanArrayOf(false)
        val outThread = thread(name = "pb-out") { pump(proc.inputStream, outBuf, maxCaptureBytes, truncated) }
        val errThread = thread(name = "pb-err") { pump(proc.errorStream, errBuf, maxCaptureBytes, truncated) }

        val finished = try {
            proc.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        var timedOut = false
        if (!finished) {
            timedOut = true
            runCatching { proc.destroy() }
            runCatching { proc.waitFor(SandboxCommandPolicy.TERM_WAIT_MS, TimeUnit.MILLISECONDS) }
            if (proc.isAlive) runCatching { proc.destroyForcibly() }
            runCatching { proc.waitFor(SandboxCommandPolicy.KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
        }
        runCatching { outThread.join(500) }
        runCatching { errThread.join(500) }
        val exit = try {
            proc.exitValue()
        } catch (_: Throwable) {
            137
        }
        return Outcome(
            exitCode = if (timedOut && exit == 0) 143 else exit,
            stdout = outBuf.toString("UTF-8"),
            stderr = errBuf.toString("UTF-8"),
            timedOut = timedOut,
            truncated = truncated[0],
            durationMs = System.currentTimeMillis() - started,
            usedNative = false
        )
    }

    private fun pump(src: java.io.InputStream, sink: ByteArrayOutputStream, capBytes: Int, truncated: BooleanArray) {
        val buf = ByteArray(READ_CHUNK)
        try {
            src.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    synchronized(sink) {
                        val remaining = capBytes - sink.size()
                        if (remaining <= 0) {
                            truncated[0] = true
                        } else {
                            val take = minOf(remaining, n)
                            sink.write(buf, 0, take)
                            if (take < n) truncated[0] = true
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }
}
