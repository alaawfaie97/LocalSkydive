package com.localskydive.agent.voice

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Freedive Phase 4 — الاستماع المستمر بعد انتهاء المهمة (Keep listening).
 *
 * آلة حالة نقية (Kotlin خالص — قابلة للاختبار على JVM بدون أندرويد) مبنية على فكرة
 * `FollowUpVoice.kt` من LarryWg/freedive (رخصة MIT) ومُعاد تكييفها لـ LocalSkydive:
 *
 *  - LISTENING: المايك مفتوح لالتقاط الطلب التالي (بميزانية صمت [SILENCE_LIMIT_MS] = دقيقتان).
 *  - RUNNING: الوكيل ينفّذ المهمة أو ينتظر الموافقة/التسليم اليدوي — المايك مغلق تماماً.
 *  - WAITING_TTS: انتهت المهمة بنتيجة متحققة وبانتظار انتهاء نطق [TtsSpeaker] (منع التقاط صدى الصوت).
 *  - STOPPED: أُغلقت الجلسة بسبب [ContinuousVoiceStop] (لا يعود المايك يُفتح تلقائياً).
 *
 * كل الانتقالات محصورة (لا انتقال عشوائي).
 */
enum class ContinuousVoiceStage { IDLE, LISTENING, RUNNING, WAITING_TTS, STOPPED }

/** Freedive Phase 4 — سبب إيقاف جلسة الاستماع المستمر. */
enum class ContinuousVoiceStop {
    NONE,
    STOP_PHRASE,      // «توقف عن الاستماع» / «stop listening»
    STOP_BUTTON,      // زر Stop / إيقاف الوكيل
    SILENCE_TIMEOUT,  // دقيقتان بلا كلام
    ERROR,            // خطأ في المهمة أو في محرك الصوت
    OTP_HANDOFF,      // تسليم OTP
    SCREEN_LOCKED,    // قفل الشاشة
    APP_SWITCHED,     // تبديل يدوي للتطبيق
    DISABLED          // أُطفئ الإعداد / أُغلقت الخدمة
}

class ContinuousVoiceSession(private val now: () -> Long = { System.currentTimeMillis() }) {

    companion object {
        /** مهلة الصمت القصوى أثناء مرحلة الاستماع (دقيقتان). */
        const val SILENCE_LIMIT_MS = 120_000L
        /** مهلة قصيرة بعد انتهاء النطق قبل إعادة فتح المايك (تفادي ذيل الصوت/الصدى). */
        const val TTS_SETTLE_MS = 450L
        /** تأخير إعادة تشغيل SpeechRecognizer بعد no-match/timeout. */
        const val RECOGNIZER_RESTART_MS = 400L
    }

    var stage: ContinuousVoiceStage = ContinuousVoiceStage.IDLE
        private set

    var stopReason: ContinuousVoiceStop = ContinuousVoiceStop.NONE
        private set

    private var silenceDeadlineMs: Long = 0L

    /** هل الجلسة حيّة (تستمع أو تنفّذ أو تنتظر انتهاء النطق)؟ */
    val isLive: Boolean
        get() = stage == ContinuousVoiceStage.LISTENING ||
            stage == ContinuousVoiceStage.RUNNING ||
            stage == ContinuousVoiceStage.WAITING_TTS

    val isListening: Boolean get() = stage == ContinuousVoiceStage.LISTENING
    val isRunning: Boolean get() = stage == ContinuousVoiceStage.RUNNING
    val isWaitingTts: Boolean get() = stage == ContinuousVoiceStage.WAITING_TTS

    /** المايك مسموح فقط أثناء LISTENING — مغلق تماماً أثناء التنفيذ/الانتظار/نطق الرد. */
    val micAllowed: Boolean get() = stage == ContinuousVoiceStage.LISTENING

    fun start(): Boolean {
        if (isLive) return false
        stage = ContinuousVoiceStage.LISTENING
        stopReason = ContinuousVoiceStop.NONE
        silenceDeadlineMs = now() + SILENCE_LIMIT_MS
        return true
    }

    /** كلام جزئي/نشاط صوتي أثناء الاستماع → يجدّد مهلة الصمت. */
    fun onPartial(text: String?): Boolean {
        if (stage != ContinuousVoiceStage.LISTENING) return false
        if (text.isNullOrBlank()) return false
        silenceDeadlineMs = now() + SILENCE_LIMIT_MS
        return true
    }

    /** النص النهائي أُرسل للوكيل: LISTENING → RUNNING (إغلاق المايك). */
    fun onSpeechSubmitted(): Boolean = move(ContinuousVoiceStage.LISTENING, ContinuousVoiceStage.RUNNING)

    /** انتهت المهمة بنتيجة متحققة: RUNNING → WAITING_TTS (انتظار انتهاء النطق). */
    fun onAnswerReady(): Boolean = move(ContinuousVoiceStage.RUNNING, ContinuousVoiceStage.WAITING_TTS)

    /** انتهى نطق الرد (أو TTS مطفأ): WAITING_TTS → LISTENING مع مهلة صمت جديدة. */
    fun onTtsFinished(): Boolean {
        if (stage != ContinuousVoiceStage.WAITING_TTS) return false
        stage = ContinuousVoiceStage.LISTENING
        silenceDeadlineMs = now() + SILENCE_LIMIT_MS
        return true
    }

    /** خطأ في المهمة أو محرك الصوت → إيقاف نهائي. */
    fun onError(): ContinuousVoiceStop {
        stop(ContinuousVoiceStop.ERROR)
        return stopReason
    }

    /**
     * محرك الصوت لم يلتقط كلاماً (ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT).
     * يعيد true إن بقي ضمن ميزانية الدقيقتين ويمكن إعادة تشغيل الاستماع،
     * أو false بعد إيقاف الجلسة بسبب SILENCE_TIMEOUT.
     */
    fun onRecognizerNoSpeech(): Boolean {
        if (stage != ContinuousVoiceStage.LISTENING) return false
        if (now() >= silenceDeadlineMs) {
            stop(ContinuousVoiceStop.SILENCE_TIMEOUT)
            return false
        }
        return true
    }

    /** فحص دوري لمهلة الصمت؛ يعيد true إذا أُوقفت الجلسة الآن (SILENCE_TIMEOUT). */
    fun tick(): Boolean {
        if (stage != ContinuousVoiceStage.LISTENING) return false
        if (now() >= silenceDeadlineMs) {
            stop(ContinuousVoiceStop.SILENCE_TIMEOUT)
            return true
        }
        return false
    }

    /** إيقاف الجلسة لأي سبب أمان (لا يغيّر شيئاً إذا كانت متوقفة سابقاً). */
    fun stop(reason: ContinuousVoiceStop = ContinuousVoiceStop.STOP_BUTTON) {
        if (stage == ContinuousVoiceStage.STOPPED) return
        stage = ContinuousVoiceStage.STOPPED
        stopReason = reason
        silenceDeadlineMs = 0L
    }

    /** تصفير كامل للبدء من جديد. */
    fun reset() {
        stage = ContinuousVoiceStage.IDLE
        stopReason = ContinuousVoiceStop.NONE
        silenceDeadlineMs = 0L
    }

    /** ما تبقى من ميزانية الصمت أثناء الاستماع (0 في بقية المراحل). */
    fun remainingSilenceMs(): Long =
        if (stage == ContinuousVoiceStage.LISTENING) (silenceDeadlineMs - now()).coerceAtLeast(0L) else 0L

    private fun move(from: ContinuousVoiceStage, to: ContinuousVoiceStage): Boolean {
        if (stage != from) return false
        stage = to
        return true
    }
}

/** تطبيع عربي/إنجليزي خفيف للمقارنة فقط (تشكيل/تطويل/همزات/ة/ى + مسافات + ترقيم أطراف). */
fun normalizeVoicePhrase(raw: String?): String {
    if (raw == null) return ""
    return raw.lowercase()
        .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
        .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
        .replace('ة', 'ه').replace('ى', 'ي')
        .replace(Regex("[\\u200B-\\u200F\\u2060\\uFEFF]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('.', '!', '?', '؟', '،', ';', '؛')
        .trim()
}

private val stopListeningPhrases = setOf(
    "توقف عن الاستماع",
    "اوقف الاستماع",
    "ايقاف الاستماع",
    "الغاء الاستماع",
    "الغي الاستماع",
    "انهي الاستماع",
    "قف عن الاستماع",
    "توقف عن السماع",
    "stop listening",
    "stop hands free",
    "stop hands-free",
    "stop the listening"
)

private val singleWordStopPhrases = setOf(
    "توقف", "وقف", "الغي", "الغاء", "ستوب", "خلاص", "stop", "cancel", "abort", "halt"
)

/**
 * هل النص نهيٌ لجلسة الاستماع المستمر؟ (مبني على `isVoiceFollowUpStop` من Freedive)
 * يطابق: «توقف عن الاستماع» / «أوقف الاستماع» / «stop listening» / «stop hands-free»
 * وأي كلمة إيقاف مفردة («توقف» · «stop» · «cancel» ...). لا يطابق أوامر عادية تحتوي كلمة stop
 * مثل «stop timer» أو «توقف عن الكلام».
 */
fun isStopListeningPhrase(raw: String?): Boolean {
    val norm = normalizeVoicePhrase(raw)
    if (norm.isBlank()) return false
    if (norm in stopListeningPhrases) return true
    if (norm in singleWordStopPhrases) return true
    return false
}

/** رسالة عربية قصيرة لسبب إيقاف الجلسة (للعرض في الشريط/السجل). */
fun continuousVoiceStopLabel(reason: ContinuousVoiceStop): String = when (reason) {
    ContinuousVoiceStop.NONE -> ""
    ContinuousVoiceStop.STOP_PHRASE -> "توقفت الاستماع المستمر — «توقف عن الاستماع»"
    ContinuousVoiceStop.STOP_BUTTON -> "توقفت الاستماع المستمر — زر الإيقاف"
    ContinuousVoiceStop.SILENCE_TIMEOUT -> "توقفت الاستماع المستمر — دقيقتان بلا كلام"
    ContinuousVoiceStop.ERROR -> "توقفت الاستماع المستمر — حدث خطأ"
    ContinuousVoiceStop.OTP_HANDOFF -> "توقفت الاستماع المستمر — تسليم رمز التحقق (OTP)"
    ContinuousVoiceStop.SCREEN_LOCKED -> "توقفت الاستماع المستمر — قفل الشاشة"
    ContinuousVoiceStop.APP_SWITCHED -> "توقفت الاستماع المستمر — تبديل التطبيق يدوياً"
    ContinuousVoiceStop.DISABLED -> "توقفت الاستماع المستمر — أُوقف الخيار"
}

/**
 * Freedive Phase 4 — إشارات عامة لمنسّق الاستماع المستمر (منسّق واحد نشط لكل واجهة صوت).
 * يستخدمها [com.localskydive.agent.engine.AgentOrchestrator] لإيقاف الجلسة عند تسليم OTP.
 */
object ContinuousVoiceSignals {
    interface Listener {
        fun onOtpHandoff()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun notifyOtpHandoff() {
        for (listener in listeners) {
            try {
                listener.onOtpHandoff()
            } catch (_: Throwable) {
            }
        }
    }
}
