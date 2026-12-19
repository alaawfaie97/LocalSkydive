package com.localskydive.agent.ui

/**
 * Single-fire reconnect state machine inspired by Joyride's ControlsWait.
 * Ensures a single activation tap resumes at most once, even across repeated
 * onResume() callbacks or accessibility service notifications.
 */
class ControlsWait @JvmOverloads constructor(
    var deadline: Long = 0L,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    enum class Result { IDLE, ENABLE, WAIT, READY, TIMEOUT }

    fun begin(now: Long) {
        deadline = now + timeoutMs
    }

    fun cancel() {
        deadline = 0L
    }

    fun isWaiting(): Boolean = deadline != 0L

    fun advance(now: Long, connected: Boolean, enabled: Boolean): Result {
        val result = when {
            deadline == 0L -> Result.IDLE
            !enabled -> Result.ENABLE
            now >= deadline -> Result.TIMEOUT
            connected -> Result.READY
            else -> Result.WAIT
        }
        if (result != Result.WAIT) {
            deadline = 0L
        }
        return result
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}
