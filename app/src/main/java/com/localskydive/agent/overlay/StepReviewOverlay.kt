package com.localskydive.agent.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.localskydive.agent.R
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.engine.ReviewTarget
import com.localskydive.agent.engine.StepReviewInvalidation
import com.localskydive.agent.engine.StepReviewPolicy
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Freedive Phase 3 — شريط المراجعة العائم خطوة بخطوة («سماح مرة واحدة» / «رفض/إيقاف»)
 * (مبني على AgentStrip.kt + ControlRunner.kt من LarryWg/freedive · MIT).
 *
 *  - شريط داكن RTL فوق التطبيق الحالي: وصف الخطوة + اسم العنصر المستهدف + زرّا «✅ سماح مرة واحدة» و«⛔ رفض/إيقاف»
 *    + سطر توضيحي للمهلة.
 *  - تمييز العنصر المستهدف على الشاشة: نافذة شفافة غير لامسة (`FLAG_NOT_TOUCHABLE`) ترسم إطاراً كهرمانياً
 *    نابضاً حول حدود العنصر (`ReviewTarget`) دون حجب اللمس عن التطبيق.
 *  - **إبطال تلقائي** ([StepReviewPolicy]): إذا تغيّر التطبيق/جيل النافذة، أو اختفى العنصر المستهدف،
 *    أو انتهت مهلة 25 ثانية → تُغلق النوافذ ويُعاد [Decision.INVALIDATED] مع السبب.
 *  - **إعادة معايرة أثناء الانتظار:** تحرّك العنصر نفسه (نفس التسمية/النافذة) لا يُبطل الموافقة — تُحدَّث
 *    حدود الهدف والإطار الكهرماني إلى موضعه الجديد ويستمر الانتظار ([StepReviewPolicy.pollDuringWait]).
 *  - «سماح مرة واحدة» توافق على الخطوة الحالية فقط (تُستهلك فوراً) — الخطوة التالية تحتاج موافقة جديدة.
 *  - النوافذ: `TYPE_ACCESSIBILITY_OVERLAY` عبر خدمة إمكانية الوصول أو `TYPE_APPLICATION_OVERLAY` احتياطاً إن توفر إذن Overlay.
 */
object StepReviewOverlay {
    enum class Decision { APPROVED, REJECTED, INVALIDATED, UNAVAILABLE }

    data class Outcome(
        val decision: Decision,
        val invalidation: StepReviewInvalidation = StepReviewInvalidation.NONE
    )

    data class Request(
        val actionKind: String,
        val description: String,
        val targetLabel: String,
        val packageName: String,
        val windowGeneration: Long,
        val targetBounds: Rect? = null,
        val targetIndex: Int = -1,
        val timeoutMs: Long = StepReviewPolicy.REVIEW_TIMEOUT_MS
    )

    private const val POLL_MS = 500L
    private const val MAX_BAR_WIDTH_DP = 384
    private const val MIN_BAR_WIDTH_DP = 220

    private val mainHandler = Handler(Looper.getMainLooper())

    private data class WindowTarget(
        val context: Context,
        val wm: WindowManager,
        val type: Int
    )

    private fun resolveWindow(appCtx: Context): WindowTarget? {
        return try {
            val svc: AccessibilityService? = SkydiveAccessibilityService.instance
            if (svc != null) {
                val wm = svc.getSystemService(WindowManager::class.java) ?: return null
                return WindowTarget(svc, wm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            }
            if (!Settings.canDrawOverlays(appCtx)) return null
            val wm = appCtx.getSystemService(WindowManager::class.java) ?: return null
            WindowTarget(appCtx, wm, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * يعرض شريط المراجعة + تمييز العنصر وينتظر قرار المستخدم حتى:
     *  - الموافقة (APPROVED) · الرفض (REJECTED) · إبطال تلقائي (INVALIDATED + السبب) · تعذّر العرض (UNAVAILABLE).
     * [captureFresh] تُستدعى دورياً (كل 500ms) لقراءة لقطة شاشة طازجة تُقارَن بالهدف المرجعي.
     */
    suspend fun awaitDecision(
        appCtx: Context,
        request: Request,
        captureFresh: () -> ScreenSnapshot
    ): Outcome {
        val ctx = appCtx.applicationContext
        val window = resolveWindow(ctx) ?: return Outcome(Decision.UNAVAILABLE)
        return suspendCancellableCoroutine { cont ->
            val session = Session(window, ctx, request, captureFresh) { outcome ->
                if (cont.isActive) cont.resume(outcome)
            }
            cont.invokeOnCancellation { session.cancel() }
            if (Looper.myLooper() === Looper.getMainLooper()) session.start()
            else mainHandler.post { session.start() }
        }
    }

    private class Session(
        private val target: WindowTarget,
        private val appCtx: Context,
        private val request: Request,
        private val captureFresh: () -> ScreenSnapshot,
        private val onDone: (Outcome) -> Unit
    ) {
        private val ctx: Context = target.context
        private val wm: WindowManager = target.wm
        private val handler = Handler(Looper.getMainLooper())
        private val density = ctx.resources.displayMetrics.density
        private fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(if (v > 0) 1 else 0)

        private var closed = false
        private var highlightView: HighlightView? = null
        private var barView: View? = null
        private var pulse: ValueAnimator? = null
        private var deadlineAt: Long = 0L
        private var reviewTarget: ReviewTarget? = null

        private val expireRunnable = Runnable {
            if (!closed) finish(Decision.INVALIDATED, StepReviewInvalidation.EXPIRED)
        }

        private val pollRunnable = object : Runnable {
            override fun run() {
                if (closed) return
                val now = System.currentTimeMillis()
                if (now >= deadlineAt) {
                    finish(Decision.INVALIDATED, StepReviewInvalidation.EXPIRED)
                    return
                }
                val rt = reviewTarget
                val fresh = try {
                    captureFresh()
                } catch (_: Throwable) {
                    null
                }
                if (rt != null && fresh != null) {
                    val update = StepReviewPolicy.pollDuringWait(rt, fresh, request.targetIndex)
                    if (update.invalidation != StepReviewInvalidation.NONE) {
                        finish(Decision.INVALIDATED, update.invalidation)
                        return
                    }
                    val rebased = update.rebasedTarget
                    if (rebased != null && rebased.hasBounds && (update.moved || rebased != rt)) {
                        // إعادة معايرة مستمرة: العنصر نفسه (نفس التسمية/النافذة) تحرّك → حدّث الحدود والإطار وواصل الانتظار.
                        reviewTarget = rebased
                        highlightView?.moveTo(Rect(rebased.left, rebased.top, rebased.right, rebased.bottom))
                    }
                }
                handler.postDelayed(this, POLL_MS)
            }
        }

        fun start() {
            if (closed) return
            val b = request.targetBounds
            val hasBox = b != null && b.right > b.left && b.bottom > b.top
            reviewTarget = if (hasBox && b != null) {
                ReviewTarget(
                    label = request.targetLabel,
                    packageName = request.packageName,
                    windowGeneration = request.windowGeneration,
                    left = b.left, top = b.top, right = b.right, bottom = b.bottom
                )
            } else {
                StepReviewPolicy.buildTarget(request.packageName, request.windowGeneration, null, request.targetLabel)
            }
            if (hasBox && b != null) attachHighlight(Rect(b))
            val bar = buildBar()
            if (!attachBar(bar)) {
                finish(Decision.UNAVAILABLE)
                return
            }
            barView = bar
            val timeout = request.timeoutMs.coerceAtLeast(1_000L)
            deadlineAt = System.currentTimeMillis() + timeout
            handler.postDelayed(expireRunnable, timeout)
            handler.postDelayed(pollRunnable, POLL_MS)
        }

        private fun attachHighlight(box: Rect) {
            val hv = HighlightView(ctx, box)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                target.type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "LocalSkydive Step Review Highlight"
            }
            try {
                wm.addView(hv, params)
                highlightView = hv
                pulse = ValueAnimator.ofFloat(0.35f, 1f).apply {
                    duration = 720L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    addUpdateListener { anim ->
                        hv.pulseAlpha = anim.animatedValue as Float
                        hv.invalidate()
                    }
                    start()
                }
            } catch (_: Throwable) {
                highlightView = null
            }
        }

        private fun attachBar(bar: View): Boolean {
            val metrics = try {
                wm.currentWindowMetrics
            } catch (_: Throwable) {
                null
            }
            val screenW = metrics?.bounds?.width() ?: ctx.resources.displayMetrics.widthPixels
            val widthPx = (screenW - dp(24)).coerceAtMost(dp(MAX_BAR_WIDTH_DP)).coerceAtLeast(dp(MIN_BAR_WIDTH_DP))
            val topInset = try {
                metrics?.windowInsets?.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                )?.top ?: 0
            } catch (_: Throwable) {
                0
            }
            val params = WindowManager.LayoutParams(
                widthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                target.type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = topInset + dp(10)
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "LocalSkydive Step Review"
            }
            return try {
                wm.addView(bar, params)
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun buildBar(): View {
            val colorText = ContextCompat.getColor(ctx, R.color.text_primary)
            val colorAmber = ContextCompat.getColor(ctx, R.color.accent_amber)
            val colorBlueSoft = ContextCompat.getColor(ctx, R.color.accent_blue_soft)
            val colorMuted = ContextCompat.getColor(ctx, R.color.text_muted)
            val colorGreen = ContextCompat.getColor(ctx, R.color.accent_green)
            val colorRed = ContextCompat.getColor(ctx, R.color.accent_red_deep)
            val colorDark = ContextCompat.getColor(ctx, R.color.bg_primary)

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(ContextCompat.getColor(ctx, R.color.bg_card))
                    cornerRadius = 16f * density
                    setStroke((1.5f * density).toInt().coerceAtLeast(1), colorAmber)
                }
                elevation = 10f * density
            }
            card.addView(
                makeText("🛡️ مراجعة الخطوة قبل التنفيذ", 13f, colorAmber, bold = true, maxLines = 1)
            )
            val desc = StepReviewPolicy.sanitizeText(request.description, 140).ifBlank { "خطوة تحتاج موافقتك" }
            card.addView(makeText(desc, 15f, colorText, bold = true, maxLines = 3).apply {
                setPadding(0, dp(6), 0, 0)
            })
            if (request.targetLabel.isNotBlank()) {
                card.addView(
                    makeText("🎯 العنصر المستهدف: «${request.targetLabel}»", 12f, colorBlueSoft, bold = false, maxLines = 2).apply {
                        setPadding(0, dp(6), 0, 0)
                    }
                )
            }
            card.addView(
                makeText(
                    "⏱️ «سماح مرة واحدة» لهذه الخطوة فقط — تُلغى تلقائياً عند اختفاء العنصر أو تغيّر النافذة أو بعد 25 ثانية.",
                    11f, colorMuted, bold = false, maxLines = 3
                ).apply { setPadding(0, dp(6), 0, 0) }
            )

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                gravity = Gravity.CENTER_VERTICAL
            }
            val approve = actionButton("✅ سماح مرة واحدة", colorGreen, colorDark)
            approve.setOnClickListener { if (!closed) finish(Decision.APPROVED) }
            val reject = actionButton("⛔ رفض/إيقاف", colorRed, colorText)
            reject.setOnClickListener { if (!closed) finish(Decision.REJECTED) }
            row.addView(
                approve,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = dp(10)
                    marginEnd = dp(4)
                }
            )
            row.addView(
                reject,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = dp(10)
                    marginStart = dp(4)
                }
            )
            card.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            return card
        }

        private fun makeText(text: String, size: Float, color: Int, bold: Boolean, maxLines: Int): TextView =
            TextView(ctx).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                this.maxLines = maxLines
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }

        private fun actionButton(label: String, bg: Int, fg: Int): TextView = TextView(ctx).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(10), dp(6), dp(10))
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(bg)
                cornerRadius = 12f * density
            }
        }

        private fun finish(decision: Decision, invalidation: StepReviewInvalidation = StepReviewInvalidation.NONE) {
            if (closed) return
            closed = true
            handler.removeCallbacksAndMessages(null)
            try {
                pulse?.cancel()
            } catch (_: Throwable) {
            }
            pulse = null
            try {
                barView?.let { if (it.parent != null) wm.removeViewImmediate(it) }
            } catch (_: Throwable) {
            }
            try {
                highlightView?.let { if (it.parent != null) wm.removeViewImmediate(it) }
            } catch (_: Throwable) {
            }
            barView = null
            highlightView = null
            onDone(Outcome(decision, invalidation))
        }

        fun cancel() {
            if (Looper.myLooper() === Looper.getMainLooper()) {
                finish(Decision.INVALIDATED, StepReviewInvalidation.NONE)
            } else {
                mainHandler.post { finish(Decision.INVALIDATED, StepReviewInvalidation.NONE) }
            }
        }
    }

    /** إطار كهرماني نابض حول حدود العنصر المستهدف (شفاف وغير لامس — التطبيق تحته يبقى قابلاً للّمس). */
    private class HighlightView(ctx: Context, box: Rect) : View(ctx) {
        private val box = Rect(box)
        private val density = resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFF59E0B.toInt()
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFF59E0B.toInt()
            strokeWidth = 9f * density
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFF59E0B.toInt()
            strokeWidth = 2.5f * density
        }
        var pulseAlpha: Float = 1f

        /** إعادة معايرة الإطار إلى حدود العنصر بعد تحرّكه أثناء الانتظار (نفس الخيط الرئيسي). */
        fun moveTo(newBox: Rect) {
            box.set(newBox)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pad = 3f * density
            val r = RectF(box.left - pad, box.top - pad, box.right + pad, box.bottom + pad)
            val radius = 12f * density
            val alpha = pulseAlpha.coerceIn(0f, 1f)
            fillPaint.alpha = (0x22 * alpha).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(r, radius, radius, fillPaint)
            glowPaint.alpha = (0x55 * alpha).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(r, radius, radius, glowPaint)
            strokePaint.alpha = (255 * alpha).toInt().coerceIn(80, 255)
            canvas.drawRoundRect(r, radius, radius, strokePaint)
        }
    }
}
