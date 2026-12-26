package com.localskydive.agent.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.safety.SafetyGuard
import com.localskydive.agent.voice.isStopListeningPhrase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Freedive Phase 4 — التخطيط المسبق أثناء الكلام (Plan while listening — debounce 240ms).
 *
 * الجزء النقي (Kotlin خالص قابل للاختبار على JVM بدون أندرويد) مبني على وصف Freedive:
 *  - عند وصول النص الجزئي (`onPartialResults`) يُسجَّل النص + لحظة ثباته [stableSinceMs].
 *  - إذا بقي النص بلا تغيير لمدة [debounceMs] = **240ms** يعيد [dueText] النصَ مرة واحدة ليُرسَل
 *    طلب استباقي (نص الطلب فقط — بلا لقطة شاشة أو قائمة تطبيقات).
 *  - إذا عدّل المستخدم كلامه (تغيّر النص الجزئي) → يُلغى أي تنبؤ جارٍ/محضَّر وتُرمى نتيجته.
 *  - عند النص النهائي (`onResults`): مطابق (بعد التطبيع) → [consumeFinal] يعيد الرد المُحضَّر
 *    ليستهلكه الوكيل بعد فحص الشاشة الفعلية؛ معدّل → يُلغى ويُرمى ويعيد null.
 *  - أي رد مُحضَّر أقدم من [ttlMs] (30 ثانية) لا يُستهلك.
 */
class SpeculativePlanner(
    private val now: () -> Long = { System.currentTimeMillis() },
    val debounceMs: Long = DEBOUNCE_MS,
    val ttlMs: Long = PREPARED_TTL_MS
) {
    companion object {
        const val DEBOUNCE_MS = 240L
        const val PREPARED_TTL_MS = 30_000L
        const val MAX_TEXT_CHARS = 512

        /** تطبيع للمقارنة فقط: حروف صغيرة + تطبيع عربي خفيف + مسافات مفردة + حد الطول. */
        fun normalize(raw: String?): String {
            if (raw == null) return ""
            return raw.take(MAX_TEXT_CHARS).lowercase()
                .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
                .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
                .replace('ة', 'ه').replace('ى', 'ي')
                .replace(Regex("[\\u200B-\\u200F\\u2060\\uFEFF]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        /**
         * هل يمكن استهلاك هذا الإجراء المُحضَّر من طلب نصي بحت (بلا شاشة)؟
         * فقط الإجراءات التي لا تعتمد على عناصر/إحداثيات الشاشة (وتُدقَّق عبر SafetyGuard عند التنفيذ).
         */
        fun isScreenIndependentAction(action: VlmAction): Boolean = when (action) {
            is VlmAction.Answer,
            is VlmAction.OpenApp,
            is VlmAction.OpenSettings,
            is VlmAction.OpenUri,
            is VlmAction.ListApps,
            is VlmAction.GetAppInfo,
            is VlmAction.GetDeviceInfo,
            is VlmAction.MediaControl,
            is VlmAction.Clipboard,
            is VlmAction.SetAlarm,
            is VlmAction.SetTimer,
            is VlmAction.CreateCalendarEvent,
            is VlmAction.GetNotifications,
            is VlmAction.Recall,
            is VlmAction.Remember,
            is VlmAction.DraftEmail,
            is VlmAction.WriteFile,
            is VlmAction.ReadFile,
            is VlmAction.ListDownloads,
            is VlmAction.ReadDocument,
            is VlmAction.ListSkills,
            is VlmAction.ReadSkill,
            is VlmAction.SaveSkill,
            is VlmAction.AskUser,
            is VlmAction.ReadArtifact,
            is VlmAction.WebSearch,
            is VlmAction.FetchUrl,
            is VlmAction.VaultLookup,
            is VlmAction.RunPython,
            is VlmAction.RunLinux,
            is VlmAction.SandboxExport,
            is VlmAction.DelegateHarness,
            is VlmAction.SearchHistory,
            is VlmAction.McpCall -> true
            is VlmAction.ToolBatch -> action.calls.isNotEmpty() && action.calls.all { ToolBatchPolicy.isAllowed(it) }
            else -> false
        }
    }

    /** رد استباقي جاهز (نص الطلب المطبَّع + بصمة الموديل + الإجراء + التوقيتات + لحظة التحضير). */
    data class Prepared(
        val text: String,
        val signature: String,
        val action: VlmAction,
        val timings: VlmTimings,
        val preparedAtMs: Long
    )

    private var latestPartial: String = ""
    private var stableSinceMs: Long = 0L
    private var firedForText: String = ""
    private var prepared: Prepared? = null

    val currentPartial: String get() = latestPartial
    val hasPrepared: Boolean get() = prepared != null
    val preparedText: String? get() = prepared?.text

    fun reset() {
        latestPartial = ""
        stableSinceMs = 0L
        firedForText = ""
        prepared = null
    }

    /**
     * نص جزئي جديد من `onPartialResults`.
     * يعيد true إذا تغيّر النص عن السابق (وعندها يُرمى أي تنبؤ محضَّر لنص قديم ويُصفَّر عداد الثبات).
     */
    fun onPartial(text: String?, atMs: Long = now()): Boolean {
        val norm = normalize(text)
        if (norm.isBlank()) return false
        if (norm == latestPartial) return false
        latestPartial = norm
        stableSinceMs = atMs
        firedForText = ""
        if (prepared?.text != norm) prepared = null
        return true
    }

    /** النص الذي ثبت [debounceMs] وهو جاهز للإرسال الاستباقي — يُعاد مرة واحدة فقط لكل نص. */
    fun dueText(atMs: Long = now()): String? {
        val text = latestPartial
        if (text.isBlank()) return null
        if (firedForText == text) return null
        if (atMs - stableSinceMs < debounceMs) return null
        firedForText = text
        return text
    }

    /** كم تبقّى حتى يحين موعد الإرسال الاستباقي (0 = الآن، -1 = لا شيء منتظر). */
    fun dueInMs(atMs: Long = now()): Long {
        val text = latestPartial
        if (text.isBlank() || firedForText == text) return -1L
        return (stableSinceMs + debounceMs - atMs).coerceAtLeast(0L)
    }

    /**
     * تخزين الرد الاستباقي القادم من الشبكة. يُرفض (false) إذا:
     *  - النص لم يعد مطابقاً للنص الجزئي الحيّ (عُدّل الكلام)؛
     *  - أو الإجراء خطأ/غير قابل للاستهلاك بلا شاشة.
     */
    fun onPrepared(
        text: String,
        signature: String,
        action: VlmAction,
        timings: VlmTimings,
        atMs: Long = now()
    ): Boolean {
        val norm = normalize(text)
        if (norm.isBlank() || norm != latestPartial) return false
        if (action is VlmAction.Error || !isScreenIndependentAction(action)) return false
        prepared = Prepared(norm, signature, action, timings, atMs)
        return true
    }

    /** هل الرد المُحضَّر ما زال ضمن مدته؟ */
    fun isFresh(atMs: Long = now()): Boolean = prepared?.let { atMs - it.preparedAtMs <= ttlMs } == true

    /**
     * النص النهائي من `onResults`:
     *  - مطابق (بعد التطبيع) لرد مُحضَّر وطازج → يُستهلك ويُعاد؛
     *  - غير ذلك → يُلغى التنبؤ ويُرمى ويُعاد null (مع تصفير الحالة).
     */
    fun consumeFinal(text: String?, atMs: Long = now()): Prepared? {
        val norm = normalize(text)
        val current = prepared
        prepared = null
        firedForText = ""
        latestPartial = ""
        stableSinceMs = 0L
        if (norm.isBlank() || current == null) return null
        if (current.text != norm) return null
        if (atMs - current.preparedAtMs > ttlMs) return null
        return current
    }

    /** إلغاء أي تنبؤ معلّق/محضَّر (Stop / خطأ / بدء استماع جديد). */
    fun cancelPending() {
        latestPartial = ""
        stableSinceMs = 0L
        firedForText = ""
        prepared = null
    }
}

/**
 * غلاف التشغيل (Runtime) لـ[SpeculativePlanner] على أندرويد:
 *  - يُستدعى من طبقة الصوت عند `onPartialResults` ([onPartialTranscript]) — debounce 240ms عبر Handler.
 *  - عند الاستحقاق يرسل طلباً استباقياً **نصياً فقط** عبر [LocalVlmClient.planTextOnly]
 *    (بلا لقطة شاشة/UI Tree/قائمة تطبيقات) بعد تمرير نص الطلب عبر PromptInjectionSanitizer.
 *  - [onFinalTranscript] يطابق النص النهائي أو يلغي الطلب فوراً ويرمي نتيجته.
 *  - [takePreparedForCommand] يستهلكه [AgentOrchestrator.executeCommand] بعد فحص الشاشة الفعلية
 *    (وفي وضع Plan while listening فقط، وبنفس بصمة الموديل).
 */
object SpeculativeVoicePlanner {
    private const val TAG = "⚡ [Plan while listening]"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = LocalVlmClient()
    private val core = SpeculativePlanner()

    private var requestJob: Job? = null
    private var debounceRunnable: Runnable? = null
    private var generation = 0L
    private var preparedForCommand: SpeculativePlanner.Prepared? = null

    /** تصفير كامل (بدء استماع جديد / إغلاق الشاشة). */
    fun reset() {
        cancelRequest()
        core.reset()
        preparedForCommand = null
    }

    /** نص جزئي جديد من SpeechRecognizer.onPartialResults. */
    fun onPartialTranscript(context: Context, text: String?) {
        val appCtx = context.applicationContext
        val prefs = try {
            AgentPreferences(appCtx)
        } catch (_: Exception) {
            return
        }
        if (!prefs.planWhileListening) return
        if (AgentOrchestrator.state.value.isRunning) return
        val clean = text?.trim().orEmpty()
        if (clean.isBlank()) return
        if (isStopListeningPhrase(clean) || SafetyGuard.isStopCommand(clean)) return
        val changed = core.onPartial(clean)
        if (changed) {
            // النص تعدّل → إلغاء فوري لأي طلب استباقي جارٍ ورمي نتيجته.
            cancelRequest()
        }
        val waitMs = core.dueInMs()
        if (waitMs >= 0L) {
            debounceRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { fireIfDue(appCtx) }
            debounceRunnable = r
            mainHandler.postDelayed(r, waitMs + 5L)
        }
    }

    private fun fireIfDue(appCtx: Context) {
        debounceRunnable = null
        val prefs = try {
            AgentPreferences(appCtx)
        } catch (_: Exception) {
            return
        }
        if (!prefs.planWhileListening) return
        val due = core.dueText()
        if (due == null) {
            val remain = core.dueInMs()
            if (remain > 0L) {
                val r = Runnable { fireIfDue(appCtx) }
                debounceRunnable = r
                mainHandler.postDelayed(r, remain + 5L)
            }
            return
        }
        if (isStopListeningPhrase(due) || SafetyGuard.isStopCommand(due)) return
        val baseUrl = prefs.activeBaseUrl()
        val modelName = prefs.activeModelName()
        val apiKey = prefs.activeApiKey()
        val isExt = prefs.useExternalApi
        val signature = AgentOrchestrator.modelSignature(prefs)
        val sanitize = prefs.antiPromptInjectionEnabled
        val gen = ++generation
        AgentOrchestrator.logEvent("$TAG تحضير استباقي بعد ثبات النص 240ms (نص فقط — بلا لقطة/تطبيقات)")
        requestJob = scope.launch {
            val resp = try {
                client.planTextOnly(
                    baseUrl = baseUrl,
                    modelName = modelName,
                    apiKey = apiKey,
                    isExternal = isExt,
                    userGoal = due,
                    thinkingLevelId = "low",
                    sanitizePromptInjection = sanitize
                )
            } catch (_: Exception) {
                return@launch
            }
            mainHandler.post {
                if (gen != generation) return@post // أُلغي/تغيّر النص أثناء الطلب
                val action = resp.action
                if (action is VlmAction.Error || !SpeculativePlanner.isScreenIndependentAction(action)) {
                    AgentOrchestrator.logEvent("$TAG تُرمى نتيجة استباقية لا تصلح بلا شاشة")
                    return@post
                }
                if (core.onPrepared(due, signature, action, resp.timings)) {
                    AgentOrchestrator.logEvent("$TAG رد استباقي جاهز (${resp.timings.totalMs}ms) — بانتظار النص النهائي")
                }
            }
        }
    }

    /**
     * النص النهائي من SpeechRecognizer.onResults — يُستدعى قبل [AgentOrchestrator.executeCommand].
     * مطابق → يُحتفظ بالرد ليستهلكه الوكيل بعد فحص الشاشة الفعلية؛ معدّل → إلغاء فوري ورمي.
     */
    fun onFinalTranscript(text: String?) {
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        debounceRunnable = null
        val matched = core.consumeFinal(text)
        if (matched != null) {
            preparedForCommand = matched
            AgentOrchestrator.logEvent("$TAG النص النهائي طابق الرد المُحضَّر — سيُستهلك بعد فحص الشاشة")
        } else {
            preparedForCommand = null
            cancelRequest()
        }
    }

    /**
     * يُستدعى من [AgentOrchestrator.executeCommand]: يعيد رداً استباقياً جاهزاً فقط إذا
     * كان الخيار مفعّلاً، والنص النهائي مطابقاً، ونفس الموديل، وضمن المدة، والإجراء لا يعتمد على الشاشة.
     */
    fun takePreparedForCommand(command: String, prefs: AgentPreferences): VlmResponse? {
        val p = preparedForCommand ?: return null
        preparedForCommand = null
        if (!prefs.planWhileListening) return null
        if (p.signature != AgentOrchestrator.modelSignature(prefs)) return null
        if (System.currentTimeMillis() - p.preparedAtMs > SpeculativePlanner.PREPARED_TTL_MS) return null
        if (p.text != SpeculativePlanner.normalize(command)) return null
        val action = p.action
        if (action is VlmAction.Error || !SpeculativePlanner.isScreenIndependentAction(action)) return null
        return VlmResponse(action = action, timings = p.timings, rawOutput = "speculative-text-only")
    }

    /** إلغاء أي طلب استباقي جارٍ أو مُحضَّر (زر Stop / خطأ / إيقاف). */
    fun cancel() {
        cancelRequest()
        core.cancelPending()
        preparedForCommand = null
    }

    private fun cancelRequest() {
        generation++
        requestJob?.cancel()
        requestJob = null
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        debounceRunnable = null
    }
}
