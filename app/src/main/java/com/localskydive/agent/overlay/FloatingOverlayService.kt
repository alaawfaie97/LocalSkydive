package com.localskydive.agent.overlay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.localskydive.agent.MainActivity
import com.localskydive.agent.R
import com.localskydive.agent.auth.OAuthCredentialHolder
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.engine.AgentRunState
import com.localskydive.agent.engine.SpeculativeVoicePlanner
import com.localskydive.agent.live.LiveCallService
import com.localskydive.agent.live.RealtimeCloseReason
import com.localskydive.agent.live.RealtimeLiveController
import com.localskydive.agent.live.realtimeCloseReasonMessage
import com.localskydive.agent.tile.SkydiveTileService
import com.localskydive.agent.virtualdisplay.VirtualDisplayController
import com.localskydive.agent.voice.ContinuousVoiceCoordinator
import com.localskydive.agent.voice.ContinuousVoiceStage
import com.localskydive.agent.voice.ContinuousVoiceStop
import com.localskydive.agent.voice.GeminiAudioTranscriber
import com.localskydive.agent.voice.VadState
import com.localskydive.agent.voice.VoiceCommandManager
import com.localskydive.agent.widget.SkydiveWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.abs

class FloatingOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private lateinit var prefs: AgentPreferences
    private var overlayView: View? = null
    private var voiceManager: VoiceCommandManager? = null
    private var geminiAudio: GeminiAudioTranscriber? = null
    private var overlayMeterJob: Job? = null
    private var startedWithMicFgs: Boolean = false
    private var lastAgentRunning: Boolean = false
    private var lastRunState: AgentRunState = AgentRunState.IDLE
    private var lastNotifUpdateMs: Long = 0L
    private var lastNotifText: String = ""
    // Freedive Phase 4 — Continuous listening & speculative planning
    private var continuousVoice: ContinuousVoiceCoordinator? = null
    private var continuousSilenceHandled: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = AgentPreferences(this)
        // Freedive Phase 6 — Enables LocalVlmClient to refresh expired ChatGPT OAuth tokens.
        OAuthCredentialHolder.init(applicationContext)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        // Start foreground promptly so Android 12+ never throws ForegroundServiceDidNotStartInTimeException.
        startForegroundNotification()
        if (!isOverlayPermissionGranted(this)) {
            stopSelf()
            return
        }
        isRunning = true
        activeInstanceRef = WeakReference(this)
        if (!showOverlay()) {
            stopSelf()
            return
        }
        SkydiveWidgetProvider.refreshAll(this, active = true)
        SkydiveTileService.requestSync(this)
        observeAgentState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isOverlayPermissionGranted(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_PAUSE) {
            val curState = AgentOrchestrator.state.value
            if (curState.isRunning || curState.runState == AgentRunState.PAUSED) {
                val pausedNow = AgentOrchestrator.togglePause()
                if (pausedNow) RealtimeLiveController.onPaused()
                updateNotification(
                    isRunningNow = AgentOrchestrator.state.value.isRunning,
                    statusText = if (pausedNow) "⏸️ Paused — tap Resume to continue" else "▶️ Resuming…",
                    force = true,
                    paused = pausedNow
                )
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP_AGENT) {
            overlayMeterJob?.cancel()
            continuousVoice?.stop(ContinuousVoiceStop.STOP_BUTTON)
            SpeculativeVoicePlanner.cancel()
            RealtimeLiveController.stop(RealtimeCloseReason.STOP)
            LiveCallService.stop()
            voiceManager?.stopListening()
            geminiAudio?.cancelRecording()
            AgentOrchestrator.stopImmediately()
            SkydiveOverlays.clearAll()
            temporarilyHidden = false
            applyOverlayVisibility()
            updateNotification(isRunningNow = false, statusText = "Agent stopped — Ready")
            SkydiveWidgetProvider.refreshAll(this, active = true, hideWhileAgentRunning = false)
            SkydiveTileService.requestSync(this)
        }
        return START_STICKY
    }

    private fun buildNotification(isRunningNow: Boolean, statusText: String, paused: Boolean = false): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openAppPending = PendingIntent.getActivity(
            this,
            1003,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, FloatingOverlayService::class.java).apply {
            action = ACTION_STOP_AGENT
        }
        val stopPending = PendingIntent.getService(
            this,
            1002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = Intent(this, FloatingOverlayService::class.java).apply {
            action = ACTION_TOGGLE_PAUSE
        }
        val pausePending = PendingIntent.getService(
            this,
            1004,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = when {
            paused -> "LocalSkydive — Paused"
            isRunningNow -> "LocalSkydive is running…"
            else -> "LocalSkydive Ready"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openAppPending)
        if (isRunningNow || paused) {
            builder.addAction(
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) "▶️ Resume" else "⏸ Pause",
                pausePending
            )
        }
        return builder
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "🛑 Stop Agent", stopPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LocalSkydive Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
        val defaultText = "The floating bar auto-hides while running and reappears when finished."
        val notification = buildNotification(isRunningNow = false, statusText = defaultText)
        lastNotifText = defaultText
        lastNotifUpdateMs = SystemClock.uptimeMillis()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val fgsType = if (hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            try {
                startForeground(NOTIF_ID, notification, fgsType)
                startedWithMicFgs = hasMic
            } catch (_: SecurityException) {
                try {
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } catch (_: Throwable) {
                }
                startedWithMicFgs = false
            } catch (_: IllegalStateException) {
                startedWithMicFgs = false
            }
        } else {
            try {
                startForeground(NOTIF_ID, notification)
                startedWithMicFgs = true
            } catch (_: Throwable) {
                startedWithMicFgs = false
            }
        }
    }

    private fun updateNotification(isRunningNow: Boolean, statusText: String, force: Boolean = false, paused: Boolean = false) {
        val clean = statusText.trim().ifBlank {
            if (paused) "⏸️ Paused — tap Resume to continue" else if (isRunningNow) "Running…" else "Ready to listen"
        }
        val now = SystemClock.uptimeMillis()
        if (!force && (clean == lastNotifText || now - lastNotifUpdateMs < NOTIF_THROTTLE_MS)) return
        lastNotifText = clean
        lastNotifUpdateMs = now
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildNotification(isRunningNow, clean, paused))
        } catch (_: Throwable) {
        }
    }

    private fun readTopInset(): Int {
        return try {
            windowManager.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
            ).top
        } catch (_: Throwable) {
            0
        }
    }

    private fun readScreenBounds(): Pair<Int, Int> {
        return try {
            val bounds = windowManager.currentWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } catch (_: Throwable) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun showOverlay(): Boolean {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_floating_bar, null)
        overlayView = view

        val topInset = readTopInset()
        val density = resources.displayMetrics.density
        val initialTopY = topInset + (16f * density).toInt()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = initialTopY
        }

        val txtBadge = view.findViewById<TextView>(R.id.txtOverlayBadge)
        val txtCommand = view.findViewById<TextView>(R.id.txtOverlayCommand)
        val txtAnswer = view.findViewById<TextView>(R.id.txtOverlayAnswer)
        val btnMic = view.findViewById<TextView>(R.id.btnOverlayMic)
        val btnStop = view.findViewById<TextView>(R.id.btnOverlayStop)
        val btnPause = view.findViewById<TextView>(R.id.btnOverlayPause)
        val btnManual = view.findViewById<TextView>(R.id.btnOverlayManual)
        val btnClose = view.findViewById<TextView>(R.id.btnOverlayClose)
        applyManualModeButton(btnManual)

        // Freedive Phase 7 — Realtime WebSocket live feedback listener.
        val liveUiListener = object : RealtimeLiveController.UiListener {
            override fun onLiveState(text: String) {
                txtBadge.text = text
            }

            override fun onLiveDelta(delta: String, accumulated: String) {
                txtAnswer.text = "🔴 $accumulated"
                txtAnswer.visibility = View.VISIBLE
            }

            override fun onLiveAnswer(text: String, ok: Boolean) {
                txtAnswer.text = "🔴 $text"
                txtAnswer.visibility = View.VISIBLE
                AgentOrchestrator.logEvent("🔴 [Live] ${text.take(300)}")
            }

            override fun onLiveClosed(reason: RealtimeCloseReason) {
                txtBadge.text = realtimeCloseReasonMessage(reason)
            }
        }
        fun beginLiveIfEnabled() {
            if (prefs.liveRealtimeEnabled) {
                RealtimeLiveController.begin(this@FloatingOverlayService, liveUiListener)
            }
        }

        voiceManager = VoiceCommandManager(
            context = this,
            onListeningStateChanged = { listening ->
                val cont = continuousVoice
                if (listening) {
                    beginLiveIfEnabled()
                    txtBadge.text = if (cont?.isListening == true) {
                        "🎙️ Continuous listening…"
                    } else {
                        "🎙️ Listening..."
                    }
                    btnMic.text = "🔴"
                } else {
                    btnMic.text = "🎙️"
                }
                applyOverlayVisibility()
            },
            onPartialText = { partial ->
                txtCommand.text = partial
                continuousVoice?.onPartial(partial)
                SpeculativeVoicePlanner.onPartialTranscript(this, partial)
                RealtimeLiveController.onPartial(partial)
            },
            onFinalText = { finalCmd ->
                txtCommand.text = finalCmd
                val cont = continuousVoice
                if (cont == null || !cont.handleFinalTranscript(finalCmd)) {
                    SpeculativeVoicePlanner.onFinalTranscript(finalCmd)
                    RealtimeLiveController.onFinal(finalCmd)
                    val vdRunning = prefs.useVirtualDisplay && VirtualDisplayController.isActive()
                    if (!vdRunning) {
                        overlayView?.visibility = View.GONE
                    }
                    AgentOrchestrator.executeCommand(this, finalCmd)
                    val contAfter = continuousVoice
                    if (contAfter != null && contAfter.stage == ContinuousVoiceStage.RUNNING &&
                        !AgentOrchestrator.state.value.isRunning
                    ) {
                        contAfter.stop(ContinuousVoiceStop.ERROR)
                    }
                }
            },
            onError = { err ->
                val silenceHandled = continuousSilenceHandled
                continuousSilenceHandled = false
                val cont = continuousVoice
                if (silenceHandled) {
                    btnMic.text = "🎙️"
                } else if (cont != null && cont.stage == ContinuousVoiceStage.LISTENING) {
                    cont.stop(ContinuousVoiceStop.ERROR)
                } else {
                    txtBadge.text = "Notice"
                    txtAnswer.text = err
                    txtAnswer.visibility = View.VISIBLE
                    applyOverlayVisibility()
                }
            },
            onRecognizerSilence = {
                val cont = continuousVoice
                if (cont != null && cont.onRecognizerSilence()) {
                    continuousSilenceHandled = true
                    true
                } else {
                    false
                }
            }
        )

        continuousVoice = ContinuousVoiceCoordinator(
            context = this,
            scope = serviceScope,
            mainHandler = mainHandler,
            prefs = prefs,
            startListening = {
                beginLiveIfEnabled()
                voiceManager?.startListening(
                    prefs.speechLanguage,
                    preferOffline = prefs.voiceMode == AgentPreferences.VOICE_ANDROID_OFFLINE
                )
            },
            stopListening = { voiceManager?.stopListening() },
            onUpdate = { _, stop, message ->
                if (stop != ContinuousVoiceStop.NONE) {
                    btnMic.text = "🎙️"
                    txtAnswer.text = message
                    txtAnswer.visibility = View.VISIBLE
                    AgentOrchestrator.logEvent("🔇 $message")
                } else {
                    txtBadge.text = message
                }
                applyOverlayVisibility()
            }
        )
        continuousVoice?.attach()

        geminiAudio = GeminiAudioTranscriber(this)

        fun finishOverlayGeminiRecording(ga: GeminiAudioTranscriber, geminiKey: String) {
            overlayMeterJob?.cancel()
            if (!ga.isRecording) return
            btnMic.text = "⏳"
            txtBadge.text = "✨ Transcribing with Gemini..."
            serviceScope.launch {
                val res = ga.stopAndTranscribe(geminiKey)
                btnMic.text = "🎙️"
                res.onSuccess { (text, ms) ->
                    txtBadge.text = "✨ Gemini Transcribe · ${ms}ms"
                    txtCommand.text = text
                    RealtimeLiveController.onFinal(text)
                    // Hide floating bar immediately so it doesn't clutter the screen or block screenshots.
                    val vdRunning = prefs.useVirtualDisplay && VirtualDisplayController.isActive()
                    if (!vdRunning) {
                        overlayView?.visibility = View.GONE
                    }
                    AgentOrchestrator.executeCommand(this@FloatingOverlayService, text)
                }.onFailure { err ->
                    overlayView?.visibility = View.VISIBLE
                    val msg = err.message ?: "Voice error"
                    val isNetworkOutage = msg.contains("resolve", true) ||
                        msg.contains("connect", true) ||
                        msg.contains("timeout", true) ||
                        msg.contains("Socket", true) ||
                        msg.contains("HTTP 5", true)
                    if (isNetworkOutage && voiceManager != null) {
                        txtBadge.text = "🔁 Switching to device voice..."
                        txtAnswer.text = "$msg\nSwitching to local speech engine..."
                        txtAnswer.visibility = View.VISIBLE
                        voiceManager?.startListening(prefs.speechLanguage, preferOffline = true)
                    } else {
                        txtBadge.text = "Voice Notice"
                        txtAnswer.text = msg
                        txtAnswer.visibility = View.VISIBLE
                    }
                }
            }
        }

        btnMic.setOnClickListener {
            if (!startedWithMicFgs) {
                startForegroundNotification()
            }

            val geminiKey = prefs.resolvedGeminiKey()
            val mode = prefs.voiceMode
            if (mode == AgentPreferences.VOICE_GEMINI && geminiKey.isNotBlank()) {
                val ga = geminiAudio ?: return@setOnClickListener
                if (ga.isRecording) {
                    finishOverlayGeminiRecording(ga, geminiKey)
                } else {
                    if (ga.startRecording()) {
                        beginLiveIfEnabled()
                        btnMic.text = "🔴"
                        applyOverlayVisibility()
                        overlayMeterJob?.cancel()
                        overlayMeterJob = serviceScope.launch {
                            while (ga.isRecording) {
                                val vad = ga.pollVad()
                                val sec = String.format(Locale.US, "%.1f", vad.elapsedSec)
                                when (vad.state) {
                                    VadState.LISTENING -> {
                                        txtBadge.text = "🎙️ Speak... auto-stops on silence (🔊 ${vad.amplitudePct}%)"
                                    }
                                    VadState.SPEAKING -> {
                                        txtBadge.text = "🗣️ Hearing you ($sec" + "s · 🔊 ${vad.amplitudePct}%)"
                                    }
                                    VadState.SILENCE_COUNTDOWN -> {
                                        txtBadge.text = "⏳ Sending automatically..."
                                    }
                                    VadState.AUTO_STOP_SPEECH_DONE -> {
                                        finishOverlayGeminiRecording(ga, geminiKey)
                                        break
                                    }
                                    VadState.AUTO_CANCEL_NO_SPEECH -> {
                                        ga.cancelRecording()
                                        btnMic.text = "🎙️"
                                        txtBadge.text = "No speech detected — tap and speak"
                                        applyOverlayVisibility()
                                        break
                                    }
                                }
                                delay(120L)
                            }
                        }
                    } else {
                        txtBadge.text = "Notice"
                        txtAnswer.text = "Could not open microphone for recording."
                        txtAnswer.visibility = View.VISIBLE
                    }
                }
            } else {
                val vm = voiceManager ?: return@setOnClickListener
                val cont = continuousVoice
                if (cont != null && cont.isLive) {
                    cont.stop(ContinuousVoiceStop.STOP_BUTTON)
                } else if (vm.isActive()) {
                    vm.stopListening()
                } else {
                    val preferOffline = (mode == AgentPreferences.VOICE_ANDROID_OFFLINE)
                    SpeculativeVoicePlanner.reset()
                    if (cont != null && prefs.keepListeningAfterTask && cont.begin()) {
                        // cont.begin() started listening and monitoring.
                    } else {
                        vm.startListening(prefs.speechLanguage, preferOffline = preferOffline)
                    }
                }
            }
        }

        btnStop.setOnClickListener {
            overlayMeterJob?.cancel()
            continuousVoice?.stop(ContinuousVoiceStop.STOP_BUTTON)
            SpeculativeVoicePlanner.cancel()
            RealtimeLiveController.stop(RealtimeCloseReason.STOP)
            LiveCallService.stop()
            voiceManager?.stopListening()
            geminiAudio?.cancelRecording()
            btnMic.text = "🎙️"
            AgentOrchestrator.stopImmediately()
            SkydiveOverlays.clearAll()
        }

        btnClose.setOnClickListener {
            RealtimeLiveController.stop(RealtimeCloseReason.OVERLAY_CLOSED)
            stopSelf()
        }

        btnPause.setOnClickListener {
            val pausedNow = AgentOrchestrator.togglePause()
            if (pausedNow) RealtimeLiveController.onPaused()
            btnPause.text = if (pausedNow) "▶️" else "⏸"
            btnPause.contentDescription = getString(
                if (pausedNow) R.string.overlay_resume_btn else R.string.overlay_pause_btn
            )
            txtBadge.text = if (pausedNow) "⏸️ Paused — tap Resume to continue" else "▶️ Resuming..."
        }

        btnManual.setOnClickListener {
            prefs.manualModeWithoutModel = !prefs.manualModeWithoutModel
            applyManualModeButton(btnManual)
            Toast.makeText(
                this,
                if (prefs.manualModeWithoutModel) {
                    "✋ Manual mode ON — e.g., Tap \"Search\" then Type \"hello\" into \"Search\""
                } else {
                    "✋ Manual mode OFF"
                },
                Toast.LENGTH_SHORT
            ).show()
        }

        // Smooth dragging clamped inside screen bounds with touch-slop filtering.
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragging = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (!dragging) return@setOnTouchListener false
                    val (screenW, screenH) = readScreenBounds()
                    val halfW = (screenW - view.width).coerceAtLeast(0) / 2
                    val minY = readTopInset()
                    val maxY = (screenH - view.height - (16f * density).toInt()).coerceAtLeast(minY)
                    params.x = (initialX + dx.toInt()).coerceIn(-halfW, halfW)
                    params.y = (initialY + dy.toInt()).coerceIn(minY, maxY)
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Throwable) {
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val consumed = dragging
                    dragging = false
                    consumed
                }
                else -> false
            }
        }

        return try {
            windowManager.addView(view, params)
            true
        } catch (_: Throwable) {
            overlayView = null
            false
        }
    }

    private fun applyOverlayVisibility() {
        val view = overlayView ?: return
        val isRecordingNow = (geminiAudio?.isRecording == true) || (voiceManager?.isActive() == true)
        val vdRunning = prefs.useVirtualDisplay && VirtualDisplayController.isActive()
        val shouldHide = temporarilyHidden || (lastAgentRunning && !isRecordingNow && !vdRunning)
        val targetVis = if (shouldHide) View.GONE else View.VISIBLE
        if (view.visibility != targetVis) {
            view.visibility = targetVis
        }
    }

    private fun applyManualModeButton(v: TextView) {
        val on = prefs.manualModeWithoutModel
        val color = ContextCompat.getColor(this, if (on) R.color.accent_amber else R.color.text_secondary)
        v.setTextColor(color)
        v.contentDescription = getString(
            if (on) R.string.overlay_manual_mode_on else R.string.overlay_manual_mode_btn
        )
    }

    private fun observeAgentState() {
        serviceScope.launch {
            AgentOrchestrator.state.collect { state ->
                val view = overlayView ?: return@collect
                val txtBadge = view.findViewById<TextView>(R.id.txtOverlayBadge)
                val txtCommand = view.findViewById<TextView>(R.id.txtOverlayCommand)
                val txtAnswer = view.findViewById<TextView>(R.id.txtOverlayAnswer)
                val btnStop = view.findViewById<TextView>(R.id.btnOverlayStop)
                val btnPause = view.findViewById<TextView>(R.id.btnOverlayPause)

                val runChanged = state.isRunning != lastAgentRunning
                lastAgentRunning = state.isRunning
                val runStateChanged = state.runState != lastRunState
                lastRunState = state.runState
                val paused = state.runState == AgentRunState.PAUSED
                if (paused) RealtimeLiveController.onPaused()

                if (runChanged && !state.isRunning && state.runState == AgentRunState.IDLE) {
                    continuousVoice?.onAgentFinished(state.statusBadge, state.answerText)
                }

                // Auto-hide during main-screen agent runs so screenshots stay completely unpolluted.
                applyOverlayVisibility()

                txtBadge.text = state.statusBadge
                if (state.lastCommand.isNotBlank()) {
                    txtCommand.text = state.lastCommand
                }
                if (state.answerText.isNotBlank()) {
                    txtAnswer.text = state.answerText
                    txtAnswer.visibility = View.VISIBLE
                } else {
                    txtAnswer.visibility = View.GONE
                }
                val showRunControls = state.isRunning || paused
                btnStop.visibility = if (showRunControls) View.VISIBLE else View.GONE
                btnPause.visibility = if (showRunControls) View.VISIBLE else View.GONE
                btnPause.text = if (paused) "▶️" else "⏸"
                btnPause.contentDescription = getString(
                    if (paused) R.string.overlay_resume_btn else R.string.overlay_pause_btn
                )
                if (paused) {
                    txtBadge.text = "⏸️ Paused — tap Resume to continue"
                }

                // Surface live status in the ongoing shade notification while bar is hidden,
                // without re-posting on routine per-step ("خطوة N") / latency ticks that trigger
                // continuous com.android.systemui accessibility events during LLM thinking.
                val notifText = when {
                    paused -> "⏸️ Paused — tap Resume to continue"
                    state.isRunning -> stableRunningNotifText(state.statusBadge)
                    state.answerText.isNotBlank() -> state.answerText.take(100)
                    else -> "Floating bar ready — tap mic and speak."
                }
                updateNotification(state.isRunning, notifText, force = runChanged || runStateChanged, paused = paused)

                if (runChanged) {
                    SkydiveWidgetProvider.refreshAll(
                        this@FloatingOverlayService,
                        active = true,
                        hideWhileAgentRunning = state.isRunning
                    )
                    SkydiveTileService.requestSync(this@FloatingOverlayService)
                }
            }
        }
    }

    private fun stableRunningNotifText(statusBadge: String): String {
        val clean = statusBadge.trim()
        if (clean.isEmpty()) return "Running task…"
        val isMilestone = clean.contains("waiting", true) ||
            clean.contains("touch", true) ||
            clean.contains("select", true) ||
            clean.contains("block", true) ||
            clean.contains("lock", true) ||
            clean.contains("collect", true) ||
            clean.contains("save", true)
        return if (isMilestone) clean else "Running task…"
    }

    override fun onDestroy() {
        isRunning = false
        if (activeInstanceRef?.get() === this) {
            activeInstanceRef = null
        }
        temporarilyHidden = false
        overlayMeterJob?.cancel()
        continuousVoice?.detach()
        SpeculativeVoicePlanner.cancel()
        RealtimeLiveController.stop(RealtimeCloseReason.OVERLAY_CLOSED)
        voiceManager?.stopListening()
        geminiAudio?.cancelRecording()
        serviceScope.cancel()
        overlayView?.let {
            try {
                if (it.parent != null) windowManager.removeViewImmediate(it)
            } catch (_: Throwable) {
            }
        }
        overlayView = null
        SkydiveWidgetProvider.refreshAll(
            this,
            active = AgentOrchestrator.state.value.isRunning,
            hideWhileAgentRunning = AgentOrchestrator.state.value.isRunning
        )
        SkydiveTileService.requestSync(this)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP_AGENT = "com.localskydive.agent.ACTION_STOP_AGENT"
        const val ACTION_TOGGLE_PAUSE = "com.localskydive.agent.ACTION_TOGGLE_PAUSE"
        private const val CHANNEL_ID = "local_skydive_overlay"
        private const val NOTIF_ID = 1001
        private const val NOTIF_THROTTLE_MS = 1500L

        private val mainHandler = Handler(Looper.getMainLooper())
        private var activeInstanceRef: WeakReference<FloatingOverlayService>? = null

        @Volatile
        private var temporarilyHidden: Boolean = false

        @Volatile
        var isRunning: Boolean = false
            private set

        fun isOverlayPermissionGranted(context: Context): Boolean {
            return try {
                Settings.canDrawOverlays(context)
            } catch (_: Throwable) {
                false
            }
        }

        /** Temporarily hides or restores the floating bar so screenshots never capture it. */
        fun setTemporarilyHidden(hidden: Boolean) {
            temporarilyHidden = hidden
            val apply = { activeInstanceRef?.get()?.applyOverlayVisibility() }
            if (Looper.myLooper() === Looper.getMainLooper()) {
                apply()
            } else {
                mainHandler.post { apply() }
            }
        }
    }
}
