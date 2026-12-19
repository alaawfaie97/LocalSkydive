package com.localskydive.agent.tools

import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Optional Shizuku privileged bridge (UID 2000 / shell).
 * Allows safe system commands (settings, dumpsys, svc, input, cmd) without needing a USB cable.
 */
object ShizukuBridge {
    const val REQUEST_CODE = 4201

    private val blockedShellPatterns = listOf(
        "rm ", "rm\t", "rmdir", "mkfs", "dd ", "reboot", "shutdown",
        "pm uninstall", "pm clear", "recovery", "fastboot", "wipe",
        "format", "su ", "passwd", "chmod 777 /"
    )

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
            !isBinderAlive() -> "Shizuku غير شغّال (افتح تطبيق Shizuku وفعّله)"
            hasPermission() -> "Shizuku متصل ومصرّح ✅ (صلاحية Shell متاحة للوكيل)"
            else -> "Shizuku شغّال — بانتظار منح الصلاحية"
        }
    }

    suspend fun runSafeShell(command: String): String = withContext(Dispatchers.IO) {
        val clean = command.trim()
        if (clean.isBlank()) return@withContext "Error: empty command"
        val lower = clean.lowercase()
        if (lower.contains("uiautomator")) {
            return@withContext "Blocked: 'uiautomator' disconnects the active AccessibilityService and breaks screenshots! Read the UI Tree & screenshot already provided to you instead."
        }
        if (blockedShellPatterns.any { lower.contains(it) }) {
            return@withContext "Blocked by SafetyGuard: destructive shell command rejected."
        }
        if (!hasPermission()) {
            return@withContext "Error: Shizuku is not running or permission not granted."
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
                    if (out.length < 6000) {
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
                    if (out.length < 6800) {
                        out.appendLine("[err] $line")
                    }
                    line = reader.readLine()
                }
            }
            val exit = proc.waitFor()
            if (truncatedOut) {
                out.appendLine("[... output truncated at 6000 chars]")
            }
            val text = out.toString().trim()
            if (text.isBlank()) "OK (exit=$exit)" else "exit=$exit\n$text"
        } catch (e: Throwable) {
            "Shizuku exec error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
