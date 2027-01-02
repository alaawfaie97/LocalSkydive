package com.localskydive.agent.engine

import kotlin.math.max

/**
 * Policy for game and canvas screens (Unity and similar engines): a single drawing surface covers
 * most of the screen and the accessibility tree stays nearly empty and static.
 *
 * Judging actions from the UI tree always fails on these screens (every tap looks like a no-op
 * and the fingerprint never changes), so changes are judged from the step screenshot instead.
 */
object CanvasScreenPolicy {
    /** Minimum fraction of screen area covered by a drawing surface. */
    const val MIN_SURFACE_COVERAGE = 0.7

    /** Above this count of labeled actionable controls, the normal UI tree suffices. */
    const val MAX_LABELED_CONTROLS = 3

    /** Consecutive steps without a screenshot before stopping instead of tapping blindly. */
    const val MAX_BLIND_STEPS = 3

    /** Consecutive waits that do not count as stagnation (other player's turn / loading). */
    const val MAX_FREE_WAITS = 12

    private const val MIN_CHANGED_PIXELS = 8
    private const val MIN_CHANGED_RATIO = 0.002
    private const val NOTICE_PREFIX = "SCREEN NOTICE:"

    fun isCanvasScreen(view: ScreenVerifier.SnapshotView): Boolean {
        val screenArea = view.screenWidth.toLong() * view.screenHeight.toLong()
        if (screenArea <= 0L) return false
        val surfaces = view.elements.filter { isDrawingSurface(it) }
        val covered = surfaces.any { el ->
            val w = (minOf(el.bounds.right, view.screenWidth) - max(el.bounds.left, 0)).coerceAtLeast(0)
            val h = (minOf(el.bounds.bottom, view.screenHeight) - max(el.bounds.top, 0)).coerceAtLeast(0)
            w.toLong() * h.toLong() >= screenArea * MIN_SURFACE_COVERAGE
        }
        if (!covered) return false
        val labeledControls = view.elements.count { el ->
            el.isActionable && el.effectiveLabel.isNotBlank() && !isDrawingSurface(el)
        }
        return labeledControls <= MAX_LABELED_CONTROLS
    }

    private fun isDrawingSurface(el: ScreenVerifier.ElementView): Boolean {
        val cls = el.className.substringAfterLast('.')
        return cls.contains("SurfaceView", ignoreCase = true) ||
            cls.contains("TextureView", ignoreCase = true) ||
            el.viewIdTail.contains("unitysurfaceview")
    }

    /** Base fingerprint suffixed with the visual-change epoch so each new frame counts as a new screen. */
    fun fingerprint(base: String, epoch: Int): String = "$base|cv$epoch"

    /** A single playing card is roughly 0.5% of the screen, below the general 2% drawing threshold. */
    fun visiblyChanged(result: PixelVerifier.Result?): Boolean =
        result != null && result.changedPixels >= max(MIN_CHANGED_PIXELS.toDouble(), result.comparedPixels * MIN_CHANGED_RATIO)

    fun canvasNotice(): String =
        "$NOTICE_PREFIX this is a game/canvas screen. The UI tree does NOT describe it, so read everything from the attached image " +
            "and act with tap x,y (0..1000 of the full screen) or drag. The image is the only proof of what happened. " +
            "If it is not your turn, or something is loading or animating, use {\"action\":\"wait\",\"seconds\":2}. " +
            "Never tap purchases, coin/token shops, ads, gifts or chat; close such a popup instead."

    fun noImageNotice(reason: String): String =
        "$NOTICE_PREFIX NO IMAGE is attached this turn (screenshot failed: ${reason.ifBlank { "unknown" }}). You cannot see the screen. " +
            "Use only the UI tree and tools. Do NOT describe visuals and Do NOT guess coordinates."

    /** Formats a notice line for the prompt: screen notices verbatim, zoom notices with their prefix. */
    fun promptLine(notice: String): String =
        if (notice.startsWith(NOTICE_PREFIX)) notice else "ZOOM IMAGE NOTICE: $notice"

    fun joinNotices(screenNotice: String, zoomNotice: String): String = when {
        screenNotice.isBlank() -> zoomNotice
        zoomNotice.isBlank() -> screenNotice
        else -> "$screenNotice\nZOOM IMAGE NOTICE: $zoomNotice"
    }

    fun blindStopAnswer(reason: String): String =
        "Stopped because the game screen could not be captured, and tapping without an image would be blind.\n" +
            "Screenshot failure reason: ${reason.ifBlank { "unknown" }}."
}
