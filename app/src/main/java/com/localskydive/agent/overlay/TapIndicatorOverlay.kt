package com.localskydive.agent.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextPaint
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Visual tap target ring and highlight box inspired by Joyride's SkydivePointer.
 * Prefers [SkydiveOverlays] on TYPE_ACCESSIBILITY_OVERLAY (zero overlay permission needed),
 * and gracefully falls back to TYPE_APPLICATION_OVERLAY if AccessibilityService isn't connected.
 */
object TapIndicatorOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())
    private const val RING_DURATION_MS = 550L
    private const val BOX_DURATION_MS = 850L

    fun showTap(context: Context, x: Float, y: Float) {
        showTapWithBox(context, x, y, bounds = null, label = null)
    }

    fun showTapWithBox(
        context: Context,
        x: Float,
        y: Float,
        bounds: Rect? = null,
        label: String? = null
    ) {
        if (!x.isFinite() || !y.isFinite() || !SkydiveOverlays.isAnnotationsEnabled()) return

        // Prefer TYPE_ACCESSIBILITY_OVERLAY via SkydiveOverlays (no SYSTEM_ALERT_WINDOW needed).
        if (SkydiveOverlays.showTap(x, y, bounds = bounds, label = label)) {
            return
        }

        // Graceful fallback when AccessibilityService is detached but overlay permission is granted.
        if (!Settings.canDrawOverlays(context)) return

        val boundsCopy = if (bounds != null && !bounds.isEmpty) Rect(bounds) else null
        mainHandler.post {
            val wm = try {
                context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            } catch (_: Throwable) {
                null
            } ?: return@post

            showFallbackRing(context, wm, x, y)
            if (boundsCopy != null) {
                showFallbackBox(context, wm, boundsCopy, label)
            }
        }
    }

    private fun showFallbackRing(context: Context, wm: WindowManager, x: Float, y: Float) {
        try {
            val sizePx = (72 * context.resources.displayMetrics.density).toInt()
            val ringView = TapRingView(context)

            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = (x - sizePx / 2f).toInt()
                this.y = (y - sizePx / 2f).toInt()
            }

            wm.addView(ringView, params)
            val cleanup = Runnable {
                try {
                    if (ringView.parent != null) wm.removeView(ringView)
                } catch (_: Exception) {
                }
            }
            ringView.scaleX = 0.5f
            ringView.scaleY = 0.5f
            ringView.alpha = 1.0f
            ringView.animate()
                .scaleX(1.25f)
                .scaleY(1.25f)
                .alpha(0f)
                .setDuration(RING_DURATION_MS)
                .withEndAction(cleanup)
                .start()
            mainHandler.postDelayed(cleanup, RING_DURATION_MS + 250L)
        } catch (_: Exception) {
        }
    }

    private fun showFallbackBox(
        context: Context,
        wm: WindowManager,
        bounds: Rect,
        label: String?
    ) {
        try {
            val density = context.resources.displayMetrics.density
            val pad = (8 * density).toInt()
            val labelSpace = if (!label.isNullOrBlank()) (30 * density).toInt() else 0
            val boxW = (bounds.width() + pad * 2).coerceAtLeast(1)
            val boxH = (bounds.height() + pad * 2 + labelSpace).coerceAtLeast(1)
            val cleanLabel = label?.trim().orEmpty().let {
                if (it.length > 48) it.substring(0, 48) + "…" else it
            }
            val boxView = TargetBoxView(context, pad.toFloat(), labelSpace.toFloat(), cleanLabel)
            val params = WindowManager.LayoutParams(
                boxW,
                boxH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = bounds.left - pad
                y = bounds.top - pad - labelSpace
            }
            wm.addView(boxView, params)
            val cleanup = Runnable {
                try {
                    if (boxView.parent != null) wm.removeView(boxView)
                } catch (_: Exception) {
                }
            }
            boxView.alpha = 1f
            boxView.animate()
                .alpha(0f)
                .setStartDelay(BOX_DURATION_MS / 2)
                .setDuration(BOX_DURATION_MS / 2)
                .withEndAction(cleanup)
                .start()
            mainHandler.postDelayed(cleanup, BOX_DURATION_MS + 250L)
        } catch (_: Exception) {
        }
    }

    private class TapRingView(context: Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f * resources.displayMetrics.density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4438BDF8")
            style = Paint.Style.FILL
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f) - ringPaint.strokeWidth
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawCircle(cx, cy, 6f * resources.displayMetrics.density, dotPaint)
        }
    }

    private class TargetBoxView(
        context: Context,
        private val padPx: Float,
        private val labelSpacePx: Float,
        private val label: String
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 3f * d
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAA0F172A.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 5f * d
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x2A38BDF8
            style = Paint.Style.FILL
        }
        private val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xEE0F172A.toInt()
            style = Paint.Style.FILL
        }
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11.5f * d
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val rect = RectF(padPx, padPx + labelSpacePx, width - padPx, height - padPx)
            val r = 10f * d
            canvas.drawRoundRect(rect, r, r, fillPaint)
            canvas.drawRoundRect(rect, r, r, haloPaint)
            canvas.drawRoundRect(rect, r, r, borderPaint)
            if (label.isNotEmpty() && labelSpacePx > 0f) {
                val ph = 7f * d
                val pv = 3f * d
                val tw = textPaint.measureText(label)
                val fm = textPaint.fontMetrics
                val chipW = (tw + ph * 2).coerceAtMost(width.toFloat())
                val chipH = (fm.bottom - fm.top + pv * 2)
                val chip = RectF(padPx, (labelSpacePx - chipH).coerceAtLeast(0f), padPx + chipW, labelSpacePx)
                canvas.drawRoundRect(chip, chipH / 2f, chipH / 2f, chipBg)
                canvas.drawText(label, chip.left + ph, chip.top + pv - fm.top, textPaint)
            }
        }
    }
}
