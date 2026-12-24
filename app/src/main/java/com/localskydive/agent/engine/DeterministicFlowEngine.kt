package com.localskydive.agent.engine

import com.localskydive.agent.accessibility.ScreenSnapshot
import kotlinx.coroutines.delay

enum class FlowActionKind {
    ACT,
    SKIP,
    COMPLETE,
    BACK,
    WAIT,
    ABORT
}

data class FlowDecision(
    val kind: FlowActionKind,
    val targetKey: String = "",
    val label: String = "",
    val note: String = "",
    val stabilityDelayMs: Long? = null
)

data class FlowStepRecord(
    val stepIndex: Int,
    val target: String,
    val decision: FlowDecision,
    val snapshot: ScreenSnapshot,
    val note: String = ""
)

data class DeterministicFlowConfig(
    val requireStableReads: Int = 2,
    val maxSteps: Int = 30,
    val maxWaitCount: Int = 10,
    val defaultStabilityDelayMs: Long = 130L,
    val skipStabilityDelayMs: Long = 450L,
    val waitDelayMs: Long = 250L,
    val allowedPackage: String = ""
)

enum class FlowStopReason {
    COMPLETED,
    SKIPPED,
    MAX_STEPS,
    MAX_WAIT,
    CANCELLED,
    LOCKED,
    PACKAGE_CHANGED,
    ABORTED
}

data class FlowRunResult(
    val reason: FlowStopReason,
    val stepsExecuted: Int,
    val records: List<FlowStepRecord>
)

/**
 * Pure-Kotlin deterministic UI flow runner (no Android UI dependencies; directly JVM-testable).
 * Enforces cancellation/lock checks, optional package identity guard, dual-read stability
 * confirmation before non-WAIT/non-BACK actions, wait/step caps, and per-step trace callbacks.
 */
object DeterministicFlowRunner {

    fun isSameStableDecision(a: FlowDecision, b: FlowDecision): Boolean =
        a.kind == b.kind && a.targetKey == b.targetKey && a.label == b.label

    suspend fun run(
        target: String,
        config: DeterministicFlowConfig = DeterministicFlowConfig(),
        captureSnapshot: () -> ScreenSnapshot,
        decide: (snapshot: ScreenSnapshot, stepIndex: Int) -> FlowDecision,
        execute: suspend (decision: FlowDecision, snapshot: ScreenSnapshot, stepIndex: Int) -> Boolean = { _, _, _ -> true },
        isCancelled: () -> Boolean = { false },
        isDeviceUnlocked: () -> Boolean = { true },
        onTraceStep: (FlowStepRecord) -> Unit = {},
        delayFn: suspend (Long) -> Unit = { delay(it) }
    ): FlowRunResult {
        val requireStable = config.requireStableReads.coerceAtLeast(1)
        val maxSteps = config.maxSteps.coerceAtLeast(0)
        val records = mutableListOf<FlowStepRecord>()
        var stepsExecuted = 0
        var waitCount = 0
        var lastUnstableDecision: FlowDecision? = null
        var stableStreak = 0

        for (stepIndex in 0 until maxSteps) {
            if (isCancelled()) {
                return FlowRunResult(FlowStopReason.CANCELLED, stepsExecuted, records)
            }
            if (!isDeviceUnlocked()) {
                return FlowRunResult(FlowStopReason.LOCKED, stepsExecuted, records)
            }

            val snapshot = captureSnapshot()
            if (config.allowedPackage.isNotBlank() && snapshot.packageName != config.allowedPackage) {
                val abortDecision = FlowDecision(
                    kind = FlowActionKind.ABORT,
                    targetKey = snapshot.packageName,
                    label = snapshot.packageName,
                    note = "package_changed:${snapshot.packageName} (expected ${config.allowedPackage})"
                )
                val record = FlowStepRecord(
                    stepIndex = stepIndex,
                    target = target,
                    decision = abortDecision,
                    snapshot = snapshot,
                    note = abortDecision.note
                )
                records.add(record)
                onTraceStep(record)
                return FlowRunResult(FlowStopReason.PACKAGE_CHANGED, stepsExecuted, records)
            }

            val decision = decide(snapshot, stepIndex)
            val needsStable = decision.kind != FlowActionKind.WAIT && decision.kind != FlowActionKind.BACK

            if (needsStable) {
                val prev = lastUnstableDecision
                if (prev != null && isSameStableDecision(prev, decision)) {
                    stableStreak++
                } else {
                    lastUnstableDecision = decision
                    stableStreak = 1
                }
                if (stableStreak < requireStable) {
                    val waitMs = decision.stabilityDelayMs ?: if (decision.kind == FlowActionKind.SKIP) {
                        config.skipStabilityDelayMs
                    } else {
                        config.defaultStabilityDelayMs
                    }
                    if (waitMs > 0L) delayFn(waitMs)
                    continue
                }
                lastUnstableDecision = null
                stableStreak = 0
            } else {
                lastUnstableDecision = null
                stableStreak = 0
            }

            val record = FlowStepRecord(
                stepIndex = stepIndex,
                target = target,
                decision = decision,
                snapshot = snapshot,
                note = decision.note
            )
            records.add(record)
            onTraceStep(record)
            stepsExecuted++

            when (decision.kind) {
                FlowActionKind.WAIT -> {
                    waitCount++
                    if (waitCount > config.maxWaitCount) {
                        return FlowRunResult(FlowStopReason.MAX_WAIT, stepsExecuted, records)
                    }
                    if (config.waitDelayMs > 0L) delayFn(config.waitDelayMs)
                }

                FlowActionKind.BACK -> {
                    val keepGoing = execute(decision, snapshot, stepIndex)
                    if (!keepGoing) {
                        return FlowRunResult(FlowStopReason.ABORTED, stepsExecuted, records)
                    }
                }

                FlowActionKind.ACT -> {
                    val keepGoing = execute(decision, snapshot, stepIndex)
                    if (!keepGoing) {
                        return FlowRunResult(FlowStopReason.ABORTED, stepsExecuted, records)
                    }
                }

                FlowActionKind.SKIP -> {
                    execute(decision, snapshot, stepIndex)
                    return FlowRunResult(FlowStopReason.SKIPPED, stepsExecuted, records)
                }

                FlowActionKind.COMPLETE -> {
                    execute(decision, snapshot, stepIndex)
                    return FlowRunResult(FlowStopReason.COMPLETED, stepsExecuted, records)
                }

                FlowActionKind.ABORT -> {
                    execute(decision, snapshot, stepIndex)
                    return FlowRunResult(FlowStopReason.ABORTED, stepsExecuted, records)
                }
            }
        }

        return FlowRunResult(FlowStopReason.MAX_STEPS, stepsExecuted, records)
    }
}
