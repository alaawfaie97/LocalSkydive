package com.localskydive.agent.tools

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.localskydive.agent.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional Shizuku privileged bridge (UID 2000 / shell).
 * Allows safe system commands (settings, dumpsys, svc, input, cmd) without needing a USB cable.
 */
object ShizukuBridge {
    const val REQUEST_CODE = 4201
    private const val BIND_RETRY_COOLDOWN_MS = 10_000L

    private val lastBindAttemptMs = AtomicLong(0L)

    @Volatile
    private var userService: ISkydiveShizukuService? = null

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            userService = if (service != null && service.isBinderAlive) {
                ISkydiveShizukuService.Stub.asInterface(service)
            } else {
                null
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            userService = null
        }
    }

    private fun buildUserServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(
                BuildConfig.APPLICATION_ID,
                SkydiveShizukuUserService::class.java.name
            )
        )
            .daemon(false)
            .processNameSuffix("shizuku_service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    fun bindUserService(): Boolean {
        if (!hasPermission()) return false
        return try {
            val args = boundArgs ?: buildUserServiceArgs().also { boundArgs = it }
            Shizuku.bindUserService(args, userServiceConnection)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun ensureUserServiceBinding() {
        val svc = userService
        if (svc != null) {
            val binder = try {
                svc.asBinder()
            } catch (_: Throwable) {
                null
            }
            if (binder != null && binder.isBinderAlive) return
            userService = null
        }
        if (!hasPermission()) return
        val now = System.currentTimeMillis()
        val prev = lastBindAttemptMs.get()
        if (now - prev < BIND_RETRY_COOLDOWN_MS) return
        if (lastBindAttemptMs.compareAndSet(prev, now)) {
            bindUserService()
        }
    }

    fun unbindUserService() {
        val args = boundArgs ?: return
        try {
            Shizuku.unbindUserService(args, userServiceConnection, true)
        } catch (_: Throwable) {
        } finally {
            userService = null
            boundArgs = null
        }
    }

    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        if (!isBinderAlive()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission(): Boolean {
        if (!isBinderAlive()) return false
        return try {
            if (!hasPermission()) {
                Shizuku.requestPermission(REQUEST_CODE)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun statusLabel(): String {
        return when {
            !isBinderAlive() -> "Shizuku is not running (open Shizuku app and start it)"
            hasPermission() -> "Shizuku connected & authorized (Shell access available)"
            else -> "Shizuku running — waiting for permission"
        }
    }

    /**
     * v2.1.6 — جاهزية قلم stylus للرسم على كانفس Notes/PENUP: Shizuku حيّ + صلاحية Shell ممنوحة.
     * آمنة إن غاب Shizuku/التطبيق (isBinderAlive/hasPermission يلتقطان أي Throwable → false).
     */
    fun isStylusShellReady(): Boolean = try {
        isBinderAlive() && hasPermission()
    } catch (_: Throwable) {
        false
    }

    suspend fun dumpSecondaryUiTreeJson(maxNodes: Int = 200): String? = withContext(Dispatchers.IO) {
        if (!hasPermission()) return@withContext null
        if (userService == null) {
            ensureUserServiceBinding()
        }
        val svc = userService ?: return@withContext null
        try {
            val binder = svc.asBinder()
            if (binder == null || !binder.isBinderAlive) {
                userService = null
                ensureUserServiceBinding()
                return@withContext null
            }
            svc.dumpUiHierarchyJson(maxNodes)
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun runSafeShell(command: String): String = withContext(Dispatchers.IO) {
        val clean = when (val verdict = ShizukuCommandPolicy.validate(command)) {
            is ShizukuCommandPolicy.ShellValidationResult.Blocked -> return@withContext verdict.reason
            is ShizukuCommandPolicy.ShellValidationResult.Allowed -> verdict.clean
        }
        if (!hasPermission()) {
            return@withContext "Error: Shizuku is not running or permission not granted."
        }

        // Prefer the bound Shizuku UserService when live; fall back cleanly to newProcess.
        if (userService == null) {
            ensureUserServiceBinding()
        }
        val svc = userService
        if (svc != null) {
            try {
                val binder = svc.asBinder()
                if (binder != null && binder.isBinderAlive) {
                    return@withContext svc.runShell(clean)
                } else {
                    userService = null
                    ensureUserServiceBinding()
                }
            } catch (_: Throwable) {
                userService = null
                ensureUserServiceBinding()
            }
        }

        try {
            // Shizuku.newProcess is a hidden/private static helper in Shizuku API 13
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val proc = method.invoke(null, arrayOf("sh", "-c", clean), null, null) as Process

            val out = StringBuilder()
            var truncatedOut = false
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (out.length < ShizukuCommandPolicy.MAX_OUTPUT_CHARS) {
                        out.appendLine(line)
                    } else {
                        truncatedOut = true
                    }
                    line = reader.readLine()
                }
            }
            BufferedReader(InputStreamReader(proc.errorStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (out.length < ShizukuCommandPolicy.MAX_ERR_OUTPUT_CHARS) {
                        out.appendLine("[err] $line")
                    }
                    line = reader.readLine()
                }
            }
            val exit = proc.waitFor()
            if (truncatedOut) {
                out.appendLine("[... output truncated at ${ShizukuCommandPolicy.MAX_OUTPUT_CHARS} chars]")
            }
            val text = out.toString().trim()
            if (text.isBlank()) "OK (exit=$exit)" else "exit=$exit\n$text"
        } catch (e: Throwable) {
            "Shizuku exec error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
