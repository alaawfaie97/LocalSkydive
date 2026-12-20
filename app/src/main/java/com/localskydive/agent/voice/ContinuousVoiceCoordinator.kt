package com.localskydive.agent.voice

import android.content.Context
import android.os.Handler
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.SpeculativeVoicePlanner
import com.localskydive.agent.safety.SafetyGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Freedive Phase 4 — منسّق الاستماع المستمر (Keep listening) بعد انتهاء المهمة.
 *
 * يربط [ContinuousVoiceSession] النقية بمحرك الصوت [VoiceCommandManager] و[TtsSpeaker]
 * وخدمة إمكانية الوصول (قفل الشاشة / تبديل التطبيق) وإشارات OTP:
 *
 *  - بعد النتيجة المتحققة وبعد انتهاء نطق الرد (أو فوراً إن كان TTS مطفأً) يعيد فتح الاستماع تلقائياً.
 *  - المايك مغلق أثناء التنفيذ/انتظار الموافقة/نطق الرد (لا استماع ولا التقاط لصدى الصوت).
 *  - إيقاف تلقائي عند: «توقف عن الاستماع»/«stop listening» · زر Stop · دقيقتين صمت ·
 *    خطأ في المهمة أو محرك الصوت · تسليم OTP · قفل الشاشة · تبديل يدوي للتطبيق.
 */
class ContinuousVoiceCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val mainHandler: Handler,
    private val prefs: AgentPreferences,
    private val startListening: () -> Unit,
    private val stopListening: () -> Unit,
    private val onUpdate: (stage: ContinuousVoiceStage, stop: ContinuousVoiceStop, message: String) -> Unit = { _, _, _ -> },
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val TTS_TIMEOUT_MS = 15_000L
        const val LISTENING_MESSAGE = "🎙️ استماع مستمر — تكلّم الآن (يتوقف بـ«توقف عن الاستماع» أو دقيقتين صمت)"
        const val RUNNING_MESSAGE = "⏳ جاري التنفيذ — المايك مغلق"
        const val WAITING_TTS_MESSAGE = "✅ تم — بانتظار انتهاء الرد الصوتي…"

        /** هل تغيّر التطبيق في المقدمة يدوياً عن التطبيق الذي بدأ فيه الاستماع؟ */
        fun isManualAppSwitch(baseline: String?, current: String?): Boolean {
            val b = baseline?.trim().orEmpty()
            val c = current?.trim().orEmpty()
            if (b.isBlank() || c.isBlank()) return false
            if (b == c) return false
            if (c == "com.android.systemui") return false
            return true
        }
    }

    val session = ContinuousVoiceSession(now)

    private var watchJob: Job? = null
    private var ttsTimeoutJob: Job? = null
    private var restartRunnable: Runnable? = null
    private var awaitTts = false
    private var baselinePackage: String = ""
    private var attached = false

    private val ttsObserver = object : TtsSpeaker.UtteranceObserver {
        override fun onUtteranceFinished(completed: Boolean) {
            mainHandler.post { handleTtsFinished() }
        }
    }

    private val serviceListener = object : SkydiveAccessibilityService.ServiceEventListener {
        override fun onScreenOff(generation: Long) {
            mainHandler.post { if (session.isLive) stop(ContinuousVoiceStop.SCREEN_LOCKED) }
        }

        override fun onWindowChanged(windowGeneration: Long, packageName: String) {
            mainHandler.post { handleWindowChanged(packageName) }
        }
    }

    private val signalListener = object : ContinuousVoiceSignals.Listener {
        override fun onOtpHandoff() {
            mainHandler.post { if (session.isLive) stop(ContinuousVoiceStop.OTP_HANDOFF) }
        }
    }

    val isLive: Boolean get() = session.isLive
    val isListening: Boolean get() = session.isListening
    val stage: ContinuousVoiceStage get() = session.stage

    /** ربط مراقبي TTS + الشاشة/النوافذ + إشارة OTP (مرة واحدة عند إنشاء الخدمة/الشاشة). */
    fun attach() {
        if (attached) return
        attached = true
        TtsSpeaker.addUtteranceObserver(ttsObserver)
        SkydiveAccessibilityService.instance?.addServiceEventListener(serviceListener)
        ContinuousVoiceSignals.addListener(signalListener)
    }

    fun detach() {
        if (!attached) return
        attached = false
        TtsSpeaker.removeUtteranceObserver(ttsObserver)
        SkydiveAccessibilityService.instance?.removeServiceEventListener(serviceListener)
        ContinuousVoiceSignals.removeListener(signalListener)
        if (session.isLive) stop(ContinuousVoiceStop.DISABLED)
    }

    /** بدء جلسة استماع مستمر جديدة (يشترط keepListeningAfterTask مفعّلاً). */
    fun begin(): Boolean {
        if (!prefs.keepListeningAfterTask) return false
        if (session.isLive) return false
        cancelTimers()
        awaitTts = false
        if (!session.start()) return false
        baselinePackage = currentPackage()
        if (attached) SkydiveAccessibilityService.instance?.addServiceEventListener(serviceListener)
        startListening()
        startWatcher()
        onUpdate(session.stage, ContinuousVoiceStop.NONE, LISTENING_MESSAGE)
        return true
    }

    /** كلام جزئي أثناء الاستماع (يجدّد مهلة الصمت). */
    fun onPartial(text: String?) {
        if (session.onPartial(text)) {
            onUpdate(session.stage, ContinuousVoiceStop.NONE, LISTENING_MESSAGE)
        }
    }

    /**
     * النص النهائي وصل. يعيد true إذا كان نهياً لجلسة الاستماع (ولا يجب إرساله للوكيل).
     */
    fun handleFinalTranscript(finalText: String): Boolean {
        if (!session.isListening) return false
        if (isStopListeningPhrase(finalText) || SafetyGuard.isStopCommand(finalText)) {
            stop(ContinuousVoiceStop.STOP_PHRASE)
            return true
        }
        cancelRestart()
        if (session.onSpeechSubmitted()) {
            onUpdate(session.stage, ContinuousVoiceStop.NONE, RUNNING_MESSAGE)
        }
        return false
    }

    /**
     * محرك الصوت لم يلتقط كلاماً (NO_MATCH / SPEECH_TIMEOUT).
     * يعيد true إذا عالجها منسّق الجلسة (إعادة تشغيل ضمن الدقيقتين أو إيقاف بالمهلة).
     */
    fun onRecognizerSilence(): Boolean {
        if (!session.isListening) return false
        if (session.onRecognizerNoSpeech()) {
            scheduleRestart()
        } else {
            finishStopped()
        }
        return true
    }

    /** خطأ حقيقي من محرك الصوت أثناء الاستماع المستمر → إيقاف الجلسة. */
    fun onRecognizerError(): Boolean {
        if (!session.isLive) return false
        stop(ContinuousVoiceStop.ERROR)
        return true
    }

    /** انتهت مهمة الوكيل (isRunning: true → false). [badge] و[answer] من AgentState. */
    fun onAgentFinished(badge: String, answer: String) {
        if (session.stage != ContinuousVoiceStage.RUNNING) return
        val b = badge.trim()
        if (b.contains("تم الإيقاف")) {
            stop(ContinuousVoiceStop.STOP_BUTTON)
            return
        }
        val failed = b.startsWith("❌") || b.startsWith("⚠️") || b.startsWith("⛔") ||
            b.startsWith("🔒") || b.startsWith("حظر") || b.contains("تعذر") ||
            b.contains("رُفضت") || b.contains("توقف تلقائي") || answer.isBlank()
        if (failed) {
            stop(ContinuousVoiceStop.ERROR)
            return
        }
        if (!session.onAnswerReady()) return
        cancelTimers()
        if (prefs.ttsEnabled && answer.isNotBlank()) {
            awaitTts = true
            onUpdate(session.stage, ContinuousVoiceStop.NONE, WAITING_TTS_MESSAGE)
            // مهلة أمان: إن لم يصل حدث انتهاء النطق (محرك TTS متعطل) نكمل بعد 15 ثانية.
            ttsTimeoutJob?.cancel()
            ttsTimeoutJob = scope.launch {
                delay(TTS_TIMEOUT_MS)
                if (session.stage == ContinuousVoiceStage.WAITING_TTS && awaitTts) {
                    awaitTts = false
                    scheduleResume()
                }
            }
        } else {
            scheduleResume()
        }
    }

    /** زر Stop / إيقاف الوكيل. */
    fun onStopPressed() {
        if (session.isLive) stop(ContinuousVoiceStop.STOP_BUTTON)
    }

    /** إيقاف الجلسة لأي سبب (يغلق المايك فوراً ويعرض سبباً عربياً). */
    fun stop(reason: ContinuousVoiceStop) {
        cancelTimers()
        val wasLive = session.isLive
        if (wasLive) session.stop(reason)
        awaitTts = false
        stopListening()
        SpeculativeVoicePlanner.cancel()
        if (wasLive) onUpdate(session.stage, reason, continuousVoiceStopLabel(reason))
    }

    private fun finishStopped() {
        cancelTimers()
        awaitTts = false
        stopListening()
        val reason = session.stopReason
        onUpdate(session.stage, reason, continuousVoiceStopLabel(reason))
    }

    private fun startWatcher() {
        watchJob?.cancel()
        watchJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                if (!session.isLive) break
                if (session.stage == ContinuousVoiceStage.LISTENING) {
                    if (session.tick()) {
                        finishStopped()
                        break
                    }
                    if (isManualAppSwitch(baselinePackage, currentPackage())) {
                        stop(ContinuousVoiceStop.APP_SWITCHED)
                        break
                    }
                }
            }
        }
    }

    private fun handleWindowChanged(packageName: String) {
        if (!session.isListening) return
        if (isManualAppSwitch(baselinePackage, packageName)) {
            stop(ContinuousVoiceStop.APP_SWITCHED)
        }
    }

    private fun handleTtsFinished() {
        if (!awaitTts || session.stage != ContinuousVoiceStage.WAITING_TTS) return
        awaitTts = false
        ttsTimeoutJob?.cancel()
        ttsTimeoutJob = null
        scheduleResume()
    }

    private fun scheduleResume() {
        mainHandler.postDelayed({
            if (session.stage == ContinuousVoiceStage.WAITING_TTS) {
                resumeListening()
            }
        }, ContinuousVoiceSession.TTS_SETTLE_MS)
    }

    private fun resumeListening() {
        if (session.stage != ContinuousVoiceStage.WAITING_TTS) return
        if (!prefs.keepListeningAfterTask) {
            stop(ContinuousVoiceStop.DISABLED)
            return
        }
        if (!session.onTtsFinished()) return
        baselinePackage = currentPackage()
        startListening()
        startWatcher()
        onUpdate(session.stage, ContinuousVoiceStop.NONE, LISTENING_MESSAGE)
    }

    private fun scheduleRestart() {
        cancelRestart()
        val r = Runnable {
            restartRunnable = null
            if (session.stage == ContinuousVoiceStage.LISTENING && session.isLive) {
                startListening()
                onUpdate(session.stage, ContinuousVoiceStop.NONE, LISTENING_MESSAGE)
            }
        }
        restartRunnable = r
        mainHandler.postDelayed(r, ContinuousVoiceSession.RECOGNIZER_RESTART_MS)
    }

    private fun cancelRestart() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
    }

    private fun cancelTimers() {
        watchJob?.cancel()
        watchJob = null
        ttsTimeoutJob?.cancel()
        ttsTimeoutJob = null
        cancelRestart()
    }

    private fun currentPackage(): String =
        try {
            SkydiveAccessibilityService.instance?.currentPackageName.orEmpty()
        } catch (_: Throwable) {
            ""
        }
}
