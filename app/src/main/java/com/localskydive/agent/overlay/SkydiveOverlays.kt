package com.localskydive.agent.overlay

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pure Kotlin auto-expiring mark store inspired by Joyride's InkMarks.
 * Keeps highlights, strokes, and captions bounded so overlays never clutter the screen.
 */
class InkMarks<T>(
    private val supersededMs: Long = DEFAULT_SUPERSEDED_MS,
    private val maxCaptions: Int = DEFAULT_MAX_CAPTIONS,
    private val maxMarks: Int = DEFAULT_MAX_MARKS
) {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun intersects(other: Box): Boolean =
            left < other.right && other.left < right && top < other.bottom && other.top < bottom
    }

    private data class Entry<T>(val value: T, val box: Box?, var expiresAt: Long)

    private val entries = ArrayDeque<Entry<T>>()

    val size: Int get() = entries.size

    fun forEach(action: (T) -> Unit) {
        for (entry in entries) action(entry.value)
    }

    fun items(): List<T> = entries.map { it.value }

    fun clear(): Boolean {
        if (entries.isEmpty()) return false
        entries.clear()
        return true
    }

    fun prune(now: Long): Boolean = entries.removeAll { it.expiresAt <= now }

    fun nextExpiry(): Long? {
        var earliest = Long.MAX_VALUE
        for (entry in entries) {
            if (entry.expiresAt < earliest) earliest = entry.expiresAt
        }
        return if (earliest == Long.MAX_VALUE) null else earliest
    }

    fun addStroke(value: T, now: Long, ttlMs: Long = Long.MAX_VALUE) {
        prune(now)
        trimTotal()
        entries.addLast(Entry(value, null, computeExpiry(now, ttlMs)))
    }

    fun addCaption(value: T, box: Box, now: Long, ttlMs: Long = Long.MAX_VALUE) {
        prune(now)
        entries.removeAll { it.box != null && it.box.intersects(box) }
        val limit = computeExpiry(now, supersededMs)
        for (entry in entries) {
            if (entry.box != null && entry.expiresAt > limit) {
                entry.expiresAt = limit
            }
        }
        while (entries.count { it.box != null } >= maxCaptions) {
            val oldest = entries.indexOfFirst { it.box != null }
            if (oldest >= 0) entries.removeAt(oldest) else break
        }
        trimTotal()
        entries.addLast(Entry(value, box, computeExpiry(now, ttlMs)))
    }

    private fun trimTotal() {
        while (entries.size >= maxMarks) entries.removeFirst()
    }

    private fun computeExpiry(now: Long, ttlMs: Long): Long {
        if (ttlMs == Long.MAX_VALUE) return Long.MAX_VALUE
        if (ttlMs <= 0L) return now
        return if (Long.MAX_VALUE - now < ttlMs) Long.MAX_VALUE else now + ttlMs
    }

    companion object {
        const val DEFAULT_SUPERSEDED_MS = 2_500L
        const val DEFAULT_MAX_CAPTIONS = 2
        const val DEFAULT_MAX_MARKS = 64
    }
}

/**
 * Live visual feedback layer rendered on TYPE_ACCESSIBILITY_OVERLAY (inspired by Joyride).
 * Requires NO SYSTEM_ALERT_WINDOW permission whenever SkydiveAccessibilityService is connected.
 * Never intercepts user touches and is invisible to AccessibilityNodeInfo traversal.
 */
object SkydiveOverlays {

    const val COLOR_PRIMARY: Int = 0xFF38BDF8.toInt()
    const val COLOR_SUCCESS: Int = 0xFF10B981.toInt()
    const val COLOR_WARNING: Int = 0xFFF59E0B.toInt()
    const val COLOR_DANGER: Int = 0xFFEF4444.toInt()

    const val DEFAULT_ANNOUNCEMENT_MS: Long = 3_200L
    const val DEFAULT_END_PILL_MS: Long = 4_500L
    const val DEFAULT_MARK_DURATION_MS: Long = 2_800L
    const val DEFAULT_CAPTION_DURATION_MS: Long = 4_000L
    const val DEFAULT_TAP_DURATION_MS: Long = 700L

    private const val CURSOR_IDLE_HIDE_MS: Long = 4_000L
    private const val MAX_TEXT_LENGTH: Int = 512
    private const val MAX_STROKE_POINTS: Int = 4_096
    private const val SCREENSHOT_SYNC_TIMEOUT_MS: Long = 80L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var annotationsEnabled: Boolean = true

    @Volatile
    private var keepScreenOnRequested: Boolean = false

    @Volatile
    private var visibleForScreenshot: Boolean = true

    @Volatile
    var isTogglingForScreenshot: Boolean = false
        private set

    @Volatile
    private var sessionAttached: Boolean = false

    // Accessed only on main thread.
    private var serviceRef: WeakReference<AccessibilityService>? = null
    private var windowManager: WindowManager? = null
    private var session: OverlaySession? = null
    private var endPillView: View? = null
    private var endPillWm: WindowManager? = null
    private val endPillDismissRunnable = Runnable { dismissEndPillOnMain() }
    private val clearScreenshotToggleRunnable = Runnable { isTogglingForScreenshot = false }

    /** Enables or disables live cursor, ink, highlights, captions, and announcements. */
    fun setAnnotationsEnabled(enabled: Boolean) {
        annotationsEnabled = enabled
        if (!enabled) {
            clearAnnotations()
            dismissAnnouncement()
            runOnMain { session?.pointer?.hideNow() }
        }
    }

    fun isAnnotationsEnabled(): Boolean = annotationsEnabled

    fun isAttached(): Boolean = sessionAttached

    /** Attaches the overlay window using the provided AccessibilityService (no overlay permission needed). */
    fun attach(service: AccessibilityService): Boolean {
        if (isMainThread()) {
            return attachOnMain(service)
        }
        var attached = false
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                attached = attachOnMain(service)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(SCREENSHOT_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return attached
    }

    /** Detaches only if currently attached to [service], or unconditionally when null. */
    fun detach(service: AccessibilityService? = null) {
        runOnMain {
            val current = serviceRef?.get()
            if (service == null || current == null || current === service) {
                closeOnMain()
            }
        }
    }

    /**
     * Temporarily hides or restores the overlay layer so screenshots stay clean and unpolluted.
     * Uses alpha (0f / 1f) instead of flipping root WindowManager view visibility so WindowManager
     * does not emit synthetic TYPE_WINDOWS_CHANGED events on every screenshot step.
     */
    fun setVisibleForScreenshot(visible: Boolean) {
        visibleForScreenshot = visible
        mainHandler.removeCallbacks(clearScreenshotToggleRunnable)
        isTogglingForScreenshot = true
        val targetAlpha = if (visible) 1f else 0f
        val apply = {
            session?.layer?.let { layer ->
                layer.alpha = targetAlpha
                layer.invalidate()
            }
            endPillView?.let { pill ->
                pill.alpha = targetAlpha
                pill.invalidate()
            }
            if (visible) {
                mainHandler.postDelayed(clearScreenshotToggleRunnable, 120L)
            }
        }
        if (isMainThread()) {
            apply()
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    apply()
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(SCREENSHOT_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** Keeps the screen awake while an agent run is active. */
    fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOnRequested = enabled
        runOnMain {
            val current = session ?: return@runOnMain
            val wm = windowManager ?: return@runOnMain
            current.updateKeepScreenOn(wm, enabled)
        }
    }

    /** Smoothly glides the target cursor/reticle to (x, y), optionally playing a tap press pulse. */
    fun pointAt(
        x: Float,
        y: Float,
        press: Boolean = false,
        travelMs: Long = 160L
    ): Boolean {
        if (!annotationsEnabled || !x.isFinite() || !y.isFinite()) return false
        return withSessionOnMain { current ->
            current.pointer.point(x, y, press = press, travelMs = travelMs.coerceIn(0L, 1_000L))
            true
        }
    }

    /** Shows the animated cursor, expanding tap ripple ring, and optional target highlight box. */
    fun showTap(
        x: Float,
        y: Float,
        bounds: Rect? = null,
        label: String? = null,
        durationMs: Long = DEFAULT_TAP_DURATION_MS
    ): Boolean {
        if (!annotationsEnabled || !x.isFinite() || !y.isFinite()) return false
        val safeDuration = durationMs.coerceIn(250L, 5_000L)
        return withSessionOnMain { current ->
            if (bounds != null && !bounds.isEmpty) {
                current.ink.highlightRect(
                    rect = Rect(bounds),
                    color = COLOR_PRIMARY,
                    label = label,
                    durationMs = maxOf(safeDuration, 900L)
                )
            }
            current.pointer.showTap(x, y, safeDuration)
            true
        }
    }

    /** Highlights a screen rectangle with a glowing border and optional label pill. */
    fun highlightRect(
        rect: Rect,
        color: Int = COLOR_PRIMARY,
        label: String? = null,
        durationMs: Long = DEFAULT_MARK_DURATION_MS
    ): Boolean {
        if (!annotationsEnabled || rect.isEmpty) return false
        val copy = Rect(rect)
        val safeDuration = durationMs.coerceIn(300L, 15_000L)
        return withSessionOnMain { current ->
            current.ink.highlightRect(copy, color, label, safeDuration)
        }
    }

    /** Draws a high-contrast stroked polyline across screen-pixel points. */
    fun drawStroke(
        points: List<PointF>,
        color: Int = COLOR_PRIMARY,
        widthPx: Float = 8f,
        durationMs: Long = DEFAULT_MARK_DURATION_MS
    ): Boolean {
        if (!annotationsEnabled || points.isEmpty()) return false
        if (points.size > MAX_STROKE_POINTS) return false
        val copies = points.filter { it.x.isFinite() && it.y.isFinite() }.map { PointF(it.x, it.y) }
        if (copies.isEmpty()) return false
        val safeWidth = if (widthPx.isFinite()) widthPx.coerceIn(2f, 48f) else 8f
        val safeDuration = durationMs.coerceIn(300L, 15_000L)
        return withSessionOnMain { current ->
            current.ink.drawStroke(copies, color, safeWidth, safeDuration)
        }
    }

    /** Shows an auto-expiring RTL-safe caption bubble near (x, y). */
    fun showCaption(
        x: Float,
        y: Float,
        text: String,
        durationMs: Long = DEFAULT_CAPTION_DURATION_MS
    ): Boolean {
        if (!annotationsEnabled || !x.isFinite() || !y.isFinite()) return false
        val clean = sanitizeText(text)
        if (clean.isEmpty()) return false
        val safeDuration = durationMs.coerceIn(500L, 15_000L)
        return withSessionOnMain { current ->
            current.ink.showCaption(x, y, clean, safeDuration)
        }
    }

    /** Clears all highlights, strokes, and captions immediately. */
    fun clearAnnotations() {
        runOnMain {
            session?.ink?.clear()
        }
    }

    /** Shows or replaces the top floating announcement pill below the status bar and cutout. */
    fun announce(text: String, durationMs: Long = DEFAULT_ANNOUNCEMENT_MS): Boolean {
        if (!annotationsEnabled) return false
        val clean = sanitizeText(text)
        if (clean.isEmpty()) return false
        val safeDuration = durationMs.coerceIn(800L, 15_000L)
        return withSessionOnMain { current ->
            current.banner.show(clean, safeDuration)
        }
    }

    /** Immediately hides the top announcement pill. */
    fun dismissAnnouncement() {
        runOnMain {
            session?.banner?.dismiss()
        }
    }

    /**
     * Closes the active overlay layer (releasing FLAG_KEEP_SCREEN_ON) and displays a brief
     * standalone completion/pause pill that safely auto-dismisses.
     */
    fun showEndPill(text: String, durationMs: Long = DEFAULT_END_PILL_MS): Boolean {
        val clean = sanitizeText(text)
        if (clean.isEmpty()) return false
        val safeDuration = durationMs.coerceIn(1_000L, 10_000L)
        fun showEndPillOnMain(): Boolean {
            val service = serviceRef?.get() ?: SkydiveAccessibilityService.instance
            if (service == null || !canShowOnService(service)) {
                return false
            }
            closeMainLayerOnly()
            dismissEndPillOnMain()
            return try {
                val wm = service.getSystemService(WindowManager::class.java) ?: return false
                val density = service.resources.displayMetrics.density
                val topInset = readTopInset(wm)
                val pill = buildEndPillView(service, clean, density)
                if (!visibleForScreenshot) pill.alpha = 0f
                val params = baseLayoutParams(
                    w = WRAP_CONTENT,
                    h = WRAP_CONTENT,
                    extraFlags = FLAG_NOT_TOUCHABLE
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = topInset + (8f * density).roundToInt()
                    title = "LocalSkydive Session End"
                }
                wm.addView(pill, params)
                endPillView = pill
                endPillWm = wm
                mainHandler.postDelayed(endPillDismissRunnable, safeDuration)
                true
            } catch (_: Throwable) {
                dismissEndPillOnMain()
                false
            }
        }
        return if (isMainThread()) {
            showEndPillOnMain()
        } else {
            var shown = false
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    shown = showEndPillOnMain()
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(SCREENSHOT_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            shown
        }
    }

    /** Clears all annotations, cursor, banner, and releases keep-screen-on without detaching. */
    fun clearAll() {
        keepScreenOnRequested = false
        runOnMain {
            session?.let { current ->
                current.ink.clear()
                current.pointer.hideNow()
                current.banner.dismiss()
                windowManager?.let { wm -> current.updateKeepScreenOn(wm, false) }
            }
            dismissEndPillOnMain()
        }
    }

    /** Removes all overlay views and clears service references (call on lock, window tear-down, or unbind). */
    fun close() {
        keepScreenOnRequested = false
        runOnMain {
            closeOnMain()
        }
    }

    private fun withSessionOnMain(block: (OverlaySession) -> Boolean): Boolean {
        val invoke = {
            val current = ensureAttachedOnMain()
            if (current != null) {
                try {
                    block(current)
                } catch (_: Throwable) {
                    false
                }
            } else {
                false
            }
        }
        return if (isMainThread()) {
            invoke()
        } else {
            val canWait = SkydiveAccessibilityService.instance != null || session != null
            if (!canWait) return false
            mainHandler.post {
                invoke()
            }
            true
        }
    }

    private fun ensureAttachedOnMain(): OverlaySession? {
        val activeService = SkydiveAccessibilityService.instance ?: serviceRef?.get() ?: return null
        if (!canShowOnService(activeService)) {
            closeMainLayerOnly()
            return null
        }
        val existing = session
        if (existing != null && serviceRef?.get() === activeService && existing.layer.isAttachedToWindow) {
            return existing
        }
        return if (attachOnMain(activeService)) session else null
    }

    private fun attachOnMain(service: AccessibilityService): Boolean {
        if (!canShowOnService(service)) return false
        val existing = session
        if (existing != null && serviceRef?.get() === service && existing.layer.parent != null) {
            return true
        }
        closeMainLayerOnly()
        return try {
            val wm = service.getSystemService(WindowManager::class.java) ?: return false
            val overlay = OverlaySession(service, readTopInset(wm))
            val extraFlags = FLAG_NOT_TOUCHABLE or if (keepScreenOnRequested) FLAG_KEEP_SCREEN_ON else 0
            val params = baseLayoutParams(MATCH_PARENT, MATCH_PARENT, extraFlags).apply {
                title = "LocalSkydive Overlay"
            }
            overlay.layoutParams = params
            overlay.layer.alpha = if (visibleForScreenshot) 1f else 0f
            wm.addView(overlay.layer, params)
            serviceRef = WeakReference(service)
            windowManager = wm
            session = overlay
            sessionAttached = true
            true
        } catch (_: Throwable) {
            closeMainLayerOnly()
            false
        }
    }

    private fun closeOnMain() {
        mainHandler.removeCallbacks(clearScreenshotToggleRunnable)
        isTogglingForScreenshot = false
        closeMainLayerOnly()
        dismissEndPillOnMain()
        serviceRef = null
    }

    private fun closeMainLayerOnly() {
        val old = session
        val wm = windowManager
        session = null
        windowManager = null
        sessionAttached = false
        if (old != null) {
            old.dispose()
            if (wm != null && old.layer.parent != null) {
                try {
                    wm.removeViewImmediate(old.layer)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun dismissEndPillOnMain() {
        mainHandler.removeCallbacks(endPillDismissRunnable)
        val pill = endPillView
        val wm = endPillWm
        endPillView = null
        endPillWm = null
        if (pill != null && wm != null && pill.parent != null) {
            try {
                wm.removeViewImmediate(pill)
            } catch (_: Throwable) {
            }
        }
    }

    private fun canShowOnService(service: Context): Boolean {
        return try {
            val km = service.getSystemService(KeyguardManager::class.java)
            val pm = service.getSystemService(PowerManager::class.java)
            (km == null || !km.isKeyguardLocked) && (pm == null || pm.isInteractive)
        } catch (_: Throwable) {
            true
        }
    }

    private fun baseLayoutParams(w: Int, h: Int, extraFlags: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w,
            h,
            TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or extraFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun readTopInset(wm: WindowManager): Int {
        return try {
            wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
            ).top
        } catch (_: Throwable) {
            0
        }
    }

    private fun buildEndPillView(context: Context, message: String, density: Float): View {
        fun dp(v: Int) = (v * density).roundToInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            textDirection = View.TEXT_DIRECTION_ANY_RTL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = GradientDrawable().apply {
                setColor(0xF20F172A.toInt())
                cornerRadius = dp(28).toFloat()
                setStroke(maxOf(1, dp(1)), 0x6638BDF8)
            }
            setPadding(dp(16), dp(9), dp(16), dp(9))
            minimumHeight = dp(38)
            elevation = 8f * density
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_PRIMARY)
            }
        }
        container.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)).apply {
            marginEnd = dp(9)
        })
        val label = TextView(context).apply {
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_ANY_RTL
        }
        container.addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        return container
    }

    private fun sanitizeText(raw: String): String =
        raw.trim().let { if (it.length > MAX_TEXT_LENGTH) it.substring(0, MAX_TEXT_LENGTH) else it }

    private fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    private fun runOnMain(block: () -> Unit) {
        if (isMainThread()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class OverlaySession(context: Context, initialTopInset: Int) {
        private val density = context.resources.displayMetrics.density
        private fun dp(v: Int) = (v * density).roundToInt()

        var layoutParams: WindowManager.LayoutParams? = null
        var topInset: Int = initialTopInset
            private set

        val ink = InkLayerView(context, initialTopInset)
        val pointer = PointerLayerView(context)
        val banner = AnnouncementPillView(context)
        private val bannerParams = FrameLayout.LayoutParams(
            WRAP_CONTENT,
            WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            setMargins(dp(16), initialTopInset + dp(8), dp(16), dp(24))
        }

        val layer = FrameLayout(context).apply {
            clipChildren = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(ink, MATCH_PARENT, MATCH_PARENT)
            addView(pointer, MATCH_PARENT, MATCH_PARENT)
            addView(banner, bannerParams)
            setOnApplyWindowInsetsListener { _, insets ->
                val insetTop = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                ).top
                if (insetTop != topInset) {
                    topInset = insetTop
                    ink.updateSafeTop(insetTop)
                    bannerParams.topMargin = insetTop + dp(8)
                    banner.layoutParams = bannerParams
                }
                insets
            }
        }

        fun updateKeepScreenOn(wm: WindowManager, enabled: Boolean) {
            val lp = layoutParams ?: return
            val hasFlag = (lp.flags and FLAG_KEEP_SCREEN_ON) != 0
            if (hasFlag == enabled) return
            lp.flags = if (enabled) lp.flags or FLAG_KEEP_SCREEN_ON else lp.flags and FLAG_KEEP_SCREEN_ON.inv()
            if (layer.parent != null) {
                try {
                    wm.updateViewLayout(layer, lp)
                } catch (_: Throwable) {
                }
            }
        }

        fun dispose() {
            ink.clear()
            pointer.hideNow()
            banner.dismiss()
        }
    }

    /**
     * Cursor/reticle + dual-ring tap pulse view anchored directly to screen pixel coordinates.
     * Drawn procedurally so it stays razor-sharp at any display density without extra assets.
     */
    private class PointerLayerView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val glide = PathInterpolator(0.2f, 0f, 0.15f, 1f)
        private val bounce = OvershootInterpolator(1.8f)

        private var cursorX = 0f
        private var cursorY = 0f
        private var hasPosition = false
        private var cursorAlpha = 0f
        private var cursorScale = 1f

        private var pulseX = 0f
        private var pulseY = 0f
        private var pulseProgress = 1f
        private var pulseActive = false

        private var moveAnimator: android.animation.ValueAnimator? = null
        private var pressAnimator: android.animation.ValueAnimator? = null
        private var pulseAnimator: android.animation.ValueAnimator? = null
        private var fadeAnimator: android.animation.ValueAnimator? = null
        private val idleHideRunnable = Runnable { fadeOutCursor() }

        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAA0F172A.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 5f * density
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_PRIMARY
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x3338BDF8
            style = Paint.Style.FILL
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_SUCCESS
            style = Paint.Style.FILL
        }
        private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0F172A.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val arrowPath = Path()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            layoutDirection = LAYOUT_DIRECTION_LTR
        }

        fun point(x: Float, y: Float, press: Boolean, travelMs: Long) {
            fadeAnimator?.cancel()
            removeCallbacks(idleHideRunnable)
            val startX = if (hasPosition) cursorX else x
            val startY = if (hasPosition) cursorY else y
            cursorAlpha = 1f
            hasPosition = true

            moveAnimator?.cancel()
            if (travelMs <= 0L || (startX == x && startY == y)) {
                cursorX = x
                cursorY = y
                invalidate()
            } else {
                moveAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = travelMs
                    interpolator = glide
                    addUpdateListener { anim ->
                        val t = anim.animatedValue as Float
                        cursorX = startX + (x - startX) * t
                        cursorY = startY + (y - startY) * t
                        invalidate()
                    }
                    start()
                }
            }

            if (press) {
                playPressBounce()
                playPulse(x, y, DEFAULT_TAP_DURATION_MS)
            }
            postDelayed(idleHideRunnable, CURSOR_IDLE_HIDE_MS)
        }

        fun showTap(x: Float, y: Float, durationMs: Long) {
            point(x, y, press = false, travelMs = if (hasPosition) 140L else 0L)
            playPressBounce()
            playPulse(x, y, durationMs)
        }

        fun hideNow() {
            removeCallbacks(idleHideRunnable)
            moveAnimator?.cancel()
            pressAnimator?.cancel()
            pulseAnimator?.cancel()
            fadeAnimator?.cancel()
            cursorAlpha = 0f
            pulseActive = false
            hasPosition = false
            invalidate()
        }

        private fun playPressBounce() {
            pressAnimator?.cancel()
            pressAnimator = android.animation.ValueAnimator.ofFloat(0.76f, 1f).apply {
                duration = 210L
                interpolator = bounce
                addUpdateListener { anim ->
                    cursorScale = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun playPulse(x: Float, y: Float, durationMs: Long) {
            pulseAnimator?.cancel()
            pulseX = x
            pulseY = y
            pulseActive = true
            pulseProgress = 0f
            pulseAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs.coerceIn(250L, 1_500L)
                interpolator = glide
                addUpdateListener { anim ->
                    pulseProgress = anim.animatedValue as Float
                    if (pulseProgress >= 1f) pulseActive = false
                    invalidate()
                }
                start()
            }
        }

        private fun fadeOutCursor() {
            fadeAnimator?.cancel()
            val startAlpha = cursorAlpha
            if (startAlpha <= 0f) return
            fadeAnimator = android.animation.ValueAnimator.ofFloat(startAlpha, 0f).apply {
                duration = 260L
                addUpdateListener { anim ->
                    cursorAlpha = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            hideNow()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            if (pulseActive) {
                val p = pulseProgress.coerceIn(0f, 1f)
                val alphaInt = ((1f - p) * 255f).roundToInt().coerceIn(0, 255)
                val r = (12f + 26f * p) * density
                fillPaint.alpha = (alphaInt * 0.35f).roundToInt()
                haloPaint.alpha = (alphaInt * 0.7f).roundToInt()
                ringPaint.alpha = alphaInt
                dotPaint.alpha = alphaInt
                canvas.drawCircle(pulseX, pulseY, r, fillPaint)
                canvas.drawCircle(pulseX, pulseY, r, haloPaint)
                canvas.drawCircle(pulseX, pulseY, r, ringPaint)
                canvas.drawCircle(pulseX, pulseY, 5.5f * density, dotPaint)
            }

            if (hasPosition && cursorAlpha > 0.01f) {
                val a = (cursorAlpha * 255f).roundToInt().coerceIn(0, 255)
                val flipX = if (width > 0 && cursorX + 36f * density > width) -1f else 1f
                val flipY = if (height > 0 && cursorY + 36f * density > height) -1f else 1f

                // Subtle reticle ring right on the exact tap coordinate
                haloPaint.alpha = (a * 0.55f).roundToInt()
                ringPaint.alpha = a
                dotPaint.alpha = a
                val reticleR = 9f * density * cursorScale
                canvas.drawCircle(cursorX, cursorY, reticleR, haloPaint)
                canvas.drawCircle(cursorX, cursorY, reticleR, ringPaint)
                canvas.drawCircle(cursorX, cursorY, 2.8f * density, dotPaint)

                // Crisp pointer chevron anchored at exact tip (cursorX, cursorY)
                canvas.save()
                canvas.translate(cursorX, cursorY)
                canvas.scale(flipX * cursorScale, flipY * cursorScale)
                arrowPath.rewind()
                arrowPath.moveTo(0f, 0f)
                arrowPath.lineTo(0f, 22f * density)
                arrowPath.lineTo(6.5f * density, 16.5f * density)
                arrowPath.lineTo(11f * density, 25f * density)
                arrowPath.lineTo(15f * density, 23f * density)
                arrowPath.lineTo(10.5f * density, 14.5f * density)
                arrowPath.lineTo(18f * density, 14.5f * density)
                arrowPath.close()
                arrowStroke.alpha = a
                arrowFill.alpha = a
                canvas.drawPath(arrowPath, arrowStroke)
                canvas.drawPath(arrowPath, arrowFill)
                canvas.restore()
            }
        }
    }

    /**
     * Auto-expiring annotation canvas supporting highlight boxes, ink strokes, and RTL captions.
     */
    private class InkLayerView(
        context: Context,
        private var safeTopPx: Int
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val marks = InkMarks<(Canvas) -> Unit>(maxCaptions = 3)
        private val expiryRunnable = Runnable { prune() }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        fun updateSafeTop(topInset: Int) {
            safeTopPx = topInset
            invalidate()
        }

        fun clear() {
            removeCallbacks(expiryRunnable)
            if (marks.clear()) invalidate()
        }

        fun prune() {
            val removed = marks.prune(SystemClock.uptimeMillis())
            scheduleExpiry()
            if (removed) invalidate()
        }

        private fun scheduleExpiry() {
            removeCallbacks(expiryRunnable)
            val next = marks.nextExpiry() ?: return
            val delay = (next - SystemClock.uptimeMillis()).coerceAtLeast(1L)
            postDelayed(expiryRunnable, delay)
        }

        fun highlightRect(rect: Rect, color: Int, label: String?, durationMs: Long): Boolean {
            val rectF = RectF(rect)
            val corner = 12f * density
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f * density
                this.color = color
            }
            val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 5.5f * density
                this.color = 0xAA0F172A.toInt()
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                this.color = Color.argb(44, Color.red(color), Color.green(color), Color.blue(color))
            }
            val cleanLabel = label?.trim().orEmpty().let {
                if (it.length > 48) it.substring(0, 48) + "…" else it
            }
            val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 12f * density
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                this.color = Color.WHITE
            }
            val chipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                this.color = 0xEE0F172A.toInt()
            }
            val chipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = maxOf(1f, density)
                this.color = color
            }

            val box = InkMarks.Box(rect.left, rect.top, rect.right, rect.bottom)
            marks.addCaption(
                value = { canvas ->
                    canvas.drawRoundRect(rectF, corner, corner, fillPaint)
                    canvas.drawRoundRect(rectF, corner, corner, outerPaint)
                    canvas.drawRoundRect(rectF, corner, corner, strokePaint)
                    if (cleanLabel.isNotEmpty()) {
                        val padH = 8f * density
                        val padV = 4f * density
                        val textW = labelPaint.measureText(cleanLabel)
                        val fm = labelPaint.fontMetrics
                        val textH = fm.bottom - fm.top
                        val chipW = textW + padH * 2f
                        val chipH = textH + padV * 2f
                        val minX = 6f * density
                        val maxX = if (width > 0) (width - chipW - 6f * density).coerceAtLeast(minX) else rectF.left
                        val chipLeft = rectF.left.coerceIn(minX, maxX)
                        val aboveTop = rectF.top - chipH - 6f * density
                        val minTop = safeTopPx + 4f * density
                        val chipTop = if (aboveTop >= minTop) {
                            aboveTop
                        } else {
                            (rectF.bottom + 6f * density).coerceAtMost(
                                if (height > 0) (height - chipH - 6f * density).coerceAtLeast(minTop) else rectF.bottom + 6f * density
                            )
                        }
                        val chipRect = RectF(chipLeft, chipTop, chipLeft + chipW, chipTop + chipH)
                        val chipRadius = chipH / 2f
                        canvas.drawRoundRect(chipRect, chipRadius, chipRadius, chipBgPaint)
                        canvas.drawRoundRect(chipRect, chipRadius, chipRadius, chipBorderPaint)
                        canvas.drawText(
                            cleanLabel,
                            chipLeft + padH,
                            chipTop + padV - fm.top,
                            labelPaint
                        )
                    }
                },
                box = box,
                now = SystemClock.uptimeMillis(),
                ttlMs = durationMs
            )
            scheduleExpiry()
            invalidate()
            return true
        }

        fun drawStroke(points: List<PointF>, color: Int, widthPx: Float, durationMs: Long): Boolean {
            val path = Path().apply {
                moveTo(points[0].x, points[0].y)
                for (i in 1 until points.size) {
                    lineTo(points[i].x, points[i].y)
                }
            }
            val single = if (points.size == 1) points[0] else null
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                style = Paint.Style.STROKE
                this.color = color
                strokeWidth = widthPx
            }
            val rim = Paint(paint).apply {
                this.color = if (Color.luminance(color) > 0.55f) 0x99000000.toInt() else 0xCAFFFFFF.toInt()
                strokeWidth = widthPx + 2f * density
            }
            marks.addStroke(
                value = { canvas ->
                    if (single != null) {
                        canvas.drawPoint(single.x, single.y, rim)
                        canvas.drawPoint(single.x, single.y, paint)
                    } else {
                        canvas.drawPath(path, rim)
                        canvas.drawPath(path, paint)
                    }
                },
                now = SystemClock.uptimeMillis(),
                ttlMs = durationMs
            )
            scheduleExpiry()
            invalidate()
            return true
        }

        fun showCaption(x: Float, y: Float, text: String, durationMs: Long): Boolean {
            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 14f * density
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                color = Color.WHITE
            }
            val padH = (12f * density).roundToInt()
            val padV = (8f * density).roundToInt()
            val margin = (10f * density).roundToInt()
            val screenW = if (width > 0) width else resources.displayMetrics.widthPixels
            val screenH = if (height > 0) height else resources.displayMetrics.heightPixels
            val maxWrap = (screenW - 2 * (padH + margin)).coerceAtLeast(1)
            val wrap = ceil(Layout.getDesiredWidth(text, textPaint)).toInt().coerceIn(1, maxWrap)
            val staticLayout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, wrap)
                .setIncludePad(false)
                .setMaxLines(4)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
            val boxW = wrap + padH * 2
            val boxH = staticLayout.height + padV * 2
            val left = (x.roundToInt() - padH).coerceIn(margin, (screenW - boxW - margin).coerceAtLeast(margin))
            val minTop = safeTopPx + (6f * density).roundToInt()
            val top = (y.roundToInt() - padV).coerceIn(minTop, (screenH - boxH - margin).coerceAtLeast(minTop))
            val bgRect = RectF(left.toFloat(), top.toFloat(), (left + boxW).toFloat(), (top + boxH).toFloat())
            val radius = if (staticLayout.lineCount == 1) boxH / 2f else minOf(18f * density, boxH / 3f)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xF00F172A.toInt()
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x6638BDF8
                style = Paint.Style.STROKE
                strokeWidth = maxOf(1f, density)
            }
            val box = InkMarks.Box(left, top, left + boxW, top + boxH)
            marks.addCaption(
                value = { canvas ->
                    canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
                    canvas.drawRoundRect(bgRect, radius, radius, borderPaint)
                    canvas.save()
                    canvas.translate((left + padH).toFloat(), (top + padV).toFloat())
                    staticLayout.draw(canvas)
                    canvas.restore()
                },
                box = box,
                now = SystemClock.uptimeMillis(),
                ttlMs = durationMs
            )
            scheduleExpiry()
            invalidate()
            return true
        }

        override fun onDetachedFromWindow() {
            clear()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            marks.forEach { drawMark -> drawMark(canvas) }
        }
    }

    /**
     * Top floating announcement pill inspired by Joyride's SkydiveAnnouncement.
     * Supports Arabic/English RTL/LTR seamlessly and resets its reading timer on update.
     */
    private class AnnouncementPillView(context: Context) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private fun dp(v: Int) = (v * density).roundToInt()

        private val label = TextView(context).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            textDirection = TEXT_DIRECTION_ANY_RTL
        }
        private val expiryRunnable = Runnable { fadeOutAndDismiss() }

        init {
            visibility = INVISIBLE
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            textDirection = TEXT_DIRECTION_ANY_RTL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            elevation = 8f * density
            background = GradientDrawable().apply {
                setColor(0xF20F172A.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(maxOf(1, dp(1)), 0x6638BDF8)
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(COLOR_PRIMARY)
                }
            }
            addView(dot, LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            })
            addView(label, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        fun show(message: String, durationMs: Long): Boolean {
            removeCallbacks(expiryRunnable)
            animate().cancel()
            label.text = message
            if (visibility != VISIBLE) {
                visibility = VISIBLE
                alpha = 0f
                translationY = -dp(10).toFloat()
                animate().alpha(1f).translationY(0f).setDuration(150L).start()
            } else {
                alpha = 1f
                translationY = 0f
            }
            postDelayed(expiryRunnable, durationMs)
            return true
        }

        private fun fadeOutAndDismiss() {
            if (visibility != VISIBLE) return
            animate().cancel()
            animate().alpha(0f).translationY(-dp(8).toFloat()).setDuration(180L).withEndAction {
                dismiss()
            }.start()
        }

        fun dismiss() {
            removeCallbacks(expiryRunnable)
            animate().cancel()
            visibility = INVISIBLE
            alpha = 1f
            translationY = 0f
            label.text = null
        }

        override fun onDetachedFromWindow() {
            dismiss()
            super.onDetachedFromWindow()
        }
    }
}
