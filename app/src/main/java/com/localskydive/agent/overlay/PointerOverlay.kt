package com.localskydive.agent.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Freedive Phase 2 — مؤشر الإشارة بدون نقر (`point_to_element` · مبني على PipCursor.kt وScreenMarks.kt
 * وLauncherIcons.kt من LarryWg/freedive · MIT).
 *
 * يرسم فوق التطبيق الحالي نافذة شفافة غير قابلة للمس (`FLAG_NOT_TOUCHABLE`):
 *  - هالة متوهّجة نابضة حول حدود العنصر المستهدف `[i]`.
 *  - مؤشر/سهم متحرك ينطلق من منطقة الشريط العائم العلوي إلى مركز العنصر (لؤلؤة + ذيل).
 *  - تسمية واضحة (RTL) في كبسولة داكنة فوق العنصر أو تحته إن لم يجد مساحة.
 * **لا ينفّذ أي نقرة** — يختفي تلقائياً بعد عدة ثوانٍ.
 */
object PointerOverlay {
    const val DEFAULT_DURATION_MS = 4_000L
    const val MIN_DURATION_MS = 1_500L
    const val MAX_DURATION_MS = 8_000L
    const val MAX_LABEL_LENGTH = 48

    const val COLOR_ACCENT = 0xFF38BDF8.toInt()
    const val COLOR_ACCENT_SOFT = 0xFF60A5FA.toInt()

    private val mainHandler = Handler(Looper.getMainLooper())

    // Accessed on main thread only.
    private var activeView: PointerHaloView? = null
    private var activeWm: WindowManager? = null

    fun isShowing(): Boolean = activeView != null

    /**
     * يعرض المؤشر + الهالة + التسمية حول [bounds] لمدة [durationMs] (بدون نقر).
     * يعيد false إذا تعذّر إنشاء النافذة (لا خدمة إمكانية وصول ولا إذن Overlay).
     */
    fun show(
        context: Context,
        bounds: Rect,
        label: String?,
        durationMs: Long = DEFAULT_DURATION_MS
    ): Boolean {
        if (bounds.right <= bounds.left || bounds.bottom <= bounds.top) return false
        val safeDuration = durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        val cleanLabel = sanitizeLabel(label)
        val copy = Rect(bounds)
        val appCtx = context.applicationContext
        return if (isMainThread()) {
            showOnMain(appCtx, copy, cleanLabel, safeDuration)
        } else {
            mainHandler.post { showOnMain(appCtx, copy, cleanLabel, safeDuration) }
            true
        }
    }

    fun clear() {
        if (isMainThread()) {
            clearOnMain()
        } else {
            mainHandler.post { clearOnMain() }
        }
    }

    /** تسمية نظيفة بلا محارف تحكم وبطول محدود (سطر واحد). */
    fun sanitizeLabel(raw: String?): String {
        if (raw == null) return ""
        val cleaned = raw.replace(Regex("""\s+"""), " ").trim()
        if (cleaned.isEmpty()) return ""
        var out = StringBuilder(cleaned.length)
        for (ch in cleaned) {
            if (ch.isISOControl()) continue
            val code = ch.code
            if (code in 0x202A..0x202E || code in 0x2066..0x2069) continue
            out.append(ch)
        }
        val text = out.toString().trim()
        return if (text.length > MAX_LABEL_LENGTH) text.substring(0, MAX_LABEL_LENGTH - 1) + "…" else text
    }

    /**
     * موضع كبسولة التسمية: فوق الهدف إن وُجدت مساحة، وإلا تحته؛ أفقياً تتوسّط الهدف وتُحصر
     * داخل الشاشة بهامش آمن. (دالة نقية قابلة للاختبار.)
     */
    fun labelBox(
        target: AnswerBox,
        screenWidth: Int,
        screenHeight: Int,
        chipWidth: Int,
        chipHeight: Int,
        margin: Int,
        gap: Int
    ): AnswerBox {
        val safeMargin = margin.coerceAtLeast(0)
        val maxLeft = (screenWidth - chipWidth - safeMargin).coerceAtLeast(safeMargin)
        val left = (target.centerX - chipWidth / 2).coerceIn(safeMargin, maxLeft)
        val above = target.top - gap - chipHeight
        val top = if (above >= safeMargin) {
            above
        } else {
            val maxTop = (screenHeight - chipHeight - safeMargin).coerceAtLeast(safeMargin)
            (target.bottom + gap).coerceIn(safeMargin, maxTop)
        }
        return AnswerBox(left, top, left + chipWidth, top + chipHeight)
    }

    private fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    private fun showOnMain(appCtx: Context, bounds: Rect, label: String, durationMs: Long): Boolean {
        clearOnMain()
        val svc: AccessibilityService? = SkydiveAccessibilityService.instance
        val ctx: Context
        val type: Int
        if (svc != null) {
            ctx = svc
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            val canOverlay = try {
                Settings.canDrawOverlays(appCtx)
            } catch (_: Throwable) {
                false
            }
            if (!canOverlay) return false
            ctx = appCtx
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return false
        return try {
            val view = PointerHaloView(ctx, bounds, label, durationMs)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "LocalSkydive Pointer"
            }
            wm.addView(view, params)
            activeView = view
            activeWm = wm
            view.start()
            true
        } catch (_: Throwable) {
            clearOnMain()
            false
        }
    }

    private fun clearOnMain() {
        val view = activeView
        val wm = activeWm
        activeView = null
        activeWm = null
        if (view != null && wm != null) {
            try {
                if (view.parent != null) wm.removeViewImmediate(view)
            } catch (_: Throwable) {
            }
        }
    }

    private class PointerHaloView(
        context: Context,
        target: Rect,
        private val label: String,
        private val durationMs: Long
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private val startAt = SystemClock.uptimeMillis()
        private val targetBox = AnswerBox(target.left, target.top, target.right, target.bottom)
        private val box = RectF(
            target.left.toFloat(),
            target.top.toFloat(),
            target.right.toFloat(),
            target.bottom.toFloat()
        )

        private val haloFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x2438BDF8
        }
        private val haloRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.5f * d
            color = 0xAA0F172A.toInt()
        }
        private val haloStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * d
            color = COLOR_ACCENT
        }
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * d
            color = COLOR_ACCENT
        }
        private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * d
            color = 0xFF0F172A.toInt()
            strokeJoin = Paint.Join.ROUND
        }
        private val arrowPath = Path()
        private val pearl = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_ACCENT_SOFT
        }
        private val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xF20F172A.toInt()
        }
        private val chipStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, d)
            color = COLOR_ACCENT
        }
        private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * d
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val glide = PathInterpolator(0.28f, 0.08f, 0.24f, 1f)
        private val dismiss = Runnable { PointerOverlay.clear() }

        private var labelLayout: StaticLayout? = null
        private var labelLayoutWidth = 0

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
        }

        fun start() {
            visibility = VISIBLE
            postDelayed(dismiss, durationMs)
            if (!ValueAnimator.areAnimatorsEnabled()) {
                postDelayed({ invalidate() }, 460L)
            }
            invalidate()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(dismiss)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val now = SystemClock.uptimeMillis()
            val elapsed = (now - startAt).coerceAtLeast(0L)
            if (elapsed >= durationMs) {
                visibility = GONE
                return
            }
            val fade = ((durationMs - elapsed) / 360f).coerceIn(0f, 1f)
            val animators = ValueAnimator.areAnimatorsEnabled()
            val pulse = if (animators) (elapsed % 1_250L) / 1_250f else 0.35f

            // 1) هالة نابضة حول حدود العنصر
            val inflate = 6f * d
            val halo = RectF(box.left - inflate, box.top - inflate, box.right + inflate, box.bottom + inflate)
            val radius = 14f * d
            haloFill.alpha = (0x24 * fade).toInt().coerceIn(0, 255)
            haloRim.alpha = (0xAA * fade).toInt().coerceIn(0, 255)
            haloStroke.alpha = (255 * fade).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(halo, radius, radius, haloFill)
            canvas.drawRoundRect(halo, radius, radius, haloRim)
            canvas.drawRoundRect(halo, radius, radius, haloStroke)

            val grow = 6f * d + 14f * d * pulse
            pulsePaint.alpha = ((1f - pulse) * 140f * fade).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(
                RectF(halo.left - grow, halo.top - grow, halo.right + grow, halo.bottom + grow),
                radius + grow,
                radius + grow,
                pulsePaint
            )

            // 2) كبسولة التسمية (فوق العنصر أو تحته)
            if (label.isNotEmpty()) {
                val layout = buildLabelLayout()
                if (layout != null && labelLayoutWidth > 0) {
                    val padH = 12f * d
                    val padV = 7f * d
                    val chipW = (labelLayoutWidth + 2 * padH).roundToInt()
                    val chipH = (layout.height + 2 * padV).roundToInt()
                    val chip = PointerOverlay.labelBox(
                        target = targetBox,
                        screenWidth = width,
                        screenHeight = height,
                        chipWidth = chipW,
                        chipHeight = chipH,
                        margin = (10f * d).roundToInt(),
                        gap = (12f * d).roundToInt()
                    )
                    val rect = RectF(
                        chip.left.toFloat(),
                        chip.top.toFloat(),
                        chip.right.toFloat(),
                        chip.bottom.toFloat()
                    )
                    chipBg.alpha = (0xF2 * fade).toInt().coerceIn(0, 255)
                    chipStroke.alpha = (255 * fade).toInt().coerceIn(0, 255)
                    canvas.drawRoundRect(rect, chipH / 2f, chipH / 2f, chipBg)
                    canvas.drawRoundRect(rect, chipH / 2f, chipH / 2f, chipStroke)
                    canvas.save()
                    canvas.translate(chip.left + padH, chip.top + padV)
                    canvas.saveLayerAlpha(
                        0f,
                        0f,
                        labelLayoutWidth.toFloat(),
                        layout.height.toFloat(),
                        (255 * fade).toInt().coerceIn(0, 255)
                    )
                    layout.draw(canvas)
                    canvas.restore()
                    canvas.restore()
                }
            }

            // 3) مؤشر/سهم يطير من أعلى الشاشة (منطقة الشريط العائم) إلى مركز العنصر
            val flightMs = 420f
            val t = glide.getInterpolation((elapsed / flightMs).coerceIn(0f, 1f))
            val startX = width / 2f
            val startY = 64f * d
            val endX = box.centerX()
            val endY = box.centerY()
            val dx = endX - startX
            val dy = endY - startY
            val mx = startX + dx * 0.5f - dy * 0.14f
            val my = startY + dy * 0.5f + dx * 0.14f
            val inv = 1f - t
            val px = inv * inv * startX + 2f * inv * t * mx + t * t * endX
            val py = inv * inv * startY + 2f * inv * t * my + t * t * endY

            if (t < 0.85f) {
                pearl.alpha = (170 * fade).toInt().coerceIn(0, 255)
                canvas.drawCircle(px, py, 4.5f * d, pearl)
            } else {
                pearl.alpha = (235 * fade).toInt().coerceIn(0, 255)
                canvas.drawCircle(px, py, 7f * d * (1f + 0.25f * pulse), pearl)
            }
            arrowFill.alpha = (255 * fade).toInt().coerceIn(0, 255)
            arrowStroke.alpha = (255 * fade).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(px, py)
            arrowPath.rewind()
            arrowPath.moveTo(0f, 0f)
            arrowPath.lineTo(0f, 22f * d)
            arrowPath.lineTo(6.5f * d, 16.5f * d)
            arrowPath.lineTo(11f * d, 25f * d)
            arrowPath.lineTo(15f * d, 23f * d)
            arrowPath.lineTo(10.5f * d, 14.5f * d)
            arrowPath.lineTo(18f * d, 14.5f * d)
            arrowPath.close()
            canvas.drawPath(arrowPath, arrowStroke)
            canvas.drawPath(arrowPath, arrowFill)
            canvas.restore()

            if (animators) postInvalidateOnAnimation()
        }

        private fun buildLabelLayout(): StaticLayout? {
            labelLayout?.let { return it }
            if (width <= 0) return null
            val maxW = minOf((300f * d).toInt(), (width - (28f * d).toInt()).coerceAtLeast(1))
            val desired = Layout.getDesiredWidth(label, labelPaint)
            val wrap = (if (desired.isNaN() || desired <= 0f) maxW.toFloat() else desired)
                .let { ceil(it).toInt() }
                .coerceIn(1, maxW)
            val layout = StaticLayout.Builder.obtain(label, 0, label.length, labelPaint, wrap)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setTextDirection(TextDirectionHeuristics.ANYRTL_LTR)
                .build()
            var lineMax = 0f
            for (i in 0 until layout.lineCount) {
                lineMax = maxOf(lineMax, layout.getLineWidth(i))
            }
            labelLayoutWidth = ceil(lineMax).toInt().coerceIn(1, maxW)
            labelLayout = layout
            return layout
        }
    }
}
