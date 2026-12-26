package com.localskydive.agent.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.localskydive.agent.safety.SafetyGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/** طلب سؤال المستخدم من الوكيل (`VlmAction.AskUser`). */
data class AskUserRequest(
    val question: String,
    val options: List<String> = emptyList(),
    val allowFreeText: Boolean = true,
    val reason: String = ""
)

/** نتيجة سؤال المستخدم (خيار أو نص حر أو إلغاء/مهلة). */
data class AskUserResult(
    val cancelled: Boolean = false,
    val timedOut: Boolean = false,
    val answer: String = "",
    val optionIndex: Int = -1
) {
    val ok: Boolean get() = !cancelled && !timedOut && answer.isNotBlank()
}

/**
 * سياسة `ask_user` النقية (JVM بلا أندرويد):
 *  - مهلة الانتظار [TIMEOUT_MS] = 120 ثانية.
 *  - **حارس التشغيل الآلي:** أثناء مهمة آلية غير مراقَبة لا نُظهر أي حوار ولا ننتظر — نعيد فوراً
 *    نص الرفض الثابت [AUTOMATIC_RUN_REFUSAL] في الـhistory ليتصرّف النموذج بحذر.
 */
object AskUserPolicy {
    const val TIMEOUT_MS = 120_000L
    const val MAX_OPTIONS = 6
    const val MAX_OPTION_CHARS = 80
    const val MAX_QUESTION_CHARS = 400

    const val AUTOMATIC_RUN_REFUSAL: String =
        "Tool(ask_user) => Unavailable during unattended automatic run; proceed conservatively or stop safely without guessing destructive actions."

    /** هل يُمنع السؤال في هذا التشغيل؟ (المهمة الآلية فقط). */
    fun isBlockedForAutomaticRun(isAutomatic: Boolean?): Boolean = isAutomatic == true

    /** نص الرفض في الـhistory عند التشغيل الآلي — أو null إن كان السؤال مسموحاً. */
    fun refusalFor(isAutomatic: Boolean?): String? =
        if (isBlockedForAutomaticRun(isAutomatic)) AUTOMATIC_RUN_REFUSAL else null

    /** تنظيف قائمة الخيارات: بلا فراغات/مكرر · أطول خيار ≤ [MAX_OPTION_CHARS] · ≤ [MAX_OPTIONS]. */
    fun cleanOptions(raw: List<String>): List<String> = raw
        .map { it.replace(Regex("""\s+"""), " ").trim() }
        .filter { it.isNotBlank() }
        .map { if (it.length > MAX_OPTION_CHARS) it.take(MAX_OPTION_CHARS).trimEnd() else it }
        .distinct()
        .take(MAX_OPTIONS)

    /** تنظيف نص السؤال (≤ [MAX_QUESTION_CHARS]). */
    fun cleanQuestion(raw: String): String {
        val s = raw.replace(Regex("""\s+"""), " ").trim()
        return if (s.length > MAX_QUESTION_CHARS) s.take(MAX_QUESTION_CHARS).trimEnd() else s
    }

    /** السطر الذي يُضاف إلى `ctx.history` بعد جواب المستخدم. */
    fun formatHistoryAnswer(result: AskUserResult): String = when {
        result.timedOut -> "Tool(ask_user) => Timed out after ${TIMEOUT_MS / 1000}s with no answer. Proceed conservatively or ask again later without guessing destructive actions."
        result.cancelled || result.answer.isBlank() -> "Tool(ask_user) => User cancelled the question. Stop and confirm cancellation or choose a safe default."
        result.optionIndex >= 0 ->
            "Tool(ask_user) => User chose option #${result.optionIndex + 1}: ${result.answer}"
        else -> "Tool(ask_user) => User answered: ${result.answer}"
    }
}

/**
 * جسر انتظار `ask_user` (مثل [ItemPickerBridge]): يفتح [AskUserActivity] وينتظر
 * `CompletableDeferred<AskUserResult>` بمهلة [AskUserPolicy.TIMEOUT_MS] مع احترام [SafetyGuard.isCancelled].
 */
object AskUserBridge {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var currentRequest: AskUserRequest? = null
        private set

    private var pendingDeferred: CompletableDeferred<AskUserResult>? = null
    private var activeActivity: WeakReference<Activity>? = null

    suspend fun ask(context: Context, request: AskUserRequest): AskUserResult {
        val deferred = CompletableDeferred<AskUserResult>()
        val previousDeferred: CompletableDeferred<AskUserResult>?
        val previousActivity: Activity?
        synchronized(lock) {
            previousDeferred = pendingDeferred
            previousActivity = activeActivity?.get()
            currentRequest = request
            pendingDeferred = deferred
        }
        previousDeferred?.complete(AskUserResult(cancelled = true))
        if (previousActivity != null && !previousActivity.isFinishing) {
            mainHandler.post { if (!previousActivity.isFinishing) previousActivity.finish() }
        }
        val intent = Intent(context, AskUserActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)
        val outcome = try {
            withTimeoutOrNull(AskUserPolicy.TIMEOUT_MS) {
                var result: AskUserResult? = null
                while (result == null) {
                    val fast = withTimeoutOrNull(250L) { deferred.await() }
                    if (fast != null) {
                        result = fast
                        break
                    }
                    if (SafetyGuard.isCancelled()) {
                        cancelActive()
                        result = AskUserResult(cancelled = true)
                        break
                    }
                }
                result ?: AskUserResult(cancelled = true)
            } ?: AskUserResult(timedOut = true, cancelled = true)
        } finally {
            val activityToClose: Activity?
            synchronized(lock) {
                if (pendingDeferred === deferred) {
                    pendingDeferred = null
                    currentRequest = null
                }
                activityToClose = activeActivity?.get()
            }
            if (!deferred.isCompleted && activityToClose != null && !activityToClose.isFinishing) {
                mainHandler.post { if (!activityToClose.isFinishing) activityToClose.finish() }
            }
        }
        return outcome
    }

    fun registerActivity(activity: Activity) {
        synchronized(lock) { activeActivity = WeakReference(activity) }
    }

    fun unregisterActivity(activity: Activity) {
        synchronized(lock) {
            if (activeActivity?.get() === activity) activeActivity = null
        }
    }

    fun complete(result: AskUserResult) {
        val deferred: CompletableDeferred<AskUserResult>?
        synchronized(lock) {
            deferred = pendingDeferred
            pendingDeferred = null
            currentRequest = null
        }
        deferred?.complete(result)
    }

    fun cancelActive() {
        val deferred: CompletableDeferred<AskUserResult>?
        val activity: Activity?
        synchronized(lock) {
            deferred = pendingDeferred
            pendingDeferred = null
            currentRequest = null
            activity = activeActivity?.get()
        }
        deferred?.complete(AskUserResult(cancelled = true))
        if (activity != null && !activity.isFinishing) {
            mainHandler.post { if (!activity.isFinishing) activity.finish() }
        }
    }
}
