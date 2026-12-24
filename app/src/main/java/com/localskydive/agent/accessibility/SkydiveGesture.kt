package com.localskydive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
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

    /**
     * نقرة **بلا انتظار نتيجة** لكود غير معلّق يعمل على الخيط الرئيسي. ردّ dispatchGesture يصل على الخيط
     * الرئيسي نفسه، فأي `runBlocking { tapAt(..) }` من هناك = deadlock دائم يجمّد التطبيق والجوال.
     * تعيد true إذا قبل النظام الإيماءة.
     */
    fun tapNoWait(x: Float, y: Float, durationMs: Long = 55L): Boolean {
        if (held != null) return false
        val (safeX, safeY) = clampPoint(x, y)
        val stroke = StrokeDescription(pointPath(safeX, safeY), 0L, durationMs.coerceIn(15L, 400L))
        return try {
            service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Gesture dispatch failed", e)
            false
        }
    }

    suspend fun longPressAt(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        val (safeX, safeY) = clampPoint(x, y)
        val safeDuration = durationMs.coerceIn(300L, 5000L)
        return dispatchStrokeSuspend(StrokeDescription(pointPath(safeX, safeY), 0L, safeDuration))
    }

    suspend fun swipePath(
        points: List<Pair<Float, Float>>,
        durationMs: Long = 350L,
        addAntiFlingSettle: Boolean = false,
        startTimeMs: Long = 0L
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
        // v2.1.2 — startTime > 0 يؤخّر بداية الضربة (مثلاً 120ms في المحاولة البديلة للرسم) فتهدأ أي حركة
        // إغلاق/فتح لوحة قبل وصول الحبر للكانفس.
        val safeStart = startTimeMs.coerceIn(0L, MAX_STROKE_START_DELAY_MS)
        return dispatchStrokeSuspend(StrokeDescription(path, safeStart, safeDuration))
    }

    /**
     * Freedive Phase 5 — ضربة قلم متصلة (Path منحنيات Cubic Bézier) على كانفس تطبيق رسم:
     * نفس مسار [dispatchStrokeSuspend] (Path جاهز بإحداثيات مطلقة + مدة 60..3000ms).
     */
    suspend fun inkStroke(path: Path, durationMs: Long, startTimeMs: Long = 0L): Boolean =
        dispatchStrokeSuspend(
            StrokeDescription(
                path,
                startTimeMs.coerceIn(0L, MAX_STROKE_START_DELAY_MS),
                durationMs.coerceIn(60L, 3000L)
            )
        )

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

    /** نتيجة تنفيذ السحب: Native Drag (API 32+) أو مسار إصبع احتياطي أو فشل. */
    enum class DragMode { NATIVE, PATH, FAILED }

    /**
     * Freedive Phase 1 — سحب عنصر إلى عنصر:
     * - على API 32+: يحاول Native Drag أولاً (`ACTION_DRAG_START` على المصدر ثم `ACTION_DRAG_DROP` على الهدف).
     * - عند عدم دعم التطبيق للإجراءين، أو كان أحد الطرفين حقل تحرير/كلمة مرور → fallback لسحب بالمسار.
     */
    suspend fun dragElementToElement(
        from: UiElement,
        to: UiElement,
        durationMs: Long = 380L
    ): DragMode = dragElementToElement(
        from = from,
        to = to,
        fallbackFromX = from.tapCenterX.toFloat(),
        fallbackFromY = from.tapCenterY.toFloat(),
        fallbackToX = to.tapCenterX.toFloat(),
        fallbackToY = to.tapCenterY.toFloat(),
        durationMs = durationMs
    )

    suspend fun dragElementToElement(
        from: UiElement,
        to: UiElement,
        fallbackFromX: Float,
        fallbackFromY: Float,
        fallbackToX: Float,
        fallbackToY: Float,
        durationMs: Long = 380L
    ): DragMode {
        if (!from.editable && !to.editable && !from.isPassword && !to.isPassword &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2
        ) {
            if (tryNativeDrag(from, to)) return DragMode.NATIVE
        }
        return if (dragBetween(fallbackFromX, fallbackFromY, fallbackToX, fallbackToY, durationMs)) {
            DragMode.PATH
        } else {
            DragMode.FAILED
        }
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private suspend fun tryNativeDrag(from: UiElement, to: UiElement): Boolean {
        val started = onMainThread { NativeDragApi32.performDragStart(service, from) }
        if (!started) return false
        delay(NATIVE_DRAG_SETTLE_MS)
        val dropped = onMainThread { NativeDragApi32.performDrop(service, to) }
        if (dropped) return true
        onMainThread { NativeDragApi32.cancelDrag(service) }
        return false
    }

    private suspend fun onMainThread(block: () -> Boolean): Boolean = suspendCancellableCoroutine { cont ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val result = try {
                block()
            } catch (_: Throwable) {
                false
            }
            if (cont.isActive) cont.resume(result)
        } else {
            mainHandler.post {
                if (cont.isActive) {
                    val result = try {
                        block()
                    } catch (_: Throwable) {
                        false
                    }
                    if (cont.isActive) cont.resume(result)
                }
            }
        }
    }

    /**
     * Native Drag (API 32+) عبر إجراءات إمكانية الوصول الرسمية:
     * ACTION_DRAG_START (المصدر) → ACTION_DRAG_DROP (الهدف)، و ACTION_DRAG_CANCEL عند فشل الإفلات.
     * لا ننفّذ الإجراء إلا إذا أعلنه التطبيق في actionList (تطبيقات لا تدعمه → fallback بالمسار).
     */
    @RequiresApi(Build.VERSION_CODES.S_V2)
    private object NativeDragApi32 {
        private val ACTION_DRAG_START_ID = AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_START.id
        private val ACTION_DRAG_DROP_ID = AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_DROP.id
        private val ACTION_DRAG_CANCEL_ID = AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_CANCEL.id

        fun performDragStart(service: AccessibilityService, el: UiElement): Boolean =
            actOnElement(service, el, ACTION_DRAG_START_ID)

        fun performDrop(service: AccessibilityService, el: UiElement): Boolean =
            actOnElement(service, el, ACTION_DRAG_DROP_ID)

        fun cancelDrag(service: AccessibilityService): Boolean {
            val roots = readRoots(service, -1)
            try {
                for (root in roots) {
                    if (actOnAnyNode(root, ACTION_DRAG_CANCEL_ID, 0, intArrayOf(MAX_NODES))) return true
                }
            } catch (_: Throwable) {
            } finally {
                roots.forEach { safeRecycle(it) }
            }
            return false
        }

        private fun actOnElement(service: AccessibilityService, el: UiElement, actionId: Int): Boolean {
            val roots = readRoots(service, el.windowId)
            try {
                for (root in roots) {
                    if (actOnElementInTree(root, el, actionId, 0, intArrayOf(MAX_NODES))) return true
                }
            } catch (_: Throwable) {
            } finally {
                roots.forEach { safeRecycle(it) }
            }
            return false
        }

        private fun readRoots(service: AccessibilityService, windowId: Int): List<AccessibilityNodeInfo> {
            val roots = ArrayList<AccessibilityNodeInfo>(2)
            try {
                val wins = service.windows
                if (!wins.isNullOrEmpty()) {
                    for (w in wins) {
                        if (windowId < 0 || w.id == windowId) {
                            try {
                                w.root?.let { roots.add(it) }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (roots.isEmpty()) {
                try {
                    service.rootInActiveWindow?.let { roots.add(it) }
                } catch (_: Throwable) {
                }
            }
            return roots
        }

        private fun actOnElementInTree(
            node: AccessibilityNodeInfo,
            el: UiElement,
            actionId: Int,
            depth: Int,
            budget: IntArray
        ): Boolean {
            budget[0] -= 1
            if (depth > 24 || budget[0] < 0) return false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val boundsMatch = iou(rect, el.effectiveBounds) >= MATCH_IOU || iou(rect, el.bounds) >= MATCH_IOU
            if (boundsMatch && matchesLabel(node, el)) {
                val advertised = node.actionList.any { it.id == actionId }
                if (advertised && node.performAction(actionId)) return true
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val ok = try {
                    actOnElementInTree(child, el, actionId, depth + 1, budget)
                } finally {
                    safeRecycle(child)
                }
                if (ok) return true
            }
            return false
        }

        private fun actOnAnyNode(
            node: AccessibilityNodeInfo,
            actionId: Int,
            depth: Int,
            budget: IntArray
        ): Boolean {
            budget[0] -= 1
            if (depth > 24 || budget[0] < 0) return false
            if (node.actionList.any { it.id == actionId } && node.performAction(actionId)) return true
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val ok = try {
                    actOnAnyNode(child, actionId, depth + 1, budget)
                } finally {
                    safeRecycle(child)
                }
                if (ok) return true
            }
            return false
        }

        private fun matchesLabel(node: AccessibilityNodeInfo, el: UiElement): Boolean {
            val idOk = el.viewId.isBlank() || node.viewIdResourceName?.endsWith(el.viewId) == true
            if (!idOk) return false
            if (el.text.isBlank() && el.contentDescription.isBlank()) return true
            val nodeText = node.text?.toString()?.trim().orEmpty()
            val nodeDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val textOk = el.text.isBlank() || nodeText == el.text.trim()
            val descOk = el.contentDescription.isBlank() || nodeDesc == el.contentDescription.trim()
            return textOk && descOk
        }

        private fun iou(a: Rect, b: Rect): Float {
            if (a.isEmpty || b.isEmpty) return 0f
            val left = maxOf(a.left, b.left)
            val top = maxOf(a.top, b.top)
            val right = minOf(a.right, b.right)
            val bottom = minOf(a.bottom, b.bottom)
            if (right <= left || bottom <= top) return 0f
            val intersection = (right - left).toLong() * (bottom - top).toLong()
            val areaA = a.width().toLong() * a.height().toLong()
            val areaB = b.width().toLong() * b.height().toLong()
            val union = areaA + areaB - intersection
            return if (union <= 0L) 0f else intersection.toFloat() / union.toFloat()
        }

        private fun safeRecycle(node: AccessibilityNodeInfo?) {
            try {
                @Suppress("DEPRECATION")
                node?.recycle()
            } catch (_: Throwable) {
            }
        }

        private const val MATCH_IOU = 0.75f
        private const val MAX_NODES = 300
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
        /** انتظار قصير بعد ACTION_DRAG_START ليُحدّث النظام أهداف الإفلات (ACTION_DRAG_DROP). */
        const val NATIVE_DRAG_SETTLE_MS = 180L
        /** أقصى تأخير لبداية الضربة (startTime) — يُستخدم في المحاولة البديلة للرسم. */
        const val MAX_STROKE_START_DELAY_MS = 2_000L
    }
}
