package com.localskydive.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static safety check verifying that gesture helpers do not invoke blocking `runBlocking`
 * gesture calls on the main thread (which deadlocks `dispatchGesture` callbacks).
 */
class SkydiveGestureMainThreadTest {

    @Test
    fun gestureSources_exposeTapNoWaitAndAvoidRunBlockingGestureDispatch() {
        val gestureFile = File("src/main/java/com/localskydive/agent/accessibility/SkydiveGesture.kt")
        assertTrue("SkydiveGesture.kt should exist", gestureFile.exists())
        val gestureText = gestureFile.readText()
        assertTrue("SkydiveGesture must define tapNoWait", gestureText.contains("fun tapNoWait("))
        assertFalse(
            "SkydiveGesture must not wrap dispatchGesture in runBlocking",
            Regex("""runBlocking\s*\{[^}]*dispatchGesture""").containsMatchIn(gestureText)
        )

        val orchestrator = File("src/main/java/com/localskydive/agent/engine/AgentOrchestrator.kt").readText()
        assertFalse(
            "AgentOrchestrator must not call runBlocking { ... tapAt/longPressAt/swipePath }",
            Regex("""runBlocking\s*\{[^}]*\b(?:tapAt|longPressAt|swipePath|dragBetween|inkStrokePath)\s*\(""").containsMatchIn(orchestrator)
        )

        val drawing = File("src/main/java/com/localskydive/agent/engine/DrawingFlowCoordinator.kt").readText()
        assertFalse(
            "DrawingFlowCoordinator must not call runBlocking { ... tapAt/longPressAt/swipePath }",
            Regex("""runBlocking\s*\{[^}]*\b(?:tapAt|longPressAt|swipePath|dragBetween|inkStrokePath)\s*\(""").containsMatchIn(drawing)
        )
    }
}
