package com.localskydive.agent.ui

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.localskydive.agent.R

/**
 * Thinking Brain v3 — Level 1 (3.4): شاشة سؤال المستخدم (bottom-sheet RTL عربي داكن مثل ItemPickerActivity).
 *
 * تُعرض فوق التطبيق الحالي بخلفية شفافة مع بطاقة سفلية داكنة: نص السؤال + أزرار خيارات بضغطة واحدة +
 * حقل نص حر اختياري + «إلغاء». النتيجة تُرسل عبر [AskUserBridge.complete] إلى `CompletableDeferred`
 * المنتظَر في AgentOrchestrator (مهلة 120 ثانية واحترام SafetyGuard.isCancelled).
 */
class AskUserActivity : AppCompatActivity() {

    private var resultDelivered: Boolean = false
    private var request: AskUserRequest? = null

    private lateinit var txtQuestion: TextView
    private lateinit var layoutOptions: LinearLayout
    private lateinit var edtFreeText: EditText
    private lateinit var btnSubmit: Button
    private lateinit var btnCancel: Button
    private lateinit var btnClose: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val req = AskUserBridge.currentRequest
        if (req == null || req.question.isBlank()) {
            AskUserBridge.complete(AskUserResult(cancelled = true))
            finish()
            return
        }
        request = req
        AskUserBridge.registerActivity(this)
        setContentView(R.layout.activity_ask_user)

        txtQuestion = findViewById(R.id.txtAskQuestion)
        layoutOptions = findViewById(R.id.layoutAskOptions)
        edtFreeText = findViewById(R.id.edtAskFreeText)
        btnSubmit = findViewById(R.id.btnAskSubmit)
        btnCancel = findViewById(R.id.btnAskCancel)
        btnClose = findViewById(R.id.btnAskClose)

        txtQuestion.text = AskUserPolicy.cleanQuestion(req.question)
        val options = AskUserPolicy.cleanOptions(req.options)
        renderOptions(options)
        edtFreeText.visibility = if (req.allowFreeText) View.VISIBLE else View.GONE
        btnSubmit.visibility = if (req.allowFreeText) View.VISIBLE else View.GONE

        btnSubmit.setOnClickListener { submitFreeText() }
        btnCancel.setOnClickListener { cancelAndFinish() }
        btnClose.setOnClickListener { cancelAndFinish() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                cancelAndFinish()
            }
        })
    }

    private fun renderOptions(options: List<String>) {
        layoutOptions.removeAllViews()
        layoutOptions.visibility = if (options.isEmpty()) View.GONE else View.VISIBLE
        for ((index, option) in options.withIndex()) {
            val btn = Button(this).apply {
                text = option
                isAllCaps = false
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    getColor(R.color.accent_blue_deep)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                setOnClickListener { chooseOption(index, option) }
            }
            layoutOptions.addView(btn)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun chooseOption(index: Int, option: String) {
        deliver(AskUserResult(cancelled = false, answer = option, optionIndex = index))
    }

    private fun submitFreeText() {
        val text = edtFreeText.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) {
            edtFreeText.error = "اكتب إجابتك أو اختر خياراً"
            return
        }
        deliver(AskUserResult(cancelled = false, answer = AskUserPolicy.cleanQuestion(text)))
    }

    private fun cancelAndFinish() {
        deliver(AskUserResult(cancelled = true))
    }

    private fun deliver(result: AskUserResult) {
        if (resultDelivered) return
        resultDelivered = true
        finishAndRemoveTask()
        AskUserBridge.complete(result)
    }

    override fun onDestroy() {
        AskUserBridge.unregisterActivity(this)
        if (!isChangingConfigurations && !resultDelivered) {
            resultDelivered = true
            AskUserBridge.complete(AskUserResult(cancelled = true))
        }
        super.onDestroy()
    }
}
