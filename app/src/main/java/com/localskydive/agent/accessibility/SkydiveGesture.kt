package com.localskydive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Single-pointer continuous gesture controller adapted from Joyride's SkydiveGesture.
 *
 * Supports:
 * - Multi-phase continuous drag (down / move / up / cancel) via StrokeDescription.continueStroke
 *   with a safety hold timeout so pointers can never remain stuck down.
 * - Long press, multi-point swipe paths (with optional anti-fling settle segment), and taps.
 * - Safe cancellation on user touch interruption, screen off, or service unbind.
 */
class SkydiveGesture(
    private val service: AccessibilityService,
    private val screenSizeProvider: () -> Pair<Int, Int>,
    private val holdLimitMs: Long = DEFAULT_HOLD_LIMIT_MS
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var held: Touch? = null
    private var lastGestureId: Long = 0L

    private inner class Touch(val id: Long, var x: Float, var y: Float) {
        var stroke: StrokeDescription = StrokeDescription(pointPath(x, y), 0L, 16L, true)
        var pending: Boolean = false
        var cancelled: Boolean = false
        val expiry = Runnable {
            if (held === this) {
                cancelActiveGesture(id)
            }
        }

        fun send(onDone: (Boolean) -> Unit) {
            pending = true
            dispatchStroke(stroke) { ok ->
                pending = false
                if (!ok) clear()
                if (cancelled && ok) {
                    release {}
                }
                onDone(ok && !cancelled)
            }
        }

        fun clear() {
            mainHandler.removeCallbacks(expiry)
            if (held === this) held = null
        }

        fun release(targetX: Float = x, targetY: Float = y, durationMs: Long = 16L, onDone: (Boolean) -> Unit) {
            clear()
            // Continue only the original pointer; never retry a failed release as a new tap.
            val endPath = if (targetX == x && targetY == y) {
                pointPath(x, y)
            } else {
                pointPath(x, y).apply { lineTo(targetX, targetY) }
            }
            val safeDuration = if (targetX == x && targetY == y) 1L else durationMs.coerceIn(16L, 2000L)
            try {
                dispatchStroke(stroke.continueStroke(endPath, 0L, safeDuration, false), onDone)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Gesture release continuation failed", e)
                onDone(false)
            }
        }
    }

    fun hasActiveGesture(): Boolean = held != null

    fun activeGestureId(): Long? = held?.id

    fun cancelActiveGesture(gestureId: Long? = null) {
        runOnMain {
            if (gestureId != null) {
                if (gestureId < lastGestureId) return@runOnMain
                lastGestureId = gestureId
            }
            val touch = held ?: return@runOnMain
            if (touch.cancelled) return@runOnMain
            touch.cancelled = true
            mainHandler.removeCallbacks(touch.expiry)
            if (!touch.pending) {
                touch.release {}
            }
        }
    }

    suspend fun tapAt(x: Float, y: Float, durationMs: Long = 55L): Boolean {
        val (safeX, safeY) = clampPoint(x, y)
        val safeDuration = durationMs.coerceIn(15L, 400L)
        return dispatchStrokeSuspend(StrokeDescription(pointPath(safeX, safeY), 0L, safeDuration))
    }

    suspend fun longPressAt(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        val (safeX, safeY) = clampPoint(x, y)
        val safeDuration = durationMs.coerceIn(300L, 5000L)
        return dispatchStrokeSuspend(StrokeDescription(pointPath(safeX, safeY), 0L, safeDuration))
    }

    suspend fun swipePath(
        points: List<Pair<Float, Float>>,
        durationMs: Long = 350L,
        addAntiFlingSettle: Boolean = false
    ): Boolean {
        if (points.size < 2) return false
        val clamped = points.map { clampPoint(it.first, it.second) }
        val (w, _) = screenSizeProvider()
        val path = Path().apply {
            moveTo(clamped[0].first, clamped[0].second)
            for (i in 1 until clamped.size) {
                lineTo(clamped[i].first, clamped[i].second)
            }
            if (addAntiFlingSettle) {
                val last = clamped.last()
                val settleX = (last.first + 0.5f).coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
                lineTo(settleX, last.second)
            }
        }
        val safeDuration = durationMs.coerceIn(60L, 5000L)
        return dispatchStrokeSuspend(StrokeDescription(path, 0L, safeDuration))
    }

    suspend fun dragBetween(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = 380L,
        holdBeforeMoveMs: Long = 0L
    ): Boolean {
        val (sx, sy) = clampPoint(fromX, fromY)
        val (ex, ey) = clampPoint(toX, toY)
        if (holdBeforeMoveMs <= 0L) {
            return swipePath(listOf(sx to sy, ex to ey), durationMs = durationMs, addAntiFlingSettle = true)
        }
        // Drag-and-drop with initial hold uses a single continued pointer stroke.
        val id = nextSyntheticGestureId()
        val downOk = dragPhaseSuspend(id, "down", sx, sy, holdBeforeMoveMs.coerceIn(80L, 3000L))
        if (!downOk) return false
        val moveOk = dragPhaseSuspend(id, "move", ex, ey, durationMs.coerceIn(60L, 4000L))
        if (!moveOk) {
            cancelActiveGesture(id)
            return false
        }
        return dragPhaseSuspend(id, "up", ex, ey, 16L)
    }

    fun dragPhase(
        gestureId: Long,
        phase: String,
        x: Float,
        y: Float,
        durationMs: Long = 32L,
        onDone: (Boolean) -> Unit
    ) {
        runOnMain {
            val normPhase = phase.trim().lowercase()
            if (normPhase == "cancel") {
                cancelActiveGesture(if (gestureId > 0L) gestureId else null)
                onDone(true)
                return@runOnMain
            }

            val (safeX, safeY) = clampPoint(x, y)
            val touch = held
            if (touch != null &&
                (touch.pending || touch.cancelled || gestureId != touch.id || gestureId <= 0L ||
                    (normPhase != "move" && normPhase != "up"))
            ) {
                onDone(false)
                return@runOnMain
            }

            when (normPhase) {
                "down" -> {
                    if (gestureId <= 0L || gestureId <= lastGestureId) {
                        onDone(false)
                        return@runOnMain
                    }
                    lastGestureId = gestureId
                    val next = Touch(gestureId, safeX, safeY)
                    val downMs = durationMs.coerceIn(16L, 3000L)
                    next.stroke = StrokeDescription(pointPath(safeX, safeY), 0L, downMs, true)
                    held = next
                    mainHandler.postDelayed(next.expiry, holdLimitMs)
                    next.send(onDone)
                }
                "move" -> {
                    if (touch == null) {
                        onDone(false)
                        return@runOnMain
                    }
                    // Android rejects an empty continuation; preserve the held pointer instead.
                    if (safeX == touch.x && safeY == touch.y) {
                        onDone(true)
                        return@runOnMain
                    }
                    val path = pointPath(touch.x, touch.y).apply { lineTo(safeX, safeY) }
                    val moveMs = durationMs.coerceIn(16L, 4000L)
                    try {
                        touch.stroke = touch.stroke.continueStroke(path, 0L, moveMs, true)
                        touch.x = safeX
                        touch.y = safeY
                        touch.send(onDone)
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "Gesture move continuation failed", e)
                        touch.clear()
                        onDone(false)
                    }
                }
                "up" -> {
                    if (touch == null) {
                        onDone(false)
                        return@runOnMain
                    }
                    touch.release(safeX, safeY, durationMs, onDone)
                }
                else -> onDone(false)
            }
        }
    }

    suspend fun dragPhaseSuspend(
        gestureId: Long,
        phase: String,
        x: Float,
        y: Float,
        durationMs: Long = 32L
    ): Boolean = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            if (phase.equals("down", ignoreCase = true) || phase.equals("move", ignoreCase = true)) {
                cancelActiveGesture(gestureId)
            }
        }
        dragPhase(gestureId, phase, x, y, durationMs) { ok ->
            if (cont.isActive) cont.resume(ok)
        }
    }

    private suspend fun dispatchStrokeSuspend(stroke: StrokeDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            runOnMain {
                if (held != null) {
                    if (cont.isActive) cont.resume(false)
                    return@runOnMain
                }
                dispatchStroke(stroke) { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
            }
        }

    private fun dispatchStroke(stroke: StrokeDescription, onDone: (Boolean) -> Unit) {
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                onDone(false)
            }
        }
        val accepted = try {
            service.dispatchGesture(gesture, callback, mainHandler)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gesture dispatch failed", e)
            false
        }
        if (!accepted) {
            onDone(false)
        }
    }

    private fun clampPoint(x: Float, y: Float): Pair<Float, Float> {
        val (w, h) = screenSizeProvider()
        val maxW = (w - 1).coerceAtLeast(1).toFloat()
        val maxH = (h - 1).coerceAtLeast(1).toFloat()
        return x.coerceIn(1f, maxW) to y.coerceIn(1f, maxH)
    }

    private fun pointPath(x: Float, y: Float): Path = Path().apply { moveTo(x, y) }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    @Synchronized
    private fun nextSyntheticGestureId(): Long {
        val next = maxOf(lastGestureId + 1L, System.nanoTime() and 0x7fffffffL)
        return next
    }

    companion object {
        private const val TAG = "SkydiveGesture"
        const val DEFAULT_HOLD_LIMIT_MS = 12_000L
    }
}
