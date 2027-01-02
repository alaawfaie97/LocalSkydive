package com.localskydive.agent.accessibility

/**
 * Pure retry policy for `AccessibilityService.takeScreenshot`.
 *
 * Android rejects back-to-back `takeScreenshot` calls within its minimum interval (up to 1s on
 * older OS versions, shorter on newer ones) with `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`.
 * Previously those rejections were swallowed silently, leaving the model blind on steps that
 * immediately followed an OCR pass.
 */
object ScreenshotRetryPolicy {
    const val ERROR_INTERNAL = 1
    const val ERROR_NO_ACCESS = 2
    const val ERROR_INTERVAL_SHORT = 3
    const val ERROR_INVALID_DISPLAY = 4
    const val ERROR_INVALID_WINDOW = 5
    const val ERROR_SECURE_WINDOW = 6

    /** Internal codes (not from the system): timeout, exception, or empty hardware buffer. */
    const val ERROR_NO_REPLY = -1
    const val ERROR_EXCEPTION = -2
    const val ERROR_EMPTY_BUFFER = -3

    /** Covers the legacy 1000ms system interval with margin. */
    const val DEFAULT_MAX_WAIT_MS = 1_200L

    private const val FIRST_TARGET_GAP_MS = 360L
    private const val MIN_WAIT_MS = 60L
    private const val NEXT_WAIT_MS = 250L
    private const val INTERNAL_RETRY_MS = 150L
    private const val GIVE_UP = -1L

    /**
     * Delay in milliseconds before the next retry, or -1 to stop retrying.
     *
     * @param attempt Number of previous failed attempts for this capture (0 after the first rejection).
     * @param sinceAcceptedMs Milliseconds elapsed since the last accepted capture (negative if unknown).
     * @param waitedMs Total delay already spent waiting for this capture.
     */
    fun nextDelayMs(
        errorCode: Int,
        attempt: Int,
        sinceAcceptedMs: Long,
        waitedMs: Long,
        maxWaitMs: Long
    ): Long {
        val wait = when (errorCode) {
            ERROR_INTERVAL_SHORT ->
                if (attempt == 0 && sinceAcceptedMs in 0 until FIRST_TARGET_GAP_MS) {
                    (FIRST_TARGET_GAP_MS - sinceAcceptedMs).coerceAtLeast(MIN_WAIT_MS)
                } else {
                    NEXT_WAIT_MS
                }
            ERROR_INTERNAL, ERROR_EMPTY_BUFFER -> if (attempt == 0) INTERNAL_RETRY_MS else GIVE_UP
            else -> GIVE_UP
        }
        return if (wait > 0L && waitedMs + wait <= maxWaitMs) wait else GIVE_UP
    }

    /** Returns true if a cached frame can be reused instead of capturing a fresh one. */
    fun canReuse(ageMs: Long, reuseWithinMs: Long, sameInteraction: Boolean, sameWindow: Boolean): Boolean =
        reuseWithinMs > 0L && ageMs in 0..reuseWithinMs && sameInteraction && sameWindow

    fun describe(errorCode: Int): String = when (errorCode) {
        ERROR_INTERNAL -> "internal system error"
        ERROR_NO_ACCESS -> "accessibility service lacks permission"
        ERROR_INTERVAL_SHORT -> "screenshots requested faster than system interval"
        ERROR_INVALID_DISPLAY -> "invalid display"
        ERROR_INVALID_WINDOW -> "invalid window"
        ERROR_SECURE_WINDOW -> "window is protected from capture (FLAG_SECURE)"
        ERROR_NO_REPLY -> "system did not reply in time"
        ERROR_EXCEPTION -> "takeScreenshot request threw an exception"
        ERROR_EMPTY_BUFFER -> "empty screenshot buffer"
        else -> "error code $errorCode"
    }
}
