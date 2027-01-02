package com.localskydive.agent

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.accessibility.OnDeviceOcrRegistry
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.ocr.OcrStudioActivity
import com.localskydive.agent.ocr.PpOcrV5OnnxBackend
import com.localskydive.agent.sandbox.SandboxStudioActivity
import com.localskydive.agent.ui.McpHubActivity
import com.localskydive.agent.ui.PersonalVaultActivity
import com.localskydive.agent.ui.SkillLibraryActivity
import com.localskydive.agent.ui.WidgetDesignerActivity
import com.localskydive.agent.auth.AuthOutcome
import com.localskydive.agent.auth.ChatGptOAuthClient
import com.localskydive.agent.auth.ChatGptResponses
import com.localskydive.agent.auth.OAuthCredentialHolder
import com.localskydive.agent.auth.OAuthLoopbackService
import com.localskydive.agent.auth.OpenRouterOAuth
import com.localskydive.agent.auth.OpenRouterOAuthClient
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.databinding.ActivityMainBinding
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.engine.GeminiNanoClient
import com.localskydive.agent.engine.LocalBackendMode
import com.localskydive.agent.engine.LocalServerManager
import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.NanoAvailability
import com.localskydive.agent.engine.NanoPolicy
import com.localskydive.agent.engine.RunVideoRecorder
import com.localskydive.agent.engine.StepReviewMode
import com.localskydive.agent.engine.StepReviewPolicy
import com.localskydive.agent.engine.ThinkingPolicy
import com.localskydive.agent.ink.InkStyle
import com.localskydive.agent.ui.MainActivityTraceHelper
import com.localskydive.agent.live.LiveCallService
import com.localskydive.agent.live.RealtimeCloseReason
import com.localskydive.agent.live.RealtimeLiveController
import com.localskydive.agent.live.isValidLiveToken
import com.localskydive.agent.localtools.ShareIntentCommand
import com.localskydive.agent.mcp.ExternalMcpClient
import com.localskydive.agent.mcp.ExternalMcpServer
import com.localskydive.agent.mcp.LocalMcpServer
import com.localskydive.agent.mcp.McpServerService
import com.localskydive.agent.memory.LongTermMemoryStore
import com.localskydive.agent.memory.MemoryCategory
import com.localskydive.agent.memory.SkillMarkdownCodec
import com.localskydive.agent.memory.SkillMemoryStore
import com.localskydive.agent.models.ModelCatalog
import com.localskydive.agent.models.ModelDownloadManager
import com.localskydive.agent.models.ModelPreset
import com.localskydive.agent.overlay.FloatingOverlayService
import com.localskydive.agent.overlay.SkydiveOverlays
import com.localskydive.agent.tile.SkydiveTileService
import com.localskydive.agent.tools.AndroidToolBox
import com.localskydive.agent.tools.ShizukuBridge
import com.localskydive.agent.tools.SkydiveNotificationListener
import com.localskydive.agent.ui.ControlsWait
import com.localskydive.agent.virtualdisplay.VirtualDisplayController
import com.localskydive.agent.voice.EdgeTtsCatalog
import com.localskydive.agent.voice.GeminiAudioTranscriber
import com.localskydive.agent.voice.GeminiTtsCatalog
import com.localskydive.agent.voice.TtsResult
import com.localskydive.agent.voice.TtsSpeaker
import com.localskydive.agent.voice.VadState
import com.localskydive.agent.voice.VoiceCommandManager
import com.localskydive.agent.widget.SkydiveWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AgentPreferences
    private val vlmClient = LocalVlmClient()
    private var voiceManager: VoiceCommandManager? = null
    private var geminiAudio: GeminiAudioTranscriber? = null
    private var voiceMeterJob: Job? = null
    private var oauthJob: Job? = null
    private var nanoAvailability: NanoAvailability = NanoAvailability.UNKNOWN
    private val liveMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchLiveProjectionConsent()
        else Toast.makeText(this, "Microphone permission is required for live calls.", Toast.LENGTH_LONG).show()
    }
    private val liveProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            if (!LiveCallService.start(this, data)) {
                Toast.makeText(this, "Could not start live session — check OpenAI key and permissions.", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Screen sharing permission cancelled.", Toast.LENGTH_SHORT).show()
        }
        refreshLiveUi()
    }
    private var selectedPreset: ModelPreset = ModelCatalog.SICO_GUI_4B_Q4_0
    private val accessibilityComponent by lazy { ComponentName(this, SkydiveAccessibilityService::class.java) }
    private val controlsWait = ControlsWait()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var awaitingAccessibilityReturn = false
    private var accessibilityTimedOut = false
    private val controlsPollRunnable = object : Runnable {
        override fun run() {
            updateAccessibilityStatusUi(fromPoll = true)
        }
    }

    private val systemVoiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        binding.btnVoiceTest.text = "🎙️ Speak"
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (spoken.isNotBlank()) {
                AgentOrchestrator.logEvent("✅ [System Voice Popup] Text: \"$spoken\"")
                binding.edtTestCommand.setText(spoken)
                AgentOrchestrator.executeCommand(this, spoken)
            } else {
                AgentOrchestrator.logEvent("⚠️ [System Voice Popup] No speech captured.")
            }
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshPermissionStatuses() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshPermissionStatuses() }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            refreshPermissionStatuses()
            val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                "Shizuku linked successfully ✅"
            } else {
                "Shizuku permission denied"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val runVideoProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            RunVideoRecorder.arm(this, result.resultCode, data)
            Toast.makeText(this, "Run screen recording armed for next run", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Screen recording permission declined", Toast.LENGTH_SHORT).show()
        }
        MainActivityTraceHelper.refreshRunTraceUi(this, binding) { ::binding.isInitialized }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionStatuses()
        if (!granted) {
            Toast.makeText(this, "Microphone permission is required for voice commands", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val importSkillMdLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val mdText = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val parsed = SkillMarkdownCodec.parseSkillMarkdown(mdText)
            if (parsed == null) {
                Toast.makeText(this, "Could not parse SKILL.md — check the file format", Toast.LENGTH_LONG).show()
            } else {
                SkillMemoryStore.upsertImportedSkill(this, parsed)
                refreshSkillsCount()
                Toast.makeText(this, "✅ Imported skill: ${parsed.originalPhrase}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Error importing SKILL.md: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AgentPreferences(this)
        OnDeviceOcrRegistry.registerBackend(PpOcrV5OnnxBackend(applicationContext))
        OAuthCredentialHolder.init(applicationContext)
        TtsSpeaker.init(this)
        LiveCallService.onStateChanged = { runOnUiThread { refreshLiveUi() } }
        geminiAudio = GeminiAudioTranscriber(this)
        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {
        }
        controlsWait.deadline = savedInstanceState?.getLong(STATE_CONTROLS_DEADLINE) ?: 0L
        awaitingAccessibilityReturn = savedInstanceState?.getBoolean(STATE_AWAITING_A11Y) == true
        accessibilityTimedOut = savedInstanceState?.getBoolean(STATE_A11Y_TIMED_OUT) == true

        setupDeviceRecommendation()
        loadPreferencesIntoUi()
        installThinkingBrainStudiosCard()
        setupListeners()
        setupVoiceTest()
        observeAgentLogs()
        observeModelDownloads()
        observeLocalServer()
        observeMcpAndVirtualDisplay()

        // Open directly on Clean Answers screen if Accessibility is already active, else Settings
        val initialTab = if (SkydiveAccessibilityService.isRunning()) 0 else 2
        switchMainTab(initialTab)
        consumeShareIntent(intent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeShareIntent(intent)
    }

    /**
     * Share to LocalSkydive (`ACTION_SEND` · `text/plain`): normalizes and truncates shared text
     * to 8000 chars and prefills the command input without auto-executing.
     */
    private fun consumeShareIntent(incoming: Intent?) {
        val request = incoming ?: return
        if (!ShareIntentCommand.isValidShareRequest(request.action, request.type)) return
        setIntent(Intent())
        val shared = ShareIntentCommand.build(
            text = readSharedExtra(request, Intent.EXTRA_TEXT),
            subject = readSharedExtra(request, Intent.EXTRA_SUBJECT)
        ) ?: return
        if (AgentOrchestrator.state.value.isRunning) {
            Toast.makeText(
                this,
                "Agent is currently running — share again once the task finishes",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        switchMainTab(0)
        binding.edtTestCommand.setText(shared.text)
        binding.edtTestCommand.setSelection(shared.text.length)
        binding.edtTestCommand.requestFocus()
        try {
            getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(binding.edtTestCommand, InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Throwable) {
        }
        if (shared.truncated) {
            Toast.makeText(
                this,
                "Text truncated — maximum ${ShareIntentCommand.MAX_COMMAND_LENGTH} characters",
                Toast.LENGTH_LONG
            ).show()
        }
        AgentOrchestrator.logEvent(
            "📥 [Share] Ready in command input (${shared.text.length} chars" +
                (if (shared.linkOnly) " · link only" else "") +
                (if (shared.truncated) " · truncated" else "") + ")"
        )
    }

    private fun readSharedExtra(request: Intent, key: String): String? = try {
        request.getCharSequenceExtra(key)?.toString()
    } catch (_: RuntimeException) {
        null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_CONTROLS_DEADLINE, controlsWait.deadline)
        outState.putBoolean(STATE_AWAITING_A11Y, awaitingAccessibilityReturn)
        outState.putBoolean(STATE_A11Y_TIMED_OUT, accessibilityTimedOut)
    }

    override fun onResume() {
        super.onResume()
        handleAccessibilityResume()
        refreshPermissionStatuses()
        refreshEncryptionStatusUi()
        refreshScreenReadingStatusUi()
        refreshAuthUi()
        refreshLiveUi()
        refreshStepReviewUi()
        refreshInkStyleUi()
        MainActivityTraceHelper.refreshRunTraceUi(this, binding) { ::binding.isInitialized }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(controlsPollRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(controlsPollRunnable)
        oauthJob?.cancel()
        OAuthLoopbackService.stop(this)
        LiveCallService.onStateChanged = null
        voiceMeterJob?.cancel()
        voiceManager?.stopListening()
        geminiAudio?.cancelRecording()
        try {
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun setupDeviceRecommendation() {
        val rec = ModelCatalog.recommendForDevice(this)
        binding.txtDeviceInfo.text =
            "Your device: ${rec.deviceSummary}\nRecommended model: ${rec.recommendedPreset.displayName}"

        val savedId = prefs.selectedPresetId
        selectedPreset = if (savedId != null) ModelCatalog.byId(savedId) else rec.recommendedPreset
        refreshPresetUi()
    }

    private fun selectPreset(preset: ModelPreset) {
        selectedPreset = preset
        prefs.selectedPresetId = preset.id
        prefs.vlmModelName = preset.modelAlias
        binding.edtVlmModel.setText(preset.modelAlias)
        refreshPresetUi()
        refreshThinkingLevelUi()
    }

    private fun refreshPresetUi() {
        binding.btnPresetQ4.alpha = if (selectedPreset.id == ModelCatalog.SICO_GUI_4B_Q4_0.id) 1.0f else 0.45f
        binding.btnPresetSico9b.alpha = if (selectedPreset.id == ModelCatalog.SICO_GUI_9B_Q4_0.id) 1.0f else 0.45f
        binding.btnPresetSico2b.alpha = if (selectedPreset.id == ModelCatalog.SICO_GUI_2B_Q4_K_M.id) 1.0f else 0.45f

        val installed = ModelDownloadManager.isPresetDownloaded(this, selectedPreset)
        binding.txtPresetReadyBadge.text = if (installed) "✅ Downloaded & Ready" else "⬇️ Not Downloaded"
        binding.txtPresetReadyBadge.setTextColor(
            ContextCompat.getColor(this, if (installed) R.color.accent_green_soft else R.color.accent_amber)
        )
        binding.txtPresetReadyBadge.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (installed) R.color.badge_green_bg else R.color.badge_amber_bg)
        )
        binding.txtSelectedPresetInfo.text = buildString {
            appendLine("${selectedPreset.displayName} (${selectedPreset.approxSizeLabel})")
            appendLine(selectedPreset.subtitle)
            append("Files: ${selectedPreset.modelFileName} + ${selectedPreset.mmprojFileName}")
        }
        binding.btnDownloadModels.text =
            if (installed) "✅ Downloaded (tap to verify/re-download)" else "⬇️ Download Model + Vision (${selectedPreset.approxSizeLabel})"
    }

    private fun observeModelDownloads() {
        lifecycleScope.launch {
            ModelDownloadManager.state.collect { dl ->
                binding.progressModelDownload.visibility = if (dl.isDownloading) View.VISIBLE else View.GONE
                binding.progressModelDownload.progress = dl.progressPercent
                binding.btnCancelDownload.visibility = if (dl.isDownloading) View.VISIBLE else View.GONE
                binding.btnDownloadModels.isEnabled = !dl.isDownloading

                val statusMsg = when {
                    dl.errorText.isNotBlank() -> "❌ ${dl.errorText}"
                    dl.stageText.isNotBlank() && dl.detailText.isNotBlank() -> "${dl.stageText}\n${dl.detailText}"
                    dl.stageText.isNotBlank() -> dl.stageText
                    else -> "Ready for direct resumable download from HuggingFace."
                }
                binding.txtDownloadStatus.text = statusMsg
                val colorRes = when {
                    dl.errorText.isNotBlank() -> R.color.accent_red_soft
                    dl.progressPercent == 100 -> R.color.accent_green_soft
                    else -> R.color.text_secondary
                }
                binding.txtDownloadStatus.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))

                if (!dl.isDownloading) {
                    refreshPresetUi()
                }
            }
        }
    }

    private fun loadPreferencesIntoUi() {
        applyModeUi(prefs.useExternalApi)
        binding.chkSafetyGuard.isChecked = prefs.safetyGuardEnabled
        binding.chkTurboDecision.isChecked = prefs.useTurboDecision
        binding.edtGeminiAudioKey.setText(prefs.geminiApiKey)
        highlightVoiceModeButtons()
        updateGeminiAuxKeyVisibility()
        binding.chkTtsSpeak.isChecked = prefs.ttsEnabled
        refreshVoiceOutUi()
        binding.chkAutoLearn.isChecked = prefs.autoLearnEnabled
        binding.chkShizukuTools.isChecked = prefs.shizukuToolsEnabled
        binding.chkVirtualDisplay.isChecked = prefs.useVirtualDisplay
        binding.chkAntiPromptInjection.isChecked = prefs.antiPromptInjectionEnabled
        binding.chkOtpHandoff.isChecked = prefs.otpHandoffEnabled
        binding.chkLongTermMemory.isChecked = prefs.longTermMemoryEnabled
        binding.chkMcpBindLan.isChecked = prefs.mcpBindLan
        binding.switchPauseOnUserTouch.isChecked = prefs.pauseOnUserTouchEnabled
        binding.switchActionVerification.isChecked = prefs.actionVerificationEnabled
        binding.switchLiveAnnotations.isChecked = prefs.liveAnnotationsEnabled
        binding.switchBlockSystemInstallers.isChecked = prefs.blockSystemInstallersEnabled
        binding.switchAdaptiveZoom.isChecked = prefs.adaptiveZoomEnabled
        binding.switchClipboardFallback.isChecked = prefs.clipboardFallbackEnabled
        binding.switchFloatingAnswerCard.isChecked = prefs.showFloatingAnswerCard
        binding.switchStepReviewStrict.isChecked = prefs.stepReviewStrict
        binding.switchManualNoModel.isChecked = prefs.manualModeWithoutModel
        binding.switchKeepListening.isChecked = prefs.keepListeningAfterTask
        binding.switchPlanWhileListening.isChecked = prefs.planWhileListening
        binding.switchLiveRealtime.isChecked = prefs.liveRealtimeEnabled
        binding.switchLiveSessions.isChecked = prefs.liveSessionsEnabled
        refreshAuthUi()
        refreshLiveUi()
        SkydiveOverlays.setAnnotationsEnabled(prefs.liveAnnotationsEnabled)
        refreshEncryptionStatusUi()
        refreshBackendButtonLabel()
        refreshSkillsCount()
        highlightLanguageButtons()
        refreshThinkingLevelUi()
        binding.chkDeepScreenRead.isChecked = prefs.screenDeepReadEnabled
        refreshScreenReadingStatusUi()
    }

    /** v2.1.0 — حالة «قراءة الشاشة المتقدمة» والأذونات/التفعيل المطلوبة لكل ميزة. */
    private fun refreshScreenReadingStatusUi() {
        val a11yOn = SkydiveAccessibilityService.isRunning()
        val deepOn = prefs.screenDeepReadEnabled
        val shizukuOn = ShizukuBridge.hasPermission()

        binding.txtScreenReadingStatus.text = if (deepOn) {
            "Status: Deep Reading enabled ✅ — active automatically when Accessibility is on."
        } else {
            "Status: Deep Reading paused ⏸ — using basic Accessibility tree only."
        }
        binding.txtScreenReadingStatus.setTextColor(
            ContextCompat.getColor(this, if (deepOn) R.color.accent_green_soft else R.color.accent_amber)
        )

        binding.txtScreenReadingA11y.text =
            "• Accessibility: ${if (a11yOn) "Enabled ✅" else "Disabled ❌ — enable it in Section 1 (required)"}"
        binding.txtScreenReadingA11y.setTextColor(
            ContextCompat.getColor(this, if (a11yOn) R.color.accent_green_soft else R.color.accent_amber)
        )

        binding.txtScreenReadingDeep.text =
            "• Deep Reading: ${if (deepOn) "Enabled ✅" else "Paused ⏸"} — full node metadata (hint/state/role/extras) · WebView retry · multi-script reading order · step summary · TurnVerifier · collect_list"
        binding.txtScreenReadingDeep.setTextColor(
            ContextCompat.getColor(this, if (deepOn) R.color.accent_green_soft else R.color.text_secondary)
        )

        val ocrReady = OnDeviceOcrRegistry.activeBackend(this) != null
        binding.txtScreenReadingPending.text = buildString {
            append("• On-device OCR: ${if (ocrReady) "Ready ✅ (PP-OCRv5 ONNX)" else "Optional — download in Document & OCR Studio"}")
            appendLine()
            append("• Secondary Shizuku channel: Optional ⏳ · Shizuku link: ${if (shizukuOn) "Ready ✅" else "Not linked"}")
        }
        binding.txtScreenReadingPending.setTextColor(
            ContextCompat.getColor(this, R.color.text_secondary)
        )
    }

    private fun refreshBackendButtonLabel() {
        val mode = LocalBackendMode.fromId(prefs.localBackendMode)
        binding.btnPickBackendMode.text = "⚡ Compute Backend: ${mode.labelAr}"
    }

    private fun highlightVoiceModeButtons() {
        val mode = prefs.voiceMode
        binding.btnVoiceGemini.alpha = if (mode == AgentPreferences.VOICE_GEMINI) 1.0f else 0.45f
        binding.btnVoiceAndroidOnline.alpha = if (mode == AgentPreferences.VOICE_ANDROID_ONLINE) 1.0f else 0.45f
        binding.btnVoiceOffline.alpha = if (mode == AgentPreferences.VOICE_ANDROID_OFFLINE) 1.0f else 0.45f

        val hasKey = binding.edtGeminiAudioKey.text?.toString()?.trim().orEmpty().isNotBlank() ||
            prefs.resolvedGeminiKey().isNotBlank()
        val label = when (mode) {
            AgentPreferences.VOICE_GEMINI ->
                if (hasKey) "✨ Gemini Transcribe (High quality — key configured)"
                else "✨ Gemini Transcribe — ⚠️ Enter Gemini API key below"
            AgentPreferences.VOICE_ANDROID_ONLINE -> "🌐 Device Online Voice (Android)"
            else -> "📴 Offline Local (No internet)"
        }
        binding.txtVoiceModeStatus.text = "Speech-to-text engine: $label"
    }

    private fun updateGeminiAuxKeyVisibility() {
        val show = prefs.voiceMode == AgentPreferences.VOICE_GEMINI ||
            binding.chkTurboDecision.isChecked ||
            prefs.voiceOutMode == AgentPreferences.VOICE_OUT_GEMINI ||
            prefs.voiceOutMode == AgentPreferences.VOICE_OUT_AUTO
        binding.edtGeminiAudioKey.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** Refresh spoken replies UI (source, Edge voice, Gemini model/voice/style, and status summary). */
    private fun refreshVoiceOutUi() {
        val mode = prefs.voiceOutMode
        binding.btnVoiceOutAndroid.alpha = if (mode == AgentPreferences.VOICE_OUT_ANDROID) 1.0f else 0.45f
        binding.btnVoiceOutEdge.alpha = if (mode == AgentPreferences.VOICE_OUT_EDGE) 1.0f else 0.45f
        binding.btnVoiceOutGemini.alpha = if (mode == AgentPreferences.VOICE_OUT_GEMINI) 1.0f else 0.45f
        binding.btnVoiceOutAuto.alpha = if (mode == AgentPreferences.VOICE_OUT_AUTO) 1.0f else 0.45f

        val edgeVoice = EdgeTtsCatalog.normalizeVoice(prefs.ttsEdgeVoice)
        val edgeVoiceLabel = EdgeTtsCatalog.labelFor(edgeVoice)
        binding.btnPickEdgeVoice.text = "🌐 $edgeVoiceLabel"

        val modelId = prefs.ttsGeminiModel
        val modelLabel = GeminiTtsCatalog.MODELS.firstOrNull { it.id == modelId }?.labelAr ?: modelId
        binding.btnPickTtsModel.text = "🧠 $modelLabel"
        val voiceName = prefs.ttsGeminiVoice
        val voiceLabel = GeminiTtsCatalog.VOICES.firstOrNull { it.name == voiceName }?.labelAr ?: voiceName
        binding.btnPickTtsVoice.text = "🎙️ $voiceLabel"
        val styleId = prefs.ttsGeminiStyle
        val styleLabel = GeminiTtsCatalog.STYLES.firstOrNull { it.id == styleId }?.labelAr ?: styleId
        binding.btnPickTtsStyle.text = "💬 $styleLabel"

        val hasKey = binding.edtGeminiAudioKey.text?.toString()?.trim().orEmpty().isNotBlank() ||
            prefs.resolvedGeminiKey().isNotBlank()
        val sourceLine = when (mode) {
            AgentPreferences.VOICE_OUT_EDGE ->
                "🌐 Edge Neural TTS (Free · No API key)"
            AgentPreferences.VOICE_OUT_GEMINI ->
                if (hasKey) "✨ Google — Gemini TTS (Edge Free → Device fallback)"
                else "✨ Google — ⚠️ No Gemini key; falls back to Edge Free → Device"
            AgentPreferences.VOICE_OUT_ANDROID -> "📱 Device — Android TTS"
            else ->
                if (hasKey) "⚡ Auto — Gemini → Edge Free → Device"
                else "⚡ Auto — No Gemini key; using Edge Free → Device"
        }
        binding.txtTtsStatus.text = buildString {
            appendLine("🔊 Source: $sourceLine")
            if (mode == AgentPreferences.VOICE_OUT_EDGE) {
                append("🌐 Edge voice: $edgeVoiceLabel")
            } else {
                appendLine("🧠 Model: $modelId · 🌐 Edge fallback: $edgeVoiceLabel")
                append("🎙️ Voice: $voiceLabel · 💬 Style: $styleLabel (${prefs.ttsGeminiLanguageHint})")
            }
        }
    }

    private fun setVoiceOutMode(mode: String, label: String) {
        prefs.voiceOutMode = mode
        TtsSpeaker.setMode(prefs.voiceOutMode)
        refreshVoiceOutUi()
        updateGeminiAuxKeyVisibility()
        Toast.makeText(this, "Spoken replies: $label", Toast.LENGTH_SHORT).show()
    }

    private fun showEdgeVoicePickerDialog() {
        val voices = EdgeTtsCatalog.VOICES
        val current = EdgeTtsCatalog.normalizeVoice(prefs.ttsEdgeVoice)
        val checked = voices.indexOfFirst { it.shortName.equals(current, ignoreCase = true) }.coerceAtLeast(0)
        val labels = voices.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🌐 Select Edge Free Voice")
            .setSingleChoiceItems(labels, checked) { dialog, idx ->
                prefs.ttsEdgeVoice = voices[idx].shortName
                TtsSpeaker.reloadSettings(this)
                refreshVoiceOutUi()
                Toast.makeText(this, "Edge voice: ${voices[idx].label}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTtsModelPickerDialog() {
        val models = GeminiTtsCatalog.MODELS
        val current = prefs.ttsGeminiModel
        val labels = models.map { m ->
            val star = if (m.id == current) "⭐ " else ""
            "$star${m.labelAr}\n${m.detailAr}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🧠 Select Google Voice Model (Gemini TTS)")
            .setItems(labels) { _, idx ->
                prefs.ttsGeminiModel = models[idx].id
                TtsSpeaker.reloadSettings(this)
                refreshVoiceOutUi()
                Toast.makeText(this, "Voice model: ${models[idx].id}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTtsVoicePickerDialog() {
        val voices = GeminiTtsCatalog.VOICES
        val current = prefs.ttsGeminiVoice
        val labels = voices.map { v ->
            val star = if (v.name.equals(current, ignoreCase = true)) "⭐ " else ""
            "$star${v.labelAr} · ${v.name}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🎙️ Select Gemini TTS Voice")
            .setItems(labels) { _, idx ->
                prefs.ttsGeminiVoice = voices[idx].name
                TtsSpeaker.reloadSettings(this)
                refreshVoiceOutUi()
                Toast.makeText(this, "Voice: ${voices[idx].labelAr}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTtsStylePickerDialog() {
        val styles = GeminiTtsCatalog.STYLES
        val current = prefs.ttsGeminiStyle
        val labels = styles.map { s ->
            val star = if (s.id == current) "⭐ " else ""
            "$star${s.labelAr} — ${s.id} (${s.languageHint})"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("💬 Select Speaking Style (Gemini TTS)")
            .setItems(labels) { _, idx ->
                prefs.ttsGeminiStyle = styles[idx].id
                TtsSpeaker.reloadSettings(this)
                refreshVoiceOutUi()
                Toast.makeText(this, "Style: ${styles[idx].labelAr}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun runTtsTest() {
        val typedKey = binding.edtGeminiAudioKey.text.toString().trim()
        if (typedKey.isNotBlank()) prefs.geminiApiKey = typedKey
        TtsSpeaker.reloadSettings(this)
        refreshVoiceOutUi()
        binding.txtTtsTestResult.text = "⏳ Testing voice output..."
        binding.txtTtsTestResult.setTextColor(ContextCompat.getColor(this, R.color.accent_blue_soft))
        TtsSpeaker.speak(this, "Hello! LocalSkydive voice output is working properly.") { res: TtsResult ->
            runOnUiThread {
                val modelSuffix = res.modelLabel?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                val engineLabel = when {
                    res.usedGemini -> "Google Gemini TTS$modelSuffix"
                    res.usedEdge || res.engine == TtsResult.ENGINE_EDGE -> "Edge Neural TTS (Free)$modelSuffix"
                    else -> "Device Voice (Android TTS)$modelSuffix"
                }
                val reasonSuffix = res.fallbackReason?.let { " — Reason: $it" } ?: ""
                binding.txtTtsTestResult.text = "🧪 Last test — via: $engineLabel$reasonSuffix"
                binding.txtTtsTestResult.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (res.usedGemini || res.usedEdge) R.color.accent_green_soft else R.color.accent_amber
                    )
                )
                Toast.makeText(this@MainActivity, "🔊 $engineLabel", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshSkillsCount() {
        val all = SkillMemoryStore.loadAll(this)
        val active = all.count { !it.disabled }
        binding.txtSkillsCount.text = "Learned Skills: ${all.size} (Active: $active)"
    }

    private fun applyModeUi(useExternal: Boolean) {
        prefs.useExternalApi = useExternal
        binding.btnModeLocal.alpha = if (!useExternal) 1.0f else 0.45f
        binding.btnModeExternal.alpha = if (useExternal) 1.0f else 0.45f

        val extVis = if (useExternal) View.VISIBLE else View.GONE
        binding.layoutExternalPresets.visibility = extVis
        binding.edtApiKey.visibility = extVis
        binding.btnFetchModels.visibility = extVis
        binding.chkExternalVision.visibility = extVis

        if (useExternal) {
            binding.edtVlmUrl.setText(prefs.externalBaseUrl)
            binding.edtVlmModel.setText(prefs.externalModelName)
            binding.edtApiKey.setText(prefs.getKeyForUrl(prefs.externalBaseUrl).ifBlank { prefs.externalApiKey })
            binding.chkExternalVision.isChecked = prefs.externalSendVision
        } else {
            binding.edtVlmUrl.setText(prefs.vlmBaseUrl)
            binding.edtVlmModel.setText(prefs.vlmModelName)
        }
        refreshThinkingLevelUi()
    }

    /** Current model name / base URL / mode as shown in the settings UI (used by the thinking picker). */
    private fun currentThinkingTarget(): Triple<String, String, Boolean> {
        val isExt = prefs.useExternalApi
        val model = if (isExt) {
            binding.edtVlmModel.text.toString().trim().ifBlank { prefs.externalModelName }
        } else {
            prefs.vlmModelName
        }
        val baseUrl = if (isExt) {
            binding.edtVlmUrl.text.toString().trim().ifBlank { prefs.externalBaseUrl }
        } else {
            prefs.vlmBaseUrl
        }
        return Triple(baseUrl, model, isExt)
    }

    private fun refreshThinkingLevelUi() {
        val (baseUrl, model, isExt) = currentThinkingTarget()
        val saved = ThinkingPolicy.Level.fromId(prefs.thinkingLevelFor(model))
        val spec = ThinkingPolicy.plan(baseUrl, model, isExt, saved.id)
        binding.btnPickThinkingLevel.text = if (saved == ThinkingPolicy.Level.AUTO) {
            "🧠 Thinking Level: ${saved.shortAr} → ${spec.shortActual()}"
        } else {
            "🧠 Thinking Level: ${saved.shortAr} (${spec.shortActual()})"
        }
        binding.txtThinkingLevelCurrent.text = buildString {
            append("Effective now: ${spec.shortActual()} · Provider: ${spec.provider.labelAr}")
            if (model.isBlank()) append(" — specify a model name first")
        }
        binding.txtThinkingLevelInfo.text = buildString {
            appendLine("Saved for this model: ${if (saved == ThinkingPolicy.Level.AUTO) "Auto (model default)" else saved.labelAr}")
            append("Higher effort improves accuracy at extra latency/cost — saved per model · Log: ${spec.logLine(model.ifBlank { "—" })}")
        }
    }

    private fun showThinkingLevelPickerDialog() {
        val (baseUrl, model, isExt) = currentThinkingTarget()
        if (model.isBlank()) {
            Toast.makeText(this, "Select a model first", Toast.LENGTH_SHORT).show()
            return
        }
        val levels = ThinkingPolicy.Level.values()
        val saved = ThinkingPolicy.Level.fromId(prefs.thinkingLevelFor(model))
        val checked = levels.indexOf(saved).coerceAtLeast(0)
        val labels = levels.map { level ->
            val spec = ThinkingPolicy.plan(baseUrl, model, isExt, level.id)
            val actual = when (spec.provider) {
                ThinkingPolicy.Provider.LOCAL ->
                    if (spec.localBudget > 0) "budget=${spec.localBudget} tokens · requires restarting local engine"
                    else "No thinking (budget=0)"
                else -> "reasoning_effort=${spec.effort ?: "default"}"
            }
            val autoNote = if (level == ThinkingPolicy.Level.AUTO) " — model default" else ""
            "${level.labelAr}$autoNote — $actual"
        }.toTypedArray()

        // NOTE: never add .setMessage() to this dialog. In appcompat 1.6.1,
        // AlertController.setupContent() jumps past the block that attaches mListView to the
        // dialog whenever mMessage != null (bytecode: goto 154), which hid all six levels.
        // The explanatory hint lives in a custom-view TextView above the single-choice list.
        val hintView = TextView(this).apply {
            text = "Higher effort improves accuracy at extra latency and cost. Saved per model."
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }

        AlertDialog.Builder(this)
            .setTitle("🧠 Thinking Level — $model")
            .setView(hintView)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val chosen = levels[which]
                prefs.setThinkingLevelFor(model, chosen.id)
                refreshThinkingLevelUi()
                val spec = ThinkingPolicy.plan(baseUrl, model, isExt, chosen.id)
                var msg = "Level: ${chosen.shortAr} (${spec.logLabel()})"
                if (spec.provider == ThinkingPolicy.Provider.LOCAL && LocalServerManager.isRunning()) {
                    msg += " — restart the local engine to apply the new level"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun persistCurrentExternalKeyBeforeSwitch() {
        if (prefs.useExternalApi) {
            val curUrl = binding.edtVlmUrl.text.toString().trim()
            val curKey = binding.edtApiKey.text.toString().trim()
            if (curUrl.isNotBlank() && curKey.isNotBlank()) {
                prefs.saveKeyForUrl(curUrl, curKey)
            }
        }
    }

    private fun highlightLanguageButtons() {
        val isAr = prefs.speechLanguage.startsWith("ar")
        binding.btnLangAr.alpha = if (isAr) 1.0f else 0.45f
        binding.btnLangEn.alpha = if (!isAr) 1.0f else 0.45f
    }

    private fun switchMainTab(index: Int) {
        binding.tabAnswersView.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.tabLogsView.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.tabSettingsView.visibility = if (index == 2) View.VISIBLE else View.GONE

        val activeTint = ContextCompat.getColorStateList(this, R.color.accent_blue_deep)
        val idleTint = ContextCompat.getColorStateList(this, R.color.bg_input)
        binding.btnTabAnswers.backgroundTintList = if (index == 0) activeTint else idleTint
        binding.btnTabLogs.backgroundTintList = if (index == 1) activeTint else idleTint
        binding.btnTabSettings.backgroundTintList = if (index == 2) activeTint else idleTint

        val activeText = ContextCompat.getColor(this, R.color.text_primary)
        val idleText = ContextCompat.getColor(this, R.color.text_secondary)
        binding.btnTabAnswers.setTextColor(if (index == 0) activeText else idleText)
        binding.btnTabLogs.setTextColor(if (index == 1) activeText else idleText)
        binding.btnTabSettings.setTextColor(if (index == 2) activeText else idleText)
        binding.mainScrollView.scrollTo(0, 0)
    }

    private fun setupListeners() {
        binding.btnTabAnswers.setOnClickListener { switchMainTab(0) }
        binding.btnTabLogs.setOnClickListener { switchMainTab(1) }
        binding.btnTabSettings.setOnClickListener { switchMainTab(2) }
        binding.btnJumpToLogs.setOnClickListener { switchMainTab(1) }

        binding.btnStopCommand.setOnClickListener {
            AgentOrchestrator.stopImmediately()
        }

        binding.btnCopyAnswer.setOnClickListener {
            val latest = AgentOrchestrator.state.value.chatHistory.firstOrNull()?.answer
                ?: AgentOrchestrator.state.value.answerText
            if (latest.isBlank()) {
                Toast.makeText(this, "No answer to copy yet", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocalSkydive Answer", latest))
            Toast.makeText(this, "Agent answer copied ✅", Toast.LENGTH_SHORT).show()
        }

        binding.btnMuteTts.setOnClickListener {
            TtsSpeaker.stop()
            Toast.makeText(this, "Voice playback stopped", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearChat.setOnClickListener {
            AgentOrchestrator.clearChatHistory()
            Toast.makeText(this, "Answer history cleared", Toast.LENGTH_SHORT).show()
        }
        binding.btnEnableAccessibility.setOnClickListener {
            openAccessibilitySettings()
        }

        binding.btnOpenAppInfo.setOnClickListener {
            openAppInfo()
        }

        binding.btnPinWidget.setOnClickListener {
            if (!SkydiveWidgetProvider.isPinSupported(this)) {
                Toast.makeText(this, getString(R.string.widget_pin_unsupported), Toast.LENGTH_LONG).show()
            } else if (SkydiveWidgetProvider.requestPin(this)) {
                Toast.makeText(this, getString(R.string.widget_pin_requested), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.widget_pin_failed), Toast.LENGTH_LONG).show()
            }
        }

        binding.btnAddQsTile.setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(this, getString(R.string.tile_api_unsupported), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            SkydiveTileService.requestAddTile(this) { ok ->
                runOnUiThread {
                    val msgRes = if (ok) R.string.tile_added_or_exists else R.string.tile_add_failed
                    Toast.makeText(this@MainActivity, getString(msgRes), Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.switchPauseOnUserTouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.pauseOnUserTouchEnabled = isChecked
        }

        binding.switchActionVerification.setOnCheckedChangeListener { _, isChecked ->
            prefs.actionVerificationEnabled = isChecked
        }

        binding.btnStepReviewOff.setOnClickListener {
            prefs.stepReviewMode = StepReviewMode.OFF.id
            refreshStepReviewUi()
        }
        binding.btnStepReviewQuick.setOnClickListener {
            prefs.stepReviewMode = StepReviewMode.QUICK.id
            refreshStepReviewUi()
        }
        binding.btnStepReviewStrict.setOnClickListener {
            prefs.stepReviewMode = StepReviewMode.STRICT.id
            refreshStepReviewUi()
        }

        binding.btnInkStyleDefault.setOnClickListener {
            prefs.inkStyleDefault = InkStyle.DEFAULT.id
            refreshInkStyleUi()
        }
        binding.btnInkStyleFine.setOnClickListener {
            prefs.inkStyleDefault = InkStyle.FINE.id
            refreshInkStyleUi()
        }
        binding.btnInkStyleBold.setOnClickListener {
            prefs.inkStyleDefault = InkStyle.BOLD.id
            refreshInkStyleUi()
        }

        binding.switchCanvasStylusDraw.isChecked = prefs.canvasStylusDrawEnabled
        binding.switchCanvasStylusDraw.setOnCheckedChangeListener { _, isChecked ->
            prefs.canvasStylusDrawEnabled = isChecked
        }

        binding.btnRunVideoToggle.setOnClickListener {
            if (RunVideoRecorder.isArmed()) {
                RunVideoRecorder.disarm(this)
                Toast.makeText(this, "Run screen recording disarmed", Toast.LENGTH_SHORT).show()
                MainActivityTraceHelper.refreshRunTraceUi(this, binding) { ::binding.isInitialized }
            } else {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                if (mpm == null) {
                    Toast.makeText(this, "Screen capture is unavailable on this device", Toast.LENGTH_SHORT).show()
                } else {
                    try {
                        runVideoProjectionLauncher.launch(mpm.createScreenCaptureIntent())
                    } catch (_: Exception) {
                        Toast.makeText(this, "Could not request screen recording permission", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        binding.btnRunTraceExport.setOnClickListener {
            MainActivityTraceHelper.exportRunTraceZip(this, binding, { ::binding.isInitialized }) {
                MainActivityTraceHelper.refreshRunTraceUi(this, binding) { ::binding.isInitialized }
            }
        }

        binding.switchLiveAnnotations.setOnCheckedChangeListener { _, isChecked ->
            prefs.liveAnnotationsEnabled = isChecked
            SkydiveOverlays.setAnnotationsEnabled(isChecked)
        }

        binding.switchBlockSystemInstallers.setOnCheckedChangeListener { _, isChecked ->
            prefs.blockSystemInstallersEnabled = isChecked
        }

        binding.switchAdaptiveZoom.setOnCheckedChangeListener { _, isChecked ->
            prefs.adaptiveZoomEnabled = isChecked
        }

        binding.switchClipboardFallback.setOnCheckedChangeListener { _, isChecked ->
            prefs.clipboardFallbackEnabled = isChecked
        }

        binding.switchFloatingAnswerCard.setOnCheckedChangeListener { _, isChecked ->
            prefs.showFloatingAnswerCard = isChecked
        }

        binding.switchStepReviewStrict.setOnCheckedChangeListener { _, isChecked ->
            prefs.stepReviewStrict = isChecked
        }

        binding.switchManualNoModel.setOnCheckedChangeListener { _, isChecked ->
            prefs.manualModeWithoutModel = isChecked
        }

        binding.switchKeepListening.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepListeningAfterTask = isChecked
        }

        binding.switchPlanWhileListening.setOnCheckedChangeListener { _, isChecked ->
            prefs.planWhileListening = isChecked
        }

        binding.switchLiveRealtime.setOnCheckedChangeListener { _, isChecked ->
            prefs.liveRealtimeEnabled = isChecked
            if (!isChecked) RealtimeLiveController.stop(RealtimeCloseReason.MODEL_CHANGED)
            refreshLiveUi()
        }

        binding.switchLiveSessions.setOnCheckedChangeListener { _, isChecked ->
            prefs.liveSessionsEnabled = isChecked
            if (!isChecked) LiveCallService.stop()
            refreshLiveUi()
        }

        binding.btnLiveSessionToggle.setOnClickListener {
            if (LiveCallService.active) {
                LiveCallService.stop()
                refreshLiveUi()
            } else {
                startLiveSessionFlow()
            }
        }

        binding.btnEnableOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnEnableMic.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        binding.btnRequestShizuku.setOnClickListener {
            if (!ShizukuBridge.isBinderAlive()) {
                Toast.makeText(this, "Open the Shizuku app and start its service first, then tap here", Toast.LENGTH_LONG).show()
            } else if (ShizukuBridge.hasPermission()) {
                Toast.makeText(this, "Shizuku is already connected and authorized ✅", Toast.LENGTH_SHORT).show()
            } else {
                ShizukuBridge.requestPermission()
            }
            refreshPermissionStatuses()
        }

        binding.btnStartOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Enable Display Over Other Apps permission first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(this, FloatingOverlayService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "Floating bar started!", Toast.LENGTH_SHORT).show()
        }

        binding.btnStopOverlay.setOnClickListener {
            stopService(Intent(this, FloatingOverlayService::class.java))
            AgentOrchestrator.stopImmediately()
        }

        binding.btnPickLocalModel.setOnClickListener { showLocalModelPickerDialog() }
        binding.btnPresetQ4.setOnClickListener { selectPreset(ModelCatalog.SICO_GUI_4B_Q4_0) }
        binding.btnPresetSico9b.setOnClickListener { selectPreset(ModelCatalog.SICO_GUI_9B_Q4_0) }
        binding.btnPresetSico2b.setOnClickListener { selectPreset(ModelCatalog.SICO_GUI_2B_Q4_K_M) }

        binding.btnPickBackendMode.setOnClickListener { showBackendModePickerDialog() }
        binding.btnPickThinkingLevel.setOnClickListener { showThinkingLevelPickerDialog() }
        binding.edtVlmModel.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshThinkingLevelUi()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.edtVlmUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshThinkingLevelUi()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.edtGeminiAudioKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                highlightVoiceModeButtons()
                refreshVoiceOutUi()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnDownloadModels.setOnClickListener {
            ModelDownloadManager.startDownload(this, selectedPreset)
        }

        binding.btnCancelDownload.setOnClickListener {
            ModelDownloadManager.cancelDownload()
        }

        binding.btnDeleteModels.setOnClickListener {
            LocalServerManager.stopServer()
            ModelDownloadManager.deletePreset(this, selectedPreset)
            refreshPresetUi()
            Toast.makeText(this, "Model files deleted", Toast.LENGTH_SHORT).show()
        }

        binding.btnStartLocalServer.setOnClickListener {
            applyModeUi(false)
            prefs.vlmBaseUrl = "http://127.0.0.1:8080"
            prefs.vlmModelName = selectedPreset.modelAlias
            binding.edtVlmUrl.setText(prefs.vlmBaseUrl)
            binding.edtVlmModel.setText(prefs.vlmModelName)
            val localThinking = ThinkingPolicy.plan(
                baseUrl = prefs.vlmBaseUrl,
                modelName = prefs.vlmModelName,
                isExternal = false,
                levelId = prefs.thinkingLevelFor(prefs.vlmModelName)
            )
            LocalServerManager.startServer(
                context = this,
                preset = selectedPreset,
                backendMode = LocalBackendMode.fromId(prefs.localBackendMode),
                reasoningBudget = localThinking.localBudget
            )
        }

        binding.btnStopLocalServer.setOnClickListener {
            LocalServerManager.stopServer()
        }

        binding.btnSelfTest.setOnClickListener {
            prefs.geminiApiKey = binding.edtGeminiAudioKey.text.toString().trim()
            AgentOrchestrator.runSelfTest(this)
        }

        binding.btnRunBenchmark.setOnClickListener {
            prefs.geminiApiKey = binding.edtGeminiAudioKey.text.toString().trim()
            AgentOrchestrator.runBenchmark(this)
        }

        binding.chkDeepScreenRead.setOnCheckedChangeListener { _, checked ->
            prefs.screenDeepReadEnabled = checked
            refreshScreenReadingStatusUi()
        }
        binding.btnRefreshScreenReading.setOnClickListener { refreshScreenReadingStatusUi() }

        binding.btnCopyAllLogs.setOnClickListener {
            val latestAns = AgentOrchestrator.state.value.chatHistory.firstOrNull()
            val fullReport = buildString {
                appendLine("=== DEVICE ===")
                appendLine(binding.txtDeviceInfo.text)
                if (latestAns != null) {
                    appendLine("\n=== LATEST CLEAN ANSWER ===")
                    appendLine("Q: ${latestAns.command}")
                    appendLine("A (${latestAns.badge}): ${latestAns.answer}")
                }
                appendLine("\n=== AGENT & SPEED LOG ===")
                appendLine(AgentOrchestrator.state.value.logs.joinToString("\n"))
                appendLine("\n=== LLAMA-SERVER CONSOLE ===")
                appendLine(LocalServerManager.state.value.lastLogs.joinToString("\n"))
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocalSkydive Logs", fullReport))
            Toast.makeText(this, "Full log copied to clipboard ✅", Toast.LENGTH_SHORT).show()
        }

        binding.btnModeLocal.setOnClickListener {
            applyModeUi(false)
        }

        binding.btnModeExternal.setOnClickListener {
            applyModeUi(true)
        }

        binding.btnPresetGeminiHydrogen.setOnClickListener {
            persistCurrentExternalKeyBeforeSwitch()
            prefs.useExternalApi = true
            prefs.externalBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"
            prefs.externalModelName = "gemini-4-hydrogen"
            prefs.externalSendVision = true
            applyModeUi(true)
            Toast.makeText(this, "Selected Gemini 4 Hydrogen (saved key restored automatically)", Toast.LENGTH_SHORT).show()
            if (binding.edtApiKey.text.toString().isNotBlank()) {
                fetchAndShowModelsDialog()
            }
        }

        binding.btnPresetGeminiLite.setOnClickListener {
            persistCurrentExternalKeyBeforeSwitch()
            prefs.useExternalApi = true
            prefs.externalBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"
            prefs.externalModelName = "gemini-3.5-flash-lite"
            prefs.externalSendVision = true
            applyModeUi(true)
            Toast.makeText(this, "Selected Gemini 3.5 Flash-Lite (saved key restored automatically)", Toast.LENGTH_SHORT).show()
            if (binding.edtApiKey.text.toString().isNotBlank()) {
                fetchAndShowModelsDialog()
            }
        }

        binding.btnPresetOpenCode.setOnClickListener {
            persistCurrentExternalKeyBeforeSwitch()
            prefs.useExternalApi = true
            prefs.externalBaseUrl = "https://opencode.ai/zen/go/v1"
            prefs.externalModelName = "deepseek-v4.1-flash"
            prefs.externalSendVision = true
            applyModeUi(true)
            Toast.makeText(this, "Selected OpenCode Go (saved key restored automatically)", Toast.LENGTH_SHORT).show()
            fetchAndShowModelsDialog()
        }

        binding.btnPresetVercelPass.setOnClickListener {
            persistCurrentExternalKeyBeforeSwitch()
            prefs.useExternalApi = true
            prefs.externalBaseUrl = AgentPreferences.DEFAULT_VERCEL_URL
            prefs.externalModelName = AgentPreferences.DEFAULT_VERCEL_MODEL
            prefs.externalSendVision = true
            applyModeUi(true)
            Toast.makeText(this, "Selected Vercel Token Pass (saved key restored automatically)", Toast.LENGTH_SHORT).show()
            fetchAndShowModelsDialog()
        }

        binding.btnPresetDeepSeek.setOnClickListener {
            persistCurrentExternalKeyBeforeSwitch()
            prefs.useExternalApi = true
            prefs.externalBaseUrl = "https://api.deepseek.com"
            prefs.externalModelName = "deepseek-chat"
            prefs.externalSendVision = false
            applyModeUi(true)
            Toast.makeText(this, "Selected DeepSeek", Toast.LENGTH_SHORT).show()
        }

        binding.btnPresetOpenRouter.setOnClickListener {
            persistCurrentExternalKeyBeforeSwitch()
            prefs.useExternalApi = true
            prefs.externalBaseUrl = "https://openrouter.ai/api/v1"
            prefs.externalModelName = "qwen/qwen2.5-vl-72b-instruct"
            prefs.externalSendVision = true
            applyModeUi(true)
            Toast.makeText(this, "Selected OpenRouter", Toast.LENGTH_SHORT).show()
        }

        binding.btnChatGptLogin.setOnClickListener { startChatGptSignIn() }
        binding.btnOpenRouterLogin.setOnClickListener { startOpenRouterSignIn() }
        binding.btnGeminiNano.setOnClickListener { selectGeminiNano() }
        binding.btnOAuthCancel.setOnClickListener {
            oauthJob?.cancel()
            OAuthLoopbackService.stop(this)
            refreshAuthUi()
            Toast.makeText(this, "Sign-in cancelled", Toast.LENGTH_SHORT).show()
        }
        binding.btnOAuthSignOut.setOnClickListener { showSignOutDialog() }

        binding.btnFetchModels.setOnClickListener {
            fetchAndShowModelsDialog()
        }

        binding.chkExternalVision.setOnCheckedChangeListener { _, isChecked ->
            prefs.externalSendVision = isChecked
        }

        binding.btnSaveAndTestVlm.setOnClickListener {
            prefs.geminiApiKey = binding.edtGeminiAudioKey.text.toString().trim()
            val isExt = prefs.useExternalApi
            if (isExt) {
                prefs.externalBaseUrl = binding.edtVlmUrl.text.toString().ifBlank { AgentPreferences.DEFAULT_GEMINI_URL }
                prefs.externalModelName = binding.edtVlmModel.text.toString().ifBlank { AgentPreferences.DEFAULT_GEMINI_MODEL }
                prefs.externalApiKey = binding.edtApiKey.text.toString().trim()
                prefs.externalSendVision = binding.chkExternalVision.isChecked
            } else {
                prefs.vlmBaseUrl = binding.edtVlmUrl.text.toString().ifBlank { AgentPreferences.DEFAULT_VLM_URL }
                prefs.vlmModelName = binding.edtVlmModel.text.toString().ifBlank { AgentPreferences.DEFAULT_VLM_MODEL }
            }
            refreshThinkingLevelUi()
            refreshEncryptionStatusUi()
            binding.txtVlmHealth.text = "Testing..."
            lifecycleScope.launch {
                val res = vlmClient.checkHealth(
                    baseUrl = prefs.activeBaseUrl(),
                    apiKey = prefs.activeApiKey(),
                    isExternal = isExt
                )
                binding.txtVlmHealth.text = res.details
                val colorRes = if (res.reachable) R.color.accent_green else R.color.accent_amber
                binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
            }
        }

        binding.chkSafetyGuard.setOnCheckedChangeListener { _, isChecked ->
            prefs.safetyGuardEnabled = isChecked
        }

        binding.chkTurboDecision.setOnCheckedChangeListener { _, isChecked ->
            prefs.useTurboDecision = isChecked
            updateGeminiAuxKeyVisibility()
        }

        binding.btnVoiceGemini.setOnClickListener {
            prefs.voiceMode = AgentPreferences.VOICE_GEMINI
            highlightVoiceModeButtons()
            updateGeminiAuxKeyVisibility()
            Toast.makeText(this, "Voice engine: Gemini Transcribe ✨", Toast.LENGTH_SHORT).show()
        }

        binding.btnVoiceAndroidOnline.setOnClickListener {
            prefs.voiceMode = AgentPreferences.VOICE_ANDROID_ONLINE
            highlightVoiceModeButtons()
            updateGeminiAuxKeyVisibility()
            Toast.makeText(this, "Voice engine: Android Online 🌐", Toast.LENGTH_SHORT).show()
        }

        binding.btnVoiceOffline.setOnClickListener {
            prefs.voiceMode = AgentPreferences.VOICE_ANDROID_OFFLINE
            highlightVoiceModeButtons()
            updateGeminiAuxKeyVisibility()
            Toast.makeText(this, "Voice engine: Offline Local 📴", Toast.LENGTH_SHORT).show()
        }

        binding.chkTtsSpeak.setOnCheckedChangeListener { _, isChecked ->
            prefs.ttsEnabled = isChecked
            if (!isChecked) TtsSpeaker.stop()
        }

        // صوت نطق الردود: المصدر (الجهاز / Gemini TTS / تلقائي) + الموديل + الصوت + الأسلوب + زر التجربة
        binding.btnVoiceOutAndroid.setOnClickListener {
            setVoiceOutMode(AgentPreferences.VOICE_OUT_ANDROID, "Device Voice (Android TTS)")
        }
        binding.btnVoiceOutEdge.setOnClickListener {
            setVoiceOutMode(AgentPreferences.VOICE_OUT_EDGE, "Edge Neural TTS (Free)")
        }
        binding.btnVoiceOutGemini.setOnClickListener {
            setVoiceOutMode(AgentPreferences.VOICE_OUT_GEMINI, "Google Gemini TTS (High quality)")
        }
        binding.btnVoiceOutAuto.setOnClickListener {
            setVoiceOutMode(AgentPreferences.VOICE_OUT_AUTO, "Auto (Gemini → Edge Free → Device)")
        }
        binding.btnPickEdgeVoice.setOnClickListener { showEdgeVoicePickerDialog() }
        binding.btnPickTtsModel.setOnClickListener { showTtsModelPickerDialog() }
        binding.btnPickTtsVoice.setOnClickListener { showTtsVoicePickerDialog() }
        binding.btnPickTtsStyle.setOnClickListener { showTtsStylePickerDialog() }
        binding.btnTtsTest.setOnClickListener { runTtsTest() }

        binding.chkAutoLearn.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoLearnEnabled = isChecked
        }

        binding.chkShizukuTools.setOnCheckedChangeListener { _, isChecked ->
            prefs.shizukuToolsEnabled = isChecked
        }

        binding.btnViewSkills.setOnClickListener {
            showSkillsManagerDialog()
        }

        binding.btnExportSkillsMd.setOnClickListener {
            val (count, path) = SkillMarkdownCodec.exportAllToDownloads(this, AndroidToolBox(this))
            Toast.makeText(
                this,
                if (count > 0) "📤 Exported $count skills to $path" else path,
                Toast.LENGTH_LONG
            ).show()
        }

        binding.btnImportSkillsMd.setOnClickListener {
            importSkillMdLauncher.launch(arrayOf("text/*", "text/markdown", "*/*"))
        }

        // Card 4: Super Features & Advanced Security
        binding.chkVirtualDisplay.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !ShizukuBridge.hasPermission()) {
                Toast.makeText(this, "Note: Background Virtual Display requires Shizuku", Toast.LENGTH_LONG).show()
            }
            prefs.useVirtualDisplay = isChecked
        }

        binding.btnStopVirtualDisplay.setOnClickListener {
            VirtualDisplayController.stop()
            Toast.makeText(this, "Virtual Display stopped", Toast.LENGTH_SHORT).show()
        }

        binding.chkAntiPromptInjection.setOnCheckedChangeListener { _, isChecked ->
            prefs.antiPromptInjectionEnabled = isChecked
        }

        binding.chkOtpHandoff.setOnCheckedChangeListener { _, isChecked ->
            prefs.otpHandoffEnabled = isChecked
        }

        binding.chkLongTermMemory.setOnCheckedChangeListener { _, isChecked ->
            prefs.longTermMemoryEnabled = isChecked
        }

        binding.btnManageMemory.setOnClickListener {
            showLongTermMemoryManagerDialog()
        }

        binding.btnEnableNotifListener.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                Toast.makeText(this, "Select LocalSkydive and enable Notification Access", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open Notification Settings: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnDefaultAssistant.setOnClickListener {
            openDefaultAssistantSettings()
        }

        // Card 5: MCP Server & External MCP Bridge
        binding.btnStartMcpServer.setOnClickListener {
            val intent = Intent(this, McpServerService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "🔌 Starting MCP server...", Toast.LENGTH_SHORT).show()
        }

        binding.btnStopMcpServer.setOnClickListener {
            stopService(Intent(this, McpServerService::class.java))
            LocalMcpServer.stop()
            Toast.makeText(this, "MCP server stopped", Toast.LENGTH_SHORT).show()
        }

        binding.chkMcpBindLan.setOnCheckedChangeListener { _, isChecked ->
            prefs.mcpBindLan = isChecked
            if (LocalMcpServer.state.value.isRunning) {
                Toast.makeText(this, "Restart MCP server to apply the new network bind address", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnCopyMcpConfig.setOnClickListener {
            val state = LocalMcpServer.state.value
            val host = if (prefs.mcpBindLan) {
                LocalMcpServer.getLocalWifiIpAddress() ?: "127.0.0.1"
            } else {
                "127.0.0.1"
            }
            val url = if (state.isRunning) state.endpointUrl else "http://$host:${prefs.mcpServerPort}/mcp"
            val snippet = """
                {
                  "mcpServers": {
                    "localskydive-phone": {
                      "type": "streamable-http",
                      "url": "$url",
                      "headers": {
                        "Authorization": "Bearer ${prefs.mcpAuthToken}"
                      }
                    }
                  }
                }
            """.trimIndent()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocalSkydive MCP Config", snippet))
            Toast.makeText(this, "📋 MCP JSON config + Bearer token copied to clipboard ✅", Toast.LENGTH_LONG).show()
        }

        binding.btnRegenMcpToken.setOnClickListener {
            prefs.regenerateMcpAuthToken()
            refreshEncryptionStatusUi()
            Toast.makeText(this, "🔄 Generated new Bearer token (restart MCP server if running)", Toast.LENGTH_LONG).show()
        }

        binding.btnExternalMcpServers.setOnClickListener {
            showExternalMcpManagerDialog()
        }

        binding.btnClearSkills.setOnClickListener {
            SkillMemoryStore.clearAll(this)
            refreshSkillsCount()
            Toast.makeText(this, "Learned skills memory cleared", Toast.LENGTH_SHORT).show()
        }

        binding.btnLangAr.setOnClickListener {
            prefs.speechLanguage = "ar-SA"
            highlightLanguageButtons()
        }

        binding.btnLangEn.setOnClickListener {
            prefs.speechLanguage = "en-US"
            highlightLanguageButtons()
        }

        binding.btnRunCommand.setOnClickListener { runTypedCommand() }

        binding.edtTestCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                runTypedCommand()
                true
            } else {
                false
            }
        }

        binding.btnVoiceTest.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return@setOnClickListener
            }
            val geminiKey = prefs.resolvedGeminiKey()
            val vMode = prefs.voiceMode
            if (vMode == AgentPreferences.VOICE_GEMINI && geminiKey.isNotBlank()) {
                prefs.geminiApiKey = binding.edtGeminiAudioKey.text.toString().trim().ifBlank { geminiKey }
                val ga = geminiAudio ?: return@setOnClickListener
                if (ga.isRecording) {
                    finishGeminiVoiceRecording(ga)
                } else {
                    if (ga.startRecording()) {
                        binding.cardWorkingBanner.visibility = View.VISIBLE
                        voiceMeterJob?.cancel()
                        voiceMeterJob = lifecycleScope.launch {
                            while (ga.isRecording) {
                                val vad = ga.pollVad()
                                val sec = String.format(Locale.US, "%.1f", vad.elapsedSec)
                                when (vad.state) {
                                    VadState.LISTENING -> {
                                        binding.btnVoiceTest.text = "🔴 Listening ($sec" + "s)"
                                        binding.txtWorkingStatus.text =
                                            "🎙️ Speak now... auto-stops when you finish (🔊 ${vad.amplitudePct}%)"
                                    }
                                    VadState.SPEAKING -> {
                                        binding.btnVoiceTest.text = "🔴 Hearing ($sec" + "s)"
                                        binding.txtWorkingStatus.text =
                                            "🗣️ Hearing you ($sec" + "s · 🔊 ${vad.amplitudePct}%)..."
                                    }
                                    VadState.SILENCE_COUNTDOWN -> {
                                        binding.btnVoiceTest.text = "⏳ Wait..."
                                        binding.txtWorkingStatus.text =
                                            "⏳ Done speaking? Sending automatically..."
                                    }
                                    VadState.AUTO_STOP_SPEECH_DONE -> {
                                        finishGeminiVoiceRecording(ga)
                                        break
                                    }
                                    VadState.AUTO_CANCEL_NO_SPEECH -> {
                                        ga.cancelRecording()
                                        binding.btnVoiceTest.text = "🎙️ Speak"
                                        binding.cardWorkingBanner.visibility = View.GONE
                                        Toast.makeText(
                                            this@MainActivity,
                                            "No speech detected — tap \"🎙️ Speak\" and speak directly.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        break
                                    }
                                }
                                delay(120L)
                            }
                        }
                    } else {
                        Toast.makeText(this, "Could not open microphone — check the Logs tab for details", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                val vm = voiceManager ?: return@setOnClickListener
                if (vm.isActive()) {
                    vm.stopListening()
                } else {
                    val preferOffline = (vMode == AgentPreferences.VOICE_ANDROID_OFFLINE)
                    vm.startListening(prefs.speechLanguage, preferOffline = preferOffline)
                }
            }
        }
    }

    private fun finishGeminiVoiceRecording(ga: GeminiAudioTranscriber) {
        voiceMeterJob?.cancel()
        if (!ga.isRecording) return
        binding.btnVoiceTest.text = "⏳ Transcribing..."
        binding.cardWorkingBanner.visibility = View.VISIBLE
        binding.txtWorkingStatus.text = "✨ Transcribing audio with Gemini Transcribe..."
        lifecycleScope.launch {
            val res = ga.stopAndTranscribe(prefs.resolvedGeminiKey())
            binding.btnVoiceTest.text = "🎙️ Speak"
            if (!AgentOrchestrator.state.value.isRunning) {
                binding.cardWorkingBanner.visibility = View.GONE
            }
            res.onSuccess { (text, ms) ->
                binding.edtTestCommand.setText(text)
                Toast.makeText(this@MainActivity, "✨ Gemini Transcribe (${ms}ms): $text", Toast.LENGTH_SHORT).show()
                AgentOrchestrator.executeCommand(this@MainActivity, text)
            }.onFailure { err ->
                val msg = err.message ?: "Gemini Transcribe error"
                val isNetworkOutage = msg.contains("resolve", true) ||
                    msg.contains("connect", true) ||
                    msg.contains("timeout", true) ||
                    msg.contains("Socket", true) ||
                    msg.contains("HTTP 5", true)
                if (isNetworkOutage && voiceManager != null) {
                    binding.txtLatestAnswer.text = "⚠️ Gemini Audio failed — falling back to local speech engine...\n$msg"
                    voiceManager?.startListening(prefs.speechLanguage, preferOffline = true)
                } else {
                    binding.txtLatestAnswer.text = "⚠️ Voice error: $msg"
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchAndShowModelsDialog() {
        val url = binding.edtVlmUrl.text.toString().trim().ifBlank { prefs.externalBaseUrl }
        val apiKey = binding.edtApiKey.text.toString().trim()
        prefs.externalBaseUrl = url
        prefs.externalApiKey = apiKey

        binding.txtVlmHealth.text = "Fetching available models..."
        binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))

        lifecycleScope.launch {
            val res = vlmClient.fetchAvailableModels(url, apiKey)
            binding.txtVlmHealth.text = res.message
            val colorRes = if (res.success) R.color.accent_green else R.color.accent_amber
            binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))

            if (!res.success || res.models.isEmpty()) {
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
                return@launch
            }

            showSearchableModelPicker(res.models)
        }
    }

    private fun showSearchableModelPicker(allModels: List<String>) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val searchBox = styledInput("Search models (e.g. free, hydrogen, flash, claude)...")
        val filtered = allModels.toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, filtered)
        val listView = ListView(this).apply {
            this.adapter = adapter
        }

        container.addView(searchBox)
        container.addView(
            listView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380 * resources.displayMetrics.density).toInt()
            )
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle("Available Models (${allModels.size})")
            .setView(container)
            .setNegativeButton("Close", null)
            .create()

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered.clear()
                if (q.isBlank()) {
                    filtered.addAll(allModels)
                } else {
                    filtered.addAll(allModels.filter { it.lowercase().contains(q) })
                }
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = filtered[position]
            prefs.externalModelName = picked
            binding.edtVlmModel.setText(picked)

            // Keep Vision ON for multimodal models (including deepseek-v4*, gemini-*, qwen*, claude*, gpt*)
            val lower = picked.lowercase()
            val likelyTextOnly = lower == "deepseek-chat" || lower == "deepseek-reasoner"
            prefs.externalSendVision = !likelyTextOnly
            binding.chkExternalVision.isChecked = !likelyTextOnly
            refreshThinkingLevelUi()

            Toast.makeText(this, "Selected model: $picked ✅", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun launchSystemVoicePopup() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.speechLanguage)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your command now...")
            }
            systemVoiceLauncher.launch(intent)
        } catch (e: Exception) {
            val msg = "Could not open system voice dialog: ${e.message}. Enable \"Gemini Audio\" in Settings."
            AgentOrchestrator.logEvent("❌ [System Voice Popup] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun setupVoiceTest() {
        voiceManager = VoiceCommandManager(
            context = this,
            onListeningStateChanged = { listening ->
                binding.btnVoiceTest.text = if (listening) "🔴 Listening..." else "🎙️ Speak"
                if (listening) {
                    binding.cardWorkingBanner.visibility = View.VISIBLE
                    binding.txtWorkingStatus.text = "🎙️ Listening... speak clearly"
                } else if (!AgentOrchestrator.state.value.isRunning) {
                    binding.cardWorkingBanner.visibility = View.GONE
                }
            },
            onPartialText = { partial ->
                binding.edtTestCommand.setText(partial)
                binding.txtWorkingStatus.text = "🎙️ Heard: $partial"
            },
            onFinalText = { finalCmd ->
                binding.edtTestCommand.setText(finalCmd)
                AgentOrchestrator.executeCommand(this, finalCmd)
            },
            onError = { err ->
                binding.txtLatestAnswer.text = "⚠️ Voice notice:\n$err"
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            },
            onRmsPercent = { pct ->
                if (voiceManager?.isActive() == true) {
                    binding.txtWorkingStatus.text = "🎙️ Listening (mic level: $pct%)..."
                }
            },
            onNeedSystemDialogFallback = {
                launchSystemVoicePopup()
            }
        )
    }

    private fun observeLocalServer() {
        lifecycleScope.launch {
            LocalServerManager.state.collect { srv ->
                binding.txtServerStatus.text = srv.statusMessage
                val colorRes = when {
                    srv.isReady -> R.color.accent_green
                    srv.isStarting -> R.color.accent_blue
                    else -> R.color.accent_amber
                }
                binding.txtServerStatus.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
                binding.btnStartLocalServer.isEnabled = !srv.isStarting && !srv.isReady
                if (srv.lastLogs.isNotEmpty()) {
                    binding.txtServerLogs.text = srv.lastLogs.takeLast(18).joinToString("\n")
                }
                if (srv.isReady) {
                    binding.txtVlmHealth.text = "Connected locally ✅ (${srv.backendLabel} · ${srv.startupMs}ms)"
                    binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_green))
                }
            }
        }
    }

    private fun observeAgentLogs() {
        lifecycleScope.launch {
            AgentOrchestrator.state.collect { state ->
                // Header status & Full Log screen
                binding.txtHeaderStatus.text = state.statusBadge.take(30)
                binding.txtHeaderStatus.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (state.isRunning) R.color.accent_amber_soft else R.color.accent_green_soft
                    )
                )
                binding.txtHeaderStatus.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (state.isRunning) R.color.badge_amber_bg else R.color.badge_green_bg
                    )
                )
                binding.txtLiveStatus.text = "Full Log (Steps + Answers) · ${state.statusBadge}"
                if (state.logs.isNotEmpty()) {
                    binding.txtLogs.text = state.logs.joinToString("\n")
                }

                // Working progress banner on Clean Answers screen
                binding.btnStopCommand.visibility = if (state.isRunning) View.VISIBLE else View.GONE
                binding.cardWorkingBanner.visibility = if (state.isRunning) View.VISIBLE else View.GONE
                if (state.isRunning) {
                    binding.txtWorkingStatus.text = "⏳ Working on: \"${state.lastCommand}\"\nStatus: ${state.statusBadge}"
                }

                // Clean Answers screen: latest clean answer + previous clean Q&A pairs
                val latest = state.chatHistory.firstOrNull()
                if (latest != null) {
                    binding.txtLatestAnswerMeta.text = "${latest.timestamp} · ${latest.badge}"
                    binding.txtLatestQuestion.visibility = View.VISIBLE
                    binding.txtLatestQuestion.text = "Your command: ${latest.command}"
                    binding.txtLatestAnswer.text = latest.answer
                } else if (state.answerText.isNotBlank() && !state.isRunning) {
                    binding.txtLatestAnswerMeta.text = state.statusBadge
                    binding.txtLatestQuestion.visibility = if (state.lastCommand.isNotBlank()) View.VISIBLE else View.GONE
                    binding.txtLatestQuestion.text = "Your command: ${state.lastCommand}"
                    binding.txtLatestAnswer.text = state.answerText
                } else if (!state.isRunning) {
                    binding.txtLatestAnswerMeta.text = ""
                    binding.txtLatestQuestion.visibility = View.GONE
                    binding.txtLatestAnswer.text =
                        "👋 Welcome to LocalSkydive!\n\n" +
                            "✍️ Type a command above and tap \"▶️ Run Command\" (or Enter), or tap \"🎙️ Speak\" to use voice.\n\n" +
                            "Try asking:\n" +
                            "• \"What apps are currently running?\"\n" +
                            "• \"Open Settings and check Wi-Fi\"\n" +
                            "• \"Summarize my latest notifications\"\n" +
                            "• \"What is on my screen right now?\""
                }

                val older = state.chatHistory.drop(1)
                if (older.isNotEmpty()) {
                    binding.cardChatHistory.visibility = View.VISIBLE
                    binding.txtChatHistory.text = older.joinToString("\n\n──────────────\n\n") { item ->
                        "🎙️ [${item.timestamp}] ${item.command}\n🤖 (${item.badge}):\n${item.answer}"
                    }
                } else {
                    binding.cardChatHistory.visibility = View.GONE
                }

                refreshSkillsCount()
            }
        }
    }

    private fun isAccessibilityEnabledInSettings(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == accessibilityComponent
        }
    }

    private fun openAccessibilitySettings() {
        if (SkydiveAccessibilityService.isRunning()) {
            Toast.makeText(this, getString(R.string.a11y_already_connected), Toast.LENGTH_SHORT).show()
            return
        }
        accessibilityTimedOut = false
        val argsKey = accessibilityComponent.flattenToString()
        val targetedIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", argsKey)
            .putExtra(
                ":settings:show_fragment_args",
                Bundle().apply { putString(":settings:fragment_args_key", argsKey) }
            )
        val launched = try {
            startActivity(targetedIntent)
            true
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
        if (launched) {
            awaitingAccessibilityReturn = true
            Toast.makeText(
                this,
                getString(R.string.a11y_open_hint, getString(R.string.accessibility_service_label)),
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(this, getString(R.string.a11y_open_failed), Toast.LENGTH_LONG).show()
        }
    }

    private fun openAppInfo() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
            Toast.makeText(this, getString(R.string.one_ui_app_info_toast), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.one_ui_app_info_fallback), Toast.LENGTH_LONG).show()
        }
    }

    private fun handleAccessibilityResume() {
        val connected = SkydiveAccessibilityService.isRunning()
        val enabled = connected || isAccessibilityEnabledInSettings()
        if (connected) {
            awaitingAccessibilityReturn = false
            accessibilityTimedOut = false
            controlsWait.cancel()
            return
        }
        if (awaitingAccessibilityReturn) {
            awaitingAccessibilityReturn = false
            accessibilityTimedOut = false
            if (enabled) {
                controlsWait.begin(SystemClock.uptimeMillis())
            } else {
                controlsWait.cancel()
                binding.txtAccessibilityWaitStatus.visibility = View.VISIBLE
                binding.txtAccessibilityWaitStatus.text = getString(R.string.a11y_wait_not_enabled)
                binding.txtAccessibilityWaitStatus.setTextColor(
                    ContextCompat.getColor(this, R.color.accent_amber)
                )
            }
        } else if (enabled && !controlsWait.isWaiting() && !accessibilityTimedOut) {
            controlsWait.begin(SystemClock.uptimeMillis())
        }
    }

    private fun updateAccessibilityStatusUi(fromPoll: Boolean = false) {
        mainHandler.removeCallbacks(controlsPollRunnable)
        val connected = SkydiveAccessibilityService.isRunning()
        val enabled = connected || isAccessibilityEnabledInSettings()

        val waitResult = if (controlsWait.isWaiting()) {
            controlsWait.advance(SystemClock.uptimeMillis(), connected = connected, enabled = enabled)
        } else {
            ControlsWait.Result.IDLE
        }

        when (waitResult) {
            ControlsWait.Result.READY -> {
                accessibilityTimedOut = false
                binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_connected)
                binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                binding.txtAccessibilityWaitStatus.visibility = View.VISIBLE
                binding.txtAccessibilityWaitStatus.text = getString(R.string.a11y_wait_connected)
                binding.txtAccessibilityWaitStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                if (fromPoll) {
                    Toast.makeText(this, getString(R.string.a11y_wait_connected), Toast.LENGTH_SHORT).show()
                }
            }
            ControlsWait.Result.WAIT -> {
                binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_waiting)
                binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                binding.txtAccessibilityWaitStatus.visibility = View.VISIBLE
                binding.txtAccessibilityWaitStatus.text = getString(R.string.a11y_wait_connecting)
                binding.txtAccessibilityWaitStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                mainHandler.postDelayed(controlsPollRunnable, CONTROLS_POLL_INTERVAL_MS)
            }
            ControlsWait.Result.TIMEOUT -> {
                accessibilityTimedOut = true
                binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_timeout)
                binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                binding.txtAccessibilityWaitStatus.visibility = View.VISIBLE
                binding.txtAccessibilityWaitStatus.text = getString(R.string.a11y_wait_timeout)
                binding.txtAccessibilityWaitStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            ControlsWait.Result.ENABLE -> {
                accessibilityTimedOut = false
                binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_disabled)
                binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                binding.txtAccessibilityWaitStatus.visibility = View.VISIBLE
                binding.txtAccessibilityWaitStatus.text = getString(R.string.a11y_wait_not_enabled)
                binding.txtAccessibilityWaitStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            ControlsWait.Result.IDLE -> {
                when {
                    connected -> {
                        accessibilityTimedOut = false
                        binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_connected)
                        binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                        binding.txtAccessibilityWaitStatus.visibility = View.GONE
                    }
                    enabled && accessibilityTimedOut -> {
                        binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_timeout)
                        binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                        binding.txtAccessibilityWaitStatus.visibility = View.VISIBLE
                        binding.txtAccessibilityWaitStatus.text = getString(R.string.a11y_wait_timeout)
                        binding.txtAccessibilityWaitStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                    }
                    else -> {
                        binding.txtAccessibilityStatus.text = getString(R.string.a11y_status_disabled)
                        binding.txtAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                    }
                }
            }
        }
    }

    private fun refreshEncryptionStatusUi() {
        val fullyEncrypted = prefs.isSecretsEncrypted
        val keystoreActive = prefs.isKeystoreEncryptionActive()
        val (textRes, colorRes) = when {
            fullyEncrypted -> R.string.encryption_status_active to R.color.accent_green
            keystoreActive -> R.string.encryption_status_partial to R.color.accent_amber
            else -> R.string.encryption_status_fallback to R.color.accent_amber
        }
        binding.txtEncryptionStatus.text = getString(textRes)
        binding.txtEncryptionStatus.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun refreshPermissionStatuses() {
        updateAccessibilityStatusUi()
        val overlayOk = Settings.canDrawOverlays(this)
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        binding.txtOverlayStatus.text =
            if (overlayOk) "Display Over Other Apps (Overlay): Enabled ✅" else "Display Over Other Apps (Overlay): Disabled ❌"
        binding.txtOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (overlayOk) R.color.accent_green else R.color.accent_amber)
        )

        binding.txtMicStatus.text =
            if (micOk) "Microphone (Voice): Enabled ✅" else "Microphone (Voice): Disabled ❌"
        binding.txtMicStatus.setTextColor(
            ContextCompat.getColor(this, if (micOk) R.color.accent_green else R.color.accent_amber)
        )

        val shizukuOk = ShizukuBridge.hasPermission()
        binding.txtShizukuStatus.text = ShizukuBridge.statusLabel()
        binding.txtShizukuStatus.setTextColor(
            ContextCompat.getColor(this, if (shizukuOk) R.color.accent_green else R.color.text_secondary)
        )

        val notifOk = SkydiveNotificationListener.isConnected() ||
            SkydiveNotificationListener.isEnabledInSettings(this)
        binding.txtNotifListenerStatus.text =
            if (notifOk) "Notification Access (MCP/Agent): Enabled ✅" else "Notification Access (MCP/Agent): Disabled"
        binding.txtNotifListenerStatus.setTextColor(
            ContextCompat.getColor(this, if (notifOk) R.color.accent_green else R.color.text_secondary)
        )
        refreshSkillsCount()
    }

    private fun observeMcpAndVirtualDisplay() {
        lifecycleScope.launch {
            LocalMcpServer.state.collect { mcp ->
                binding.txtMcpStatus.text = if (mcp.isRunning) {
                    "🟢 Running: ${mcp.endpointUrl} (requests: ${mcp.requestCount})"
                } else {
                    mcp.lastClientLog
                }
                binding.txtMcpStatus.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (mcp.isRunning) R.color.accent_green else R.color.text_secondary
                    )
                )
            }
        }
        lifecycleScope.launch {
            VirtualDisplayController.state.collect { vd ->
                binding.txtVirtualDisplayStatus.text = vd.statusText
                binding.txtVirtualDisplayStatus.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (vd.isActive) R.color.accent_green else R.color.text_secondary
                    )
                )
            }
        }
    }

    private fun runTypedCommand() {
        val cmd = binding.edtTestCommand.text.toString().trim()
        if (cmd.isNotBlank()) {
            AgentOrchestrator.executeCommand(this, cmd)
        } else {
            Toast.makeText(this, "Type a command first or tap \"🎙️ Speak\"", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** حقل إدخال موحّد داخل الحوارات: خلفية داكنة مستديرة ونص واضح وارتفاع مريح. */
    private fun styledInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
        setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        setBackgroundResource(R.drawable.bg_input_box)
        textSize = 13f
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun showLocalModelPickerDialog() {
        val presets = ModelCatalog.allPresets
        val labels = presets.map { p ->
            val downloaded = if (ModelDownloadManager.isPresetDownloaded(this, p)) "✅ Downloaded" else "⬇️ ${p.approxSizeLabel}"
            val star = if (p.id == selectedPreset.id) "⭐ " else ""
            "$star${p.displayName}\n$downloaded · ${p.subtitle}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select Local Model (${presets.size} presets)")
            .setItems(labels) { _, idx ->
                selectPreset(presets[idx])
                Toast.makeText(this, "Selected: ${presets[idx].displayName}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showBackendModePickerDialog() {
        val modes = LocalBackendMode.values()
        val labels = modes.map { it.labelAr }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Local Compute Backend")
            .setItems(labels) { _, idx ->
                val chosen = modes[idx]
                prefs.localBackendMode = chosen.id
                refreshBackendButtonLabel()
                Toast.makeText(this, "Selected backend: ${chosen.labelAr}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSkillsManagerDialog() {
        val skills = SkillMemoryStore.loadAll(this)
        if (skills.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Learned Skills (0)")
                .setMessage("No learned skills yet. Any command the agent solves will be saved here automatically — or import a SKILL.md file!")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val items = skills.map { s ->
            val icon = if (s.kind == com.localskydive.agent.memory.LearnedSkill.KIND_INSTANT) "⚡" else "📖"
            val status = if (s.disabled) "🚫 Disabled" else "✅ Active"
            val ratePct = (s.successRate * 100).toInt()
            "$icon \"${s.originalPhrase}\" ($status · success $ratePct% · ×${s.usesCount} · rev ${s.revision})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Manage Skills (${skills.size})")
            .setItems(items) { _, idx ->
                val target = skills[idx]
                val toggleLabel = if (target.disabled) "✅ Enable Skill" else "🚫 Disable Skill"
                val detail = buildString {
                    appendLine("Kind: ${target.kind} · Source: ${target.source}")
                    appendLine("Success: ${target.successCount} | Failures: ${target.failureCount} (${(target.successRate * 100).toInt()}%)")
                    if (target.appPackage.isNotBlank()) appendLine("App: ${target.appPackage}")
                    if (target.lastResultNote.isNotBlank()) appendLine("Last result: ${target.lastResultNote}")
                    if (target.playbookHint.isNotBlank()) appendLine("\nPlaybook:\n${target.playbookHint}")
                }
                AlertDialog.Builder(this)
                    .setTitle(target.originalPhrase)
                    .setMessage(detail)
                    .setPositiveButton(toggleLabel) { _, _ ->
                        SkillMemoryStore.setDisabled(this, target.normalizedPhrase, !target.disabled)
                        refreshSkillsCount()
                        showSkillsManagerDialog()
                    }
                    .setNeutralButton("📤 Export SKILL.md") { _, _ ->
                        val slug = SkillMarkdownCodec.slugify(target.originalPhrase)
                        val res = AndroidToolBox(this).writeRawDocument(
                            "skill_$slug.md",
                            SkillMarkdownCodec.toSkillMarkdown(target)
                        )
                        Toast.makeText(this, res.output, Toast.LENGTH_LONG).show()
                    }
                    .setNegativeButton("🗑️ Delete") { _, _ ->
                        SkillMemoryStore.deleteSkill(this, target.normalizedPhrase)
                        refreshSkillsCount()
                        Toast.makeText(this, "Skill deleted", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showLongTermMemoryManagerDialog() {
        val (facts, relations) = LongTermMemoryStore.loadData(this)
        val preview = buildString {
            appendLine("Facts (${facts.size}) | Relations (${relations.size})")
            appendLine()
            if (facts.isEmpty() && relations.isEmpty()) {
                append("Long-term memory is currently empty.")
            } else {
                facts.take(15).forEach { f ->
                    appendLine("• [${f.category.name}] ${f.content}")
                }
                if (relations.isNotEmpty()) {
                    appendLine("\nRelations:")
                    relations.take(15).forEach { r ->
                        appendLine("• ${r.subject} --[${r.predicate}]--> ${r.obj}")
                    }
                }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("🕸️ Long-Term Memory")
            .setMessage(preview)
            .setPositiveButton("➕ Add Preference / Fact") { _, _ ->
                val input = styledInput("e.g. Prefer dark mode when opening apps")
                AlertDialog.Builder(this)
                    .setTitle("Add to Long-Term Memory")
                    .setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        val text = input.text.toString().trim()
                        if (text.isNotBlank()) {
                            LongTermMemoryStore.rememberFact(this, text, MemoryCategory.PREFERENCE)
                            Toast.makeText(this, "Saved to long-term memory ✅", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNeutralButton("🗑️ Clear All") { _, _ ->
                LongTermMemoryStore.clearAll(this)
                Toast.makeText(this, "Long-term memory cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showExternalMcpManagerDialog() {
        val servers = ExternalMcpClient.loadServers(this)
        val cachedTools = ExternalMcpClient.loadCachedTools(this)
        val labels = if (servers.isEmpty()) {
            arrayOf("No external servers added yet — tap \"➕ Add Server\"")
        } else {
            servers.map { s ->
                val tCount = cachedTools.count { it.serverId == s.id }
                val st = if (s.enabled) "🟢" else "⚪"
                "$st ${s.name} ($tCount tools)\n${s.url}"
            }.toTypedArray()
        }

        AlertDialog.Builder(this)
            .setTitle("🌐 External MCP Servers (${servers.size})")
            .setItems(labels) { _, idx ->
                if (servers.isEmpty()) return@setItems
                val srv = servers[idx]
                AlertDialog.Builder(this)
                    .setTitle(srv.name)
                    .setMessage("URL: ${srv.url}\nStatus: ${if (srv.enabled) "Enabled" else "Disabled"}")
                    .setPositiveButton("🔍 Test & Fetch Tools") { _, _ ->
                        lifecycleScope.launch {
                            val res = ExternalMcpClient.discoverTools(srv)
                            res.onSuccess { tools ->
                                ExternalMcpClient.refreshAllTools(this@MainActivity)
                                Toast.makeText(
                                    this@MainActivity,
                                    "✅ Fetched ${tools.size} tools from ${srv.name}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }.onFailure { err ->
                                Toast.makeText(
                                    this@MainActivity,
                                    "❌ Connection failed: ${err.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNeutralButton(if (srv.enabled) "Disable" else "Enable") { _, _ ->
                        val updated = servers.map {
                            if (it.id == srv.id) it.copy(enabled = !it.enabled) else it
                        }
                        ExternalMcpClient.saveServers(this, updated)
                        lifecycleScope.launch { ExternalMcpClient.refreshAllTools(this@MainActivity) }
                        showExternalMcpManagerDialog()
                    }
                    .setNegativeButton("🗑️ Delete") { _, _ ->
                        val updated = servers.filterNot { it.id == srv.id }
                        ExternalMcpClient.saveServers(this, updated)
                        lifecycleScope.launch { ExternalMcpClient.refreshAllTools(this@MainActivity) }
                        Toast.makeText(this, "Deleted ${srv.name}", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .setPositiveButton("➕ Add Server") { _, _ ->
                showAddExternalMcpDialog()
            }
            .setNeutralButton("🔄 Refresh Tools") { _, _ ->
                lifecycleScope.launch {
                    val all = ExternalMcpClient.refreshAllTools(this@MainActivity)
                    Toast.makeText(this@MainActivity, "Refreshed ${all.size} MCP tools ✅", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showAddExternalMcpDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val edtName = styledInput("Name (e.g. my-pc-mcp)")
        val edtUrl = styledInput("URL (e.g. http://192.168.1.50:8765/mcp)")
        val edtToken = styledInput("Bearer Token (optional)")
        box.addView(edtName)
        box.addView(
            edtUrl,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        box.addView(
            edtToken,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )

        AlertDialog.Builder(this)
            .setTitle("Add External MCP Server")
            .setView(box)
            .setPositiveButton("Add & Test") { _, _ ->
                val name = edtName.text.toString().trim()
                val url = edtUrl.text.toString().trim()
                val token = edtToken.text.toString().trim()
                if (name.isBlank() || url.isBlank()) {
                    Toast.makeText(this, "Enter both name and URL", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val srv = ExternalMcpServer(name = name, url = url, authToken = token, enabled = true)
                val list = ExternalMcpClient.loadServers(this)
                list.add(srv)
                ExternalMcpClient.saveServers(this, list)
                lifecycleScope.launch {
                    val res = ExternalMcpClient.discoverTools(srv)
                    ExternalMcpClient.refreshAllTools(this@MainActivity)
                    res.onSuccess { tools ->
                        Toast.makeText(this@MainActivity, "✅ Added and fetched ${tools.size} tools", Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "Saved, but connection failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ===== Freedive Phase 1 — Default Digital Assistant =====

    private fun openDefaultAssistantSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                Toast.makeText(this, "Select LocalSkydive as your Digital Assistant app", Toast.LENGTH_LONG).show()
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: Exception) {
            }
        }
        Toast.makeText(this, getString(R.string.default_assistant_open_failed), Toast.LENGTH_LONG).show()
    }

    // ===== Freedive Phase 6 — Browser OAuth (ChatGPT · OpenRouter) + Gemini Nano =====

    private fun refreshAuthUi() {
        val busy = oauthJob?.isActive == true
        val chatGpt = prefs.chatGptSignedIn()
        val openRouter = prefs.openRouterOAuthKey.isNotBlank()
        binding.btnOAuthCancel.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnOAuthSignOut.visibility = if (!busy && (chatGpt || openRouter || prefs.hasChatGptRegistration())) View.VISIBLE else View.GONE
        binding.txtOAuthStatus.text = when {
            busy -> getString(R.string.auth_waiting_browser)
            chatGpt && openRouter -> "Connected: ChatGPT & OpenRouter (encrypted on device)"
            chatGpt -> "Connected: ChatGPT OAuth (store=false · encrypted on device)"
            openRouter -> "Connected: OpenRouter temporary key (encrypted on device)"
            prefs.hasChatGptRegistration() -> "Not signed in (saved ChatGPT client registration present)"
            nanoAvailability == NanoAvailability.READY -> "Gemini Nano (ML Kit system model) is ready."
            else -> "No OAuth account connected."
        }
    }

    private fun startChatGptSignIn() {
        if (oauthJob?.isActive == true) {
            Toast.makeText(this, "Sign-in already in progress — complete it in your browser.", Toast.LENGTH_SHORT).show()
            return
        }
        if (prefs.hasChatGptRegistration()) {
            AlertDialog.Builder(this)
                .setTitle("Sign in with ChatGPT")
                .setMessage(
                    "A previous ChatGPT app registration is saved on this device. If you saw an HTTP 400 error or want to use a different account, choose \"New sign-in\" to reset it."
                )
                .setPositiveButton("New sign-in (reset old link)") { _, _ ->
                    launchChatGptSignIn(newAccount = true)
                }
                .setNeutralButton("Continue with saved link") { _, _ ->
                    launchChatGptSignIn(newAccount = false)
                }
                .setNegativeButton(getString(R.string.auth_cancel), null)
                .show()
            return
        }
        launchChatGptSignIn(newAccount = false)
    }

    private fun launchChatGptSignIn(newAccount: Boolean) {
        oauthJob = lifecycleScope.launch {
            refreshAuthUi()
            val outcome = try {
                ChatGptOAuthClient().signIn(this@MainActivity, prefs, newAccount = newAccount)
            } catch (e: Exception) {
                AuthOutcome.Failure("Sign-in failed (${e.javaClass.simpleName})")
            }
            when (outcome) {
                is AuthOutcome.Success -> {
                    prefs.useExternalApi = true
                    prefs.externalBaseUrl = ChatGptResponses.RESPONSES_URL
                    prefs.externalSendVision = true
                    if (outcome.model.isNotBlank()) prefs.externalModelName = outcome.model
                    applyModeUi(true)
                    binding.txtVlmHealth.text = "Signed in to ChatGPT Responses ✅"
                    binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_green))
                    Toast.makeText(this@MainActivity, "Signed in to ChatGPT ✅", Toast.LENGTH_LONG).show()
                }
                is AuthOutcome.Failure -> {
                    binding.txtVlmHealth.text = outcome.message
                    binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                    Toast.makeText(this@MainActivity, outcome.message, Toast.LENGTH_LONG).show()
                }
                AuthOutcome.Cancelled -> Toast.makeText(this@MainActivity, "Sign-in cancelled", Toast.LENGTH_SHORT).show()
            }
            refreshAuthUi()
        }
    }

    private fun startOpenRouterSignIn() {
        if (oauthJob?.isActive == true) {
            Toast.makeText(this, "Sign-in already in progress — complete it in your browser.", Toast.LENGTH_SHORT).show()
            return
        }
        oauthJob = lifecycleScope.launch {
            refreshAuthUi()
            val outcome = try {
                OpenRouterOAuthClient().signIn(this@MainActivity, prefs)
            } catch (e: Exception) {
                AuthOutcome.Failure("Sign-in failed (${e.javaClass.simpleName})")
            }
            when (outcome) {
                is AuthOutcome.Success -> {
                    prefs.useExternalApi = true
                    prefs.externalBaseUrl = OpenRouterOAuth.API_BASE
                    prefs.externalSendVision = true
                    if (outcome.model.isNotBlank()) prefs.externalModelName = outcome.model
                    applyModeUi(true)
                    binding.txtVlmHealth.text = "Signed in to OpenRouter ✅"
                    binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_green))
                    Toast.makeText(this@MainActivity, "Signed in to OpenRouter ✅", Toast.LENGTH_LONG).show()
                }
                is AuthOutcome.Failure -> {
                    binding.txtVlmHealth.text = outcome.message
                    binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                    Toast.makeText(this@MainActivity, outcome.message, Toast.LENGTH_LONG).show()
                }
                AuthOutcome.Cancelled -> Toast.makeText(this@MainActivity, "Sign-in cancelled", Toast.LENGTH_SHORT).show()
            }
            refreshAuthUi()
        }
    }

    private fun selectGeminiNano() {
        if (oauthJob?.isActive == true) return
        oauthJob = lifecycleScope.launch {
            try {
                binding.txtVlmHealth.text = "⏳ Checking Gemini Nano (ML Kit) availability…"
                binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue_soft))
                val availability = try {
                    withContext(Dispatchers.IO) { GeminiNanoClient().checkAvailability() }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AgentOrchestrator.logEvent("❌ [Gemini Nano] Availability check failed: ${t.javaClass.simpleName}: ${t.message}")
                    val errMsg = "❌ Gemini Nano check failed (${t.javaClass.simpleName})"
                    nanoAvailability = NanoAvailability.UNKNOWN
                    binding.txtVlmHealth.text = errMsg
                    binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                    Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
                    return@launch
                }
                nanoAvailability = availability
                val message = when (availability) {
                    NanoAvailability.READY -> "💫 Gemini Nano (system model) is ready ✅"
                    else -> "Gemini Nano unavailable (${availability.name})"
                }
                if (availability == NanoAvailability.READY) {
                    prefs.useExternalApi = true
                    prefs.externalBaseUrl = GeminiNanoClient.BASE_URL
                    prefs.externalModelName = GeminiNanoClient.MODEL_NAME
                    prefs.externalSendVision = false
                    applyModeUi(true)
                }
                binding.txtVlmHealth.text = message
                binding.txtVlmHealth.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (availability == NanoAvailability.READY) R.color.accent_green else R.color.accent_amber
                    )
                )
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                refreshAuthUi()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AgentOrchestrator.logEvent("❌ [Gemini Nano] Selection error: ${t.javaClass.simpleName}: ${t.message}")
                val errMsg = "❌ Gemini Nano error (${t.javaClass.simpleName})"
                nanoAvailability = NanoAvailability.UNKNOWN
                binding.txtVlmHealth.text = errMsg
                binding.txtVlmHealth.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_amber))
                Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showSignOutDialog() {
        val choices = mutableListOf<Pair<String, Int>>()
        if (prefs.chatGptSignedIn()) choices += "Sign out of ChatGPT (revoke session)" to 1
        if (prefs.hasChatGptRegistration()) choices += "Reset saved ChatGPT registration (start fresh)" to 2
        if (prefs.openRouterOAuthKey.isNotBlank()) choices += "Sign out of OpenRouter (delete temporary key)" to 3
        if (choices.isEmpty()) {
            Toast.makeText(this, "No OAuth account connected.", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Sign out")
            .setItems(choices.map { it.first }.toTypedArray()) { dialog, which ->
                dialog.dismiss()
                when (choices[which].second) {
                    1 -> performSignOut(chatGpt = true)
                    2 -> {
                        val wasChatGpt = prefs.useExternalApi && ChatGptResponses.isResponsesBase(prefs.externalBaseUrl)
                        prefs.clearChatGptRegistration()
                        if (wasChatGpt) {
                            prefs.useExternalApi = false
                            applyModeUi(false)
                        }
                        Toast.makeText(this, "Saved ChatGPT registration cleared.", Toast.LENGTH_LONG).show()
                        refreshAuthUi()
                    }
                    else -> performSignOut(chatGpt = false)
                }
            }
            .setNegativeButton(getString(R.string.auth_cancel), null)
            .show()
    }

    private fun performSignOut(chatGpt: Boolean) {
        oauthJob = lifecycleScope.launch {
            val activeWasTarget = if (chatGpt) {
                prefs.useExternalApi && ChatGptResponses.isResponsesBase(prefs.externalBaseUrl)
            } else {
                prefs.useExternalApi && prefs.externalBaseUrl.contains("openrouter.ai", ignoreCase = true)
            }
            try {
                withContext(Dispatchers.IO) {
                    if (chatGpt) ChatGptOAuthClient().signOut(prefs) else OpenRouterOAuthClient().signOut(prefs)
                }
            } catch (_: Exception) {
            }
            if (activeWasTarget) {
                prefs.useExternalApi = false
                applyModeUi(false)
            }
            Toast.makeText(this@MainActivity, "Signed out and local tokens cleared.", Toast.LENGTH_LONG).show()
            refreshAuthUi()
        }
    }

    // ===== Freedive Phase 7 — Live & Realtime Sessions =====

    private fun refreshLiveUi() {
        val realtimeOn = prefs.liveRealtimeEnabled
        val liveOn = prefs.liveSessionsEnabled
        val hasToken = isValidLiveToken(prefs.liveToken())
        val active = LiveCallService.active
        binding.txtLiveSessionStatus.text = buildString {
            append("Realtime WS: ")
            append(if (realtimeOn) "ON" else "Off")
            if (realtimeOn && !hasToken) append(" (needs OpenAI key)")
            append(" · Live WebRTC: ")
            append(if (liveOn) "ON" else "Off")
            if (liveOn && !hasToken) append(" (needs OpenAI key)")
            append(" · Session: ")
            append(if (active) "Active 🔴" else "Idle")
        }
        binding.btnLiveSessionToggle.text = getString(
            if (active) R.string.live_end_session else R.string.live_start_session
        )
        binding.btnLiveSessionToggle.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (active) R.color.accent_red_deep else R.color.bg_input)
        )
    }

    private fun startLiveSessionFlow() {
        if (!prefs.liveSessionsEnabled) {
            Toast.makeText(this, "Enable \"Live Call Sessions (GPT-Live WebRTC)\" first.", Toast.LENGTH_LONG).show()
            return
        }
        if (!isValidLiveToken(prefs.liveToken())) {
            Toast.makeText(this, "Add an OpenAI API key or sign in with ChatGPT first.", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            liveMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        launchLiveProjectionConsent()
    }

    private fun launchLiveProjectionConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            Toast.makeText(this, "Screen capture is unavailable on this device.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            liveProjectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (_: Exception) {
            Toast.makeText(this, "Could not request screen sharing permission.", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshStepReviewUi() {
        val mode = StepReviewPolicy.normalizeMode(prefs.stepReviewMode)
        fun style(btn: androidx.appcompat.widget.AppCompatButton, selected: Boolean) {
            btn.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (selected) R.color.accent_green else R.color.bg_input)
            )
            btn.setTextColor(
                ContextCompat.getColor(this, if (selected) R.color.bg_primary else R.color.text_primary)
            )
        }
        style(binding.btnStepReviewOff, mode == StepReviewMode.OFF)
        style(binding.btnStepReviewQuick, mode == StepReviewMode.QUICK)
        style(binding.btnStepReviewStrict, mode == StepReviewMode.STRICT)
        binding.txtStepReviewModeStatus.text = when (mode) {
            StepReviewMode.OFF -> "Current: Off (no step review prompts)"
            StepReviewMode.QUICK -> "Current: Quick (review typing, drag, drawing, long press, delete keys)"
            StepReviewMode.STRICT -> "Current: Strict (review every interactive step before executing)"
        }
    }

    private fun refreshInkStyleUi() {
        val style = prefs.inkStyleDefaultStyle
        fun paint(btn: androidx.appcompat.widget.AppCompatButton, selected: Boolean) {
            btn.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (selected) R.color.accent_green else R.color.bg_input)
            )
            btn.setTextColor(
                ContextCompat.getColor(this, if (selected) R.color.bg_primary else R.color.text_primary)
            )
        }
        paint(binding.btnInkStyleDefault, style == InkStyle.DEFAULT)
        paint(binding.btnInkStyleFine, style == InkStyle.FINE)
        paint(binding.btnInkStyleBold, style == InkStyle.BOLD)
    }

    /**
     * v2.2.0 — Thinking Brain v3 & On-Device Studios launcher card added at the top of Settings.
     * Opens Document & OCR Studio, Skills Library (SKILL.md), Managed MCP Hub,
     * Personal Context Vault, and Rootless Linux & Python Sandbox (PRoot).
     */
    private fun installThinkingBrainStudiosCard() {
        val container = binding.tabSettingsView
        if (container.findViewWithTag<View>("card_thinking_brain_studios") != null) return
        val dp = resources.displayMetrics.density
        fun Int.dpPx(): Int = (this * dp).toInt()

        val card = LinearLayout(this).apply {
            tag = "card_thinking_brain_studios"
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_dark)
            setPadding(14.dpPx(), 14.dpPx(), 14.dpPx(), 14.dpPx())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 12.dpPx()
            }
        }

        val title = TextView(this).apply {
            text = "🧠 Thinking Brain v3 & On-Device Studios"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue_soft))
        }
        val subtitle = TextView(this).apply {
            text = "Design live home screen widgets, and manage on-device OCR/Document models, reusable SKILL.md playbooks, managed MCP servers, encrypted personal vault, and the rootless ARM64 Linux/Python PRoot sandbox."
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            setPadding(0, 4.dpPx(), 0, 10.dpPx())
        }
        card.addView(title)
        card.addView(subtitle)

        val entries = listOf(
            "🧩 Describe-a-Widget (Live Home Screen Widgets)" to WidgetDesignerActivity::class.java,
            "📄 Document & OCR Studio (PDF · DOCX · Nuqta · PP-OCRv5)" to OcrStudioActivity::class.java,
            "🧠 Skills Library (SKILL.md & Auto-Learned Playbooks)" to SkillLibraryActivity::class.java,
            "🔌 Managed MCP Hub (Presets & Custom Servers)" to McpHubActivity::class.java,
            "🔐 Personal Context Vault (AES-GCM + Trace Redaction)" to PersonalVaultActivity::class.java,
            "🐧 Linux & Python Sandbox (Rootless ARM64 PRoot)" to SandboxStudioActivity::class.java
        )
        entries.forEachIndexed { idx, (label, activityClass) ->
            val btn = androidx.appcompat.widget.AppCompatButton(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this@MainActivity, R.color.bg_input)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = 6.dpPx()
                }
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, activityClass))
                }
            }
            card.addView(btn)
        }

        container.addView(card, 0)
    }

    companion object {
        private const val STATE_CONTROLS_DEADLINE = "controls_wait_deadline"
        private const val STATE_AWAITING_A11Y = "awaiting_a11y_return"
        private const val STATE_A11Y_TIMED_OUT = "a11y_timed_out"
        private const val CONTROLS_POLL_INTERVAL_MS = 250L
    }
}
