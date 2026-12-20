package com.localskydive.agent.live

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.localskydive.agent.MainActivity
import com.localskydive.agent.R
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.accessibility.WindowPolicy
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.engine.AgentRunState
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONObject

/**
 * Freedive Phase 7 — خدمة الجلسة الحية [LiveCallService] (مبنية على `LiveCallService.kt` من LarryWg/freedive · رخصة MIT).
 *
 * خدمة أمامية (`foregroundServiceType="mediaProjection|microphone"`) تطلب موافقة أندرويد الصريحة
 * لمشاركة الشاشة + المايك في كل مكالمة جديدة (لا تُخزَّن أي موافقة في intent أو حالة محفوظة).
 *
 *  - تنقل فيديو الشاشة + الصوت ثنائي الاتجاه عبر [WebRtcLiveSession] إلى `gpt-live-1.2`
 *    (`POST https://api.openai.com/v1/live/sessions` بمفتاح OpenAI — `liveOffer`).
 *  - الأحداث تُغذّى إلى [LiveConversation]: التفويض للـ AgentOrchestrator بعد فحص SafetyGuard والشاشة،
 *    والمقاطعة (barge-in) عبر `AgentOrchestrator.stopImmediately()`.
 *  - **إيقاف تلقائي:** بعد 10 دقائق (`LIVE_SESSION_LIMIT_MS`) · قفل الشاشة · إطفاء الشاشة ·
 *    سحب صلاحية المايك · تغيّر الموديل/المزود/المفتاح · إطفاء «الجلسات الحية» · الضغط على Stop
 *    من الشريط العائم أو الإشعار (`END_ACTION`) أو `LiveCallService.stop()`.
 *  - لا يُخزَّن المفتاح في أي intent/لوج — يُقرأ من SecurePrefs لحظة البدء.
 */
class LiveCallService : Service() {

    // Never put the model key or screen permission in saved state.
    private class Grant(val baseline: LiveSessionBaseline, val permission: Intent) {
        val id: String = UUID.randomUUID().toString()
    }

    internal companion object {
        private const val CHANNEL = "skydive_live_call"
        private const val NOTIFICATION = 1007
        private const val END_ACTION = "com.localskydive.agent.live.END_LIVE"
        private const val EXTRA_ID = "id"

        @Volatile
        private var grant: Grant? = null

        @Volatile
        private var running: LiveCallService? = null

        /** هل توجد جلسة حية نشطة الآن؟ */
        val active: Boolean get() = grant != null

        var onStateChanged: (() -> Unit)? = null

        /** يبدأ جلسة حية جديدة — يجب استدعاؤها بعد موافقة MediaProjection الصريحة من Activity. */
        fun start(activity: Activity, permission: Intent): Boolean {
            if (active || activity.isFinishing || activity.isDestroyed) return false
            val appCtx = activity.applicationContext
            val prefs = AgentPreferences(appCtx)
            if (!prefs.liveSessionsEnabled) return false
            val token = prefs.liveToken()
            if (!isValidLiveToken(token)) return false
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) return false
            val baseline = LiveSessionBaseline.of(
                prefs.activeBaseUrl(),
                prefs.activeModelName(),
                liveSessionsEnabled = true,
                token = token
            )
            val next = Grant(baseline, permission)
            grant = next
            return try {
                checkNotNull(
                    activity.startForegroundService(
                        Intent(activity, LiveCallService::class.java).setAction(next.id)
                    )
                )
                onStateChanged?.invoke()
                true
            } catch (_: RuntimeException) {
                grant = null
                false
            }
        }

        /** إيقاف الجلسة الحية فوراً (idempotent — آمن من أي خيط). */
        fun stop() {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                val service = running
                if (service != null) {
                    service.end(LiveEndReason.USER_STOPPED)
                } else if (grant != null) {
                    grant = null
                    try {
                        onStateChanged?.invoke()
                    } catch (_: Throwable) {
                    }
                }
            } else {
                Handler(Looper.getMainLooper()).post { stop() }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val stateScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null
    private var peer: WebRtcLiveSession? = null
    private var conversation: LiveConversation? = null
    private var handshake: Call? = null
    private var sessionId: String? = null
    private var started = false
    private var lastNotifText: String = ""
    private val timeout = Runnable { end(LiveEndReason.START_TIMEOUT) }
    private val watch = object : Runnable {
        override fun run() {
            if (running !== this@LiveCallService) return
            val selected = grant ?: return end(LiveEndReason.DISABLED)
            val verdict = guardVerdict(selected)
            if (verdict != LiveEndReason.NONE) return end(verdict)
            conversation?.tick()
            if (running === this@LiveCallService) main.postDelayed(this, 500)
        }
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val selected = grant
        if (intent?.action == END_ACTION) {
            if (selected != null && selected.id == intent.getStringExtra(EXTRA_ID)) stop()
            if (!active) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (selected == null || intent?.action != selected.id || running != null) {
            if (running == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        running = this
        try {
            val prefs = AgentPreferences(applicationContext)
            foreground(selected)
            val chat = LiveConversation(
                host = Host(),
                safetyEnabled = prefs.safetyGuardEnabled,
                antiInjectionEnabled = prefs.antiPromptInjectionEnabled
            )
            conversation = chat
            chat.connecting()
            main.postDelayed(timeout, LIVE_START_TIMEOUT_MS)
            main.post(watch)
            stateJob = stateScope.launch { observeAgentState() }
            peer = WebRtcLiveSession(
                this,
                selected.permission,
                onOffer = { offer -> if (grant === selected) connect(selected, offer) },
                onEvent = { event -> if (grant === selected) receive(selected, event) },
                onFailure = {
                    if (grant === selected) {
                        end(if (started) LiveEndReason.CONNECTION_LOST else LiveEndReason.UNAVAILABLE)
                    }
                },
                onVideoStopped = { if (grant === selected) end(LiveEndReason.USER_STOPPED) }
            ).also { it.start() }
        } catch (_: RuntimeException) {
            end(LiveEndReason.UNAVAILABLE)
        }
        return START_NOT_STICKY
    }

    private fun foreground(selected: Grant) {
        val title = getString(R.string.live_call_channel_title)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val text = getString(R.string.live_call_notification_text)
        lastNotifText = text
        val notification = buildNotification(getString(R.string.live_call_notification_title), text, selected.id)
        startForeground(
            NOTIFICATION,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
    }

    private fun buildNotification(title: String, text: String, grantId: String): Notification {
        val stopIntent = Intent(this, LiveCallService::class.java)
            .setAction(END_ACTION)
            .putExtra(EXTRA_ID, grantId)
        val cancel = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPending = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    getString(R.string.live_call_stop),
                    cancel
                ).build()
            )
            .build()
    }

    private fun updateNotificationText(text: String) {
        val selected = grant ?: return
        val clean = text.trim().take(120).ifBlank { getString(R.string.live_call_notification_text) }
        if (clean == lastNotifText) return
        lastNotifText = clean
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(
                NOTIFICATION,
                buildNotification(getString(R.string.live_call_notification_title), clean, selected.id)
            )
        } catch (_: Throwable) {
        }
    }

    private fun guardVerdict(selected: Grant): LiveEndReason {
        val prefs = AgentPreferences(applicationContext)
        val current = LiveSessionBaseline.of(
            prefs.activeBaseUrl(),
            prefs.activeModelName(),
            prefs.liveSessionsEnabled,
            prefs.liveToken()
        )
        val kg = getSystemService(KeyguardManager::class.java)
        return LiveSessionCheck.evaluate(
            granted = selected.baseline,
            current = current,
            keyguardLocked = kg?.isKeyguardLocked == true,
            screenInteractive = WindowPolicy.isScreenInteractive(this),
            micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    private fun connect(selected: Grant, offer: String) {
        val verdict = guardVerdict(selected)
        if (verdict != LiveEndReason.NONE) return end(verdict)
        val prefs = AgentPreferences(applicationContext)
        val token = prefs.liveToken()
        try {
            val request = liveOffer(token, offer)
            val call = http.newCall(request)
            handshake = call
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = reject(LiveEndReason.CONNECTION_LOST)

                private fun reject(reason: LiveEndReason) {
                    main.post { if (grant === selected) end(reason) }
                }

                override fun onResponse(call: Call, response: Response) {
                    val answer = try {
                        response.use {
                            if (!it.isSuccessful) {
                                return reject(
                                    when (it.code) {
                                        401 -> LiveEndReason.AUTH_FAILED
                                        403, 404 -> LiveEndReason.ACCESS_DENIED
                                        402, 429 -> LiveEndReason.LIMIT
                                        else -> LiveEndReason.UNAVAILABLE
                                    }
                                )
                            }
                            val text = readBounded(it, 128 * 1024) ?: return reject(LiveEndReason.UNAVAILABLE)
                            LiveAnswer.parse(text)
                        }
                    } catch (_: Exception) {
                        return reject(LiveEndReason.UNAVAILABLE)
                    }
                    main.post {
                        if (grant !== selected) return@post
                        handshake = null
                        val current = guardVerdict(selected)
                        if (current != LiveEndReason.NONE) return@post end(current)
                        sessionId = answer.id
                        peer?.answer(answer.sdp)
                    }
                }
            })
        } catch (_: RuntimeException) {
            end(LiveEndReason.UNAVAILABLE)
        }
    }

    private fun receive(selected: Grant, text: String) {
        try {
            val verdict = guardVerdict(selected)
            if (verdict != LiveEndReason.NONE) return end(verdict)
            if (text.length > 256 * 1024) return end(LiveEndReason.INVALID_EVENT)
            val event = JSONObject(text)
            when (event.optString("type")) {
                "session.started" -> {
                    val eventSession = event.optJSONObject("session")?.optString("id").orEmpty()
                    if (started || sessionId == null || eventSession != sessionId) {
                        return end(LiveEndReason.INVALID_EVENT)
                    }
                    started = true
                    main.removeCallbacks(timeout)
                    peer?.enableMedia()
                    conversation?.connected()
                }
                "session.closed", "error" -> end(LiveEndReason.CONNECTION_LOST)
                else -> if (started) conversation?.event(event)
            }
        } catch (_: Exception) {
            end(LiveEndReason.INVALID_EVENT)
        }
    }

    private suspend fun observeAgentState() {
        var sawRunning = false
        AgentOrchestrator.state.collect { st ->
            if (st.isRunning) {
                sawRunning = true
            } else if (sawRunning && st.runState == AgentRunState.IDLE) {
                sawRunning = false
                val badge = st.statusBadge.trim()
                val failed = badge.startsWith("❌") || badge.startsWith("⛔") ||
                    badge.contains("failed", true) || badge.contains("could not", true) ||
                    badge.contains("stopped", true) || badge.contains("missing permission", true) ||
                    badge.contains("تعذر") || badge.contains("تم الإيقاف") ||
                    badge.contains("صلاحية ناقصة")
                val message = st.answerText.trim().ifBlank { badge }.ifBlank { if (failed) "Execution failed" else "Done" }
                conversation?.onDelegationFinished(message, !failed)
            }
        }
    }

    private fun end(reason: LiveEndReason) {
        if (running !== this) return
        running = null
        val chat = conversation
        if (chat != null && !chat.isClosed) {
            try {
                chat.end(reason)
            } catch (_: Throwable) {
            }
        }
        conversation = null
        grant = null
        main.removeCallbacksAndMessages(null)
        peer?.close()
        peer = null
        handshake?.cancel()
        handshake = null
        started = false
        sessionId = null
        stateJob?.cancel()
        stateJob = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        try {
            onStateChanged?.invoke()
        } catch (_: Throwable) {
        }
        val message = liveEndReasonMessage(reason)
        if (message.isNotBlank()) {
            try {
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onDestroy() {
        end(LiveEndReason.USER_STOPPED)
        stateScope.cancel()
        super.onDestroy()
    }

    private fun readBounded(response: Response, maxBytes: Int): String? {
        val body = response.body ?: return null
        body.byteStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            return out.toString("UTF-8")
        }
    }

    private inner class Host : LiveConversationHost {
        override fun sendEvent(event: String): Boolean = peer?.send(event) == true

        override fun beginAgent(goal: String): Boolean {
            if (SkydiveAccessibilityService.instance == null) return false
            // فحص SafetyGuard + PromptInjectionSanitizer تمّ داخل LiveConversation (LiveGuard) قبل الاستدعاء.
            AgentOrchestrator.executeCommand(applicationContext, goal)
            return true
        }

        override fun interruptAgent() {
            AgentOrchestrator.stopImmediately()
        }

        override fun isScreenReady(): Boolean {
            if (SkydiveAccessibilityService.instance == null) return false
            return WindowPolicy.isDeviceInteractiveAndUnlocked(this@LiveCallService)
        }

        override fun screenPackage(): String? =
            SkydiveAccessibilityService.instance?.currentPackageName?.takeIf { it.isNotBlank() }

        override fun onStateChanged(state: LiveConversationState, caption: String) {
            if (!caption.isBlank()) updateNotificationText(caption)
        }

        override fun onEnd(reason: LiveEndReason) {
            main.post { if (running === this@LiveCallService) end(reason) }
        }
    }
}
