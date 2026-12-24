package com.localskydive.agent.tools

/**
 * Pure JVM-testable shell command validation policy and constants shared by
 * [ShizukuBridge] and [SkydiveShizukuUserService].
 */
object ShizukuCommandPolicy {
    /**
     * android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES (hidden/API constant = 1).
     * UiAutomation MUST always be connected with this flag so the active AccessibilityService
     * stays connected and screenshots keep working.
     */
    const val FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1

    const val MAX_OUTPUT_CHARS = 6000
    const val MAX_ERR_OUTPUT_CHARS = 6800
    const val SHELL_TIMEOUT_SECONDS = 15L

    const val UIAUTOMATOR_BLOCK_REASON =
        "Blocked: 'uiautomator' disconnects the active AccessibilityService and breaks screenshots! Read the UI Tree & screenshot already provided to you instead."
    const val DESTRUCTIVE_BLOCK_REASON =
        "Blocked by SafetyGuard: destructive shell command rejected."
    const val EMPTY_BLOCK_REASON =
        "Error: empty command"

    val blockedShellPatterns = listOf(
        "rm ", "rm\t", "rmdir", "mkfs", "dd ", "reboot", "shutdown",
        "pm uninstall", "pm clear", "recovery", "fastboot", "wipe",
        "format", "su ", "passwd", "chmod 777 /"
    )

    // Avoid false-positive blocking of legitimate `input stylus swipe` / `input -d N swipe` commands.
    private val swipeWordRegex = Regex("""\bswipe\b""")

    sealed class ShellValidationResult {
        data class Allowed(val clean: String) : ShellValidationResult()
        data class Blocked(val reason: String) : ShellValidationResult()
    }

    fun validate(command: String): ShellValidationResult {
        val clean = command.trim()
        if (clean.isBlank()) {
            return ShellValidationResult.Blocked(EMPTY_BLOCK_REASON)
        }
        val lower = clean.lowercase()
        if (lower.contains("uiautomator")) {
            return ShellValidationResult.Blocked(UIAUTOMATOR_BLOCK_REASON)
        }
        val lowerWithoutSwipe = swipeWordRegex.replace(lower, " ")
        if (blockedShellPatterns.any { pattern ->
                val target = if (pattern == "wipe") lowerWithoutSwipe else lower
                target.contains(pattern)
            }
        ) {
            return ShellValidationResult.Blocked(DESTRUCTIVE_BLOCK_REASON)
        }
        return ShellValidationResult.Allowed(clean)
    }
}
