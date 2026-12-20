package com.localskydive.agent.live

import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

/**
 * Freedive Phase 7 — وضع Realtime عبر WebSocket (Live Mode).
 *
 * مبني على `RealtimeChannel.kt` من LarryWg/freedive (رخصة MIT) ومُعاد تكييفه لـ LocalSkydive:
 *  - OkHttp `newWebSocket` إلى `wss://<base>/realtime?model=<model>` (أو `realtime/<model>` لخادم مخصص).
 *  - `session.update` بلا turn_detection تلقائي + إخراج نصّي فقط + بلا أدوات (`tool_choice=none`).
 *  - بث النص الجزئي للكلام + تحديثات شجرة الشاشة + صورة مصغّرة عند تغيّر الشاشة فقط
 *    (يُفلتر في [RealtimeLiveController] عبر [RealtimeFeedPolicy]).
 *  - إغلاق تلقائي: 5 دقائق مهلة قصوى · أمر إيقاف · طلب مسودة إيميل · إغلاق الشريط · Pause ·
 *    تبديل الموديل · إطفاء الإعداد — كله عبر [stop] بأسباب [RealtimeCloseReason].
 *  - لا يُطبع المفتاح في أي لوج ([toString] لا يحتوي التوكن).
 */
class RealtimeWsClient(
    private val config: RealtimeConfig,
    private val listener: Listener
) : WebSocketListener(), AutoCloseable {

    interface Listener {
        fun onStateChanged(open: Boolean) {}
        fun onDelta(delta: String, accumulated: String) {}
        fun onAnswer(outcome: RealtimeProtocol.RealtimeOutcome) {}
        fun onClosed(reason: RealtimeCloseReason)
    }

    private val writer = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "skydive-realtime").apply { isDaemon = true }
    }
    private val outbox = RealtimeOutbox(config.supportsVision)
    private var queued = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var stopped: RealtimeCloseReason? = null
    @Volatile private var current: RealtimeExchange? = null
    @Volatile private var completion: ((RealtimeProtocol.RealtimeOutcome) -> Unit)? = null
    @Volatile private var closedNotified = false
    private var serial = 0

    /** هل الاتصال ما زال حيّاً (لم يُغلق)؟ */
    val isActive: Boolean get() = stopped == null
    val closeReason: RealtimeCloseReason? get() = stopped

    init {
        if (!config.isValid || !config.isRealtime) {
            stop(RealtimeCloseReason.INVALID_INPUT)
        } else {
            writer.schedule({ stop(RealtimeCloseReason.TIMEOUT) }, RealtimeProtocol.SESSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            writer.execute { connect() }
        }
    }

    private fun connect() {
        try {
            val url = requireNotNull(config.endpoint)
            val request = Request.Builder().url(url).apply {
                if (config.token.isNotEmpty()) header("Authorization", "Bearer " + config.token)
            }.build()
            val client = if (url.startsWith("wss://", ignoreCase = true)) http
            else http.newBuilder().proxy(Proxy.NO_PROXY).build()
            if (stopped != null) return
            val connection = client.newWebSocket(request, this)
            synchronized(this) {
                if (stopped != null) {
                    connection.cancel()
                    return
                }
                socket = connection
            }
            sendEvent(RealtimeProtocol.sessionUpdateEvent())
        } catch (_: Exception) {
            stop(RealtimeCloseReason.NETWORK)
        }
    }

    private fun sendEvent(event: JSONObject) {
        val connection = socket ?: throw IllegalStateException("no socket")
        val json = event.toString()
        if (json.toByteArray().size > RealtimeProtocol.MAX_EVENT_CHARS) {
            throw RealtimeProtocolException("event_too_large")
        }
        if (stopped != null) return
        if (connection.queueSize() > RealtimeProtocol.MAX_QUEUED_BYTES || !connection.send(json)) {
            stop(RealtimeCloseReason.NETWORK)
        }
    }

    /** تحديث شاشة (نص الشجرة + صورة مصغّرة عند تغيّر الشاشة فقط). يُتجاهل التكرار. */
    @Synchronized
    fun screen(text: String, image: String?) {
        if (stopped != null) return
        if (outbox.screen(text, image)) queue()
    }

    /** مسح الشاشة الحالية من سياق المحادثة (شاشة محمية/بنكية أو شاشة الوكيل). */
    @Synchronized
    fun clearScreen() {
        if (stopped != null) return
        if (outbox.clearScreen()) queue()
    }

    /**
     * بث نص جزئي أثناء كلام المستخدم. يعيد قرار التصفية:
     * أمر إيقاف أو طلب مسودة إيميل يُغلق الاتصال تلقائياً.
     */
    @Synchronized
    fun speech(partial: String): RealtimeSpeechDecision {
        if (stopped != null) return RealtimeSpeechDecision.REJECTED
        val decision = outbox.speech(partial)
        when (decision) {
            RealtimeSpeechDecision.STOP -> stop(RealtimeCloseReason.STOP)
            RealtimeSpeechDecision.EMAIL_DRAFT -> stop(RealtimeCloseReason.EMAIL_DRAFT)
            RealtimeSpeechDecision.ACCEPTED, RealtimeSpeechDecision.REJECTED -> queue()
        }
        return decision
    }

    /**
     * يطلب رداً نصياً واحداً من النموذج الحي (بث deltas عبر [Listener.onDelta] ثم النتيجة عبر [onComplete]).
     * يعيد false إذا كان الاتصال مغلقاً/مشغولاً أو الهدف غير صالح.
     */
    @Synchronized
    fun ask(
        goal: String,
        screenText: String?,
        image: String?,
        onComplete: (RealtimeProtocol.RealtimeOutcome) -> Unit
    ): Boolean {
        if (stopped != null || current != null) return false
        if (!RealtimeProtocol.validGoal(goal)) return false
        if (image != null && screenText == null) return false
        val safeImage = image?.takeIf {
            screenText != null && RealtimeProtocol.acceptsImage(it, config.supportsVision)
        }
        val safeScreen = screenText?.takeIf { it.length in 1..RealtimeProtocol.MAX_TEXT_CHARS }
        var holder: RealtimeExchange? = null
        val exchange = RealtimeExchange(
            id = (++serial).toString(),
            goal = goal,
            screenText = safeScreen,
            image = safeImage,
            onDelta = { delta -> listener.onDelta(delta, holder?.streamedText.orEmpty()) }
        )
        holder = exchange
        current = exchange
        completion = onComplete
        queue()
        return true
    }

    // Callers hold the channel lock. Encoding and WebSocket writes stay on the worker.
    private fun queue() {
        if (queued || stopped != null) return
        queued = true
        try {
            writer.execute {
                try {
                    flush()
                } catch (_: RealtimeProtocolException) {
                    stop(RealtimeCloseReason.INVALID_REPLY)
                } catch (_: Exception) {
                    stop(RealtimeCloseReason.INVALID_INPUT)
                }
            }
        } catch (_: RejectedExecutionException) {
            queued = false
        }
    }

    private fun flush() {
        val exchange: RealtimeExchange?
        synchronized(this) {
            if (stopped != null) return
            queued = false
            exchange = current
        }
        for (event in outbox.flush()) sendEvent(event)
        if (exchange != null && !exchange.submitted) {
            exchange.submitted = true
            sendEvent(exchange.buildRequest())
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (stopped != null) return
        listener.onStateChanged(true)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (stopped != null) return
        try {
            when (val event = RealtimeProtocol.parseEvent(text)) {
                is RealtimeProtocol.RealtimeEvent.Invalid -> stop(RealtimeCloseReason.INVALID_REPLY)
                is RealtimeProtocol.RealtimeEvent.ServerError -> {
                    val outcome = RealtimeProtocol.RealtimeOutcome.Failed(
                        event.code,
                        RealtimeProtocol.errorMessageAr(event.code)
                    )
                    failCurrent(outcome)
                    stop(RealtimeCloseReason.ERROR)
                }
                is RealtimeProtocol.RealtimeEvent.SessionCreated -> listener.onStateChanged(true)
                is RealtimeProtocol.RealtimeEvent.ResponseCreated,
                is RealtimeProtocol.RealtimeEvent.TextDelta,
                is RealtimeProtocol.RealtimeEvent.TextDone,
                is RealtimeProtocol.RealtimeEvent.ResponseDone -> {
                    val exchange = current ?: return
                    val done = exchange.receive(event)
                    if (done != null) finishExchange(exchange, done)
                }
                is RealtimeProtocol.RealtimeEvent.Ignored -> Unit
            }
        } catch (_: RealtimeProtocolException) {
            stop(RealtimeCloseReason.INVALID_REPLY)
        } catch (_: Exception) {
            stop(RealtimeCloseReason.INVALID_REPLY)
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = stop(RealtimeCloseReason.INVALID_REPLY)

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = stop(RealtimeCloseReason.NETWORK)

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = stop(RealtimeCloseReason.NETWORK)

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        stop(
            when {
                response != null -> RealtimeCloseReason.ERROR
                t is SocketTimeoutException -> RealtimeCloseReason.TIMEOUT
                else -> RealtimeCloseReason.NETWORK
            }
        )
    }

    override fun close() = stop(RealtimeCloseReason.CANCELLED)

    /** يُغلق الاتصال نهائياً بسبب واضح (idempotent). */
    fun stop(reason: RealtimeCloseReason) {
        val (exchange, callback) = synchronized(this) {
            if (stopped != null) return
            stopped = reason
            val ex = current
            val cb = completion
            current = null
            completion = null
            queued = false
            ex to cb
        }
        outbox.reset()
        writer.shutdownNow()
        if (exchange != null && callback != null) {
            val outcome: RealtimeProtocol.RealtimeOutcome = when (reason) {
                RealtimeCloseReason.CANCELLED -> RealtimeProtocol.RealtimeOutcome.Cancelled
                else -> RealtimeProtocol.RealtimeOutcome.Failed(
                    reason.name.lowercase(),
                    realtimeCloseReasonMessage(reason)
                )
            }
            callbacks.execute {
                try {
                    callback.invoke(outcome)
                } catch (_: Throwable) {
                }
            }
        }
        val connection = socket
        if (connection != null) {
            callbacks.execute { runCatching { connection.cancel() } }
        }
        callbacks.execute { reportClosed(reason) }
    }

    private fun failCurrent(outcome: RealtimeProtocol.RealtimeOutcome) {
        val (exchange, callback) = synchronized(this) {
            val ex = current
            val cb = completion
            current = null
            completion = null
            queued = false
            ex to cb
        }
        if (exchange != null) {
            callbacks.execute {
                try {
                    callback?.invoke(outcome)
                } catch (_: Throwable) {
                }
                try {
                    listener.onAnswer(outcome)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun finishExchange(exchange: RealtimeExchange, outcome: RealtimeProtocol.RealtimeOutcome) {
        val callback = synchronized(this) {
            if (current !== exchange) return
            current = null
            val cb = completion
            completion = null
            outbox.clearSpeech()
            queue()
            cb
        }
        try {
            listener.onAnswer(outcome)
        } catch (_: Throwable) {
        }
        try {
            callback?.invoke(outcome)
        } catch (_: Throwable) {
        }
    }

    private fun reportClosed(reason: RealtimeCloseReason) {
        if (closedNotified) return
        closedNotified = true
        try {
            listener.onClosed(reason)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private val http by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .build()
        }
        private val callbacks = Executors.newSingleThreadExecutor { r ->
            Thread(r, "skydive-realtime-cb").apply { isDaemon = true }
        }
    }
}
