package com.localskydive.agent.ui

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.SuggestionSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.localskydive.agent.R
import com.localskydive.agent.localtools.LocalSelectionAnswer
import kotlin.math.roundToInt

/**
 * Freedive Phase 1 — اختصار قائمة تحديد النص (ACTION_PROCESS_TEXT · text/plain).
 *
 * نافذة داكنة RTL للقراءة فقط: تحسب محلياً (0 توكنز / بدون إنترنت) نتيجة:
 * تحويل وحدة من كمية واحدة، أو حساب رياضي/نسبة مئوية، أو تحويل موعد بين مدينتين.
 * لا تُخزَّن أي بيانات ولا تُرسل لخادم؛ FLAG_SECURE يمنع الالتقاط.
 */
class TextSelectionActivity : Activity() {

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setResult(RESULT_CANCELED)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)

        if (state != null) {
            setIntent(Intent())
            finish()
            return
        }
        val request = intent
        val valid = LocalSelectionAnswer.isValidProcessTextRequest(
            action = request.action,
            type = request.type,
            hasData = request.data != null,
            hasClipData = request.clipData != null,
            hasSelector = request.selector != null,
            flags = request.flags
        )
        if (!valid) {
            setIntent(Intent())
            finish()
            return
        }
        val answer = selectionText(request)?.let { LocalSelectionAnswer.answerForSelection(it) }
        // Clear the intent so the selected text is not retained/redelivered.
        setIntent(Intent())
        showAnswer(answer)
        setFinishOnTouchOutside(true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        finish()
    }

    private fun selectionText(request: Intent): String? {
        val value: CharSequence = try {
            request.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) ?: return null
        } catch (_: RuntimeException) {
            return null
        }
        if (value.length !in 1..LocalSelectionAnswer.MAX_TEXT_LENGTH) return null
        if (hasAmbiguousFormatting(value)) return null
        val text = value.toString().trim(' ')
        if (text.isEmpty() || text.length > LocalSelectionAnswer.MAX_TEXT_LENGTH) return null
        return text
    }

    /** يرفض النصوص المنسّقة التي قد تخفي محتوى مختلفاً عن المعروض (استبدال/اقتراح/إخفاء). */
    private fun hasAmbiguousFormatting(value: CharSequence): Boolean {
        if (value !is Spanned) return false
        return value.getSpans(0, value.length, Any::class.java).any { span ->
            span is ReplacementSpan || span is SuggestionSpan ||
                span.javaClass.simpleName.contains("Hidden", ignoreCase = true) ||
                span.javaClass.simpleName.contains("Secret", ignoreCase = true)
        }
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()

    private fun showAnswer(answer: String?) {
        val accent = ContextCompat.getColor(this, R.color.accent_blue_soft)
        val bg = ContextCompat.getColor(this, R.color.bg_card)
        val stroke = ContextCompat.getColor(this, R.color.stroke_subtle)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val btnBg = ContextCompat.getColor(this, R.color.accent_blue_deep)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        content.addView(TextView(this).apply {
            text = getString(R.string.selection_action)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(accent)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        content.addView(TextView(this).apply {
            text = if (answer != null && '\n' in answer) answerText(answer, accent)
            else answer ?: getString(R.string.selection_unsupported)
            setTextColor(if (answer != null) textPrimary else textSecondary)
            if (answer != null && '\n' in answer) {
                textSize = 17f
                setLineSpacing(0f, 1.15f)
            } else {
                textSize = if (answer == null) 17f else 24f
                setTypeface(null, Typeface.BOLD)
            }
            gravity = Gravity.START
            setPadding(0, dp(12), 0, dp(10))
            setTextIsSelectable(false)
        })
        content.addView(TextView(this).apply {
            text = getString(if (answer == null) R.string.selection_examples else R.string.selection_note)
            textSize = 13f
            setTextColor(textSecondary)
            gravity = Gravity.START
            setPadding(0, 0, 0, dp(16))
        })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(20), dp(16), dp(20), dp(18))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= 30) {
                importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            }
        }
        body.addView(
            ScrollView(this).apply { addView(content) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f)
        )
        body.addView(Button(this).apply {
            text = getString(R.string.selection_close)
            isAllCaps = false
            minHeight = dp(48)
            background = RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF),
                GradientDrawable().apply {
                    setColor(btnBg)
                    cornerRadius = dp(14).toFloat()
                },
                null
            )
            setTextColor(textPrimary)
            textSize = 15f
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        setContentView(body)
        window.setGravity(Gravity.CENTER)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_LTR
        window.setBackgroundDrawable(GradientDrawable().apply {
            setColor(bg)
            setStroke(dp(1), stroke)
            cornerRadius = dp(22).toFloat()
        })
        window.decorView.clipToOutline = true
        val widthDp = (resources.configuration.screenWidthDp - 32).coerceIn(240, 440)
        window.setLayout(dp(widthDp), WRAP_CONTENT)
    }

    private fun answerText(answer: String, color: Int): CharSequence {
        val sp = SpannableString(answer)
        fun emphasize(start: Int) {
            val end = answer.indexOf('\n', start).let { if (it >= 0) it else answer.length }
            if (end <= start) return
            sp.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (end - start <= 40) {
                sp.setSpan(RelativeSizeSpan(1.18f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        emphasize(0)
        val destination = answer.indexOf("\n→ ")
        if (destination >= 0) emphasize(destination + 1)
        return sp
    }
}
