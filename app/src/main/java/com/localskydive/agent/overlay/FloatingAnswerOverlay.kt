package com.localskydive.agent.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.localskydive.agent.R
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.voice.TtsSpeaker
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Freedive Phase 2 — بطاقة الإجابة العائمة الذكية (مبنية على AnswerOverlay.kt من LarryWg/freedive · MIT).
 *
 * بطاقة داكنة RTL قابلة للسحب تعرض إجابة الوكيل فوق التطبيق الحالي:
 *  - موضع ذكي عبر [AnswerPlacementEngine] مع anchor فهرس عنصر SoM `[i]` (تتجنّب تغطية العنصر
 *    والكيبورد ولوحة المفاتيح أثناء الكتابة).
 *  - نص قابل للتمرير + «📋 نسخ» + «🔊 نطق» + «✕ إغلاق» + حقل «اسأل متابعة…» يرسل السؤال التالي
 *    بسياق السؤال/الإجابة السابقة **فقط** (عبر [AgentOrchestrator.executeFollowUp]).
 *  - النقر خارج البطاقة يصل للتطبيق أسفلها (`FLAG_NOT_TOUCH_MODAL`)؛ النقرة الخارجية تُغلق البطاقة
 *    (أو تُنهي التحرير فقط إن كان الحقل مفتوحاً).
 *  - تنظيف سياق المتابعة عند الإغلاق أو تغيّر الموديل/المزوّد ([AnswerFollowUpContext]).
 */
object FloatingAnswerOverlay {
    private const val ANSWER_TIMEOUT_MS = 45_000L
    private const val EDIT_TIMEOUT_MS = 120_000L
    private const val MAX_CARD_WIDTH_DP = 350
    private const val MIN_CARD_WIDTH_DP = 200
    private const val MIN_CARD_HEIGHT_DP = 120

    private val mainHandler = Handler(Looper.getMainLooper())

    // Accessed on main thread only.
    private var card: Card? = null

    fun isShowing(): Boolean = card != null

    /**
     * يعرض بطاقة إجابة. [modelSignature] بصمة الموديل/المزوّد وقت الإجابة — تُستخدم لإبطال
     * سياق المتابعة تلقائياً إذا تغيّر الموديل قبل إرسال المتابعة.
     */
    fun showForAnswer(
        context: Context,
        question: String,
        answer: String,
        modelSignature: String,
        anchorIndex: Int = -1,
        snapshot: ScreenSnapshot? = null
    ): Boolean {
        val text = answer.trim()
        if (text.isEmpty()) return false
        // لا نغطّي بطاقة مسودة إيميل ظاهرة (المسودة مستقلة بزرّيها فقط).
        if (EmailDraftOverlay.isShowing()) return false
        val appCtx = context.applicationContext
        if (!isMainThread()) {
            mainHandler.post { showAnswerOnMain(appCtx, question, text, modelSignature, anchorIndex, snapshot) }
            return true
        }
        return showAnswerOnMain(appCtx, question, text, modelSignature, anchorIndex, snapshot)
    }

    private fun showAnswerOnMain(
        appCtx: Context,
        question: String,
        text: String,
        modelSignature: String,
        anchorIndex: Int,
        snapshot: ScreenSnapshot?
    ): Boolean {
        val target = resolveWindow(appCtx) ?: return false
        // إغلاق البطاقة السابقة أولاً (يُفرّغ السياق القديم) ثم تسجيل سياق الإجابة الجديدة.
        card?.close()
        AnswerFollowUpContext.remember(question, text, modelSignature)
        val candidate = Card(target, text, anchorIndex, snapshot)
        if (!candidate.attach()) {
            AnswerFollowUpContext.clear()
            return false
        }
        card = candidate
        return true
    }

    /** إغلاق البطاقة الحالية (يُنظّف سياق المتابعة أيضاً). */
    fun close() {
        val active = card ?: return
        if (isMainThread()) {
            active.close()
        } else {
            mainHandler.post { active.close() }
        }
    }

    /** يُنظّف سياق «اسأل متابعة…» فقط دون إغلاق البطاقة (يُستدعى عند تغيير الموديل من الإعدادات). */
    fun clearFollowUpContext() {
        AnswerFollowUpContext.clear()
    }

    private fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    private data class WindowTarget(
        val context: Context,
        val wm: WindowManager,
        val service: AccessibilityService?,
        val type: Int
    )

    /** نافذة فوق كل التطبيقات: عبر خدمة إمكانية الوصول (بلا إذن إضافي) أو TYPE_APPLICATION_OVERLAY كاحتياط. */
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
        private val text: String,
        anchorIndex: Int,
        snapshot: ScreenSnapshot?
    ) {
        private val ctx: Context = target.context
        private val wm: WindowManager = target.wm
        private val density: Float = ctx.resources.displayMetrics.density
        private fun dp(v: Int): Int = (v * density).roundToInt()

        private val anchorBox: AnswerBox? = AnswerPlacementEngine.anchorBox(snapshot, anchorIndex)
        private val regions: List<AnswerPlacementEngine.Region> =
            AnswerPlacementEngine.regionsFor(snapshot, anchorBox)

        private var viewport: AnswerBox? = null
        private var moved = false
        private var editing = false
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
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            title = "LocalSkydive Answer Card"
        }

        private val colorAccent = ContextCompat.getColor(ctx, R.color.accent_blue_soft)
        private val colorText = ContextCompat.getColor(ctx, R.color.text_primary)
        private val colorTextSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        private val colorInputBg = ContextCompat.getColor(ctx, R.color.bg_input)
        private val colorStroke = ContextCompat.getColor(ctx, R.color.stroke_input)
        private val colorCardBg = ContextCompat.getColor(ctx, R.color.bg_card)
        private val colorCardStroke = ContextCompat.getColor(ctx, R.color.stroke_feature)
        private val colorBtnBg = ContextCompat.getColor(ctx, R.color.bg_subcard)
        private val colorAccentDeep = ContextCompat.getColor(ctx, R.color.accent_blue_deep)

        private val baseTimeout: Long = try {
            val am = ctx.getSystemService(AccessibilityManager::class.java)
            am?.getRecommendedTimeoutMillis(
                ANSWER_TIMEOUT_MS.toInt(),
                AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS
            )?.toLong() ?: ANSWER_TIMEOUT_MS
        } catch (_: Throwable) {
            ANSWER_TIMEOUT_MS
        }

        private val dismissRunnable = Runnable {
            if (!closed && FloatingAnswerOverlay.card === this) close()
        }

        private val refreshRunnable = Runnable {
            if (closed || FloatingAnswerOverlay.card !== this) return@Runnable
            val previous = viewport
            try {
                if (!measure()) {
                    close()
                } else if (viewport != previous) {
                    wm.updateViewLayout(root, params)
                }
            } catch (_: Throwable) {
                close()
            }
        }

        private val input: EditText = EditText(ctx).apply {
            setSingleLine(true)
            textSize = 15f
            hint = ctx.getString(R.string.answer_follow_up_hint)
            setTextColor(colorText)
            setHintTextColor(colorTextSecondary)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = (imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or
                EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_FULLSCREEN
            background = GradientDrawable().apply {
                setColor(colorInputBg)
                cornerRadius = dp(20).toFloat()
                setStroke(maxOf(1, dp(1)), colorStroke)
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minHeight = dp(44)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            setOnFocusChangeListener { _, hasFocus -> if (hasFocus) beginEditing() }
            setOnClickListener { beginEditing() }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitFollowUp()
                    true
                } else {
                    false
                }
            }
        }

        private val sendButton: TextView = pillButton(
            ctx.getString(R.string.answer_follow_up_send),
            colorAccentDeep,
            colorText
        ) { submitFollowUp() }.apply {
            contentDescription = ctx.getString(R.string.answer_follow_up_send)
            isEnabled = false
            alpha = 0.45f
        }

        private val bodyText: TextView = TextView(ctx).apply {
            text = this@Card.text
            textSize = 16f
            setTextColor(colorText)
            setLineSpacing(dp(3).toFloat(), 1f)
            gravity = Gravity.START
            textDirection = View.TEXT_DIRECTION_LOCALE
            setTextIsSelectable(false)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
            }
            setPadding(dp(6), dp(2), dp(6), dp(6))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        private val scrollParams: LinearLayout.LayoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        }

        private val scroll: ScrollView = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(10))
            addView(bodyText, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        }

        private val copyButton: TextView = pillButton(
            ctx.getString(R.string.answer_card_copy),
            colorBtnBg,
            colorAccent
        ) { copyAnswer() }

        private val speakButton: TextView = pillButton(
            ctx.getString(R.string.answer_card_speak),
            colorBtnBg,
            colorAccent
        ) { speakAnswer() }

        private val actionsRow: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isBaselineAligned = false
            setPadding(dp(10), dp(8), dp(10), 0)
            addView(
                copyButton,
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
            )
            addView(
                speakButton,
                LinearLayout.LayoutParams(0, dp(40), 1f)
            )
        }

        private val composer: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isBaselineAligned = false
            setPadding(dp(10), dp(8), dp(10), 0)
            addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            )
            addView(sendButton, LinearLayout.LayoutParams(dp(64), dp(44)))
        }

        private val header: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            minimumHeight = dp(48)
            setPadding(dp(14), 0, dp(4), 0)
            addView(
                TextView(ctx).apply {
                    text = ctx.getString(R.string.answer_card_title)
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
                    contentDescription = ctx.getString(R.string.answer_card_close)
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

        private val paper: LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(0, 0, 0, dp(10))
            background = GradientDrawable().apply {
                setColor(colorCardBg)
                cornerRadius = dp(22).toFloat()
                setStroke(maxOf(1, dp(1)), colorCardStroke)
            }
            elevation = dp(8).toFloat()
            addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)))
            addView(scroll, scrollParams)
            addView(
                actionsRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                composer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        private val root: FrameLayout = object : FrameLayout(ctx) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && editing) {
                    input.windowInsetsController?.show(WindowInsets.Type.ime())
                }
            }

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        if (editing) endEditing() else close()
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
            accessibilityPaneTitle = ctx.getString(R.string.answer_card_title)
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
            header.contentDescription = ctx.getString(R.string.answer_card_title)
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val hasText = !s.isNullOrBlank()
                    sendButton.isEnabled = hasText
                    sendButton.alpha = if (hasText) 1f else 0.45f
                    resetTimeout()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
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

        private fun copyAnswer() {
            if (closed) return
            try {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("LocalSkydive", text))
                copyButton.text = ctx.getString(R.string.answer_card_copied)
            } catch (_: Throwable) {
                toast(ctx.getString(R.string.answer_card_copy_failed))
            }
        }

        private fun speakAnswer() {
            if (closed) return
            try {
                TtsSpeaker.speak(ctx.applicationContext, text)
            } catch (_: Throwable) {
            }
        }

        private fun beginEditing() {
            if (closed) return
            if (!editing) {
                editing = true
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                try {
                    wm.updateViewLayout(root, params)
                } catch (_: Throwable) {
                    close()
                    return
                }
                input.requestFocus()
                try {
                    input.windowInsetsController?.show(WindowInsets.Type.ime())
                } catch (_: Throwable) {
                }
                resetTimeout()
            }
        }

        private fun endEditing() {
            if (!editing) return
            editing = false
            try {
                input.clearFocus()
                ctx.getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(input.windowToken, 0)
            } catch (_: Throwable) {
            }
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            try {
                if (root.parent != null) wm.updateViewLayout(root, params)
            } catch (_: Throwable) {
            }
        }

        private fun submitFollowUp() {
            if (closed) return
            val goal = input.text?.toString()?.trim().orEmpty()
            if (goal.isBlank()) return
            endEditing()
            val accepted = try {
                AgentOrchestrator.executeFollowUp(ctx, goal)
            } catch (_: Throwable) {
                false
            }
            if (accepted) {
                close()
            } else {
                toast(ctx.getString(R.string.answer_follow_up_expired))
            }
        }

        private fun resetTimeout() {
            root.removeCallbacks(dismissRunnable)
            val delay = if (editing) maxOf(baseTimeout, EDIT_TIMEOUT_MS) else baseTimeout
            root.postDelayed(dismissRunnable, delay)
        }

        fun attach(): Boolean {
            root.setOnApplyWindowInsetsListener { v, insets ->
                v.removeCallbacks(refreshRunnable)
                v.post(refreshRunnable)
                insets
            }
            return try {
                if (!measure()) return false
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
            if (FloatingAnswerOverlay.card === this) FloatingAnswerOverlay.card = null
            root.removeCallbacks(dismissRunnable)
            root.removeCallbacks(refreshRunnable)
            root.animate().cancel()
            if (editing) {
                editing = false
                try {
                    ctx.getSystemService(InputMethodManager::class.java)
                        ?.hideSoftInputFromWindow(input.windowToken, 0)
                } catch (_: Throwable) {
                }
            }
            try {
                if (root.parent != null) wm.removeViewImmediate(root)
            } catch (_: Throwable) {
            }
            AnswerFollowUpContext.clear()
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
                val imeBottom = try {
                    bounds.bottom - insets.getInsets(WindowInsets.Type.ime()).bottom
                } catch (_: Throwable) {
                    bounds.bottom
                }
                var area = AnswerBox(
                    bounds.left + sys.left,
                    bounds.top + sys.top,
                    bounds.right - sys.right,
                    minOf(bounds.bottom - sys.bottom, imeBottom)
                )
                if (area.width < minWidth || area.height < minHeight) return null
                // بعض لوحات المفاتيح تبلّغ فقط جزءاً من الإزاحة أثناء الظهور/الاختفاء —
                // نفحص أيضاً نوافذ الـIME الفعلية من خدمة إمكانية الوصول.
                target.service?.let { svc ->
                    try {
                        for (window in svc.windows) {
                            if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                            val r = Rect().also(window::getBoundsInScreen)
                            if (r.width() <= 0 || r.height() <= 0) continue
                            val keyboard = AnswerBox(r.left, r.top, r.right, r.bottom)
                            area = AnswerPlacementEngine.clearOfKeyboard(area, keyboard, minWidth, minHeight)
                                ?: return null
                        }
                    } catch (_: Throwable) {
                    }
                }
                area
            } catch (_: Throwable) {
                null
            }
        }

        private fun measure(): Boolean {
            val minWidth = dp(MIN_CARD_WIDTH_DP)
            val minHeight = dp(MIN_CARD_HEIGHT_DP)
            val area = safeArea(minWidth, minHeight) ?: return false
            if (area == viewport) return true
            val gap = dp(4)
            val available = AnswerPlacementEngine.maxWidth(area, anchorBox, minWidth, minHeight, gap)
            val widthSpec = MeasureSpec.makeMeasureSpec(
                minOf(available, dp(MAX_CARD_WIDTH_DP)),
                MeasureSpec.AT_MOST
            )
            val preferred = minOf(dp(420), area.height * 2 / 3)
            val limit = maxOf(minHeight, preferred)
            val verticalChrome = dp(10) + dp(16) // حشوة أسفل paper + حشوة root (8 أعلى + 8 أسفل)

            // قياس أولي (يضبط العرض المقاس) ثم اختيار سقف الارتفاع مع مراعاة الـanchor.
            scrollParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
            scroll.layoutParams = scrollParams
            root.measure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            val capByAnchor = AnswerPlacementEngine.maxHeight(
                area, anchorBox, root.measuredWidth, minHeight, gap
            )
            val effectiveLimit = minOf(limit, maxOf(minHeight, capByAnchor))

            // قياس طبيعي: إن تجاوز مجموع المحتوى السقف تُقلَّص منطقة التمرير صراحةً
            // حتى تبقى أزرار النسخ/النطق وحقل المتابعة ظاهرة داخل البطاقة دائماً.
            scrollParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
            scroll.layoutParams = scrollParams
            root.measure(widthSpec, MeasureSpec.makeMeasureSpec(effectiveLimit, MeasureSpec.AT_MOST))
            val used = header.measuredHeight + scroll.measuredHeight + actionsRow.measuredHeight +
                composer.measuredHeight + verticalChrome
            if (used > effectiveLimit) {
                val fixed = used - scroll.measuredHeight
                scrollParams.height = (effectiveLimit - fixed).coerceAtLeast(dp(40))
                scroll.layoutParams = scrollParams
                root.measure(widthSpec, MeasureSpec.makeMeasureSpec(effectiveLimit, MeasureSpec.AT_MOST))
            }
            val w = root.measuredWidth.coerceAtLeast(1)
            val h = root.measuredHeight.coerceAtLeast(1)
            val bounds = if (moved) {
                AnswerPlacementEngine.fit(area, params.x, params.y, w, h)
            } else {
                AnswerPlacementEngine.place(area, w, h, anchorBox, regions, gap)
            }
            params.x = bounds.left
            params.y = bounds.top
            params.width = bounds.width
            params.height = bounds.height
            viewport = area
            return true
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
                Toast.makeText(ctx.applicationContext, message, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }
}
