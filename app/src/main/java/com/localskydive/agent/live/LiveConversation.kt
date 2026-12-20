package com.localskydive.agent.live

import org.json.JSONObject

/**
 * Freedive Phase 7 — آلة حالات الجلسة الحية [LiveConversation] (Kotlin نقي · قابل للاختبار على JVM).
 *
 * منقولة/مُعاد تكييفها من `LiveConversation.kt` في LarryWg/freedive (رخصة MIT):
 *  - جلسة صوت/فيديو واحدة مستمرة، مع مهمة أندرويد واحدة قابلة للإلغاء في كل وقت.
 *  - التفويض: عندما يطلب النموذج الحي إجراءً (`session.delegation.created`) يُطابق مع آخر كلام
 *    للمستخدم ([LiveTranscript]) ثم يُفحص عبر [LiveGuard] (SafetyGuard + PromptInjectionSanitizer
 *    + فحص الشاشة/النافذة) ويُمرَّر إلى [LiveConversationHost.beginAgent] (AgentOrchestrator).
 *  - المقاطعة (barge-in): أي كلام جديد من المستخدم أثناء تنفيذ مهمة يقاطعها فوراً
 *    ([LiveConversationHost.interruptAgent]) ويُبلّغ الخدمة الحية بنتيجة المقاطعة.
 *  - الإغلاق التلقائي: قفل الشاشة · إطفاء الشاشة · تغيّر الصلاحية · تغيّر الموديل · إطفاء الإعداد ·
 *    مهلة 10 دقائق · أمر إيقاف · فقد الاتصال — كله عبر [LiveEndReason].
 *
 * كل المؤثرات الخارجية (الإرسال/البدء/المقاطعة/الشاشة/الوقت) تُمرَّر عبر [LiveConversationHost]
 * لذلك يمكن اختبار الآلة بالكامل بدون أندرويد.
 */
enum class LiveConversationState { CONNECTING, LISTENING, SPEAKING, DELEGATING, CLOSED }

interface LiveConversationHost {
    /** إرسال حدث عبر DataChannel (`oai-events`). يعيد false عند فشل الإرسال. */
    fun sendEvent(event: String): Boolean

    /** بدء تنفيذ الهدف المفوَّض عبر AgentOrchestrator (بعد فحص SafetyGuard والشاشة). */
    fun beginAgent(goal: String): Boolean

    /** إلغاء/مقاطعة المهمة الجارية (barge-in) — AgentOrchestrator.stopImmediately(). */
    fun interruptAgent()

    /** هل الشاشة متاحة الآن (خدمة إمكانية الوصول متصلة + الجهاز مفتوح ومضيء)؟ */
    fun isScreenReady(): Boolean

    /** حزمة التطبيق/النافذة النشطة الآن (null إذا غير متاحة). */
    fun screenPackage(): String?

    /** تحديث حالة آلة الحالة + النص الظاهر في الشريط/الإشعار. */
    fun onStateChanged(state: LiveConversationState, caption: String) {}

    /** طلب إغلاق الخدمة الحية بسبب واضح. */
    fun onEnd(reason: LiveEndReason) {}

    /** الوقت الحالي (ms) — يُستبدل في الاختبارات. */
    fun now(): Long = System.currentTimeMillis()
}

class LiveConversation(
    private val host: LiveConversationHost,
    private val safetyEnabled: Boolean = true,
    private val antiInjectionEnabled: Boolean = true
) {
    companion object {
        const val SESSION_LIMIT_MS = LIVE_SESSION_LIMIT_MS
        const val PENDING_SETTLE_MS = LIVE_PENDING_SETTLE_MS
        const val MAX_EVENT_CHARS = 256 * 1024
        const val MAX_TRANSCRIPT_MS = 610_000L
        const val MAX_CAPTION_CHARS = 95
    }

    var state: LiveConversationState = LiveConversationState.CONNECTING
        private set

    var endReason: LiveEndReason = LiveEndReason.NONE
        private set

    val isClosed: Boolean get() = state == LiveConversationState.CLOSED
    val hasTask: Boolean get() = task != null

    private val transcript = LiveTranscript()
    private var startedAtMs: Long = 0L
    private var closed = false
    private var pending: Pending? = null
    private var task: Delegation? = null
    private var origin: String? = null
    private var speaking = false
    private var caption = ""
    private var lastGoal: String = ""

    private class Pending(val id: String, val offset: Long, val screenPackage: String?, val dueAt: Long?)

    init {
        startedAtMs = host.now()
    }

    /** بدء الاتصال (بعد إنشاء الخدمة). */
    fun connecting() {
        if (closed) return
        state = LiveConversationState.CONNECTING
        emit(LiveMessages.CONNECTING)
    }

    /** اكتمل الاتصال (`session.started`). */
    fun connected() {
        if (closed) return
        pending = null
        state = LiveConversationState.LISTENING
        caption = LiveMessages.PROMPT
        emit(caption)
    }

    /** تغيّر عرض/أبعاد الشاشة: أبقِ الاتصال، وأسقط الأهداف/المقاطع المرتبطة بالأبعاد القديمة. */
    fun displayChanged(started: Boolean) {
        if (closed) return
        origin = null
        pending?.let { beginPending(it, interrupted = true) }
        if (closed) return
        interrupt()
        if (closed) return
        speaking = false
        caption = ""
        state = if (started) LiveConversationState.LISTENING else LiveConversationState.CONNECTING
        emit(if (started) LiveMessages.PROMPT else LiveMessages.CONNECTING)
    }

    /** يستقبل حدثاً من DataChannel (`oai-events`). */
    fun event(event: JSONObject) {
        if (closed) return
        try {
            when (event.get("type") as? String ?: return) {
                "session.input_transcript.delta" -> input(event)
                "session.output_transcript.delta" -> output(event)
                "session.delegation.created" -> delegate(event)
            }
        } catch (_: Exception) {
            end(LiveEndReason.INVALID_EVENT)
        }
    }

    /** فحص دوري (كل 500ms من الخدمة): مهلة الـ10 دقائق + بدء التفويض المؤجَّل بعد 350ms. */
    fun tick() {
        if (closed) return
        val now = host.now()
        if (now - startedAtMs >= SESSION_LIMIT_MS) {
            end(LiveEndReason.SESSION_TIMEOUT)
            return
        }
        val next = pending
        if (next != null && next.dueAt != null && now >= next.dueAt) {
            beginPending(next)
        }
    }

    // ===== أحداث المستخدم =====

    private fun input(event: JSONObject) {
        val delta = event.get("delta") as String
        if (delta.isEmpty()) return
        val start = millis(event, "start_ms")
        val finish = millis(event, "end_ms")
        if ((pending != null || task != null) && liveStopCommand(delta)) {
            end(LiveEndReason.STOP_COMMAND)
            return
        }
        pending?.let {
            if (start > it.offset) beginPending(it, interrupted = true)
        }
        if (closed) return
        val spoken = delta.any { it.isLetterOrDigit() || it.isSurrogate() }
        val bindWindow = pending == null || transcript.text.isEmpty()
        if (!transcript.append(delta, start, finish)) {
            // Only a late fragment from this turn can invalidate the running task.
            if (spoken && task?.let { finish >= it.startMs } == true) {
                interrupt()
                if (!closed) emit(LiveMessages.PROMPT)
            }
            return
        }
        if (liveStopCommand(transcript.text)) {
            end(LiveEndReason.STOP_COMMAND)
            return
        }
        if (spoken) {
            interrupt()
            if (closed) return
            // A delayed transcript must not retarget a pending request.
            if (bindWindow) origin = host.screenPackage()
        }
        speaking = false
        caption = transcript.text.takeLast(MAX_CAPTION_CHARS).ifBlank { LiveMessages.PROMPT }
        emit(caption)
        pending?.let {
            if (!transcript.awaitingSpeech(it.offset)) beginPending(it)
        }
    }

    private fun output(event: JSONObject) {
        val delta = event.get("delta") as String
        if (!speaking) {
            if (pending == null) transcript.answered(millis(event, "start_ms"))
            caption = ""
        }
        speaking = true
        caption = (caption + delta).takeLast(MAX_CAPTION_CHARS)
        if (task == null) state = LiveConversationState.SPEAKING
        emit(caption.ifBlank { LiveMessages.PROMPT })
    }

    private fun delegate(event: JSONObject) {
        val request = event.getJSONObject("delegation")
        require(request.get("target") == "client" && request.get("type") == "delegation")
        val id = request.get("id") as String
        if (!RealtimeProtocol.isVisibleValue(id, 256)) throw IllegalArgumentException("bad_id")
        val offset = millis(event, "offset_ms")
        if (pending?.id == id || transcript.hasSeen(id)) return
        if (pending != null || task != null) {
            transcript.reserve(id)
            sendResult(id, LiveMessages.BUSY)
            return
        }
        val awaiting = transcript.awaitingSpeech(offset)
        val next = Pending(
            id,
            offset,
            host.screenPackage(),
            if (awaiting) host.now() + PENDING_SETTLE_MS else null
        )
        pending = next
        if (!awaiting) beginPending(next)
    }

    private fun beginPending(next: Pending, interrupted: Boolean = false) {
        if (closed || pending !== next) return
        pending = null
        val id = next.id
        if (transcript.startsAfter(next.offset)) {
            runCatching { transcript.reserve(id) }
            sendResult(id, LiveMessages.INTERRUPTED)
            return
        }
        val goal: String? = try {
            transcript.delegate(id, next.offset)
        } catch (_: IllegalArgumentException) {
            end(LiveEndReason.INVALID_EVENT)
            return
        }
        val window = origin
        origin = null
        if (interrupted) {
            sendResult(id, LiveMessages.INTERRUPTED)
            return
        }
        if (goal == null) {
            sendResult(id, LiveMessages.REPEAT)
            return
        }
        val currentPackage = host.screenPackage()
        val samePackage = window != null && next.screenPackage == window && currentPackage == window
        val check = LiveGuard.check(
            goal = goal,
            safetyEnabled = safetyEnabled,
            antiInjectionEnabled = antiInjectionEnabled,
            screenReady = host.isScreenReady(),
            samePackage = samePackage
        )
        when (check.rejection) {
            LiveDelegationRejection.STOP_COMMAND -> {
                end(LiveEndReason.STOP_COMMAND)
                return
            }
            LiveDelegationRejection.NONE -> Unit
            else -> {
                sendResult(id, LiveGuard.rejectionMessage(check.rejection))
                return
            }
        }
        val delegation = Delegation(id, check.goal, transcript.startMs)
        task = delegation
        lastGoal = check.goal
        speaking = false
        val started = try {
            host.beginAgent(check.goal)
        } catch (_: Throwable) {
            false
        }
        if (!started) {
            task = null
            sendResult(id, LiveMessages.START_FAILED)
            return
        }
        caption = "⏳ جاري التنفيذ: ${check.goal.takeLast(60)}"
        state = LiveConversationState.DELEGATING
        emit(caption)
    }

    /** مقاطعة المهمة الجارية (barge-in) وإبلاغ الخدمة الحية. */
    private fun interrupt() {
        if (closed) return
        val interrupted = task ?: return
        task = null
        try {
            host.interruptAgent()
        } catch (_: Throwable) {
        }
        sendResult(interrupted.id, LiveMessages.INTERRUPTED)
        if (!closed) {
            state = LiveConversationState.LISTENING
            emit(transcript.text.takeLast(MAX_CAPTION_CHARS).ifBlank { LiveMessages.PROMPT })
        }
    }

    private fun sendResult(id: String, message: String) {
        if (closed) return
        val ok = try {
            host.sendEvent(liveResult(id, message))
        } catch (_: Throwable) {
            false
        }
        if (!ok) end(LiveEndReason.CONNECTION_LOST)
    }

    // ===== نتائج الوكيل المفوَّض =====

    /** انتهت مهمة الوكيل المفوَّضة (نجحت أو فشلت) — تُرسل النتيجة للخدمة الحية وتُعرض في الشريط. */
    fun onDelegationFinished(message: String, success: Boolean) {
        val current = task ?: return
        if (closed) return
        task = null
        val clean = message.trim().take(300).ifBlank { if (success) "تم" else "تعذّر التنفيذ" }
        sendResult(current.id, clean)
        if (closed) return
        caption = clean.takeLast(MAX_CAPTION_CHARS)
        speaking = true
        state = LiveConversationState.LISTENING
        emit(caption)
    }

    // ===== الإغلاق التلقائي =====

    fun onScreenLocked() = end(LiveEndReason.SCREEN_LOCKED)
    fun onScreenOff() = end(LiveEndReason.SCREEN_OFF)
    fun onPermissionRevoked() = end(LiveEndReason.PERMISSION_REVOKED)
    fun onModelChanged() = end(LiveEndReason.MODEL_CHANGED)
    fun onDisabled() = end(LiveEndReason.DISABLED)
    fun onConnectionLost() = end(LiveEndReason.CONNECTION_LOST)
    fun onInvalidEvent() = end(LiveEndReason.INVALID_EVENT)
    fun stop() = end(LiveEndReason.USER_STOPPED)

    /** ينهي الجلسة نهائياً (idempotent) ويُبلّغ الخدمة الحية بالسبب. لا يُلغي مهمة وكيل جارية. */
    fun end(reason: LiveEndReason) {
        if (closed) return
        closed = true
        endReason = reason
        pending = null
        task = null
        state = LiveConversationState.CLOSED
        host.onStateChanged(state, liveEndReasonMessage(reason))
        try {
            host.onEnd(reason)
        } catch (_: Throwable) {
        }
    }

    private fun emit(text: String) {
        try {
            host.onStateChanged(state, text)
        } catch (_: Throwable) {
        }
    }

    // Only the task that owns an action may complete it.
    inner class Delegation(val id: String, val goal: String, val startMs: Long) {
        fun finished(message: String, success: Boolean) = onDelegationFinished(message, success)
    }
}

private fun liveStopCommand(text: String): Boolean =
    com.localskydive.agent.safety.SafetyGuard.isStopCommand(text)

private fun millis(event: JSONObject, field: String): Long {
    val value = event.get(field)
    require(value is Int || value is Long)
    return (value as Number).toLong().also { require(it in 0..LiveConversation.MAX_TRANSCRIPT_MS) }
}
