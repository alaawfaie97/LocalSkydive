package com.localskydive.agent.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.localskydive.agent.R
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.tools.EmailDraft
import com.localskydive.agent.tools.EmailDraftParser
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Freedive Phase 2 — بطاقة مسودة الإيميل العائمة المستقلة (مبنية على EmailDraft.kt / AnswerOverlay.kt).
 *
 * بطاقة داكنة RTL قابلة للسحب تعرض موضوع المسودة ونصها الصافي مع زرَّي إجراء **فقط**:
 *  - «📋 نسخ المسودة» → الحافظة (مع علامة IS_SENSITIVE).
 *  - «📧 فتح في تطبيق البريد» → `Intent(ACTION_SENDTO, "mailto:")` بمستلم **فارغ** + الموضوع/النص
 *    كـ extras — لا إرسال تلقائي أبداً؛ المستخدم يختار المستلم ويرسل بنفسه.
 * الإغلاق: زر ✕ بالرأس أو النقرة خارج البطاقة أو المهلة التلقائية (120 ثانية، تحترم إعدادات الوصول).
 */
object EmailDraftOverlay {
    private const val TIMEOUT_MS = 120_000L
    private const val MAX_CARD_WIDTH_DP = 360
    private const val MIN_CARD_WIDTH_DP = 200
    private const val MIN_CARD_HEIGHT_DP = 140

    private val mainHandler = Handler(Looper.getMainLooper())

    // Accessed on main thread only.
    private var card: Card? = null

    fun isShowing(): Boolean = card != null

    /** يعرض مسودة مُنظَّفة مسبقاً عبر [EmailDraftParser.parse] (تعيد false إن تعذّر العرض). */
    fun show(context: Context, draft: EmailDraft): Boolean {
        val appCtx = context.applicationContext
        if (!isMainThread()) {
            mainHandler.post { showOnMain(appCtx, draft) }
            return true
        }
        return showOnMain(appCtx, draft)
    }

    private fun showOnMain(appCtx: Context, draft: EmailDraft): Boolean {
        val target = resolveWindow(appCtx) ?: return false
        card?.close()
        // بطاقة الإجابة العائمة القائمة تُغلق حتى لا تتراكب مع البطاقة المستقلة.
        FloatingAnswerOverlay.close()
        val candidate = Card(target, draft)
        if (!candidate.attach()) return false
        card = candidate
        return true
    }

    fun close() {
        val active = card ?: return
        if (isMainThread()) {
            active.close()
        } else {
            mainHandler.post { active.close() }
        }
    }

    private fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    private data class WindowTarget(
        val context: Context,
        val wm: WindowManager,
        val service: AccessibilityService?,
        val type: Int
    )

    private fun resolveWindow(appCtx: Context): WindowTarget? {
        try {
            val svc = SkydiveAccessibilityService.instance
            if (svc != null) {
                val wm = svc.getSystemService(WindowManager::class.java) ?: return null
                return WindowTarget(svc, wm, svc, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            }
            if (!Settings.canDrawOverlays(appCtx)) return null
            val wm = appCtx.getSystemService(WindowManager::class.java) ?: return null
            return WindowTarget(appCtx, wm, null, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        } catch (_: Throwable) {
            return null
        }
    }

    private class Card(
        private val target: WindowTarget,
        private val draft: EmailDraft
    ) {
        private val ctx: Context = target.context
        private val wm: WindowManager = target.wm
        private val density: Float = ctx.resources.displayMetrics.density
        private fun dp(v: Int): Int = (v * density).roundToInt()

        private var viewport: AnswerBox? = null
        private var moved = false
        private var closed = false

        private val params: WindowManager.LayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            target.type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "LocalSkydive Email Draft"
        }

        private val colorAccent = ContextCompat.getColor(ctx, R.color.accent_blue_soft)
        private val colorText = ContextCompat.getColor(ctx, R.color.text_primary)
        private val colorTextSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        private val colorCardBg = ContextCompat.getColor(ctx, R.color.bg_card)
        private val colorCardStroke = ContextCompat.getColor(ctx, R.color.stroke_feature)
        private val colorBtnBg = ContextCompat.getColor(ctx, R.color.bg_subcard)
        private val colorAccentDeep = ContextCompat.getColor(ctx, R.color.accent_blue_deep)

        private val baseTimeout: Long = try {
            val am = ctx.getSystemService(AccessibilityManager::class.java)
            am?.getRecommendedTimeoutMillis(
                TIMEOUT_MS.toInt(),
                AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS
            )?.toLong() ?: TIMEOUT_MS
        } catch (_: Throwable) {
            TIMEOUT_MS
        }

        private val dismissRunnable = Runnable {
            if (!closed && EmailDraftOverlay.card === this) close()
        }

        private val copyButton: TextView = pillButton(
            ctx.getString(R.string.draft_card_copy),
            colorBtnBg,
            colorAccent
        ) { copyDraft() }

        private val openButton: TextView = pillButton(
            ctx.getString(R.string.draft_card_open_mail),
            colorAccentDeep,
            colorText
        ) { openInMailApp() }

        private val header: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            minimumHeight = dp(48)
            setPadding(dp(14), 0, dp(4), 0)
            addView(
                TextView(ctx).apply {
                    text = ctx.getString(R.string.draft_card_title)
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(colorAccent)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(
                TextView(ctx).apply {
                    text = "✕"
                    contentDescription = ctx.getString(R.string.draft_card_close)
                    textSize = 18f
                    gravity = Gravity.CENTER
                    setTextColor(colorTextSecondary)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { close() }
                },
                LinearLayout.LayoutParams(dp(44), dp(44))
            )
        }

        private val subjectText: TextView = TextView(ctx).apply {
            text = draft.subject
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(colorText)
            textDirection = View.TEXT_DIRECTION_LOCALE
            gravity = Gravity.START
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(6), dp(14), dp(4))
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                isAccessibilityHeading = true
            }
        }

        private val bodyText: TextView = TextView(ctx).apply {
            text = draft.body
            textSize = 15f
            setTextColor(colorText)
            setLineSpacing(dp(3).toFloat(), 1f)
            gravity = Gravity.START
            textDirection = View.TEXT_DIRECTION_LOCALE
            setTextIsSelectable(false)
            setPadding(dp(14), dp(4), dp(14), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        private val noteText: TextView = TextView(ctx).apply {
            text = ctx.getString(R.string.draft_card_note)
            textSize = 12f
            setTextColor(colorTextSecondary)
            textDirection = View.TEXT_DIRECTION_LOCALE
            gravity = Gravity.START
            setPadding(dp(14), 0, dp(14), dp(4))
        }

        private val scrollParams: LinearLayout.LayoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )

        private val scroll: ScrollView = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(10))
            addView(
                bodyText,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        private val actionsRow: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isBaselineAligned = false
            setPadding(dp(10), dp(8), dp(10), 0)
            addView(
                copyButton,
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            )
            addView(
                openButton,
                LinearLayout.LayoutParams(0, dp(42), 1f)
            )
        }

        private val paper: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(0, 0, 0, dp(12))
            background = GradientDrawable().apply {
                setColor(colorCardBg)
                cornerRadius = dp(22).toFloat()
                setStroke(maxOf(1, dp(1)), colorCardStroke)
            }
            elevation = dp(8).toFloat()
            addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)))
            addView(
                subjectText,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(scroll, scrollParams)
            addView(
                noteText,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                actionsRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        private val root: FrameLayout = object : FrameLayout(ctx) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        close()
                        return true
                    }
                    MotionEvent.ACTION_DOWN -> removeCallbacks(dismissRunnable)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetTimeout()
                }
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            val margin = dp(8)
            setPadding(margin, margin, margin, margin)
            clipToPadding = false
            isFocusableInTouchMode = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            isSaveFromParentEnabled = false
            isForceDarkAllowed = false
            accessibilityPaneTitle = ctx.getString(R.string.draft_card_title)
            addView(
                paper,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        init {
            header.setOnTouchListener(Drag())
        }

        private fun pillButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView =
            TextView(ctx).apply {
                text = label
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTextColor(fg)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener { onClick() }
            }

        private fun copyDraft() {
            if (closed) return
            try {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                val clip = ClipData.newPlainText("LocalSkydive Draft", draft.clipboardText).apply {
                    description.extras = PersistableBundle().apply {
                        // نفس مفتاح أندرويد 12 (لا يوجد ثابت عام له إلا من API 33)
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                }
                cm?.setPrimaryClip(clip)
                copyButton.text = ctx.getString(R.string.draft_card_copied)
            } catch (_: Throwable) {
                toast(ctx.getString(R.string.draft_card_copy_failed))
            }
        }

        private fun openInMailApp() {
            if (closed) return
            try {
                // ACTION_SENDTO + mailto: بمستلم فارغ دائماً — لا إرسال تلقائي.
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse(EmailDraftParser.MAILTO_URI)).apply {
                    putExtra(Intent.EXTRA_SUBJECT, draft.subject)
                    putExtra(Intent.EXTRA_TEXT, draft.body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                close()
            } catch (_: Throwable) {
                toast(ctx.getString(R.string.draft_card_open_failed))
            }
        }

        private fun resetTimeout() {
            root.removeCallbacks(dismissRunnable)
            root.postDelayed(dismissRunnable, baseTimeout)
        }

        private fun safeArea(minWidth: Int, minHeight: Int): AnswerBox? {
            return try {
                val metrics = wm.currentWindowMetrics
                val bounds = metrics.bounds
                val insets = metrics.windowInsets
                val sys = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.systemGestures() or
                        WindowInsets.Type.displayCutout()
                )
                val area = AnswerBox(
                    bounds.left + sys.left,
                    bounds.top + sys.top,
                    bounds.right - sys.right,
                    bounds.bottom - sys.bottom
                )
                if (area.width < minWidth || area.height < minHeight) null else area
            } catch (_: Throwable) {
                null
            }
        }

        fun attach(): Boolean {
            return try {
                val area = safeArea(dp(MIN_CARD_WIDTH_DP), dp(MIN_CARD_HEIGHT_DP)) ?: return false
                val width = minOf(dp(MAX_CARD_WIDTH_DP), area.width - dp(8)).coerceAtLeast(1)
                val widthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST)
                val limit = minOf(area.height - dp(8), dp(600)).coerceAtLeast(dp(MIN_CARD_HEIGHT_DP))
                val verticalChrome = dp(12) + dp(16) // حشوة أسفل paper + حشوة root (8 أعلى + 8 أسفل)
                scrollParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
                scroll.layoutParams = scrollParams
                root.measure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
                // إن تجاوز المحتوى السقف تُقلَّص منطقة تمرير الجسم حتى يبقى زرّا النسخ/الفتح ظاهرين دائماً.
                val used = header.measuredHeight + subjectText.measuredHeight + scroll.measuredHeight +
                    noteText.measuredHeight + actionsRow.measuredHeight + verticalChrome
                if (used > limit) {
                    val fixed = used - scroll.measuredHeight
                    scrollParams.height = (limit - fixed).coerceAtLeast(dp(48))
                    scroll.layoutParams = scrollParams
                    root.measure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
                }
                val w = root.measuredWidth.coerceAtLeast(1)
                val h = root.measuredHeight.coerceAtLeast(1)
                val bounds = AnswerPlacementEngine.fit(
                    area,
                    area.left + (area.width - w) / 2,
                    area.top + dp(8),
                    w,
                    h
                )
                params.x = bounds.left
                params.y = bounds.top
                params.width = bounds.width
                params.height = bounds.height
                viewport = area
                wm.addView(root, params)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    root.alpha = 0f
                    root.translationY = dp(6).toFloat()
                    root.animate().alpha(1f).translationY(0f).setDuration(160L).start()
                }
                root.postDelayed(dismissRunnable, baseTimeout)
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun close() {
            if (closed) return
            closed = true
            if (EmailDraftOverlay.card === this) EmailDraftOverlay.card = null
            root.removeCallbacks(dismissRunnable)
            root.animate().cancel()
            try {
                if (root.parent != null) wm.removeViewImmediate(root)
            } catch (_: Throwable) {
            }
        }

        private fun move(x: Int, y: Int) {
            if (closed) return
            val area = viewport ?: return
            val pos = AnswerPlacementEngine.fit(area, x, y, params.width, params.height)
            if (params.x == pos.left && params.y == pos.top) return
            moved = true
            params.x = pos.left
            params.y = pos.top
            try {
                wm.updateViewLayout(root, params)
            } catch (_: Throwable) {
                close()
            }
        }

        private inner class Drag : View.OnTouchListener {
            private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
            private var tracking = false
            private var dragging = false
            private var startX = 0f
            private var startY = 0f
            private var x = 0
            private var y = 0

            override fun onTouch(view: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.rawX
                        startY = event.rawY
                        x = params.x
                        y = params.y
                        dragging = false
                        tracking = true
                    }
                    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tracking = false
                    MotionEvent.ACTION_MOVE -> if (tracking) {
                        val dx = event.rawX - startX
                        val dy = event.rawY - startY
                        if (abs(dx) > slop || abs(dy) > slop) dragging = true
                        if (dragging) move(x + dx.roundToInt(), y + dy.roundToInt())
                    }
                    MotionEvent.ACTION_UP -> {
                        if (tracking && !dragging) view.performClick()
                        tracking = false
                    }
                }
                return true
            }
        }

        private fun toast(message: String) {
            try {
                Toast.makeText(ctx.applicationContext, message, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }
}
