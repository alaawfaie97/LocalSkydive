package com.localskydive.agent

import com.localskydive.agent.accessibility.ScreenshotRetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotRetryPolicyTest {

    /** Simulates the system guard rejecting requests before [minIntervalMs] after the last capture. */
    private fun waitUntilAccepted(minIntervalMs: Long, sinceAcceptedMs: Long, maxWaitMs: Long): Long? {
        var elapsed = sinceAcceptedMs
        var waited = 0L
        var attempt = 0
        while (elapsed <= minIntervalMs) {
            val wait = ScreenshotRetryPolicy.nextDelayMs(
                ScreenshotRetryPolicy.ERROR_INTERVAL_SHORT, attempt, elapsed, waited, maxWaitMs
            )
            if (wait < 0L) return null
            elapsed += wait
            waited += wait
            attempt++
        }
        return waited
    }

    @Test
    fun everyRejectedStepOfTheJawakerTraceNowGetsItsPicture() {
        // Gaps recorded between the OCR screenshot and the step screenshot in the 2026-12-26 trace.
        for (gap in listOf(186L, 106L, 98L, 110L, 140L, 187L, 190L, 188L, 180L, 191L)) {
            val waited = waitUntilAccepted(333L, gap, ScreenshotRetryPolicy.DEFAULT_MAX_WAIT_MS)
            assertNotNull("gap=$gap", waited)
            assertTrue("gap=$gap waited=$waited", waited!! <= 300L)
        }
    }

    @Test
    fun olderOneSecondIntervalIsCoveredToo() {
        for (gap in listOf(0L, 100L, 400L, 900L)) {
            assertNotNull("gap=$gap", waitUntilAccepted(1_000L, gap, ScreenshotRetryPolicy.DEFAULT_MAX_WAIT_MS))
        }
    }

    @Test
    fun zeroWaitNeverDelays() {
        assertNull(waitUntilAccepted(333L, 100L, maxWaitMs = 0L))
    }

    @Test
    fun waitingIsBounded() {
        assertNull(waitUntilAccepted(60_000L, 0L, ScreenshotRetryPolicy.DEFAULT_MAX_WAIT_MS))
    }

    @Test
    fun permanentRefusalsAreNotRetriedAndInternalErrorsOnlyOnce() {
        for (code in listOf(
            ScreenshotRetryPolicy.ERROR_NO_ACCESS, ScreenshotRetryPolicy.ERROR_INVALID_DISPLAY,
            ScreenshotRetryPolicy.ERROR_SECURE_WINDOW, ScreenshotRetryPolicy.ERROR_EXCEPTION, ScreenshotRetryPolicy.ERROR_NO_REPLY
        )) {
            assertEquals("code=$code", -1L, ScreenshotRetryPolicy.nextDelayMs(code, 0, -1L, 0L, 1_200L))
        }
        assertTrue(ScreenshotRetryPolicy.nextDelayMs(ScreenshotRetryPolicy.ERROR_INTERNAL, 0, -1L, 0L, 1_200L) > 0L)
        assertEquals(-1L, ScreenshotRetryPolicy.nextDelayMs(ScreenshotRetryPolicy.ERROR_INTERNAL, 1, -1L, 150L, 1_200L))
    }

    @Test
    fun sharedFrameIsReusedOnlyForTheSameFreshUntouchedScreen() {
        assertTrue(ScreenshotRetryPolicy.canReuse(190L, 900L, sameInteraction = true, sameWindow = true))
        assertFalse(ScreenshotRetryPolicy.canReuse(901L, 900L, sameInteraction = true, sameWindow = true))
        assertFalse(ScreenshotRetryPolicy.canReuse(190L, 900L, sameInteraction = false, sameWindow = true))
        assertFalse(ScreenshotRetryPolicy.canReuse(190L, 900L, sameInteraction = true, sameWindow = false))
        assertFalse(ScreenshotRetryPolicy.canReuse(0L, 0L, sameInteraction = true, sameWindow = true))
    }

    @Test
    fun everyCodeHasAReadableReason() {
        for (code in -3..6) assertTrue(ScreenshotRetryPolicy.describe(code).isNotBlank())
        assertTrue(ScreenshotRetryPolicy.describe(99).contains("99"))
    }
}
