package com.localskydive.agent

import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.engine.DeterministicFlowConfig
import com.localskydive.agent.engine.DeterministicFlowRunner
import com.localskydive.agent.engine.FlowActionKind
import com.localskydive.agent.engine.FlowDecision
import com.localskydive.agent.engine.FlowStepRecord
import com.localskydive.agent.engine.FlowStopReason
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeterministicFlowEngineTest {

    private fun snap(pkg: String = "com.example.notes"): ScreenSnapshot = ScreenSnapshot(
        packageName = pkg,
        screenWidth = 1440,
        screenHeight = 3120,
        elements = emptyList(),
        activeWindowCount = 1
    )

    @Test
    fun stabilityConfirmation_blocksOscillatingDecisions_andExecutesAfterMatchingReads() = runBlocking {
        val sequence = listOf(
            FlowDecision(FlowActionKind.ACT, targetKey = "row_a", label = "Remove", note = "a1"),
            FlowDecision(FlowActionKind.ACT, targetKey = "row_b", label = "Add", note = "b1"),
            FlowDecision(FlowActionKind.ACT, targetKey = "row_a", label = "Remove", note = "a2"),
            FlowDecision(FlowActionKind.COMPLETE, targetKey = "done", label = "Done", note = "c1"),
            FlowDecision(FlowActionKind.COMPLETE, targetKey = "done", label = "Done", note = "c2")
        )
        var idx = 0
        val executed = mutableListOf<FlowDecision>()
        val traced = mutableListOf<FlowStepRecord>()
        val delays = mutableListOf<Long>()

        val result = DeterministicFlowRunner.run(
            target = "@alpha",
            config = DeterministicFlowConfig(requireStableReads = 2, maxSteps = 20),
            captureSnapshot = { snap() },
            decide = { _, _ -> sequence[idx++.coerceAtMost(sequence.lastIndex)] },
            execute = { d, _, _ ->
                executed.add(d)
                true
            },
            onTraceStep = { traced.add(it) },
            delayFn = { delays.add(it) }
        )

        assertEquals(FlowStopReason.COMPLETED, result.reason)
        assertEquals(1, executed.size)
        assertEquals(FlowActionKind.COMPLETE, executed.single().kind)
        assertEquals("Done", executed.single().label)
        assertEquals(1, result.stepsExecuted)
        assertEquals(1, traced.size)
        assertEquals("@alpha", traced.single().target)
        assertEquals(FlowActionKind.COMPLETE, traced.single().decision.kind)
        assertEquals(4, delays.size)
    }

    @Test
    fun allowedPackageGuard_stopsWithPackageChangedAndTracesStep() = runBlocking {
        val traced = mutableListOf<FlowStepRecord>()
        var executedCount = 0

        val result = DeterministicFlowRunner.run(
            target = "@beta",
            config = DeterministicFlowConfig(allowedPackage = "com.example.notes"),
            captureSnapshot = { snap("com.android.launcher") },
            decide = { _, _ -> FlowDecision(FlowActionKind.ACT, label = "Remove") },
            execute = { _, _, _ ->
                executedCount++
                true
            },
            onTraceStep = { traced.add(it) },
            delayFn = {}
        )

        assertEquals(FlowStopReason.PACKAGE_CHANGED, result.reason)
        assertEquals(0, executedCount)
        assertEquals(0, result.stepsExecuted)
        assertEquals(1, traced.size)
        assertEquals(FlowActionKind.ABORT, traced.single().decision.kind)
        assertTrue(traced.single().note.contains("com.android.launcher"))
    }

    @Test
    fun cancellationAndLockChecks_stopImmediately() = runBlocking {
        var calls = 0
        val cancelledResult = DeterministicFlowRunner.run(
            target = "@cancel",
            captureSnapshot = {
                calls++
                snap()
            },
            decide = { _, _ -> FlowDecision(FlowActionKind.ACT) },
            isCancelled = { true },
            delayFn = {}
        )
        assertEquals(FlowStopReason.CANCELLED, cancelledResult.reason)
        assertEquals(0, calls)

        val lockedResult = DeterministicFlowRunner.run(
            target = "@lock",
            captureSnapshot = {
                calls++
                snap()
            },
            decide = { _, _ -> FlowDecision(FlowActionKind.ACT) },
            isDeviceUnlocked = { false },
            delayFn = {}
        )
        assertEquals(FlowStopReason.LOCKED, lockedResult.reason)
        assertEquals(0, calls)
    }

    @Test
    fun maxStepsAndMaxWaitCaps_areEnforced() = runBlocking {
        val waitTraced = mutableListOf<FlowStepRecord>()
        val waitRes = DeterministicFlowRunner.run(
            target = "@wait",
            config = DeterministicFlowConfig(maxSteps = 20, maxWaitCount = 3, waitDelayMs = 10L),
            captureSnapshot = { snap() },
            decide = { _, _ -> FlowDecision(FlowActionKind.WAIT, note = "still loading") },
            onTraceStep = { waitTraced.add(it) },
            delayFn = {}
        )
        assertEquals(FlowStopReason.MAX_WAIT, waitRes.reason)
        assertEquals(4, waitRes.stepsExecuted)
        assertEquals(4, waitTraced.size)

        val stepRes = DeterministicFlowRunner.run(
            target = "@steps",
            config = DeterministicFlowConfig(requireStableReads = 1, maxSteps = 3),
            captureSnapshot = { snap() },
            decide = { _, i -> FlowDecision(FlowActionKind.ACT, targetKey = "k$i", label = "Step $i") },
            delayFn = {}
        )
        assertEquals(FlowStopReason.MAX_STEPS, stepRes.reason)
        assertEquals(3, stepRes.stepsExecuted)
        assertEquals(3, stepRes.records.size)
    }

    @Test
    fun backAction_bypassesStabilityDelay_andRecordsTrace() = runBlocking {
        val executed = mutableListOf<FlowActionKind>()
        val traced = mutableListOf<FlowStepRecord>()
        val decisions = listOf(
            FlowDecision(FlowActionKind.BACK, note = "leave chat"),
            FlowDecision(FlowActionKind.SKIP, targetKey = "nc", label = "Add", note = "not connected"),
            FlowDecision(FlowActionKind.SKIP, targetKey = "nc", label = "Add", note = "not connected")
        )
        var i = 0
        val res = DeterministicFlowRunner.run(
            target = "@chat",
            config = DeterministicFlowConfig(requireStableReads = 2, maxSteps = 10),
            captureSnapshot = { snap() },
            decide = { _, _ -> decisions[i++.coerceAtMost(decisions.lastIndex)] },
            execute = { d, _, _ ->
                executed.add(d.kind)
                true
            },
            onTraceStep = { traced.add(it) },
            delayFn = {}
        )
        assertEquals(FlowStopReason.SKIPPED, res.reason)
        assertEquals(listOf(FlowActionKind.BACK, FlowActionKind.SKIP), executed)
        assertEquals(listOf(FlowActionKind.BACK, FlowActionKind.SKIP), traced.map { it.decision.kind })
    }
}
