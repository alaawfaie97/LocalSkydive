package com.localskydive.agent.engine

import com.localskydive.agent.R

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.ViewConfiguration
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.localskydive.agent.accessibility.ListCollectStopReason
import com.localskydive.agent.accessibility.SecondaryUiTreeMerger
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.StateSummary
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.accessibility.WindowPolicy
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.ink.InkCanvasBaseline
import com.localskydive.agent.ink.InkCanvasStop
import com.localskydive.agent.ink.InkLine
import com.localskydive.agent.ink.InkOverlayController
import com.localskydive.agent.ink.InkStyle
import com.localskydive.agent.ink.inkCanvasStop
import com.localskydive.agent.ink.inkCanvasStopMessage
import com.localskydive.agent.live.RealtimeLiveController
import com.localskydive.agent.mcp.ExternalMcpClient
import com.localskydive.agent.mcp.ManagedMcpRegistry
import com.localskydive.agent.mcp.McpApprovalMode
import com.localskydive.agent.memory.AgentSkillLibrary
import com.localskydive.agent.memory.CachedDecision
import com.localskydive.agent.memory.DecisionCacheKey
import com.localskydive.agent.memory.DecisionCachePolicy
import com.localskydive.agent.memory.DecisionCacheStore
import com.localskydive.agent.memory.LearnedStep
import com.localskydive.agent.memory.LongTermMemoryStore
import com.localskydive.agent.memory.MemoryCategory
import com.localskydive.agent.memory.PersonalVaultStore
import com.localskydive.agent.memory.SkillMemoryStore
import com.localskydive.agent.memory.TaskLedger
import com.localskydive.agent.memory.TaskLedgerStore
import com.localskydive.agent.ocr.DeviceDocumentTool
import com.localskydive.agent.overlay.AnswerFollowUpContext
import com.localskydive.agent.overlay.EmailDraftOverlay
import com.localskydive.agent.overlay.FloatingAnswerOverlay
import com.localskydive.agent.overlay.FloatingOverlayService
import com.localskydive.agent.overlay.PointerOverlay
import com.localskydive.agent.overlay.SkydiveOverlays
import com.localskydive.agent.overlay.StepReviewOverlay
import com.localskydive.agent.overlay.TapIndicatorOverlay
import com.localskydive.agent.safety.HandoffReason
import com.localskydive.agent.safety.PromptInjectionSanitizer
import com.localskydive.agent.safety.SafetyGuard
import com.localskydive.agent.safety.TraceRedactor
import com.localskydive.agent.sandbox.CliHarnessBridge
import com.localskydive.agent.sandbox.ProotSandboxRunner
import com.localskydive.agent.sandbox.SandboxCommandPolicy
import com.localskydive.agent.sandbox.SandboxExporter
import com.localskydive.agent.tools.AndroidToolBox
import com.localskydive.agent.tools.EmailDraftParser
import com.localskydive.agent.tools.ShizukuBridge
import com.localskydive.agent.tools.WebResearchTool
import com.localskydive.agent.ui.AskUserBridge
import com.localskydive.agent.ui.AskUserPolicy
import com.localskydive.agent.ui.AskUserRequest
import com.localskydive.agent.ui.HandoffBridge
import com.localskydive.agent.ui.ItemPickerBridge
import com.localskydive.agent.ui.PickerRequest
import com.localskydive.agent.virtualdisplay.VirtualDisplayController
import com.localskydive.agent.voice.ContinuousVoiceSignals
import com.localskydive.agent.voice.TtsSpeaker
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ChatMessage(
    val command: String,
    val answer: String,
    val badge: String,
    val timestamp: String
)

/** Freedive Phase 3 — Agent lifecycle state (IDLE / RUNNING / PAUSED / WAITING_APPROVAL). */
enum class AgentRunState { IDLE, RUNNING, PAUSED, WAITING_APPROVAL }

/** Freedive Phase 3 — Pure Pause/Resume controller with epoch invalidation. */
class AgentPauseController {
    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    var epoch: Long = 0L
        private set

    @Synchronized
    fun requestPause(): Boolean {
        if (isPaused) return false
        isPaused = true
        epoch++
        return true
    }

    @Synchronized
    fun requestResume(): Boolean {
        if (!isPaused) return false
        isPaused = false
        epoch++
        return true
    }

    fun changedSince(observedEpoch: Long): Boolean = epoch != observedEpoch

    @Synchronized
    fun reset() {
        if (isPaused) {
            isPaused = false
            epoch++
        }
    }
}

data class AgentState(
    val isRunning: Boolean = false,
    val lastCommand: String = "",
    val statusBadge: String = "Ready",
    val answerText: String = "",
    val chatHistory: List<ChatMessage> = emptyList(),
    val logs: List<String> = emptyList(),
    val runState: AgentRunState = AgentRunState.IDLE
)

object AgentOrchestrator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var activeJob: Job? = null
    private val vlmClient = LocalVlmClient()
    private val decisionClient = GeminiDecisionClient()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(AgentState())
    val state: StateFlow<AgentState> = _state.asStateFlow()

    /** Freedive Phase 3 — Pause/Resume controller. */
    private val pauseController = AgentPauseController()

    fun isPaused(): Boolean = pauseController.isPaused

    fun togglePause(): Boolean {
        if (pauseController.isPaused) {
            requestResume()
            return false
        }
        requestPause()
        return pauseController.isPaused
    }

    fun requestPause(): Boolean {
        val cur = _state.value
        if (!cur.isRunning || !pauseController.requestPause()) return false
        pushState(
            runState = AgentRunState.PAUSED,
            badge = "⏸️ Paused",
            logEntry = "⏸️ Paused: planning/network/screenshots suspended — tap Resume to continue"
        )
        return true
    }

    fun requestResume(): Boolean {
        if (!pauseController.requestResume()) return false
        pushState(
            runState = AgentRunState.RUNNING,
            badge = "▶️ Resuming...",
            logEntry = "▶️ Resumed: recapturing screen and UI tree before continuing"
        )
        return true
    }

    private suspend fun awaitPauseIfNeeded(): Boolean {
        if (!pauseController.isPaused) return false
        while (pauseController.isPaused) {
            if (SafetyGuard.isCancelled()) return true
            delay(120L)
        }
        pushState(logEntry = "▶️ Resumed after pause — re-reading screen and re-planning")
        return true
    }

    /** Freedive Phase 2 — Follow-up question from the floating answer card. */
    fun executeFollowUp(context: Context, followUp: String): Boolean {
        val question = followUp.trim()
        if (question.isBlank()) return false
        val appCtx = context.applicationContext
        val prefs = AgentPreferences(appCtx)
        val prompt = AnswerFollowUpContext.buildPrompt(modelSignature(prefs)) ?: return false
        executeCommand(appCtx, question, followUpContext = prompt)
        return true
    }

    internal fun modelSignature(prefs: AgentPreferences): String =
        "${if (prefs.useExternalApi) "ext" else "loc"}|${prefs.activeBaseUrl()}|${prefs.activeModelName()}"

    fun clearChatHistory() {
        _state.value = _state.value.copy(
            answerText = "",
            chatHistory = emptyList()
        )
    }

    fun logEvent(entry: String) {
        pushState(logEntry = entry)
    }

    fun stopImmediately() {
        SafetyGuard.requestCancel()
        pauseController.reset()
        SpeculativeVoicePlanner.cancel()
        ItemPickerBridge.cancelActive()
        HandoffBridge.cancelActive()
        SkydiveAccessibilityService.instance?.cancelActiveGesture()
        SkydiveOverlays.clearAll()
        FloatingAnswerOverlay.close()
        EmailDraftOverlay.close()
        PointerOverlay.clear()
        InkOverlayController.clear()
        FloatingOverlayService.setTemporarilyHidden(false)
        TtsSpeaker.stop()
        activeJob?.cancel()
        activeJob = null
        pushState(
            isRunning = false,
            runState = AgentRunState.IDLE,
            badge = "Stopped",
            answer = "Execution cancelled immediately.",
            logEntry = "🛑 Agent stopped by user"
        )
    }

    fun runBenchmark(context: Context) {
        val appCtx = context.applicationContext
        val prefs = AgentPreferences(appCtx)
        activeJob?.cancel()
        SafetyGuard.resetCancel()
        activeJob = scope.launch {
            pushState(
                isRunning = true,
                command = "Benchmark Suite",
                badge = "🏁 Benchmarking...",
                answer = "",
                logEntry = "🏁 Running Benchmark Suite..."
            )
            val report = BenchmarkRunner.runSuite(appCtx) { line ->
                pushState(logEntry = line)
            }
            val summary = buildString {
                appendLine("Benchmark Results:")
                appendLine("• UI & SoM: Tree=${report.treeMs}ms | Shot=${report.screenshotMs}ms (${report.screenshotKb}KB)")
                appendLine("• Security & Guardrails: ${report.securityPassed}/${report.securityTotal} passed")
                appendLine("• Memory & SKILL.md: ${if (report.memoryPassed) "✅ Passed" else "⚠️ Failed"} (${report.memoryLatencyMs}ms)")
                appendLine("• Engine: ${report.llmSummary}")
                append("• ${report.deltaSummary} (saved to benchmark_report.md)")
            }
            finishWithAnswer(
                appCtx,
                prefs,
                badge = "🏁 Benchmark Done",
                answer = summary,
                logEntry = "✅ Benchmark suite completed"
            )
        }
    }

    suspend fun executeCommandAndWait(
        context: Context,
        command: String,
        timeoutMs: Long = 90_000L
    ): String = withContext(Dispatchers.Main.immediate) {
        executeCommand(context, command)
        val job = activeJob
        if (job != null) {
            withTimeoutOrNull(timeoutMs) {
                job.join()
            }
        }
        val cur = _state.value
        cur.answerText.ifBlank { cur.chatHistory.firstOrNull()?.answer.orEmpty() }
            .ifBlank { cur.statusBadge }
    }

    fun runSelfTest(context: Context) {
        val appCtx = context.applicationContext
        val prefs = AgentPreferences(appCtx)
        val isExt = prefs.useExternalApi
        val baseUrl = prefs.activeBaseUrl()
        val model = prefs.activeModelName()
        val apiKey = prefs.activeApiKey()
        val modeLabel = if (isExt) "Cloud ($model)" else "Local NPU ($model)"

        activeJob?.cancel()
        activeJob = scope.launch {
            pushState(
                isRunning = true,
                badge = "🧪 Self-Test...",
                logEntry = "=== 🧪 Starting Self-Test ($modeLabel) ==="
            )

            val service = SkydiveAccessibilityService.instance
            if (service == null) {
                pushState(logEntry = "❌ Accessibility Service: Disabled")
            } else {
                val t0 = System.currentTimeMillis()
                val snap = service.captureScreenSnapshot()
                val treeMs = System.currentTimeMillis() - t0
                pushState(logEntry = "✅ UI Tree: ${treeMs}ms (${snap.elements.size} elements · ${snap.screenWidth}x${snap.screenHeight})")

                val s0 = System.currentTimeMillis()
                val b64 = service.captureScreenshotBase64(maxWidth = 540, jpegQuality = 65)
                val shotMs = System.currentTimeMillis() - s0
                if (b64 != null) {
                    val kb = (b64.length * 3 / 4) / 1024
                    pushState(logEntry = "✅ Screenshot: ${shotMs}ms (${kb} KB JPEG)")
                } else {
                    pushState(logEntry = "❌ Screenshot: Capture failed after ${shotMs}ms")
                }
            }

            pushState(logEntry = "🔧 Shizuku: ${ShizukuBridge.statusLabel()}")
            pushState(logEntry = "🧠 Auto-learned skills: ${SkillMemoryStore.count(appCtx)}")

            val geminiKey = prefs.resolvedGeminiKey()
            if (prefs.useTurboDecision || geminiKey.isNotBlank()) {
                val decPing = decisionClient.pingDecisionSpeed(geminiKey)
                pushState(logEntry = decPing)
            }

            val health = vlmClient.checkHealth(baseUrl, apiKey, isExt)
            pushState(logEntry = if (health.reachable) "✅ Health: ${health.details}" else "❌ Health: ${health.details}")

            if (health.reachable || isExt) {
                val pingRes = vlmClient.pingModelSpeed(
                    baseUrl,
                    model,
                    apiKey,
                    isExt,
                    thinkingLevelId = prefs.thinkingLevelFor(model)
                )
                pushState(logEntry = pingRes)
            } else {
                pushState(logEntry = "ℹ️ To start local engine: tap '▶️ Start Local Engine' in Settings.")
            }

            pushState(
                isRunning = false,
                badge = "Self-Test Done",
                logEntry = "=== Self-Test Complete ==="
            )
        }
    }

    fun executeCommand(context: Context, command: String, followUpContext: String = "") {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return

        if (SafetyGuard.isStopCommand(trimmed)) {
            stopImmediately()
            return
        }

        val appCtx = context.applicationContext
        val service = SkydiveAccessibilityService.instance
        if (service == null) {
            pushState(
                isRunning = false,
                runState = AgentRunState.IDLE,
                command = trimmed,
                badge = "Permission required",
                answer = "Please enable the Accessibility Service first.",
                logEntry = "❌ Accessibility Service is not enabled"
            )
            return
        }

        // Freedive Phases 2/3/4/5 — Reset overlays and pause state on each new run.
        FloatingAnswerOverlay.close()
        EmailDraftOverlay.close()
        PointerOverlay.clear()
        InkOverlayController.clear()
        pauseController.reset()

        activeJob?.cancel()
        SafetyGuard.resetCancel()
        TtsSpeaker.init(appCtx)

        val prefs = AgentPreferences(appCtx)
        val fastPath = FastPathRouter(appCtx)
        val toolBox = AndroidToolBox(appCtx)
        val speculativeFirst = if (followUpContext.isBlank()) {
            SpeculativeVoicePlanner.takePreparedForCommand(trimmed, prefs)
        } else {
            SpeculativeVoicePlanner.cancel()
            null
        }

        activeJob = scope.launch {
            RunJournal.begin(appCtx, trimmed, prefs)
            val traceRunId = RunTrace.begin(appCtx, trimmed, prefs)
            pushState(
                isRunning = true,
                command = trimmed,
                badge = "Running...",
                answer = "",
                logEntry = "🎙️ Command: \"$trimmed\""
            )

            // 1) Check Auto-Learned Skill Memory first (Instant <50ms replay OR Playbook guidance!)
            var learnedPlaybookHint: String? = null
            var matchedSkillNorm: String? = null
            if (prefs.autoLearnEnabled) {
                val learned = SkillMemoryStore.findMatch(appCtx, trimmed, service.currentPackageName)
                if (learned != null) {
                    matchedSkillNorm = learned.normalizedPhrase
                    if (learned.kind == com.localskydive.agent.memory.LearnedSkill.KIND_INSTANT && learned.steps.isNotEmpty()) {
                        val t0 = System.currentTimeMillis()
                        val outputs = mutableListOf<String>()
                        var replayAllOk = true
                        for (step in learned.steps) {
                            if (SafetyGuard.isCancelled()) return@launch
                            val resText = replayLearnedStep(toolBox, step, prefs.safetyGuardEnabled)
                            if (resText.startsWith("Error", true) ||
                                resText.startsWith("Blocked", true) ||
                                resText.startsWith("Failed", true) ||
                                resText.contains("not found", true)
                            ) {
                                replayAllOk = false
                            }
                            outputs.add(resText)
                        }
                        val ms = System.currentTimeMillis() - t0
                        val summary = outputs.joinToString("\n").ifBlank { "تم تنفيذ المهارة المتعلّمة." }
                        SkillMemoryStore.recordOutcome(
                            appCtx,
                            learned.normalizedPhrase,
                            succeeded = replayAllOk,
                            note = "Instant replay ${ms}ms"
                        )
                        finishWithAnswer(
                            appCtx,
                            prefs,
                            badge = "⚡ Instant Skill · ${ms}ms",
                            answer = summary,
                            logEntry = "⚡ [Instant Skill #${learned.usesCount} · rev ${learned.revision} · ${ms}ms] $summary"
                        )
                        return@launch
                    } else if (learned.playbookHint.isNotBlank() || learned.steps.isNotEmpty()) {
                        val hint = learned.playbookHint.ifBlank {
                            SkillMemoryStore.buildPlaybookHint(learned.steps)
                        }
                        val learnedTaskType = learned.taskType.ifBlank { SkillMemoryStore.detectTaskType(learned.originalPhrase) }
                        // SkillMemoryStore: for remove_friend, append the two caveats (never «Find friends»;
                        // long_press the RESULT ROW not the search field) so an old saved hint is unambiguous.
                        learnedPlaybookHint = SkillMemoryStore.withPlaybookNotes(hint, learnedTaskType)
                        val ratePct = (learned.successRate * 100).toInt()
                        pushState(logEntry = "📖 [Playbook متعلّم #${learned.usesCount} · نسبة النجاح $ratePct%] تطبيق المسار المحفوظ: ${hint.take(160)}")
                    }
                }
            }

            // 1.5) Optional Virtual Display background execution mode
            val goalIsRemoveFriendEarly = LocalVlmClient.isRemoveFriendCommand(trimmed) ||
                SkillMemoryStore.detectTaskType(trimmed) == "remove_friend"
            var vdActive = false
            if (prefs.useVirtualDisplay && !goalIsRemoveFriendEarly) {
                if (ShizukuBridge.hasPermission()) {
                    val vdStart = VirtualDisplayController.start(appCtx)
                    if (vdStart.isSuccess) {
                        vdActive = true
                        pushState(logEntry = "🖥️ Virtual Display enabled (#${VirtualDisplayController.displayId}) — you can use your phone freely")
                    } else {
                        pushState(logEntry = "⚠️ Could not start Virtual Display (${vdStart.exceptionOrNull()?.message}) — continuing on main screen")
                    }
                } else {
                    pushState(logEntry = "⚠️ Virtual Display requires Shizuku — continuing on main screen")
                }
            }

            // 2) Try deterministic Fast Path (skipped in Virtual Display mode so apps stay off the real screen)
            if (!vdActive) {
                val fast = fastPath.tryHandle(trimmed, service, prefs.safetyGuardEnabled)
                if (fast.handled && !fast.continueWithVlm) {
                    finishWithAnswer(
                        appCtx,
                        prefs,
                        badge = fast.badge.ifBlank { "⚡ Fast Path · ${fast.latencyMs}ms" },
                        answer = fast.message,
                        logEntry = "⚡ [Fast Path · ${fast.latencyMs}ms] ${fast.message}"
                    )
                    return@launch
                }

                if (fast.handled && fast.continueWithVlm) {
                    pushState(
                        isRunning = true,
                        command = trimmed,
                        badge = "⚡ Fast Step",
                        answer = fast.message,
                        logEntry = "⚡ [Fast Step · ${fast.latencyMs}ms] ${fast.message}"
                    )

                    delay(1500L)
                    if (SafetyGuard.isCancelled()) return@launch

                    if (fast.autoTapSendButton) {
                        var sent = false
                        for (attempt in 1..4) {
                            if (SafetyGuard.isCancelled()) return@launch
                            if (service.tapSendButtonIfVisible()) {
                                sent = true
                                break
                            }
                            delay(500L)
                        }
                        if (sent) {
                            finishWithAnswer(
                                appCtx,
                                prefs,
                                badge = "⚡ Sent",
                                answer = "Message sent via WhatsApp successfully ✅",
                                logEntry = "✅ [Fast Send] تم النقر على زر الإرسال في واتساب"
                            )
                            return@launch
                        } else {
                            pushState(logEntry = "ℹ️ لم يظهر زر الإرسال تلقائياً — جاري الاستعانة بالنموذج...")
                        }
                    }
                }
            }

            // 3) Autonomous Universal Tool-Calling + Vision ReAct Loop
            val isExt = prefs.useExternalApi
            val baseUrl = prefs.activeBaseUrl()
            val modelName = prefs.activeModelName()
            val apiKey = prefs.activeApiKey()
            val sendVision = prefs.activeSendVision()
            val shizukuReady = prefs.shizukuToolsEnabled && ShizukuBridge.hasPermission()
            val geminiKeyForDecision = prefs.resolvedGeminiKey()
            val turboEnabled = prefs.useTurboDecision && geminiKeyForDecision.isNotBlank()
            val tag = if (isExt) "🌐 $modelName" else "🧠 $modelName"
            val thinkingLevelId = prefs.thinkingLevelFor(modelName)
            val thinkingSpec = ThinkingPolicy.plan(baseUrl, modelName, isExt, thinkingLevelId)

            pushState(
                logEntry = "ℹ️ المتابعة عبر $tag (Vision=${if (sendVision) "ON" else "OFF"}, TurboDecision=${if (turboEnabled) "ON ⚡" else "OFF"}, Shizuku=${if (shizukuReady) "ON" else "OFF"}, ${thinkingSpec.logLabel()})"
            )

            // Continuity between commands: a follow-up command restores the persisted Task Ledger,
            // whereas a fresh file-selection command wipes any stale ledger so pick_items runs cleanly first.
            val restoredLedger = if (TaskLedgerStore.requestsFreshSelection(trimmed)) {
                TaskLedgerStore.clear(appCtx)
                pushState(logEntry = "📒 Cleared previous task ledger — waiting for new selection")
                null
            } else {
                TaskLedgerStore.load(appCtx)?.takeIf {
                    TaskLedgerStore.isFollowUp(it, trimmed, service.currentPackageName)
                }
            }
            val previousSessionRestored = restoredLedger != null
            val history = mutableListOf<String>()
            if (!learnedPlaybookHint.isNullOrBlank()) {
                history.add("Learned Playbook (reference path proven in an earlier successful run — adapt live and verify each screen): $learnedPlaybookHint")
            }
            if (restoredLedger != null) {
                history.add(
                    "Previous session restored from Task Ledger: goal=\"${restoredLedger.goal.take(120)}\" | done=[${restoredLedger.done.joinToString(", ")}] | remaining=[${restoredLedger.remaining.joinToString(", ")}]. Continue with the remaining targets — do NOT call pick_items again."
                )
            }
            // Destructive social goal (remove contact/friend): keep the safety net that blocks tapping any
            // Add/Accept/Follow control, plus any Call control unless explicitly requested.
            val allowCallControls = SafetyGuard.userRequestedCall(trimmed)
            val goalIsRemoveFriend = LocalVlmClient.isRemoveFriendCommand(trimmed) ||
                restoredLedger?.taskType == "remove_friend" ||
                SkillMemoryStore.detectTaskType(trimmed) == "remove_friend"
            var ledger: TaskLedger? = restoredLedger
            val selectedTargetNames = mutableListOf<String>()
            if (restoredLedger != null) selectedTargetNames.addAll(restoredLedger.remaining)
            var removeEvidenceConfirmed = restoredLedger?.lastSuccessEvidence?.isNotBlank() == true
            var inProgressTarget = ""
            var lastForeignPackage = ""
            val recentTapKeys = ArrayDeque<String>()
            val actionHistory = mutableListOf<ScreenVerifier.ActionRecord>()
            val blockedByScreen = mutableMapOf<String, MutableSet<Int>>()
            val recordedToolSteps = mutableListOf<LearnedStep>()
            val emergencyCircuitBreaker = 400
            var skipNextScreenshot = false
            var inFileExtractionLoop = false
            var consecutiveZeroNewLines = 0
            var consecutiveModelErrors = 0
            var consecutiveDec2Scrolls = 0
            var scrolledSinceLastWrite = true
            val filesStartedThisRun = mutableSetOf<String>()
            var lastCollectListScreenFp = ""
            var lastCollectListSavedFile = ""
            var lastCollectListReachedEnd = false
            var forceLowThinkingOnce = false
            var playbookSavedThisRun = false
            var stagnantSteps = 0
            var lastScreenHash = ""
            var lastCompletedHandoffSig = ""
            var verificationNudgeIssued = false
            val stylusReadyForRun = prefs.shizukuToolsEnabled && ShizukuBridge.isStylusShellReady()
            val drawingRouteForRun = DrawingMacro.effectiveDrawingRoute(
                trimmed, canvasSettingEnabled = prefs.canvasStylusDrawEnabled, stylusReady = stylusReadyForRun
            )
            val inkStyleForRun = InkStyle.resolve(trimmed, prefs.inkStyleDefaultStyle)
            val loopState = GuiLoopState(
                appCtx = appCtx,
                prefs = prefs,
                service = service,
                vdActive = vdActive,
                allowCallControls = allowCallControls,
                goalIsRemoveFriend = goalIsRemoveFriend,
                goalIsDrawing = DrawingMacro.isDrawingGoal(trimmed),
                drawingEraseRequested = DrawingMacro.userExplicitlyAskedErase(trimmed),
                drawingInkDefault = drawingRouteForRun == DrawingRoute.INK_OVERLAY && DrawingMacro.isDrawingGoal(trimmed),
                canvasRouteRequested = drawingRouteForRun != DrawingRoute.INK_OVERLAY,
                canvasStylusUnavailable = DrawingMacro.stylusCanvasUnavailable(
                    trimmed,
                    canvasSettingEnabled = prefs.canvasStylusDrawEnabled,
                    stylusReady = stylusReadyForRun
                ),
                inkStyle = inkStyleForRun,
                history = history,
                recentTapKeys = recentTapKeys,
                actionHistory = actionHistory,
                recordedToolSteps = recordedToolSteps
            )
            var userSelectionText = ""
            var memoryPkgQueried = service.currentPackageName
            var memoryBlock = if (prefs.longTermMemoryEnabled) {
                LongTermMemoryStore.queryHybrid(appCtx, trimmed, memoryPkgQueried, maxChars = 1100)
            } else {
                ""
            }
            val externalMcpPrompt = ExternalMcpClient.buildPromptToolLines(appCtx)
            // Thinking Brain v3 — LivingPlan + Reflector + SessionContext + Vault TraceRedactor + Skills
            var livingPlan = LivingPlan(goal = trimmed)
            val reflectorState = ReflectorState()
            val sessionContext = AgentSessionContext()
            var lastReadDocumentSig = ""
            var repeatReadDocumentCount = 0
            var consecutiveToolFailures = 0
            var pythonStepCounter = 0
            val personalVault = runCatching { PersonalVaultStore(appCtx).also { it.registerRedactionHook() } }.getOrNull()
            runCatching { AgentSkillLibrary.seedBuiltinsIfNeeded(appCtx) }
            val runStartTime = System.currentTimeMillis()
            var totalMainInTok = 0
            var totalMainOutTok = 0
            var totalDecInTok = 0

            // Joyride-style live user touch & screen-off listener + overlay lifecycle
            val serviceListener = object : SkydiveAccessibilityService.ServiceEventListener {
                override fun onUserInterrupt(generation: Long, timestampMs: Long) {
                    if (!vdActive) loopState.userTouchedDuringRun.set(true)
                }
                override fun onWindowChanged(windowGeneration: Long, packageName: String) {}
                override fun onScreenOff(generation: Long) {
                    if (!vdActive) loopState.screenTurnedOff.set(true)
                }
                override fun onServiceDisconnected() {
                    SafetyGuard.requestCancel()
                }
            }
            service.addServiceEventListener(serviceListener)
            SkydiveOverlays.setAnnotationsEnabled(prefs.liveAnnotationsEnabled)
            if (!vdActive) {
                SkydiveOverlays.attach(service)
                SkydiveOverlays.setKeepScreenOn(true)
                FloatingOverlayService.setTemporarilyHidden(true)
                if (prefs.liveAnnotationsEnabled) {
                    SkydiveOverlays.announce("🚀 جاري تنفيذ الأمر...", 2200L)
                }
            }

            fun captureSnapshotNow(): ScreenSnapshot = captureSnapshotFor(service, vdActive)

            suspend fun checkFreshnessBeforeAction(
                preGen: Long,
                preWinGen: Long,
                prePkg: String
            ): String {
                val res = checkFreshnessImpl(loopState, preGen, preWinGen, prePkg)
                if (res == "reobserve" && loopState.resetStagnationRequested) {
                    loopState.resetStagnationRequested = false
                    stagnantSteps = 0
                    lastScreenHash = ""
                }
                return res
            }

            suspend fun verifyScreenChangeAfterAction(
                beforeSnap: ScreenSnapshot,
                beforeView: ScreenVerifier.SnapshotView,
                beforeFp: String,
                actionKind: String,
                actionDesc: String,
                targetKey: String,
                targetElement: UiElement? = null,
                tapX: Int = -1,
                tapY: Int = -1,
                allowSelfHeal: Boolean = false,
                settleMs: Long = 440L,
                learnedStep: LearnedStep? = null
            ) {
                verifyScreenChangeImpl(
                    loopState, beforeSnap, beforeView, beforeFp, actionKind, actionDesc,
                    targetKey, targetElement, tapX, tapY, allowSelfHeal, settleMs, learnedStep
                )
            }

            val recentSessionsText = _state.value.chatHistory.take(2).reversed().joinToString("\n") { msg ->
                "- User: ${msg.command.replace("\n", " ").take(200)} | Agent: ${msg.answer.replace("\n", " ").take(140)}"
            }
            // Pinned block rebuilt every step from the live ledger (never truncated by the history window).
            fun pinnedBlock(): String {
                val base = TaskLedgerStore.buildPinnedBlock(
                    ledger = ledger,
                    userSelectionText = userSelectionText,
                    previousSession = previousSessionRestored,
                    goalIsRemoveFriend = goalIsRemoveFriend,
                    recentSessionsText = recentSessionsText
                )
                val withMemory = if (memoryBlock.isNotBlank()) {
                    if (base.isBlank()) memoryBlock else "$base\n$memoryBlock"
                } else {
                    base
                }
                return withMemory
            }
            fun noteTargetMention(text: String, reasonHint: String = "") {
                val active = ledger ?: return
                val remainingNow = active.remaining
                if (remainingNow.isEmpty()) return
                val matched = matchingTargetIn(remainingNow, text) ?: matchingTargetIn(remainingNow, reasonHint)
                if (matched != null && !matched.equals(inProgressTarget, ignoreCase = true)) {
                    inProgressTarget = matched
                }
            }

            fun logRunTotals() {
                val totalSec = (System.currentTimeMillis() - runStartTime) / 1000.0
                val estUsd = estimateRunCostUsd(modelName, totalMainInTok, totalMainOutTok, totalDecInTok)
                val costStr = if (estUsd >= 0.0) String.format(Locale.US, " | ~\$%.4f", estUsd) else ""
                pushState(
                    logEntry = String.format(
                        Locale.US,
                        "📊 ملخص المهمة: %.1fs | Main: %d in / %d out | Decision2: %d in%s",
                        totalSec, totalMainInTok, totalMainOutTok, totalDecInTok, costStr
                    )
                )
            }

            fun saveLearnedPlaybookIfSuccessful(answerSummary: String = "") {
                if (playbookSavedThisRun) return
                // Include the Task Ledger targets/handles in sanitization so a display-name path
                // learned from a successful live run generalizes to any target ({target}), even
                // when the run resumed from the ledger instead of pick_items.
                val learnedTargets = (selectedTargetNames +
                    (ledger?.targets ?: emptyList()) +
                    (ledger?.handles?.keys ?: emptySet()))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                val matchedNorm = matchedSkillNorm
                var updatedExistingSkill = false
                if (matchedNorm != null) {
                    val outcomeCanRevise = !goalIsRemoveFriend || removeEvidenceConfirmed
                    val updated = SkillMemoryStore.recordOutcome(
                        context = appCtx,
                        normalizedPhrase = matchedNorm,
                        succeeded = outcomeCanRevise,
                        revisedSteps = if (outcomeCanRevise) recordedToolSteps else emptyList(),
                        note = answerSummary.take(120),
                        targetNames = learnedTargets
                    )
                    if (updated != null && outcomeCanRevise) {
                        updatedExistingSkill = true
                        playbookSavedThisRun = true
                        pushState(logEntry = "📖 تم تحديث Playbook المحفوظ (rev ${updated.revision} · ${updated.steps.size} خطوة)")
                    }
                }
                if (prefs.longTermMemoryEnabled) {
                    LongTermMemoryStore.autoDistillFromRun(
                        context = appCtx,
                        command = trimmed,
                        appPackage = lastForeignPackage,
                        taskType = SkillMemoryStore.detectTaskType(trimmed),
                        answer = answerSummary
                    )
                }
                // Avoid calling rememberSkill() again when recordOutcome already updated the matched skill
                // (prevents double-counting successCount/revision and overwriting shorter proven paths).
                if (updatedExistingSkill) return
                if (!prefs.autoLearnEnabled || recordedToolSteps.isEmpty()) return
                if (goalIsRemoveFriend && !removeEvidenceConfirmed) {
                    pushState(logEntry = "📖 لم يُحفظ Playbook — لا يوجد دليل من الواجهة على نجاح الإزالة (اختفاء حوار التأكيد + زر Done، أو نص نجاح صريح مثل «تمت الإزالة / Removed» — وليس مجرد اختفاء الاسم من القائمة)")
                    return
                }
                SkillMemoryStore.rememberSkill(
                    context = appCtx,
                    originalCommand = trimmed,
                    steps = recordedToolSteps,
                    cleanHistoryTrail = history,
                    appPackage = lastForeignPackage,
                    targetNames = learnedTargets
                )
                playbookSavedThisRun = true
                val learnedType = SkillMemoryStore.detectTaskType(trimmed).ifBlank { "عام" }
                pushState(logEntry = "📖 تم حفظ Playbook للمسار الناجح (${recordedToolSteps.size} خطوة · نوع=$learnedType · تطبيق=${lastForeignPackage.ifBlank { "غير معروف" }}) — سيُستخدم تلقائياً في الأمر القادم")
            }

            fun recordRunFailure(note: String) {
                val matchedNorm = matchedSkillNorm
                if (matchedNorm != null) {
                    val updated = SkillMemoryStore.recordOutcome(
                        context = appCtx,
                        normalizedPhrase = matchedNorm,
                        succeeded = false,
                        note = note.take(120)
                    )
                    if (updated?.disabled == true) {
                        pushState(logEntry = "📖 تم تعطيل المهارة المتكررة الفشل تلقائياً (${updated.failureCount} إخفاقات)")
                    }
                }
            }

            try {
            var speculativeReady: VlmResponse? = speculativeFirst
            val stepReviewStrict = StepReviewPolicy.isStrict(prefs.stepReviewMode)
            var step = 0
            while (step < emergencyCircuitBreaker) {
                step++
                loopState.currentStep = step
                if (loopState.abortRunRequested) return@launch
                if (SafetyGuard.isCancelled()) {
                    logRunTotals()
                    pushState(
                        isRunning = false,
                        runState = AgentRunState.IDLE,
                        badge = "Stopped",
                        answer = "Execution cancelled.",
                        logEntry = "🛑 Cancelled before step $step"
                    )
                    return@launch
                }
                // Freedive Phase 3 — Pause/Resume gate before screenshots/planning/network.
                if (awaitPauseIfNeeded()) {
                    if (SafetyGuard.isCancelled()) return@launch
                    skipNextScreenshot = false
                    continue
                }
                val turnPauseEpoch = pauseController.epoch

                // Joyride screen-off/lock check before reading tree
                if (!vdActive && (loopState.screenTurnedOff.get() || !service.isDeviceUnlockedAndInteractive())) {
                    loopState.screenTurnedOff.set(false)
                    logRunTotals()
                    finishWithAnswer(
                        appCtx,
                        prefs,
                        badge = "🔒 Screen Locked",
                        answer = "Task stopped because the screen was turned off or locked.",
                        logEntry = "🔒 تم إيقاف المهمة تلقائياً (الشاشة مقفلة/مطفأة)"
                    )
                    return@launch
                }

                val preActionGen = service.interactionGeneration
                val tTree = System.currentTimeMillis()
                var snapshot = captureSnapshotNow()
                // v2.1.0: WebView يبني شجرته كسولاً — إعادة قراءة واحدة مؤجلة إن ظهر WebView بلا أبناء.
                if (prefs.screenDeepReadEnabled && snapshot.webViewNeedsRetry) {
                    delay(220L)
                    val retrySnap = captureSnapshotNow()
                    if (retrySnap.elements.size > snapshot.elements.size || !retrySnap.webViewNeedsRetry) {
                        pushState(logEntry = "🌐 WebView retry: nodes=${snapshot.elements.size}→${retrySnap.elements.size}")
                        snapshot = retrySnap
                    }
                }
                snapshot = enrichWithSecondaryUiTree(prefs, snapshot, vdActive)
                val treeMs = System.currentTimeMillis() - tTree
                val snapView = snapshotToVerifierView(snapshot)
                val baseFp = ScreenVerifier.fingerprint(snapView)
                val canvasScreen = isCanvasForRun(appCtx, loopState, snapView)
                loopState.canvasScreen = canvasScreen
                if (!canvasScreen) {
                    loopState.pendingCanvasAction = null
                    loopState.blindCanvasSteps = 0
                }
                var screenFp = if (canvasScreen) CanvasScreenPolicy.fingerprint(baseFp, loopState.canvasEpoch) else baseFp

                // Remember the last foreign app we were in (target app of the learned playbook)
                if (snapshot.packageName.isNotBlank() && snapshot.packageName != appCtx.packageName) {
                    lastForeignPackage = snapshot.packageName
                    if (prefs.longTermMemoryEnabled && snapshot.packageName != memoryPkgQueried) {
                        memoryPkgQueried = snapshot.packageName
                        memoryBlock = LongTermMemoryStore.queryHybrid(appCtx, trimmed, memoryPkgQueried, maxChars = 1100)
                    }
                }

                // Scan Accessibility tree for indirect Prompt Injection (arXiv:2608.08939)
                val injReport = snapshot.scanPromptInjections(prefs.antiPromptInjectionEnabled)
                if (injReport.flaggedCount > 0) {
                    pushState(logEntry = "🛡️ [Anti-Injection] تم تعقيم ${injReport.flaggedCount} محاولة حقن أوامر في نص الشاشة (${injReport.samples.firstOrNull().orEmpty()})")
                }

                // Accepted evidence for removal tasks: explicit removal success wording in the UI tree.
                var removedNow: String? = null
                var removalEvidence = ""
                if (goalIsRemoveFriend) {
                    val signal = detectRemovalSuccessSignal(snapshot)
                    if (signal != null) {
                        if (!removeEvidenceConfirmed) {
                            removeEvidenceConfirmed = true
                            pushState(logEntry = "✅ دليل نجاح الإزالة من الواجهة: \"$signal\"")
                        }
                        val remainingNow = ledger?.remaining.orEmpty()
                        // Only credit the target the agent was actively working on (inProgressTarget)
                        // so a lingering toast can never mark the wrong name as done; when only one
                        // target remains, an explicit success text can safely credit it.
                        val doneCandidate = remainingNow.firstOrNull { it.equals(inProgressTarget, ignoreCase = true) }
                            ?: remainingNow.singleOrNull()
                        if (doneCandidate != null) {
                            removedNow = doneCandidate
                            removalEvidence = signal
                        }
                    }
                }
                if (removedNow != null) {
                    val activeLedger = ledger
                    if (activeLedger != null) {
                        val updated = activeLedger.markDone(removedNow).copy(lastSuccessEvidence = removalEvidence)
                        ledger = updated
                        TaskLedgerStore.save(appCtx, updated)
                        inProgressTarget = ""
                        recentTapKeys.clear()
                        blockedByScreen.clear()
                        stagnantSteps = 0
                        lastScreenHash = ""
                        history.add(
                            "✅ Completed target \"$removedNow\" — Task Ledger updated. Done=[${updated.done.joinToString(", ")}], remaining=[${updated.remaining.joinToString(", ")}]."
                        )
                        pushState(
                            logEntry = "📒 Task Ledger: completed \"$removedNow\" (${updated.done.size}/${updated.targets.size}) — remaining: ${updated.remaining.joinToString(", ").ifBlank { "none" }}"
                        )
                        saveLearnedPlaybookIfSuccessful("Completed $removedNow")
                        if (updated.remaining.isEmpty()) {
                            logRunTotals()
                            finishWithAnswer(
                                appCtx,
                                prefs,
                                badge = "✅ Completed",
                                answer = "Completed all selected targets (${updated.done.joinToString(", ")}) ✅",
                                logEntry = "✅ Task Ledger complete (${updated.done.size}/${updated.targets.size})"
                            )
                            return@launch
                        } else {
                            val nextSearchable = updated.remaining.firstOrNull()
                            if (nextSearchable != null) {
                                history.add(
                                    "Next target from Task Ledger: \"$nextSearchable\" — continue with it directly. Do NOT call pick_items again."
                                )
                            }
                        }
                    }
                }

                // Track structural screen progress (ignores ticking status-bar clock/battery noise!)
                // An unexecuted freshness reobserve sets skipStagnationOnce so it neither inflates
                // stagnantSteps nor wipes prior real stagnation.
                if (loopState.skipStagnationOnce) {
                    loopState.skipStagnationOnce = false
                } else if (screenFp == lastScreenHash && (!skipNextScreenshot || canvasScreen) && loopState.pendingZoomRegion == null) {
                    stagnantSteps++
                } else {
                    stagnantSteps = 0
                    lastScreenHash = screenFp
                }
                if (stagnantSteps >= 6) {
                    recordRunFailure("توقف تلقائي بعد جمود الشاشة 6 خطوات")
                    logRunTotals()
                    val ledgerNow = ledger
                    val ledgerNote = if (ledgerNow != null && ledgerNow.targets.isNotEmpty()) {
                        " | المنجز: ${ledgerNow.done.joinToString(", ").ifBlank { "لا شيء" }} | المتبقي: ${ledgerNow.remaining.joinToString(", ").ifBlank { "لا شيء" }}"
                    } else {
                        ""
                    }
                    finishWithAnswer(
                        appCtx,
                        prefs,
                        badge = "Auto-Stopped",
                        answer = "Screen content did not change for 6 consecutive steps — reached end of list or unable to proceed.$ledgerNote",
                        logEntry = "ℹ️ توقف ذكي تلقائي (لم يعد هناك تغير في الشاشة)$ledgerNote"
                    )
                    return@launch
                }

                if (SafetyGuard.isBlockedPackage(snapshot.packageName, prefs.safetyGuardEnabled)) {
                    recordRunFailure("حظر أمني: ${snapshot.packageName}")
                    finishWithAnswer(
                        appCtx,
                        prefs,
                        badge = "Safety Block",
                        answer = "Stopped: app (${snapshot.packageName}) is protected from automated control.",
                        logEntry = "🔒 حظر أمني للتطبيق ${snapshot.packageName}"
                    )
                    return@launch
                }

                val handoffSig = "${snapshot.packageName}_${snapshot.elements.size}_vd${snapshot.displayId}"
                val systemDialogReason = SafetyGuard.detectSystemDialogHandoff(
                    snapshot.packageName,
                    prefs.safetyGuardEnabled && prefs.blockSystemInstallersEnabled
                )
                val handoffReason = systemDialogReason ?: SafetyGuard.detectSensitiveHandoff(
                    snapshot,
                    prefs.safetyGuardEnabled && prefs.otpHandoffEnabled,
                    blockSystemInstallers = prefs.blockSystemInstallersEnabled
                )
                if (handoffReason != null && handoffSig != lastCompletedHandoffSig) {
                    if (prefs.liveAnnotationsEnabled && !vdActive) {
                        SkydiveOverlays.announce("🔐 ${handoffReason.arabicLabel} — تدخّل يدوي", 3000L)
                    }
                    pushState(
                        isRunning = true,
                        badge = "🔐 Waiting for manual action...",
                        logEntry = "🔐 تم رصد ${handoffReason.arabicLabel} (${snapshot.packageName}) — إيقاف مؤقت للتسليم اليدوي"
                    )
                    if (prefs.ttsEnabled) {
                        TtsSpeaker.speak(appCtx, "توقف مؤقت: يرجى إكمال ${handoffReason.arabicLabel} ثم الضغط على متابعة")
                    }
                    val resumed = HandoffBridge.requestHandoff(appCtx, handoffReason, snapshot.packageName)
                    if (!resumed || SafetyGuard.isCancelled()) {
                        recordRunFailure("تم إيقاف المهمة أثناء التسليم اليدوي")
                        logRunTotals()
                        finishWithAnswer(
                            appCtx,
                            prefs,
                            badge = "Stopped",
                            answer = "Task stopped during manual handoff (${handoffReason.name}).",
                            logEntry = "🛑 أوقف المستخدم المهمة أثناء التسليم اليدوي"
                        )
                        return@launch
                    }
                    lastCompletedHandoffSig = handoffSig
                    stagnantSteps = 0
                    lastScreenHash = ""
                    loopState.lastTapProducedNoChange = false
                    history.add("User completed manual handoff (${handoffReason.name}). Continue from the updated screen.")
                    pushState(logEntry = "✅ استأنف المستخدم المهمة بعد التسليم اليدوي")
                    delay(450L)
                    continue
                }

                // Adaptive screenshot capture (sharp 768-900px for Cloud VLMs, fast 540px local NPU,
                // 960px crop for zoom_inspect!) with self-overlay temporarily hidden so VLM never
                // mistakes our banner/reticle/box for app buttons!
                var screenshotB64: String? = null
                var shotInfo = "Vision OFF"
                var zoomNoticeForPrompt = ""
                var canvasThumb: PixelVerifier.Thumb? = null
                val activeZoom = loopState.pendingZoomRegion
                loopState.pendingZoomRegion = null
                // Game/canvas screens can only be read from their image; never skip after a tool reply.
                val wasToolFollowUp = skipNextScreenshot && !canvasScreen
                val traceOn = RunTrace.isActive()
                val nativeSink: ((Bitmap) -> Unit)? = if (traceOn || canvasScreen) {
                    { bmp ->
                        if (traceOn) RunTrace.offerNativeFrame(bmp)
                        if (canvasScreen) canvasThumb = canvasThumbOf(bmp)
                    }
                } else null
                val frameReq = SkydiveAccessibilityService.FrameRequest(
                    reuseWithinMs = STEP_FRAME_REUSE_MS,
                    keepForReuse = turboEnabled && !canvasScreen
                )
                if ((sendVision || turboEnabled) && !wasToolFollowUp) {
                    val tShot = System.currentTimeMillis()
                    val shotSpec = ScreenVerifier.recommendedScreenshotSpec(
                        isExternal = isExt,
                        snapshot = snapView,
                        isZoomCrop = activeZoom != null
                    )
                    val hideOverlays = !vdActive && prefs.liveAnnotationsEnabled
                    if (hideOverlays) SkydiveOverlays.setVisibleForScreenshot(false)
                    try {
                        screenshotB64 = if (activeZoom != null && !vdActive) {
                            zoomNoticeForPrompt = "Attached image is a SHARP ZOOM CROP of region " +
                                "[${(activeZoom[0] * 1000).toInt()},${(activeZoom[1] * 1000).toInt()}.." +
                                "${(activeZoom[2] * 1000).toInt()},${(activeZoom[3] * 1000).toInt()}] (0..1000 full-screen scale). " +
                                "Reason: ${loopState.lastZoomReason}. Use tap_element index or full-screen 0..1000 coords from the UI tree!"
                            service.captureCroppedRegionBase64(
                                leftNorm = activeZoom[0],
                                topNorm = activeZoom[1],
                                rightNorm = activeZoom[2],
                                bottomNorm = activeZoom[3],
                                maxWidth = shotSpec.maxWidth,
                                jpegQuality = shotSpec.jpegQuality,
                                somSnapshot = snapshot,
                                nativeFrameSink = nativeSink,
                                frame = frameReq
                            )
                        } else if (vdActive && VirtualDisplayController.isActive()) {
                            VirtualDisplayController.captureScreenshotBase64(
                                maxWidth = shotSpec.maxWidth,
                                jpegQuality = shotSpec.jpegQuality,
                                somSnapshot = snapshot
                            )
                        } else {
                            service.captureScreenshotBase64(
                                maxWidth = shotSpec.maxWidth,
                                jpegQuality = shotSpec.jpegQuality,
                                somSnapshot = snapshot,
                                nativeFrameSink = nativeSink,
                                frame = frameReq
                            )
                        }
                    } finally {
                        if (hideOverlays) SkydiveOverlays.setVisibleForScreenshot(true)
                    }
                    val shotMs = System.currentTimeMillis() - tShot
                    val shotKb = if (screenshotB64 != null) (screenshotB64.length * 3 / 4) / 1024 else 0
                    shotInfo = "${if (vdActive) "VD-" else ""}${shotSpec.reason}: ${shotSpec.maxWidth}px/q${shotSpec.jpegQuality} ${shotMs}ms (${shotKb}KB)"
                    if (screenshotB64 == null) {
                        val reason = if (vdActive) "" else service.lastScreenshotFailure
                        shotInfo += " ⚠️ no image: ${reason.ifBlank { "unknown" }}"
                        if (sendVision) zoomNoticeForPrompt = CanvasScreenPolicy.noImageNotice(reason)
                    }
                } else if (wasToolFollowUp) {
                    shotInfo = "Skipped (Tool Reply Fast Turn)"
                }
                if (canvasScreen && !sendVision) {
                    zoomNoticeForPrompt = CanvasScreenPolicy.noImageNotice("vision is OFF in the app settings; a game cannot be played without it — tell the user")
                }
                // Snapshot windowGeneration AFTER screenshot capture & overlay restore so our own
                // capture step never falsely trips the pre-action window-switch guard.
                var preThinkWinGen = service.windowGeneration
                if (zoomNoticeForPrompt.isBlank() && prefs.adaptiveZoomEnabled && sendVision && isExt && !wasToolFollowUp) {
                    val crowded = ScreenVerifier.findCrowdedRegion(snapView)
                    if (crowded != null) {
                        zoomNoticeForPrompt = "Tip: ${crowded.reason} at [${(crowded.leftNorm * 1000).toInt()},${(crowded.topNorm * 1000).toInt()}.." +
                            "${(crowded.rightNorm * 1000).toInt()},${(crowded.bottomNorm * 1000).toInt()}]. If icons look ambiguous, call zoom_inspect!"
                    }
                }
                if (canvasScreen && screenshotB64 != null) {
                    zoomNoticeForPrompt = CanvasScreenPolicy.joinNotices(CanvasScreenPolicy.canvasNotice(), zoomNoticeForPrompt)
                }
                skipNextScreenshot = false

                pushState(
                    isRunning = true,
                    badge = if (turboEnabled && !wasToolFollowUp && !canvasScreen && !loopState.lastTapProducedNoChange) "⚡ Decision2 · Step $step" else "$tag · Step $step",
                    logEntry = "📸 خطوة $step | UI Tree: ${treeMs}ms (${snapshot.elements.size} عنصر · ${snapshot.activeWindowCount} نافذة) | $shotInfo"
                )
                if (!vdActive && RunTrace.isActive() && !RunTrace.hasStagedNativeFrame()) {
                    service.captureTraceNativeFrame { bmp -> RunTrace.offerNativeFrame(bmp) }
                }
                RunTrace.beginStep(step, snapshot, screenFp, screenshotB64, shotInfo)

                if (canvasScreen && sendVision) {
                    if (screenshotB64 == null) {
                        loopState.blindCanvasSteps++
                        val reason = service.lastScreenshotFailure
                        pushState(
                            logEntry = "🙈 [Canvas] No screenshot (${reason.ifBlank { "unknown" }}) — attempt ${loopState.blindCanvasSteps}/${CanvasScreenPolicy.MAX_BLIND_STEPS} without tapping"
                        )
                        if (loopState.blindCanvasSteps < CanvasScreenPolicy.MAX_BLIND_STEPS) {
                            delay(700L)
                            continue
                        }
                        recordRunFailure("Failed to capture game/canvas screen: $reason")
                        logRunTotals()
                        finishWithAnswer(
                            appCtx,
                            prefs,
                            badge = "🙈 Screen Not Visible",
                            answer = CanvasScreenPolicy.blindStopAnswer(reason),
                            logEntry = "🙈 Stopped after ${loopState.blindCanvasSteps} steps without a screenshot on a canvas screen"
                        )
                        return@launch
                    }
                    loopState.blindCanvasSteps = 0
                    val thumbNow = canvasThumb
                    if (thumbNow != null) {
                        val before = loopState.canvasThumb?.takeIf { loopState.canvasPackage == snapshot.packageName }
                        val diff = before?.let { PixelVerifier.compare(it, thumbNow) }
                        val changed = before == null || CanvasScreenPolicy.visiblyChanged(diff)
                        if (changed) {
                            loopState.canvasEpoch++
                            loopState.canvasThumb = thumbNow
                            loopState.canvasPackage = snapshot.packageName
                            screenFp = CanvasScreenPolicy.fingerprint(baseFp, loopState.canvasEpoch)
                        }
                        val pending = loopState.pendingCanvasAction
                        if (pending != null) {
                            loopState.pendingCanvasAction = null
                            if (before != null) {
                                val pct = diff?.percentText() ?: "?"
                                recordActionOutcome(loopState, pending.beforeFp, pending.kind, pending.targetKey, pending.x, pending.y, producedChange = changed)
                                if (changed) {
                                    loopState.lastActionFeedback = "The picture changed ($pct%) after ${pending.desc}. Check the image: the change may also come from other players or animation."
                                    pushState(logEntry = "🎮 [Canvas] Picture changed ($pct%) after ${pending.desc.take(90)}")
                                } else {
                                    loopState.lastTapProducedNoChange = pending.kind == "tap" || pending.kind == "long_press"
                                    loopState.lastActionFeedback = "⚠️ UNCHANGED picture after ${pending.desc}. Pick a different point from the image, or wait."
                                    pushState(logEntry = "🎮 [Canvas] Picture unchanged after ${pending.desc.take(90)}")
                                }
                            }
                        }
                    }
                }

                val cachedOutcome = tryReplayDecisionCacheIfEligible(
                    appCtx, trimmed, loopState, snapshot, snapView, screenFp,
                    preActionGen, preThinkWinGen, tag,
                    wasToolFollowUp || canvasScreen || inFileExtractionLoop || stepReviewStrict || activeZoom != null,
                    { t, r -> noteTargetMention(t, r) }, { logRunTotals() }
                )
                if (cachedOutcome == true) {
                    service.releaseSharedFrame()
                    return@launch
                }
                if (cachedOutcome == false) {
                    service.releaseSharedFrame()
                    continue
                }

                val isSelfApp = snapshot.packageName == appCtx.packageName
                val screenBlocked = blockedByScreen.getOrPut(screenFp) { mutableSetOf() }
                if (turboEnabled && !wasToolFollowUp && !inFileExtractionLoop && !isSelfApp &&
                    consecutiveDec2Scrolls == 0 && activeZoom == null && !canvasScreen && !loopState.lastTapProducedNoChange &&
                    !stepReviewStrict
                ) {
                    val decOut = runTurboDecisionStep(
                        appCtx, prefs, service, loopState, geminiKeyForDecision, trimmed,
                        snapshot, snapView, screenshotB64, screenFp, screenBlocked,
                        history, recentTapKeys, recordedToolSteps, ledger,
                        vdActive, allowCallControls, goalIsRemoveFriend,
                        step, preActionGen, preThinkWinGen,
                        onCheckFreshness = { g, w, pkg -> checkFreshnessBeforeAction(g, w, pkg) },
                        onRecordFailure = { note -> recordRunFailure(note) },
                        onSavePlaybook = { saveLearnedPlaybookIfSuccessful() },
                        onLogTotals = { logRunTotals() },
                        onMention = { lbl -> noteTargetMention(lbl) }
                    )
                    service.releaseSharedFrame()
                    totalDecInTok += decOut.decInputTokens
                    if (decOut.scrolled) consecutiveDec2Scrolls++
                    if (decOut.finished) return@launch
                    if (decOut.handledContinue) continue
                } else {
                    service.releaseSharedFrame()
                }

                // Main VLM turn — reset Decision 2 scroll lock & unchanged-tap bypass so Decision 2 can assist on fresh screens
                consecutiveDec2Scrolls = 0
                val feedbackForVlm = loopState.lastActionFeedback
                loopState.lastTapProducedNoChange = false
                preThinkWinGen = service.windowGeneration
                val stepThinkingLevelId = if (forceLowThinkingOnce) "low" else thinkingLevelId
                val stepThinkingSpec = if (forceLowThinkingOnce) {
                    ThinkingPolicy.plan(baseUrl, modelName, isExt, "low")
                } else {
                    thinkingSpec
                }
                if (forceLowThinkingOnce) {
                    pushState(logEntry = "🧠 [تخفيف تلقائي بعد قص الإجابة] ${stepThinkingSpec.logLine(modelName)}")
                    forceLowThinkingOnce = false
                } else {
                    // Per-round thinking badge so users can see the level actually sent (🧠 thinking=high (model))
                    pushState(logEntry = stepThinkingSpec.logLine(modelName))
                }

                val preparedResp = if (step == 1) speculativeReady else null
                speculativeReady = null
                val vlmResp = if (preparedResp != null) {
                    pushState(logEntry = "⚡ [Plan while listening] Using pre-planned first step (text-only)")
                    preparedResp
                } else {
                    if (pauseController.changedSince(turnPauseEpoch)) {
                        skipNextScreenshot = false
                        continue
                    }
                    vlmClient.decideNextAction(
                        baseUrl = baseUrl,
                        modelName = modelName,
                        apiKey = apiKey,
                        isExternal = isExt,
                        sendImage = sendVision && screenshotB64 != null,
                        shizukuAvailable = shizukuReady,
                        userGoal = trimmed,
                        snapshot = snapshot,
                        screenshotBase64 = screenshotB64,
                        history = history,
                        strictJsonMode = (step > 1 || inFileExtractionLoop),
                        pinnedContext = buildString {
                            if (followUpContext.isNotBlank()) appendLine(followUpContext)
                            val basePinned = pinnedBlock()
                            if (basePinned.isNotBlank()) appendLine(basePinned)
                            val sessionBlock = sessionContext.pinnedBlock()
                            if (sessionBlock.isNotBlank()) appendLine(sessionBlock)
                        }.trim(),
                        sanitizePromptInjection = prefs.antiPromptInjectionEnabled,
                        externalMcpToolsPrompt = externalMcpPrompt,
                        thinkingLevelId = stepThinkingLevelId,
                        lastActionFeedback = feedbackForVlm,
                        zoomNotice = zoomNoticeForPrompt,
                        stepSummaries = loopState.stepSummaries.toList(),
                        deepReadEnabled = prefs.screenDeepReadEnabled,
                        inkSink = InkOverlayController,
                        inkStyle = loopState.inkStyle,
                        canvasStylusRouteEnabled = prefs.canvasStylusDrawEnabled,
                        stylusReady = shizukuReady,
                        livingPlanPrompt = livingPlan.formatForPrompt(),
                        skillsIndexPrompt = runCatching {
                            AgentSkillLibrary.indexForPrompt(appCtx, trimmed, snapshot.packageName)
                        }.getOrDefault("")
                    )
                }
                // Apply optional piggybacked LivingPlan & working-memory updates (zero extra latency)
                vlmClient.extractPlanUpdate(vlmResp.rawOutput)?.let { delta ->
                    livingPlan = livingPlan.applyDelta(delta)
                }
                val workingNote = vlmClient.extractWorkingNote(vlmResp.rawOutput)
                if (workingNote.isNotBlank()) {
                    sessionContext.pinnedFacts.put("note_s$step", workingNote)
                }
                if (pauseController.changedSince(turnPauseEpoch)) {
                    pushState(logEntry = "⏸️ Model reply discarded (paused/resumed during request) — re-reading screen")
                    skipNextScreenshot = false
                    continue
                }
                if (vlmResp.thinkingNotice.isNotBlank()) {
                    pushState(logEntry = vlmResp.thinkingNotice)
                }
                val timingStr = vlmResp.timings.formatSummary()
                totalMainInTok += vlmResp.timings.promptTokens
                totalMainOutTok += vlmResp.timings.predictedTokens
                if (vlmResp.action !is VlmAction.Error) {
                    consecutiveModelErrors = 0
                }

                if (SafetyGuard.isCancelled()) return@launch

                // Freedive Phase 5 — Clear partial ink preview if final action is not draw_ink.
                if (vlmResp.action !is VlmAction.DrawInk && InkOverlayController.isShowing()) {
                    InkOverlayController.clear()
                }
                if (DrawingFlowCoordinator.rejectNonInkWhileSwitchPending(loopState, vlmResp.action, timingStr)) {
                    skipNextScreenshot = false
                    continue
                }

                if (vlmResp.action !is VlmAction.Wait) {
                    loopState.consecutiveWaits = 0
                }
                when (val action = vlmResp.action) {
                    is VlmAction.Answer -> {
                        saveLearnedPlaybookIfSuccessful(action.text)
                        logRunTotals()
                        finishWithAnswer(
                            appCtx,
                            prefs,
                            badge = "$tag · ${vlmResp.timings.totalMs}ms",
                            answer = action.text,
                            logEntry = "✅ [$timingStr] Answer: ${action.text}",
                            anchorIndex = action.anchor,
                            snapshot = snapshot
                        )
                        return@launch
                    }

                    is VlmAction.DrawInk -> {
                        DrawingFlowCoordinator.handleDrawInkAction(appCtx, loopState, action, snapshot, timingStr) { logRunTotals() }
                        return@launch
                    }

                    is VlmAction.DrawPath, is VlmAction.DrawPaths, is VlmAction.DrawShape -> {
                        if (dispatchDrawVlmAction(loopState, action, snapshot, snapView, screenFp, timingStr)) return@launch
                        continue
                    }

                    is VlmAction.DraftEmail -> {
                        RealtimeLiveController.stop(com.localskydive.agent.live.RealtimeCloseReason.EMAIL_DRAFT)
                        handleDraftEmailAction(action, appCtx, history, timingStr)
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.Done -> {
                        // v2.1.0 TurnVerifier: لا يُقبل ادعاء «تم» لمهمة شاشة بلا أي إجراء متحقق —
                        // جولة تحقق واحدة (إعادة قراءة الشاشة) قبل قبول الإنهاء.
                        if (prefs.screenDeepReadEnabled && prefs.actionVerificationEnabled &&
                            !verificationNudgeIssued &&
                            TurnVerifier.requiresVerificationClaim(
                                action.text,
                                loopState.verifiedActions + loopState.noEffectActions,
                                loopState.verifiedActions
                            )
                        ) {
                            verificationNudgeIssued = true
                            pushState(logEntry = "🛡️ TurnVerifier: ادعاء «تم» بلا أي إجراء متحقق (${loopState.noEffectActions} بلا أثر) — جولة تحقق واحدة قبل الإبلاغ")
                            history.add("🛡️ TurnVerifier: your done claim has NO host-verified evidence yet (verified=${loopState.verifiedActions}, no-effect=${loopState.noEffectActions}). Re-read the current screen with fresh eyes and verify the goal state is really achieved before replying again — if it is, reply done with the visible evidence; if not, continue fixing.")
                            skipNextScreenshot = false
                            continue
                        }
                        if (prefs.screenDeepReadEnabled && prefs.actionVerificationEnabled &&
                            loopState.verifiedActions == 0 && loopState.noEffectActions > 0
                        ) {
                            pushState(logEntry = "⚠️ TurnVerifier: اكتملت المهمة بلا إجراء متحقق واحد — يُسجَّل للشفافية")
                        }
                        saveLearnedPlaybookIfSuccessful(action.text)
                        logRunTotals()
                        finishWithAnswer(
                            appCtx,
                            prefs,
                            badge = "$tag · ${vlmResp.timings.totalMs}ms",
                            answer = action.text,
                            logEntry = "✅ [$timingStr] اكتمل: ${action.text}"
                        )
                        return@launch
                    }

                    is VlmAction.Error -> {
                        consecutiveModelErrors++
                        if (vlmResp.wasTruncated || vlmResp.timings.predictedTokens >= 3800) {
                            forceLowThinkingOnce = true
                        }
                        if (consecutiveModelErrors <= 3) {
                            history.add(
                                "Previous response was rejected (${action.message}). NEVER simulate **Tool:**/**Result:**. Output ONLY 1 real JSON action object, or {\"action\":\"answer\",\"text\":\"...\"} using ONLY real outputs already in History."
                            )
                            pushState(
                                logEntry = "🔁 [إعادة محاولة $consecutiveModelErrors/3 · $timingStr] ${action.message}"
                            )
                            skipNextScreenshot = true
                            delay(400L)
                            continue
                        }
                        recordRunFailure(action.message)
                        logRunTotals()
                        finishWithAnswer(
                            appCtx,
                            prefs,
                            badge = "❌ Error",
                            answer = "Could not complete response after 3 attempts: ${action.message}",
                            logEntry = "❌ [$timingStr] توقف بعد 3 محاولات: ${action.message}"
                        )
                        return@launch
                    }

                    // === Universal Android OS Tool Execution (extracted to keep invokeSuspend compact) ===
                    is VlmAction.ListApps,
                    is VlmAction.OpenApp,
                    is VlmAction.GetAppInfo,
                    is VlmAction.GetDeviceInfo,
                    is VlmAction.OpenUri,
                    is VlmAction.OpenSettings,
                    is VlmAction.MediaControl,
                    is VlmAction.Clipboard,
                    is VlmAction.ReadFile,
                    is VlmAction.ShizukuShell -> {
                        val toolOut = handleSimpleOsToolAction(
                            appCtx, prefs, toolBox, loopState, action, goalIsRemoveFriend,
                            vdActive, shizukuReady, tag, vlmResp.timings.totalMs, timingStr, history, recordedToolSteps
                        )
                        if (toolOut.skipNext) skipNextScreenshot = true
                        if (toolOut.delayMs > 0L) delay(toolOut.delayMs)
                        continue
                    }

                    // === Document & On-Device OCR Studio Tools ===
                    is VlmAction.ListDownloads -> {
                        val docTool = DeviceDocumentTool(appCtx)
                        val res = docTool.listDownloadsFormatted(query = action.query, extFilter = action.ext)
                        history.add("Tool(list_downloads query='${action.query}' ext='${action.ext}') => ${res.output}")
                        pushState(logEntry = "📂 [$timingStr] list_downloads(${action.ext.ifBlank { action.query.ifBlank { "all" } }})")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.ReadDocument -> {
                        val docSig = "${action.file.lowercase()}|${action.engine.lowercase()}|${action.saveTo.lowercase()}"
                        if (docSig == lastReadDocumentSig && action.saveTo.isBlank() && repeatReadDocumentCount >= 2) {
                            history.add(
                                "Tool(read_document '${action.file}') => ⚠️ BLOCKED duplicate read: you already extracted '${action.file}' above. " +
                                    "Use save_to=\"auto\" once to save it to Downloads, or call write_file / done."
                            )
                            pushState(logEntry = "🛡️ [$timingStr] Blocked duplicate read_document('${action.file}')")
                        } else {
                            val docTool = DeviceDocumentTool(appCtx)
                            val res = docTool.readDocument(
                                fileQuery = action.file,
                                question = action.question.ifBlank { trimmed },
                                maxPages = action.maxPages,
                                richLayout = action.richLayout,
                                enginePref = action.engine,
                                baseUrl = baseUrl,
                                apiKey = apiKey,
                                modelName = modelName,
                                saveTo = action.saveTo
                            )
                            if (res.ok) {
                                if (docSig == lastReadDocumentSig) repeatReadDocumentCount++ else { lastReadDocumentSig = docSig; repeatReadDocumentCount = 1 }
                                consecutiveToolFailures = 0
                            } else consecutiveToolFailures++
                            sessionContext.recordToolOutputInto(history, "read_document '${action.file}'", res.output)
                            pushState(logEntry = "📑 [$timingStr] read_document('${action.file}'): ${if (res.ok) "✅" else "⚠️"} ${res.output.take(120)}")
                        }
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.OcrScreen -> {
                        val docTool = DeviceDocumentTool(appCtx)
                        val cap = runCatching { service.captureScreenshotBase64(maxWidth = 1440, jpegQuality = 92, somSnapshot = null) }.getOrNull()
                        val res = if (!cap.isNullOrBlank()) {
                            val bytes = runCatching { android.util.Base64.decode(cap, android.util.Base64.DEFAULT) }.getOrNull()
                            val bmp = bytes?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
                            if (bmp != null) try { docTool.ocrBitmap(bmp, enginePref = action.engine, mode = action.mode) } finally { bmp.recycle() }
                            else com.localskydive.agent.tools.ToolExecutionResult(false, "Could not decode screenshot for OCR.")
                        } else com.localskydive.agent.tools.ToolExecutionResult(false, "Could not capture screenshot for OCR.")
                        history.add("Tool(ocr_screen ${action.engine}/${action.mode}) => ${res.output}")
                        pushState(logEntry = "👁️ [$timingStr] ocr_screen(${action.engine}/${action.mode}): ${if (res.ok) "✅" else "⚠️"}")
                        skipNextScreenshot = true
                        continue
                    }

                    // === Thinking Brain v3 — Level 1 (AskUser · Skills · Reflect) ===
                    is VlmAction.AskUser -> {
                        val ans = AskUserBridge.ask(
                            appCtx,
                            AskUserRequest(
                                question = action.question,
                                options = action.options,
                                allowFreeText = action.allowFreeText
                            )
                        )
                        if (ans.ok) {
                            sessionContext.pinnedFacts.putUserAnswer(action.question, ans.answer)
                        }
                        val outText = AskUserPolicy.formatHistoryAnswer(ans)
                        history.add(outText)
                        pushState(logEntry = "🤝 [$timingStr] ask_user => ${outText.take(100)}")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.ListSkills -> {
                        val out = AgentSkillLibrary.listForVlm(appCtx, action.query)
                        history.add("Tool(list_skills '${action.query}') => $out")
                        pushState(logEntry = "🧠 [$timingStr] list_skills('${action.query}')")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.ReadSkill -> {
                        val out = AgentSkillLibrary.readForVlm(appCtx, action.name).ifBlank {
                            "Skill '${action.name}' not found."
                        }
                        history.add("Tool(read_skill '${action.name}') => $out")
                        pushState(logEntry = "📖 [$timingStr] read_skill('${action.name}')")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.SaveSkill -> {
                        val msg = AgentSkillLibrary.saveLearned(
                            context = appCtx,
                            name = action.name,
                            description = action.description,
                            content = action.content,
                            apps = action.apps
                        )
                        history.add("Tool(save_skill '${action.name}') => $msg")
                        pushState(logEntry = "💾 [$timingStr] save_skill('${action.name}'): ${msg.take(100)}")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.Wait -> {
                        loopState.consecutiveWaits++
                        val waits = loopState.consecutiveWaits
                        pushState(logEntry = "⏱️ [$timingStr] Wait ${action.seconds}s${RunReport.reasonSuffix(action.reason)}")
                        val until = System.currentTimeMillis() + action.seconds * 1000L
                        while (System.currentTimeMillis() < until && !SafetyGuard.isCancelled()) delay(200L)
                        if (waits <= CanvasScreenPolicy.MAX_FREE_WAITS) {
                            loopState.skipStagnationOnce = true
                            history.add("wait(${action.seconds}s)")
                        } else {
                            history.add("wait(${action.seconds}s) — $waits waits in a row. Act on the image now, or finish and tell the user what is blocking.")
                        }
                        continue
                    }

                    is VlmAction.Reflect -> {
                        val req = reflectorState.decide(step, ReflectorSignals(explicitReflect = true))
                        if (req != null) {
                            val prompt = ReflectorEngine.buildCritiquePrompt(
                                userGoal = trimmed,
                                plan = livingPlan,
                                recentActions = history.takeLast(6),
                                stateLine = StateSummary.stateLine(snapshot),
                                trigger = req.trigger
                            )
                            val cr = vlmClient.completeTextOnly(
                                baseUrl = baseUrl, modelName = modelName, apiKey = apiKey, isExternal = isExt,
                                systemPrompt = ReflectorEngine.CRITIQUE_SYSTEM_PROMPT, userPrompt = prompt, maxTokens = 450
                            )
                            val parsed = ReflectorEngine.parseCritique(cr.content)
                            if (parsed != null && !parsed.isEmpty) {
                                livingPlan = ReflectorEngine.applyCritique(livingPlan, parsed)
                                history.add("SELF-REFLECTION #${req.revisionNumber}: root_cause=${parsed.rootCause} | new_strategy=${parsed.newStrategy}")
                                pushState(logEntry = "🪞 [$timingStr] Self-reflection #${req.revisionNumber}: ${parsed.newStrategy.take(120)}")
                            } else {
                                history.add("Tool(reflect) => No revision suggested; proceed with a different concrete action.")
                            }
                        } else {
                            history.add("Tool(reflect) => Reflection cooldown active; choose a concrete next action.")
                        }
                        skipNextScreenshot = true
                        continue
                    }

                    // === Thinking Brain v3 — Level 2 (Artifacts · Batch · Web · Vault · SearchHistory) ===
                    is VlmAction.ReadArtifact -> {
                        val out = sessionContext.artifacts.readForTool(action.id, action.offset, action.length)
                        history.add(out)
                        pushState(logEntry = "📦 [$timingStr] read_artifact('${action.id}')")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.WebSearch -> {
                        val web = WebResearchTool()
                        val outcome = web.search(action.query, action.maxResults)
                        val formatted = outcome.formatForModel(action.query)
                        sessionContext.recordToolOutputInto(history, "web_search '${action.query}'", formatted)
                        pushState(logEntry = "🌐 [$timingStr] web_search('${action.query}'): ${outcome.hits.size} results")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.FetchUrl -> {
                        val web = WebResearchTool()
                        val outcome = web.fetch(action.url, action.maxChars)
                        val formatted = outcome.formatForModel()
                        sessionContext.recordToolOutputInto(history, "fetch_url '${action.url}'", formatted)
                        pushState(logEntry = "🌐 [$timingStr] fetch_url('${action.url.take(60)}'): ${if (outcome.ok) "✅" else "⚠️"}")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.VaultLookup -> {
                        val out = personalVault?.vlmLookup(action.query) ?: "Personal vault unavailable."
                        history.add("Tool(vault_lookup '${action.query}') => $out")
                        pushState(logEntry = "🔐 [$timingStr] vault_lookup('${action.query}')")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.SearchHistory -> {
                        history.add("Tool(search_history '${action.query}') => No matching archived chat entries.")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.ToolBatch -> {
                        val check = ToolBatchPolicy.validate(action.calls)
                        if (check.accepted.isEmpty()) {
                            val why = check.error.ifBlank { check.rejectedKinds.joinToString(", ") }
                            history.add("Tool(tool_batch) => ⚠️ Rejected: $why")
                        } else {
                            val web = WebResearchTool()
                            val docTool = DeviceDocumentTool(appCtx)
                            val results = kotlinx.coroutines.coroutineScope {
                                check.accepted.mapIndexed { idx, sub ->
                                    async {
                                        val label = StepReviewPolicy.policyKindOf(sub)
                                        val out = when (sub) {
                                            is VlmAction.ListDownloads -> docTool.listDownloadsFormatted(sub.query, sub.ext).output
                                            is VlmAction.ReadDocument -> docTool.readDocument(sub.file, sub.question.ifBlank { trimmed }, sub.maxPages, sub.richLayout, sub.engine, baseUrl, apiKey, modelName, sub.saveTo).output
                                            is VlmAction.ReadFile -> toolBox.readFile(sub.filename).output
                                            is VlmAction.ReadArtifact -> sessionContext.artifacts.readForTool(sub.id, sub.offset, sub.length)
                                            is VlmAction.GetDeviceInfo -> toolBox.getDeviceInfo().output
                                            is VlmAction.GetAppInfo -> toolBox.getAppInfo(sub.appName).output
                                            is VlmAction.ListApps -> toolBox.listInstalledApps(sub.query).output
                                            is VlmAction.GetNotifications -> toolBox.getNotifications(filterPkg = sub.filterPkg).output
                                            is VlmAction.Recall -> LongTermMemoryStore.queryHybrid(appCtx, sub.query, snapshot.packageName, maxChars = 1100)
                                            is VlmAction.ListSkills -> AgentSkillLibrary.listForVlm(appCtx, sub.query)
                                            is VlmAction.ReadSkill -> AgentSkillLibrary.readForVlm(appCtx, sub.name).ifBlank { "Skill '${sub.name}' not found." }
                                            is VlmAction.WebSearch -> web.search(sub.query, sub.maxResults).formatForModel(sub.query)
                                            is VlmAction.FetchUrl -> web.fetch(sub.url, sub.maxChars).formatForModel()
                                            is VlmAction.VaultLookup -> personalVault?.vlmLookup(sub.query) ?: "Personal vault unavailable."
                                            else -> "Skipped unsupported batch item: $label"
                                        }
                                        "[$idx:$label]\n$out"
                                    }
                                }.awaitAll()
                            }
                            val merged = results.joinToString("\n\n").take(ToolBatchPolicy.MAX_COMBINED_CHARS)
                            val warn = if (check.rejectedKinds.isNotEmpty()) "\n[Skipped unsafe calls: ${check.rejectedKinds.joinToString(", ")}]" else ""
                            history.add("Tool(tool_batch ${check.accepted.size}) => $merged$warn")
                            pushState(logEntry = "🧩 [$timingStr] tool_batch (${check.accepted.size} parallel calls)")
                        }
                        skipNextScreenshot = true
                        continue
                    }

                    // === Thinking Brain v3 — Level 3 (Rootless PRoot Linux/Python Sandbox) ===
                    is VlmAction.RunPython -> {
                        pythonStepCounter++
                        val runner = ProotSandboxRunner(appCtx)
                        val res = runner.runPython(action.code, stepIndex = pythonStepCounter, timeoutSec = action.timeoutSec)
                        val safeOut = PromptInjectionSanitizer.sanitize(res.formatForModel(), enabled = prefs.antiPromptInjectionEnabled).text
                        sessionContext.recordToolOutputInto(history, "run_python #$pythonStepCounter", safeOut)
                        pushState(logEntry = "🐧 [$timingStr] run_python #$pythonStepCounter → exit=${res.exitCode} · ${res.durationMs}ms")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.RunLinux -> {
                        val runner = ProotSandboxRunner(appCtx)
                        val res = runner.runShell(action.command, timeoutSec = action.timeoutSec)
                        val safeOut = PromptInjectionSanitizer.sanitize(res.formatForModel(), enabled = prefs.antiPromptInjectionEnabled).text
                        sessionContext.recordToolOutputInto(history, "run_linux", safeOut)
                        pushState(logEntry = "🐧 [$timingStr] run_linux → exit=${res.exitCode} · ${res.durationMs}ms")
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.SandboxExport -> {
                        val runner = ProotSandboxRunner(appCtx)
                        val resolved = runner.resolveWorkspacePath(action.srcPath)
                        if (!resolved.ok || resolved.file == null) {
                            history.add("Tool(sandbox_export '${action.srcPath}') => ⚠️ Rejected: ${resolved.reason}")
                            pushState(logEntry = "📤 [$timingStr] sandbox_export rejected: ${resolved.reason}")
                        } else {
                            val exporter = SandboxExporter(appCtx)
                            val out = exporter.export(resolved.file, action.destFilename)
                            history.add("Tool(sandbox_export '${action.srcPath}') => ${if (out.ok) "✅ ${out.message}" else "⚠️ ${out.message}"}")
                            pushState(logEntry = "📤 [$timingStr] sandbox_export → ${out.publicPath.ifBlank { out.message }}")
                        }
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.DelegateHarness -> {
                        val runner = ProotSandboxRunner(appCtx)
                        val driver = CliHarnessBridge.driverById(action.driver)
                        if (driver == null) {
                            history.add("Tool(delegate_harness '${action.driver}') => ⚠️ Unknown driver (supported: dsh, claude)")
                        } else if (!driver.isInstalled(runner)) {
                            history.add("Tool(delegate_harness '${driver.id}') => ⚠️ Driver '${driver.displayName}' is not installed in the sandbox yet.")
                        } else {
                            val res = driver.runTask(runner, "/workspace", action.task)
                            val safeOut = PromptInjectionSanitizer.sanitize(res.output, enabled = prefs.antiPromptInjectionEnabled).text
                            history.add("Tool(delegate_harness '${driver.id}') => exit=${res.exitCode}\n$safeOut")
                            pushState(logEntry = "🛠️ [$timingStr] delegate_harness(${driver.id}) → exit=${res.exitCode}")
                        }
                        skipNextScreenshot = true
                        continue
                    }

                    is VlmAction.WriteFile -> {
                        val wf = handleWriteFileAction(
                            appCtx, prefs, toolBox, service, action, timingStr, history,
                            filesStartedThisRun, scrolledSinceLastWrite, consecutiveZeroNewLines,
                            onSavePlaybook = { note -> saveLearnedPlaybookIfSuccessful(note) },
                            onLogTotals = { logRunTotals() }
                        )
                        inFileExtractionLoop = true
                        scrolledSinceLastWrite = wf.scrolledSinceLastWrite
                        consecutiveZeroNewLines = wf.consecutiveZeroNewLines
                        if (wf.resetStagnation) stagnantSteps = 0
                        skipNextScreenshot = wf.skipNextScreenshot
                        if (wf.delayMs > 0L) delay(wf.delayMs)
                        if (wf.finished) return@launch
                        continue
                    }

                    is VlmAction.PickItems -> {
                        val pk = handlePickItemsAction(
                            appCtx, service, toolBox, loopState, action, snapshot, trimmed,
                            goalIsRemoveFriend, lastForeignPackage, timingStr, history, ledger, selectedTargetNames
                        )
                        if (SafetyGuard.isCancelled()) return@launch
                        if (pk.createdLedger != null) {
                            ledger = pk.createdLedger
                            inProgressTarget = ""
                            userSelectionText = pk.userSelectionText
                        }
                        if (pk.resetLoopState) {
                            stagnantSteps = 0
                            lastScreenHash = ""
                            consecutiveModelErrors = 0
                        }
                        skipNextScreenshot = pk.skipNextScreenshot
                        continue
                    }

                    is VlmAction.CollectList -> {
                        // استُخرجت كدالة مساعدة (jrif) لتفادي حد 64KB لـinvokeSuspend.
                        val clOutcome = handleCollectListAction(
                            state = loopState,
                            action = action,
                            snapshot = snapshot,
                            screenFp = screenFp,
                            trimmed = trimmed,
                            vdActive = vdActive,
                            service = service,
                            toolBox = toolBox,
                            timingStr = timingStr,
                            skipNextScreenshotIn = skipNextScreenshot,
                            filesStartedThisRun = filesStartedThisRun,
                            lastReachedEndIn = lastCollectListReachedEnd,
                            lastSavedFileIn = lastCollectListSavedFile,
                            lastScreenFpIn = lastCollectListScreenFp
                        )
                        skipNextScreenshot = clOutcome.skipNextScreenshot
                        lastCollectListReachedEnd = clOutcome.lastReachedEnd
                        lastCollectListSavedFile = clOutcome.lastSavedFile
                        lastCollectListScreenFp = clOutcome.lastScreenFp
                        continue
                    }

                    // === GUI Actions (extracted to private suspend helpers to stay well under JVM 64KB method limit!) ===
                                is VlmAction.TapElement,
                    is VlmAction.Tap,
                    is VlmAction.LongPress,
                    is VlmAction.Drag,
                    is VlmAction.Type,
                    is VlmAction.PressKey,
                    is VlmAction.Scroll,
                    is VlmAction.ScrollToText,
                    is VlmAction.FindElement,
                    is VlmAction.ZoomInspect,
                    is VlmAction.Annotate,
                    is VlmAction.Announce,
                    is VlmAction.PointToElement,
                    is VlmAction.Back,
                    is VlmAction.Home -> {
                        val (reviewOutcome, effectiveAction) = reviewStepIfNeeded(loopState, action, snapshot)
                        if (reviewOutcome == StepReviewGate.REJECTED) return@launch
                        if (reviewOutcome == StepReviewGate.RETRY) {
                            skipNextScreenshot = false
                            continue
                        }
                        loopState.skipNextScreenshot = skipNextScreenshot
                        loopState.scrolledSinceLastWrite = scrolledSinceLastWrite
                        loopState.inFileExtractionLoop = inFileExtractionLoop
                        val shouldFinish = handleGuiActionImpl(
                            state = loopState,
                            action = effectiveAction,
                            snapshot = snapshot,
                            snapView = snapView,
                            screenFp = screenFp,
                            preActionGen = preActionGen,
                            preActionWinGen = preThinkWinGen,
                            tag = tag,
                            vlmTotalMs = vlmResp.timings.totalMs,
                            timingStr = timingStr,
                            onMention = { t, r -> noteTargetMention(t, r) },
                            onLogRunTotals = { logRunTotals() }
                        )
                        updateDecisionCacheOutcome(
                            appCtx, trimmed, effectiveAction, snapshot, screenFp,
                            loopState.lastVerifyChanged, fromDecisionCache = false, cacheKeyOverride = null
                        )
                        skipNextScreenshot = loopState.skipNextScreenshot
                        scrolledSinceLastWrite = loopState.scrolledSinceLastWrite
                        if (loopState.resetStagnationRequested) {
                            loopState.resetStagnationRequested = false
                            stagnantSteps = 0
                            lastScreenHash = ""
                        }
                        if (shouldFinish) return@launch
                        continue
                    }

                    is VlmAction.ProfileOpen -> {
                        history.add("profile_open noted: ${action.reason}")
                    }

                    is VlmAction.RequestHandoff -> {
                        // Freedive Phase 4 — OTP/password handoff stops continuous listening immediately.
                        ContinuousVoiceSignals.notifyOtpHandoff()
                        pushState(
                            isRunning = true,
                            badge = "🔐 Waiting for manual action...",
                            logEntry = "🔐 طلب الوكيل تسليماً يدوياً: ${action.reason}"
                        )
                        if (prefs.ttsEnabled) {
                            TtsSpeaker.speak(appCtx, "يرجى إكمال هذه الخطوة يدوياً ثم الضغط على متابعة")
                        }
                        val resumed = HandoffBridge.requestHandoff(appCtx, HandoffReason.MODEL_REQUESTED, action.reason)
                        if (!resumed || SafetyGuard.isCancelled()) {
                            recordRunFailure("إلغاء المستخدم للتسليم اليدوي")
                            logRunTotals()
                            finishWithAnswer(
                                appCtx,
                                prefs,
                                badge = "Stopped",
                                answer = "Task stopped at your request.",
                                logEntry = "🛑 ألغى المستخدم المتابعة"
                            )
                            return@launch
                        }
                        lastCompletedHandoffSig = handoffSig
                        stagnantSteps = 0
                        history.add("User completed manual handoff step (${action.reason}). Continue.")
                        pushState(logEntry = "✅ استأنف المستخدم المهمة")
                    }

                    is VlmAction.Remember,
                    is VlmAction.Recall,
                    is VlmAction.McpCall,
                    is VlmAction.SetAlarm,
                    is VlmAction.SetTimer,
                    is VlmAction.CreateCalendarEvent,
                    is VlmAction.GetNotifications -> {
                        val auxRes = handleAuxOsToolAction(
                            appCtx, toolBox, action, trimmed, lastForeignPackage, timingStr, history
                        )
                        if (auxRes.updatedMemoryBlock != null) memoryBlock = auxRes.updatedMemoryBlock
                        if (auxRes.skipNext) skipNextScreenshot = true
                        if (auxRes.delayMs > 0L) delay(auxRes.delayMs)
                        continue
                    }
                }

                delay(420L)
            }

            logRunTotals()
            pushState(
                isRunning = false,
                badge = "Session Complete",
                answer = "Reached safety circuit-breaker limit ($emergencyCircuitBreaker steps).",
                logEntry = "ℹ️ توقف وقائي بعد $emergencyCircuitBreaker خطوة"
            )
            } finally {
                RunTrace.finish(appCtx, traceRunId)
                service.removeServiceEventListener(serviceListener)
                if (!vdActive) {
                    SkydiveOverlays.setVisibleForScreenshot(true)
                    SkydiveOverlays.setKeepScreenOn(false)
                    SkydiveOverlays.clearAnnotations()
                    FloatingOverlayService.setTemporarilyHidden(false)
                }
            }
        }
    }

    /** نتيجة معالجة أداة collect_list (jrif: استُخرجت من حلقة الوكيل لتفادي حد 64KB لـinvokeSuspend). */
    private data class CollectListOutcome(
        val skipNextScreenshot: Boolean,
        val lastReachedEnd: Boolean,
        val lastSavedFile: String,
        val lastScreenFp: String
    )

    /**
     * jrif: معالجة أداة `collect_list` — نُقلت كما هي من `executeCommand$1.invokeSuspend` (الذي صار
     * على حد JVM 64KB) إلى دالة عضوية مستقلة. السلوك مطابق تماماً للأصل.
     */
    private suspend fun handleCollectListAction(
        state: GuiLoopState,
        action: VlmAction.CollectList,
        snapshot: ScreenSnapshot,
        screenFp: String,
        trimmed: String,
        vdActive: Boolean,
        service: SkydiveAccessibilityService,
        toolBox: AndroidToolBox,
        timingStr: String,
        skipNextScreenshotIn: Boolean,
        filesStartedThisRun: MutableSet<String>,
        lastReachedEndIn: Boolean,
        lastSavedFileIn: String,
        lastScreenFpIn: String
    ): CollectListOutcome {
        val loopState = state
        val history = state.history
        var skipNextScreenshot = skipNextScreenshotIn
        var lastCollectListReachedEnd = lastReachedEndIn
        var lastCollectListSavedFile = lastSavedFileIn
        var lastCollectListScreenFp = lastScreenFpIn
        fun outcome() = CollectListOutcome(
            skipNextScreenshot, lastCollectListReachedEnd, lastCollectListSavedFile, lastCollectListScreenFp
        )
        loopState.consecutiveReobserves = 0
        if (vdActive) {
            history.add("Tool(collect_list) => Not supported on VirtualDisplay. Use scroll/tap_element instead.")
            pushState(logEntry = "ℹ️ collect_list غير مدعوم على الشاشة الافتراضية")
            skipNextScreenshot = true
            return outcome()
        }
        if (lastCollectListReachedEnd &&
            lastCollectListSavedFile.isNotBlank() &&
            lastCollectListScreenFp == screenFp
        ) {
            history.add(
                "Tool(collect_list) => SKIPPED: already collected to end of list and saved to '$lastCollectListSavedFile'. Do NOT call collect_list again. If the user needs to choose items from the saved list, call {\"action\":\"pick_items\",\"title\":\"اختر من القائمة\",\"source_file\":\"$lastCollectListSavedFile\",\"multi_select\":true} now."
            )
            pushState(logEntry = "🔄 [Anti-Loop] منع تكرار collect_list — القائمة محفوظة بالفعل في $lastCollectListSavedFile")
            skipNextScreenshot = true
            return outcome()
        }
        val wantsSaveOrPick = TaskLedgerStore.requestsFreshSelection(trimmed) ||
            trimmed.contains("ملف", ignoreCase = true) ||
            trimmed.contains("احفظ", ignoreCase = true) ||
            trimmed.contains("حفظ", ignoreCase = true) ||
            trimmed.contains("save", ignoreCase = true) ||
            trimmed.contains("file", ignoreCase = true) ||
            trimmed.contains("قائمة", ignoreCase = true) ||
            trimmed.contains("قائمه", ignoreCase = true)
        val autoFilename = "collected_list.txt"
        val continuedSaveFile = if (!lastCollectListReachedEnd && lastCollectListSavedFile.isNotBlank()) {
            lastCollectListSavedFile
        } else {
            ""
        }
        val effectiveSaveAs = action.saveAs
            .ifBlank { continuedSaveFile }
            .ifBlank { if (wantsSaveOrPick) autoFilename else "" }
        pushState(
            isRunning = true,
            badge = "📜 Collecting list...",
            logEntry = "📜 [$timingStr] collect_list: جمع تلقائي بالتمرير (حد ${action.maxScrolls} تمريرات${if (effectiveSaveAs.isNotBlank()) " · حفظ: $effectiveSaveAs" else ""})..."
        )
        val collected = service.collectScrollableList(action.maxScrolls)
        if (collected.ok) {
            val body = collected.items.joinToString("\n")
            var saveNote = ""
            var savedFileLabel = ""
            if (effectiveSaveAs.isNotBlank()) {
                val fileKey = effectiveSaveAs.trim().lowercase()
                val effectiveAppend = !filesStartedThisRun.add(fileKey)
                val wr = toolBox.writeFile(
                    rawFilename = effectiveSaveAs,
                    content = body,
                    append = effectiveAppend,
                    includeScrollHint = false
                )
                saveNote = " | ${wr.output}"
                if (wr.ok) savedFileLabel = effectiveSaveAs
                pushState(logEntry = "💾 [$timingStr] collect_list save (append=$effectiveAppend): ${wr.output}")
            }
            val sample = if (collected.items.size <= 10) {
                collected.items.joinToString("\n")
            } else {
                collected.items.take(5).joinToString("\n") +
                    "\n... (${collected.items.size - 10} more items omitted) ...\n" +
                    collected.items.takeLast(5).joinToString("\n")
            }
            val reachedEnd = collected.stopReason == ListCollectStopReason.REACHED_END
            val nextGuidance = when {
                savedFileLabel.isNotBlank() && reachedEnd ->
                    "Reached END of list and saved all unique items to '$savedFileLabel'. Do NOT call collect_list again and do NOT rewrite the file. If the user needs to choose items, call {\"action\":\"pick_items\",\"title\":\"اختر من القائمة\",\"source_file\":\"$savedFileLabel\",\"multi_select\":true} immediately."
                savedFileLabel.isNotBlank() && (collected.stopReason == ListCollectStopReason.HIT_MAX_SCROLLS || collected.stopReason == ListCollectStopReason.HIT_MAX_ITEMS) ->
                    "Saved batch to '$savedFileLabel' (stopped: ${collected.stopReason.name}; more items may exist below). Call collect_list again with save_as=\"$savedFileLabel\" to append more items, OR call pick_items with source_file=\"$savedFileLabel\" if done collecting."
                savedFileLabel.isNotBlank() ->
                    "Saved to '$savedFileLabel' (stop=${collected.stopReason.name}). Call {\"action\":\"pick_items\",\"title\":\"اختر من القائمة\",\"source_file\":\"$savedFileLabel\",\"multi_select\":true} to let the user select."
                else ->
                    "NOT saved to any file (save_as was empty). Pass save_as to save to a file."
            }
            history.add(
                "Tool(collect_list '${savedFileLabel.ifBlank { "unsaved" }}') => ${collected.items.size} items, ${collected.scrolls} scroll(s), stop=${collected.stopReason.name} [${collected.note}]$saveNote\nSample:\n$sample\n$nextGuidance"
            )
            pushState(
                isRunning = true,
                badge = "📜 Collected ${collected.items.size} items",
                logEntry = "📜 [$timingStr] collect_list (${collected.stopReason.name}): ${collected.note}$saveNote"
            )
            loopState.lastActionFeedback = "✅ collect_list collected ${collected.items.size} items (${collected.scrolls} scrolls, ${collected.stopReason.name})${if (savedFileLabel.isNotBlank()) " → saved to $savedFileLabel" else ""}."
            val afterCollectSnap = captureSnapshotFor(service, vdActive)
            lastCollectListScreenFp = ScreenVerifier.fingerprint(snapshotToVerifierView(afterCollectSnap))
            lastCollectListSavedFile = savedFileLabel
            lastCollectListReachedEnd = reachedEnd && savedFileLabel.isNotBlank()
            skipNextScreenshot = savedFileLabel.isNotBlank() && reachedEnd
        } else {
            history.add("Tool(collect_list) => Error: ${collected.note}")
            pushState(logEntry = "⚠️ [$timingStr] collect_list: ${collected.note}")
            loopState.lastActionFeedback = "⚠️ collect_list failed: ${collected.note}"
            skipNextScreenshot = false
        }
        return outcome()
    }

    private data class TurboDecisionOut(
        val decInputTokens: Int = 0,
        val scrolled: Boolean = false,
        val handledContinue: Boolean = false,
        val finished: Boolean = false
    )

    private suspend fun runTurboDecisionStep(
        appCtx: Context,
        prefs: AgentPreferences,
        service: SkydiveAccessibilityService,
        loopState: GuiLoopState,
        geminiKeyForDecision: String,
        trimmed: String,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenshotB64: String?,
        screenFp: String,
        screenBlocked: MutableSet<Int>,
        history: MutableList<String>,
        recentTapKeys: ArrayDeque<String>,
        recordedToolSteps: MutableList<LearnedStep>,
        ledger: TaskLedger?,
        vdActive: Boolean,
        allowCallControls: Boolean,
        goalIsRemoveFriend: Boolean,
        step: Int,
        preActionGen: Long,
        preThinkWinGen: Long,
        onCheckFreshness: suspend (Long, Long, String) -> String,
        onRecordFailure: (String) -> Unit,
        onSavePlaybook: () -> Unit,
        onLogTotals: () -> Unit,
        onMention: (String) -> Unit
    ): TurboDecisionOut {
        val dec = decisionClient.evaluateStep(
            apiKey = geminiKeyForDecision,
            userGoal = trimmed,
            snapshot = snapshot,
            screenshotBase64 = screenshotB64,
            history = history,
            blockedIndices = screenBlocked,
            sanitizePromptInjection = prefs.antiPromptInjectionEnabled,
            lastActionFeedback = loopState.lastActionFeedback,
            skipReasonIfUnchanged = loopState.lastTapProducedNoChange
        )
        if (SafetyGuard.isCancelled()) return TurboDecisionOut(finished = true)
        if (!dec.ok) {
            pushState(logEntry = "⚠️ [${dec.modelUsed}] ${dec.errorMessage} — falling back to main model...")
            return TurboDecisionOut()
        }
        val decTok = dec.inputTokens
        val confPct = (dec.choiceConfidence * 100).toInt()
        val goalPct = (dec.goalAchievedProb * 100).toInt()
        val dangerPct = (dec.dangerProb * 100).toInt()

        if (prefs.safetyGuardEnabled && dec.dangerProb >= 0.85) {
            onLogTotals()
            finishWithAnswer(
                appCtx, prefs,
                badge = "🔒 Decision2 Block",
                answer = "Stopped by Safety Guard: screen contains a payment or sensitive action ($dangerPct%).",
                logEntry = "🔒 [⚡ ${dec.modelUsed} · ${dec.latencyMs}ms] safety block (danger=$dangerPct%)"
            )
            return TurboDecisionOut(decTok, finished = true)
        }

        val ledgerRemainingNow = ledger?.remaining.orEmpty()
        if (step > 1 && dec.goalAchievedProb >= 0.90 && ledgerRemainingNow.isEmpty()) {
            onSavePlaybook()
            onLogTotals()
            finishWithAnswer(
                appCtx, prefs,
                badge = "⚡ Done · ${dec.latencyMs}ms",
                answer = "Goal achieved successfully ✅",
                logEntry = "✅ [⚡ ${dec.modelUsed} · ${dec.latencyMs}ms | $decTok tok] Goal achieved (goal=$goalPct%)"
            )
            return TurboDecisionOut(decTok, finished = true)
        } else if (step > 1 && dec.goalAchievedProb >= 0.90 && ledgerRemainingNow.isNotEmpty()) {
            history.add("⚠️ Decision2 reported goal=$goalPct% but Task Ledger has remaining targets: [${ledgerRemainingNow.joinToString(", ")}]. Continue with the next target.")
            pushState(logEntry = "📒 [Decision2] Goal $goalPct% but ${ledgerRemainingNow.size} target(s) remaining — continuing")
        }

        val minDecisionConf = if (dec.chosenOption.startsWith("el_")) 0.75 else 0.65
        if (dec.chosenOption.isBlank() || dec.choiceConfidence < minDecisionConf) {
            pushState(logEntry = "⚡ [${dec.modelUsed} · ${dec.latencyMs}ms] Handing off to main model (choice=${dec.chosenOption}, conf=$confPct%, goal=$goalPct%)")
            return TurboDecisionOut(decTok)
        }

        when {
            dec.chosenOption.startsWith("el_") -> {
                val idx = dec.chosenOption.removePrefix("el_").toIntOrNull()
                val el = idx?.let { id -> snapshot.elements.firstOrNull { it.index == id } } ?: return TurboDecisionOut(decTok)
                if (el.displayLabel.isBlank() || el.bestLogLabel.startsWith("#")) {
                    screenBlocked.add(el.index)
                    history.add("🛡️ Decision2 picked an unlabeled control [${el.index}] (${el.bestLogLabel}) — skipped for main model.")
                    pushState(logEntry = "🛡️ [Decision2] Skipped unlabeled [${el.index}]")
                    return TurboDecisionOut(decTok)
                }
                if (!allowCallControls && SafetyGuard.isCallControl(el.displayLabel, el.viewId)) {
                    screenBlocked.add(el.index)
                    history.add("⚠️ BLOCKED TAP: [${el.index}] \"${el.bestLogLabel}\" is a CALL button.")
                    pushState(logEntry = "🛡️ [Decision2] Blocked unsolicited call control [${el.index}]")
                    return TurboDecisionOut(decTok)
                }
                if (goalIsRemoveFriend && LocalVlmClient.isAddFriendControlLabel(el.displayLabel, el.viewId)) {
                    screenBlocked.add(el.index)
                    history.add("⚠️ BLOCKED TAP: [${el.index}] \"${el.bestLogLabel}\" is an ADD/ACCEPT/FOLLOW control during removal task.")
                    pushState(logEntry = "🛡️ [Decision2] Blocked add/accept control [${el.index}]")
                    return TurboDecisionOut(decTok)
                }
                val decTapKey = "$screenFp|xy_${el.tapCenterX / 50}_${el.tapCenterY / 50}"
                if (recentTapKeys.contains(decTapKey)) {
                    screenBlocked.add(el.index)
                    pushState(logEntry = "🔄 [Anti-Loop Decision2] Skipped repeated [${el.index}]")
                    return TurboDecisionOut(decTok)
                }
                if (snapshot.packageName == appCtx.packageName &&
                    (el.displayLabel.contains("Run") || el.viewId.contains("btnRunCommand"))
                ) {
                    history.add("Blocked tapping LocalSkydive own Run button — reply directly.")
                    return TurboDecisionOut(decTok, handledContinue = true)
                }
                when (onCheckFreshness(preActionGen, preThinkWinGen, snapshot.packageName)) {
                    "abort" -> return TurboDecisionOut(decTok, finished = true)
                    "screen_off" -> {
                        onLogTotals()
                        finishWithAnswer(appCtx, prefs, "🔒 Screen locked", "Task stopped because the screen turned off.", "🔒 Auto-stopped on screen lock")
                        return TurboDecisionOut(decTok, finished = true)
                    }
                    "window_unstable" -> {
                        onRecordFailure("window unstable during thinking")
                        onLogTotals()
                        finishWithAnswer(appCtx, prefs, "⚠️ Window Unstable", "Active window changed 3 times while thinking — auto-stopped.", "⚠️ Auto-stopped: window unstable")
                        return TurboDecisionOut(decTok, finished = true)
                    }
                    "reobserve" -> return TurboDecisionOut(decTok, handledContinue = true)
                }
                if (!isDecision2TapTargetStillFresh(service, vdActive, snapshot, el)) {
                    screenBlocked.add(el.index)
                    history.add("⚠️ [Decision2] [${el.index}] \"${el.bestLogLabel}\" is stale on fresh snapshot — handing off.")
                    return TurboDecisionOut(decTok, handledContinue = true)
                }
                recentTapKeys.addLast(decTapKey)
                if (recentTapKeys.size > 8) recentTapKeys.removeFirst()
                screenBlocked.add(el.index)
                val tx = el.tapCenterX.toFloat()
                val ty = el.tapCenterY.toFloat()
                if (!vdActive && prefs.liveAnnotationsEnabled) {
                    TapIndicatorOverlay.showTapWithBox(appCtx, tx, ty, el.effectiveBounds, el.bestLogLabel.take(26))
                    SkydiveOverlays.announce("⚡ ${el.bestLogLabel.take(28)}", 1600L)
                }
                if (vdActive && VirtualDisplayController.isActive()) VirtualDisplayController.tap(tx, ty) else service.tapAt(tx, ty)
                onMention(el.displayLabel)
                val note = "tap_element([${el.index}] \"${el.bestLogLabel}\" @${tx.toInt()},${ty.toInt()})"
                history.add(note)
                pushState(isRunning = true, badge = "⚡ ${dec.latencyMs}ms ($confPct%)", answer = "Quick tap: ${el.bestLogLabel}", logEntry = "⚡ [${dec.modelUsed} · ${dec.latencyMs}ms | conf=$confPct% | $decTok tok] $note")
                verifyScreenChangeImpl(
                    loopState, snapshot, snapView, screenFp, "tap", note, decTapKey,
                    targetElement = el, tapX = tx.toInt(), tapY = ty.toInt(),
                    allowSelfHeal = true, settleMs = 420L, learnedStep = LearnedStep("gui_tap", el.bestLogLabel, el.viewId)
                )
                return TurboDecisionOut(decTok, handledContinue = true)
            }
            dec.chosenOption == "scroll_down" -> {
                recordedToolSteps.add(LearnedStep("gui_scroll", "down"))
                if (vdActive && VirtualDisplayController.isActive()) VirtualDisplayController.scroll("down") else service.scroll("down")
                history.add("scroll(down)")
                pushState(logEntry = "⚡ [${dec.modelUsed} · ${dec.latencyMs}ms | conf=$confPct%] scroll(down)")
                delay(500L)
                return TurboDecisionOut(decTok, scrolled = true, handledContinue = true)
            }
            dec.chosenOption == "scroll_up" -> {
                recordedToolSteps.add(LearnedStep("gui_scroll", "up"))
                if (vdActive && VirtualDisplayController.isActive()) VirtualDisplayController.scroll("up") else service.scroll("up")
                history.add("scroll(up)")
                pushState(logEntry = "⚡ [${dec.modelUsed} · ${dec.latencyMs}ms | conf=$confPct%] scroll(up)")
                delay(500L)
                return TurboDecisionOut(decTok, scrolled = true, handledContinue = true)
            }
            dec.chosenOption == "go_back" -> {
                recordedToolSteps.add(LearnedStep("gui_back"))
                if (vdActive && VirtualDisplayController.isActive()) VirtualDisplayController.pressBack() else service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                history.add("back")
                pushState(logEntry = "⚡ [${dec.modelUsed} · ${dec.latencyMs}ms | conf=$confPct%] back")
                delay(700L)
                return TurboDecisionOut(decTok, handledContinue = true)
            }
        }
        return TurboDecisionOut(decTok)
    }

    private fun estimateRunCostUsd(
        modelName: String,
        mainIn: Int,
        mainOut: Int,
        decIn: Int
    ): Double {
        val decCost = (decIn / 1_000_000.0) * 0.10
        val m = modelName.lowercase()
        val (inPer1M, outPer1M) = when {
            m.contains("sico-gui") || m.contains("local") -> Pair(0.0, 0.0)
            m.contains("gemini-4-hydrogen") -> Pair(1.50, 7.50)
            m.contains("gemini-4-carbon") -> Pair(2.00, 10.00)
            m.contains("gemini-4-neon") -> Pair(3.00, 15.00)
            m.contains("gemini-3.5-flash-lite") -> Pair(0.30, 2.50)
            m.contains("gemini-3.8-flash") || m.contains("gemini-3.6-flash") -> Pair(0.75, 3.75)
            m.contains("gpt-4o-mini") -> Pair(0.15, 0.60)
            else -> return if (decIn > 0) decCost else -1.0
        }
        return ((mainIn / 1_000_000.0) * inPer1M) + ((mainOut / 1_000_000.0) * outPer1M) + decCost
    }

    private suspend fun replayLearnedStep(
        toolBox: AndroidToolBox,
        step: LearnedStep,
        safetyEnabled: Boolean
    ): String {
        return when (step.action) {
            "open_app" -> toolBox.openApp(step.param1).output
            "get_app_info" -> toolBox.getAppInfo(step.param1).output
            "get_device_info" -> toolBox.getDeviceInfo().output
            "open_uri" -> toolBox.openUri(step.param1, safetyEnabled).output
            "open_settings" -> toolBox.openSettings(step.param1).output
            "media_control" -> toolBox.mediaControl(step.param1).output
            "shizuku_shell" -> ShizukuBridge.runSafeShell(step.param1)
            else -> "تم"
        }
    }

    internal fun finishWithAnswer(
        context: Context,
        prefs: AgentPreferences,
        badge: String,
        answer: String,
        logEntry: String,
        anchorIndex: Int = -1,
        snapshot: ScreenSnapshot? = null,
        allowFloatingCard: Boolean = true
    ) {
        val cur = _state.value
        val ts = timeFmt.format(Date())
        val msg = ChatMessage(
            command = cur.lastCommand.ifBlank { "Direct command" },
            answer = answer,
            badge = badge,
            timestamp = ts
        )
        pushState(
            isRunning = false,
            runState = AgentRunState.IDLE,
            badge = badge,
            answer = answer,
            logEntry = logEntry,
            chatMessage = msg
        )
        notifyTaskCompleted(context, badge, answer)
        if (prefs.liveAnnotationsEnabled && badge.isNotBlank()) {
            SkydiveOverlays.showEndPill(badge, 2600L)
        }
        if (prefs.ttsEnabled && answer.isNotBlank()) {
            TtsSpeaker.speak(context, answer)
        }
        // Freedive Phase 2 — Smart floating answer card (draggable + avoids anchor & keyboard + follow-up)
        if (allowFloatingCard && prefs.showFloatingAnswerCard && answer.isNotBlank() && !badge.startsWith("❌") &&
            !InkOverlayController.isShowing()
        ) {
            FloatingAnswerOverlay.showForAnswer(
                context = context,
                question = cur.lastCommand,
                answer = answer,
                modelSignature = modelSignature(prefs),
                anchorIndex = anchorIndex,
                snapshot = snapshot
            )
        }
    }

    private fun notifyTaskCompleted(context: Context, titleBadge: String, body: String) {
        // 1. Short tactile vibration so you feel completion immediately
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }

        // 2. Heads-up completion notification with sound (visible over any app!)
        try {
            val channelId = "local_skydive_done_alerts"
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "تنبيهات اكتمال المهام",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    enableVibration(true)
                }
                nm.createNotificationChannel(channel)
            }
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_skydive)
                .setContentTitle("✅ LocalSkydive أنهى المهمة · $titleBadge")
                .setContentText(body.take(140))
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(2001, notif)
        } catch (_: Exception) {
        }

        // 3. On-screen Toast banner
        try {
            Toast.makeText(context, "✅ اكتملت المهمة: ${body.take(100)}", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
    }

    internal fun pushState(
        isRunning: Boolean? = null,
        command: String? = null,
        badge: String? = null,
        answer: String? = null,
        logEntry: String? = null,
        chatMessage: ChatMessage? = null,
        runState: AgentRunState? = null
    ) {
        val cur = _state.value
        val ts = timeFmt.format(Date())
        val updatedLogs = if (logEntry != null) {
            val line = RunJournal.appendLog(ts, logEntry)
            (listOf(line) + cur.logs).take(120)
        } else {
            cur.logs
        }
        val updatedChat = if (chatMessage != null) {
            (listOf(chatMessage) + cur.chatHistory).take(30)
        } else {
            cur.chatHistory
        }
        val nextRunning = isRunning ?: cur.isRunning
        RunJournal.onRunningChanged(nextRunning)
        val nextRunState = runState ?: when {
            !nextRunning -> AgentRunState.IDLE
            cur.runState == AgentRunState.PAUSED -> AgentRunState.PAUSED
            else -> AgentRunState.RUNNING
        }
        _state.value = cur.copy(
            isRunning = nextRunning,
            lastCommand = command ?: cur.lastCommand,
            statusBadge = badge ?: cur.statusBadge,
            answerText = answer ?: cur.answerText,
            chatHistory = updatedChat,
            logs = updatedLogs,
            runState = nextRunState
        )
    }

    private val removalSuccessPhrases = listOf(
        "تمت الازاله", "تمت ازاله", "تم الازاله", "تم ازاله",
        "تم حذف الصديق", "تمت ازاله الصديق", "تم حذف الصداقه", "تم الغاء الصداقه", "تم الحذف",
        "removed friend", "friend removed", "removed from friends", "no longer friends"
    )

    /**
     * Returns the UI text that proves a friend was removed (explicit success toast / confirmation
     * wording only — NEVER "the name is not visible in the list"). Stronger live UI evidence is the
     * confirmation dialog «as a friend?» being gone AND a «Done» button appearing.
     */
    private fun detectRemovalSuccessSignal(snapshot: ScreenSnapshot): String? {
        for (el in snapshot.elements) {
            val raw = (el.text + " " + el.contentDescription).trim()
            if (raw.isBlank()) continue
            val lite = SkillMemoryStore.normalizeArabicLite(raw).replace(Regex("""\s+"""), " ").trim()
            if (removalSuccessPhrases.any { lite.contains(it) }) {
                return raw.take(90)
            }
        }
        return null
    }

    /**
     * Scans EVERY element under (or within 10px of) the tap point for a Call/Video Call control.
     */
    private fun findCallControlAtTapPoint(snapshot: ScreenSnapshot, x: Float, y: Float): UiElement? {
        val margin = 10f
        val under = snapshot.elements.filter { el ->
            x >= el.bounds.left - margin && x <= el.bounds.right + margin &&
                y >= el.bounds.top - margin && y <= el.bounds.bottom + margin &&
                (el.clickable || el.editable || el.displayLabel.isNotBlank() || el.viewId.isNotBlank())
        }
        val callCandidates = under.filter { SafetyGuard.isCallControl(it.displayLabel, it.viewId) }
        if (callCandidates.isNotEmpty()) {
            return callCandidates.minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
        }
        return findElementAtTapPoint(snapshot, x, y)?.takeIf {
            SafetyGuard.isCallControl(it.displayLabel, it.viewId)
        }
    }

    /**
     * Scans EVERY element under (or within 10px of) the tap point with [matches], so an unlabeled
     * inner child never hides the surrounding control. Falls back to the single best element from
     * findElementAtTapPoint.
     */
    private fun findControlAtTapPoint(
        snapshot: ScreenSnapshot,
        x: Float,
        y: Float,
        matches: (UiElement) -> Boolean
    ): UiElement? {
        val margin = 10f
        val under = snapshot.elements.filter { el ->
            x >= el.bounds.left - margin && x <= el.bounds.right + margin &&
                y >= el.bounds.top - margin && y <= el.bounds.bottom + margin &&
                (el.clickable || el.editable || el.displayLabel.isNotBlank() || el.viewId.isNotBlank())
        }
        val candidates = under.filter(matches)
        if (candidates.isNotEmpty()) {
            return candidates.minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
        }
        return findElementAtTapPoint(snapshot, x, y)?.takeIf(matches)
    }

    /** Add/Accept/Follow control under the tap point (blocked during a remove-friend task). */
    private fun findAddFriendControlAtTapPoint(snapshot: ScreenSnapshot, x: Float, y: Float): UiElement? =
        findControlAtTapPoint(snapshot, x, y) { LocalVlmClient.isAddFriendControlLabel(it.displayLabel, it.viewId) }

    /**
     * Finds the UI element under a raw tap point (pixels). Prefers the smallest labeled/clickable
     * element containing the point (never an unlabeled inner child when a labeled one covers the
     * point) so an "Add" button under the finger is detected; falls back to the nearest clickable
     * element within 160px.
     */
    private fun findElementAtTapPoint(snapshot: ScreenSnapshot, x: Float, y: Float): UiElement? {
        val xi = x.toInt()
        val yi = y.toInt()
        val inside = snapshot.elements.filter { el ->
            el.bounds.contains(xi, yi) &&
                (el.clickable || el.editable || el.displayLabel.isNotBlank() || el.viewId.isNotBlank())
        }
        if (inside.isNotEmpty()) {
            val labeled = inside.filter { it.displayLabel.isNotBlank() || it.viewId.isNotBlank() }
            return labeled.ifEmpty { inside }
                .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
        }
        val maxDist2 = 160L * 160L
        return snapshot.elements
            .filter { it.clickable || it.editable }
            .map { el -> el to (sq(el.centerX - xi) + sq(el.centerY - yi)) }
            .filter { it.second <= maxDist2 }
            .minByOrNull { it.second }
            ?.first
    }

    /**
     * Returns the UI element that actually lies under a raw tap point for the live tap guard:
     * if ANY labeled element covers the point the point counts as labeled (navigation tap),
     * otherwise the smallest element covering the point is returned (e.g. an unlabeled / obfuscated
     * node the model may only tap with a visual-verification reason). Null when nothing lies under
     * the point.
     */
    private fun elementUnderPointForGuard(snapshot: ScreenSnapshot, x: Float, y: Float): UiElement? {
        val xi = x.toInt()
        val yi = y.toInt()
        val inside = snapshot.elements.filter { el ->
            el.bounds.contains(xi, yi) &&
                (el.clickable || el.editable || el.displayLabel.isNotBlank() || el.viewId.isNotBlank())
        }
        if (inside.isEmpty()) return null
        val labeled = inside.filter { it.displayLabel.isNotBlank() }
        return labeled.ifEmpty { inside }
            .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
    }

    private fun normalizeLabelForMatch(text: String): String =
        SkillMemoryStore.normalizeArabicLite(text)
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    /**
     * Returns the ledger target mentioned in a UI label / typed text / tap reason:
     * the text may contain the full target name, or be a prefix of it (e.g. typed search "بنت السودان").
     */
    private fun matchingTargetIn(targets: List<String>, text: String): String? {
        if (text.isBlank()) return null
        val x = normalizeLabelForMatch(text)
        if (x.length < 3) return null
        return targets.firstOrNull { target ->
            val n = normalizeLabelForMatch(target)
            n.length >= 2 && (x.contains(n) || (n.contains(x) && x.length >= 5))
        }
    }

    internal class GuiLoopState(
        val appCtx: Context,
        val prefs: AgentPreferences,
        val service: SkydiveAccessibilityService,
        val vdActive: Boolean,
        val allowCallControls: Boolean,
        val goalIsRemoveFriend: Boolean,
        val goalIsDrawing: Boolean = false,
        val drawingEraseRequested: Boolean = false,
        val drawingInkDefault: Boolean = false,
        val canvasRouteRequested: Boolean = false,
        val canvasStylusUnavailable: Boolean = false,
        val inkStyle: InkStyle = InkStyle.DEFAULT,
        val penSettingsToggleCounts: MutableMap<String, Int> = mutableMapOf(),
        val history: MutableList<String>,
        val recentTapKeys: ArrayDeque<String>,
        val actionHistory: MutableList<ScreenVerifier.ActionRecord>,
        val recordedToolSteps: MutableList<LearnedStep>,
        val userTouchedDuringRun: AtomicBoolean = AtomicBoolean(false),
        val screenTurnedOff: AtomicBoolean = AtomicBoolean(false),
        var lastActionFeedback: String = "",
        var lastTapProducedNoChange: Boolean = false,
        var lastVerifyChanged: Boolean = false,
        var pendingZoomRegion: FloatArray? = null,
        var lastZoomReason: String = "",
        var skipNextScreenshot: Boolean = false,
        var scrolledSinceLastWrite: Boolean = true,
        var inFileExtractionLoop: Boolean = false,
        var resetStagnationRequested: Boolean = false,
        var skipStagnationOnce: Boolean = false,
        var consecutiveReobserves: Int = 0,
        val stepSummaries: MutableList<String> = mutableListOf(),
        var currentStep: Int = 0,
        var verifiedActions: Int = 0,
        var noEffectActions: Int = 0,
        var abortRunRequested: Boolean = false,
        var reviewInteractionBaseline: Long = -1L,
        var canvasAutoDrawBlocked: Boolean = false,
        var switchToInkPending: Boolean = false,
        var inkSwitchRejects: Int = 0,
        var inkDefaultRejects: Int = 0,
        // Game/canvas screens (CanvasScreenPolicy): track visual change epoch and pending action.
        var canvasScreen: Boolean = false,
        var canvasEpoch: Int = 0,
        var canvasThumb: PixelVerifier.Thumb? = null,
        var canvasPackage: String = "",
        var pendingCanvasAction: PendingCanvasAction? = null,
        var blindCanvasSteps: Int = 0,
        var consecutiveWaits: Int = 0
    )

    private const val STEP_FRAME_REUSE_MS = 900L

    internal data class PendingCanvasAction(
        val kind: String,
        val desc: String,
        val targetKey: String,
        val beforeFp: String,
        val x: Int,
        val y: Int
    )

    private fun canvasThumbOf(bitmap: Bitmap): PixelVerifier.Thumb? = try {
        val n = 64
        val scaled = Bitmap.createScaledBitmap(bitmap, n, n, true)
        val pixels = IntArray(n * n)
        scaled.getPixels(pixels, 0, n, 0, 0, n, n)
        if (scaled !== bitmap) scaled.recycle()
        PixelVerifier.thumbFromArgb(pixels, n, n)
    } catch (_: Throwable) {
        null
    }

    private fun isCanvasForRun(
        appCtx: Context,
        loopState: GuiLoopState,
        view: ScreenVerifier.SnapshotView
    ): Boolean = !loopState.vdActive &&
        !loopState.goalIsDrawing &&
        view.packageName != appCtx.packageName &&
        !DrawingMacro.isDrawingAppPackage(view.packageName) &&
        CanvasScreenPolicy.isCanvasScreen(view)

    /**
     * Secondary UI reading channel via Shizuku (`UiAutomation` with
     * `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1`).
     * Only queried when the primary accessibility tree is sparse or an incomplete WebView.
     */
    private suspend fun enrichWithSecondaryUiTree(
        prefs: AgentPreferences,
        snapshot: ScreenSnapshot,
        virtualDisplayActive: Boolean
    ): ScreenSnapshot {
        val shizukuReady = runCatching { ShizukuBridge.hasPermission() }.getOrDefault(false)
        if (!SecondaryUiTreeMerger.shouldQuerySecondary(
                snapshot = snapshot,
                deepReadEnabled = prefs.screenDeepReadEnabled,
                shizukuReady = shizukuReady,
                safetyEnabled = prefs.safetyGuardEnabled,
                virtualDisplayActive = virtualDisplayActive
            )
        ) {
            return snapshot
        }
        val secondaryJson = withTimeoutOrNull(1800L) {
            runCatching { ShizukuBridge.dumpSecondaryUiTreeJson(maxNodes = 200) }.getOrNull()
        } ?: return snapshot
        val merged = SecondaryUiTreeMerger.parseAndMerge(
            primary = snapshot,
            secondaryJson = secondaryJson,
            antiPromptInjectionEnabled = prefs.antiPromptInjectionEnabled,
            safetyEnabled = prefs.safetyGuardEnabled
        )
        if (merged.used) {
            pushState(
                logEntry = "🔎 [Shizuku secondary tree] Added ${merged.addedCount} elements (${snapshot.elements.size}→${merged.snapshot.elements.size})"
            )
        }
        return merged.snapshot
    }

    private fun captureSnapshotFor(service: SkydiveAccessibilityService, vdActive: Boolean): ScreenSnapshot =
        if (vdActive && VirtualDisplayController.isActive()) {
            service.captureScreenSnapshotForDisplay(
                VirtualDisplayController.displayId,
                VirtualDisplayController.WIDTH,
                VirtualDisplayController.HEIGHT
            )
        } else {
            service.captureScreenSnapshot()
        }

    private fun recordActionOutcome(
        state: GuiLoopState,
        beforeFp: String,
        actionKind: String,
        targetKey: String,
        x: Int,
        y: Int,
        producedChange: Boolean
    ) {
        state.actionHistory.add(
            ScreenVerifier.ActionRecord(
                screenFingerprint = beforeFp,
                actionKind = actionKind,
                targetKey = targetKey,
                x = x,
                y = y,
                producedChange = producedChange,
                timestampMs = System.currentTimeMillis()
            )
        )
        if (state.actionHistory.size > 30) state.actionHistory.removeAt(0)
        if (producedChange) state.verifiedActions++ else state.noEffectActions++
    }

    /**
     * v2.1.0 Post-Action Summary: ملخص حتمي لخطوة سابقة يُحقن في التاريخ (بلا LLM).
     * يُضاف فقط عند تفعيل «قراءة الشاشة المتقدمة».
     */
    private fun recordStepOutcome(
        state: GuiLoopState,
        actionDesc: String,
        diff: ScreenVerifier.DiffResult?,
        verified: Boolean,
        afterSnap: ScreenSnapshot?
    ) {
        if (!state.prefs.screenDeepReadEnabled) return
        val stateLine = afterSnap?.let { StateSummary.stateLine(it) }.orEmpty()
        val line = StepSummary.format(
            step = state.currentStep.coerceAtLeast(1),
            actionDesc = actionDesc,
            diff = diff,
            verified = verified,
            stateLine = stateLine
        )
        state.stepSummaries.add(line)
        while (state.stepSummaries.size > 10) state.stepSummaries.removeAt(0)
    }

    private suspend fun checkFreshnessImpl(
        state: GuiLoopState,
        preGen: Long,
        preWinGen: Long,
        prePkg: String
    ): String {
        if (state.vdActive) return "ok"
        if (state.screenTurnedOff.get() || !state.service.isDeviceUnlockedAndInteractive()) {
            state.screenTurnedOff.set(false)
            return "screen_off"
        }
        if (state.userTouchedDuringRun.get() ||
            (state.service.interactionGeneration != preGen &&
                state.service.interactionGeneration != state.reviewInteractionBaseline)
        ) {
            state.userTouchedDuringRun.set(false)
            if (state.prefs.pauseOnUserTouchEnabled) {
                if (state.prefs.liveAnnotationsEnabled) {
                    SkydiveOverlays.announce("✋ لمست الشاشة — إيقاف مؤقت", 2600L)
                }
                pushState(
                    isRunning = true,
                    badge = "✋ User touched screen",
                    logEntry = "✋ المستخدم لمس الشاشة — إيقاف مؤقت لحمايتك (بانتظار متابعة)"
                )
                val resumed = HandoffBridge.requestHandoff(
                    state.appCtx,
                    HandoffReason.MODEL_REQUESTED,
                    "لمست الشاشة أثناء عمل الوكيل — اضغط متابعة لإعادة قراءة الشاشة وإكمال المهمة."
                )
                if (!resumed || SafetyGuard.isCancelled()) return "abort"
                state.resetStagnationRequested = true
                state.lastTapProducedNoChange = false
                state.lastActionFeedback = "User touched screen and resumed — re-read the updated screen before acting."
                pushState(logEntry = "✅ استأنف المستخدم المهمة بعد لمس الشاشة")
            } else {
                state.skipStagnationOnce = true
                state.lastActionFeedback = "User touched screen while thinking — discarded stale action and re-read screen."
                pushState(logEntry = "🔄 تغيّرت الشاشة بلمسة مستخدم أثناء التفكير — إلغاء الإجراء القديم وإعادة القراءة")
            }
            return "reobserve"
        }
        val nowPkg = state.service.resolveForegroundPackage()
        val isPassiveSystemUi = nowPkg == WindowPolicy.SYSTEM_UI_PACKAGE &&
            !state.service.isSystemUiActivelyFocused()
        if (state.service.windowGeneration != preWinGen &&
            nowPkg.isNotBlank() &&
            nowPkg != prePkg &&
            !isPassiveSystemUi
        ) {
            state.skipStagnationOnce = true
            state.consecutiveReobserves++
            state.lastActionFeedback = "Active app changed while thinking ($prePkg -> $nowPkg) — stale action discarded; re-read screen."
            pushState(logEntry = "🔄 تغيّر التطبيق ($prePkg ← $nowPkg) أثناء التفكير — إلغاء الإجراء القديم وإعادة القراءة (${state.consecutiveReobserves}/3)")
            if (state.consecutiveReobserves >= 3) {
                return "window_unstable"
            }
            return "reobserve"
        }
        state.consecutiveReobserves = 0
        return "ok"
    }

    /**
     * Handles the non-"ok" outcomes of [checkFreshnessImpl] uniformly across all GUI handlers.
     * Returns null when execution should proceed ("ok"), true to terminate the run, or false to reobserve.
     */
    private suspend fun checkFreshnessOrShortCircuit(
        state: GuiLoopState,
        preGen: Long,
        preWinGen: Long,
        prePkg: String,
        onLogRunTotals: () -> Unit
    ): Boolean? = when (checkFreshnessImpl(state, preGen, preWinGen, prePkg)) {
        "abort" -> true
        "screen_off" -> {
            onLogRunTotals()
            finishWithAnswer(
                state.appCtx, state.prefs,
                "🔒 الشاشة مقفلة",
                "تم إيقاف المهمة لأن الشاشة أُغلقت.",
                "🔒 إيقاف تلقائي عند قفل الشاشة"
            )
            true
        }
        "window_unstable" -> {
            onLogRunTotals()
            finishWithAnswer(
                state.appCtx, state.prefs,
                "⚠️ عدم استقرار النافذة",
                "تكرّر تبدّل النافذة النشطة 3 مرات متتالية أثناء التفكير (${state.lastActionFeedback}) — توقف تلقائي لمنع الدوران.",
                "⚠️ توقف تلقائي: عدم استقرار النافذة (3 إعادات قراءة متتالية)"
            )
            true
        }
        "reobserve" -> false
        else -> null
    }

    internal suspend fun verifyScreenChangeImpl(
        state: GuiLoopState,
        beforeSnap: ScreenSnapshot,
        beforeView: ScreenVerifier.SnapshotView,
        beforeFp: String,
        actionKind: String,
        actionDesc: String,
        targetKey: String,
        targetElement: UiElement? = null,
        tapX: Int = -1,
        tapY: Int = -1,
        allowSelfHeal: Boolean = false,
        settleMs: Long = 440L,
        learnedStep: LearnedStep? = null,
        beforePixelThumb: PixelVerifier.Thumb? = null,
        pixelRegion: PixelVerifier.DrawRegion? = null,
        executedDrawStrokes: Int = 0,
        drawAttempts: Int = 0
    ) {
        state.lastVerifyChanged = false
        RunTrace.noteActionFromVerify(actionKind, actionDesc, targetElement, tapX, tapY)
        delay(settleMs)
        if (SafetyGuard.isCancelled()) return
        if (!state.prefs.actionVerificationEnabled) {
            if (learnedStep != null) state.recordedToolSteps.add(learnedStep)
            return
        }

        val afterSnap = captureSnapshotFor(state.service, state.vdActive)
        val afterView = snapshotToVerifierView(afterSnap)
        val diff = ScreenVerifier.computeChangeScore(beforeView, afterView)
        RunTrace.noteDiff(diff.score, diff.changed, diff.addedLabels, diff.removedLabels, diff.summary)

        // Game/canvas screens: the UI tree rarely changes, so skip tree no-op verdict and judge from next image.
        if (!diff.changed && state.canvasScreen) {
            state.pendingCanvasAction = PendingCanvasAction(
                actionKind,
                actionDesc.replace('\n', ' ').take(140),
                targetKey,
                beforeFp,
                tapX,
                tapY
            )
            state.lastTapProducedNoChange = false
            state.lastActionFeedback = "$actionKind sent. The UI tree cannot show its effect on this screen; judge from the next image."
            pushState(logEntry = "🎮 [Canvas] Sent ${actionDesc.replace('\n', ' ').take(90)} — judging from next image")
            return
        }

        if (!diff.changed && beforePixelThumb != null && !state.vdActive && PixelVerifier.isDrawingGesture(actionKind)) {
            val afterThumb = state.service.captureVerificationThumb(beforePixelThumb.width, beforePixelThumb.height)
            val regionThumb = pixelRegion?.thumb
            val cmp = if (afterThumb != null && regionThumb != null) {
                PixelVerifier.compare(beforePixelThumb, afterThumb, region = regionThumb)
            } else null
            if (PixelVerifier.drawingConfirmed(cmp) && cmp != null) {
                state.lastVerifyChanged = true
                state.lastTapProducedNoChange = false
                state.lastActionFeedback = "✅ Pixel change ${cmp.percentText()}% — drawing stroke applied"
                state.history.add("🖌️ ${state.lastActionFeedback}")
                pushState(logEntry = "🖌️ [PixelVerify] ${cmp.percentText()}% (${cmp.insideOutsideText()})")
                return
            } else {
                val tinyTrace = cmp != null && cmp.changedPixels > 0
                val bboxNote = cmp?.insideOutsideText() ?: "no pixel diff"
                DrawingFlowCoordinator.noteCanvasDrawNoBenefit(
                    state, beforeView.packageName, actionDesc, bboxNote, tinyTrace, executedDrawStrokes, drawAttempts
                )
            }
        }

        if (diff.changed) {
            state.lastVerifyChanged = true
            if (learnedStep != null) state.recordedToolSteps.add(learnedStep)
            state.lastTapProducedNoChange = false
            state.lastActionFeedback = "✅ ${diff.summary}"
            recordActionOutcome(state, beforeFp, actionKind, targetKey, tapX, tapY, producedChange = true)
            if (state.prefs.screenDeepReadEnabled) {
                pushState(logEntry = TurnVerifier.judge(actionKind, actionDesc, targetKey, diff, producedChange = true).logLine)
                recordStepOutcome(state, actionDesc, diff, verified = true, afterSnap = afterSnap)
            }
            pushState(logEntry = "✅ [تحقق] ${diff.summary}")
            return
        }

        if (allowSelfHeal && targetElement != null && !state.vdActive) {
            pushState(logEntry = "⚠️ النقرة لم تغيّر الشاشة — محاولة تعافي ذكية ($actionDesc)")
            if (state.prefs.liveAnnotationsEnabled) {
                SkydiveOverlays.announce("⚠️ النقرة لم تغيّر الشاشة — تعافي ذكي", 1800L)
            }
            if (state.service.performNodeClickFallback(targetElement)) {
                delay(380L)
                val healSnap = captureSnapshotFor(state.service, state.vdActive)
                val healDiff = ScreenVerifier.computeChangeScore(beforeView, snapshotToVerifierView(healSnap))
                if (healDiff.changed) {
                    if (learnedStep != null) state.recordedToolSteps.add(learnedStep)
                    state.lastTapProducedNoChange = false
                    state.lastActionFeedback = "✅ Self-healed via ACTION_CLICK — ${healDiff.summary}"
                    recordActionOutcome(state, beforeFp, actionKind, targetKey, tapX, tapY, producedChange = true)
                    if (state.prefs.screenDeepReadEnabled) {
                        pushState(logEntry = TurnVerifier.judge(actionKind, "$actionDesc [self-heal]", targetKey, healDiff, producedChange = true).logLine)
                        recordStepOutcome(state, "$actionDesc [self-heal]", healDiff, verified = true, afterSnap = healSnap)
                    }
                    pushState(logEntry = "✅ نجح التعافي الذكي (ACTION_CLICK) — ${healDiff.summary}")
                    return
                }
            }

            val elView = beforeView.elements.firstOrNull { it.index == targetElement.index }
            val parentView = elView?.let { ScreenVerifier.findFallbackClickableParent(beforeView, it) }
            val parentEl = parentView?.let { pv -> beforeSnap.elements.firstOrNull { it.index == pv.index } }
            val parentSafe = parentEl != null &&
                (state.allowCallControls || !SafetyGuard.isCallControl(parentEl.displayLabel, parentEl.viewId)) &&
                (!state.goalIsRemoveFriend || !LocalVlmClient.isAddFriendControlLabel(parentEl.displayLabel, parentEl.viewId)) &&
                !SafetyGuard.isDangerousTarget(parentEl.displayLabel, state.prefs.safetyGuardEnabled)
            if (parentEl != null && parentSafe) {
                val px = parentEl.tapCenterX.toFloat()
                val py = parentEl.tapCenterY.toFloat()
                if (state.prefs.liveAnnotationsEnabled) {
                    TapIndicatorOverlay.showTapWithBox(
                        state.appCtx, px, py, parentEl.effectiveBounds, "تعافي: ${parentEl.bestLogLabel.take(24)}"
                    )
                }
                state.service.tapAt(px, py)
                delay(400L)
                val healSnap2 = captureSnapshotFor(state.service, state.vdActive)
                val healDiff2 = ScreenVerifier.computeChangeScore(beforeView, snapshotToVerifierView(healSnap2))
                if (healDiff2.changed) {
                    state.recordedToolSteps.add(LearnedStep("gui_tap", parentEl.bestLogLabel, parentEl.viewId))
                    state.lastTapProducedNoChange = false
                    state.lastActionFeedback = "✅ Self-healed via clickable parent [${parentEl.index}] — ${healDiff2.summary}"
                    recordActionOutcome(state, beforeFp, actionKind, targetKey, px.toInt(), py.toInt(), producedChange = true)
                    if (state.prefs.screenDeepReadEnabled) {
                        pushState(logEntry = TurnVerifier.judge(actionKind, "$actionDesc [parent ${parentEl.index}]", targetKey, healDiff2, producedChange = true).logLine)
                        recordStepOutcome(state, "$actionDesc [parent ${parentEl.index}]", healDiff2, verified = true, afterSnap = healSnap2)
                    }
                    pushState(logEntry = "✅ نجح التعافي الذكي (الحاوية الأب [${parentEl.index}]) — ${healDiff2.summary}")
                    return
                }
            }
        }

        state.lastTapProducedNoChange = (actionKind == "tap" || actionKind == "long_press")
        recordActionOutcome(state, beforeFp, actionKind, targetKey, tapX, tapY, producedChange = false)
        if (state.prefs.screenDeepReadEnabled) {
            pushState(logEntry = TurnVerifier.judge(actionKind, actionDesc, targetKey, diff, producedChange = false).logLine)
            recordStepOutcome(state, actionDesc, diff, verified = false, afterSnap = afterSnap)
        }
        val loop = ScreenVerifier.detectLoop(state.actionHistory, beforeFp, targetKey)
        val extra = if (loop.warningMessage.isNotBlank()) " | ${loop.warningMessage}" else ""
        state.lastActionFeedback = "⚠️ UNCHANGED (0% diff) after $actionDesc.$extra"
        pushState(logEntry = "⚠️ لم تتغيّر الشاشة بعد $actionDesc (${(diff.score * 100).toInt()}%)${if (loop.isLooping) " · تصعيد: ${loop.escalation.name}" else ""}")
        if (state.prefs.liveAnnotationsEnabled && (actionKind == "tap" || actionKind == "long_press")) {
            SkydiveOverlays.announce("⚠️ الشاشة لم تتغيّر — إعادة تفكير", 1800L)
        }
    }

    private suspend fun handleGuiActionImpl(
        state: GuiLoopState,
        action: VlmAction,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenFp: String,
        preActionGen: Long,
        preActionWinGen: Long,
        tag: String,
        vlmTotalMs: Long,
        timingStr: String,
        onMention: (String, String) -> Unit,
        onLogRunTotals: () -> Unit
    ): Boolean = when (action) {
        is VlmAction.TapElement -> handleTapElementImpl(
            state, action, snapshot, snapView, screenFp, preActionGen, preActionWinGen,
            tag, vlmTotalMs, timingStr, onMention, onLogRunTotals
        )
        is VlmAction.Tap -> handleTapCoordImpl(
            state, action, snapshot, snapView, screenFp, preActionGen, preActionWinGen,
            tag, vlmTotalMs, timingStr, onMention, onLogRunTotals
        )
        else -> handleExtendedGuiImpl(
            state, action, snapshot, snapView, screenFp, preActionGen, preActionWinGen,
            tag, vlmTotalMs, timingStr, onMention, onLogRunTotals
        )
    }

    private suspend fun handleTapElementImpl(
        state: GuiLoopState,
        action: VlmAction.TapElement,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenFp: String,
        preActionGen: Long,
        preActionWinGen: Long,
        tag: String,
        vlmTotalMs: Long,
        timingStr: String,
        onMention: (String, String) -> Unit,
        onLogRunTotals: () -> Unit
    ): Boolean {
        val resolved = ScreenVerifier.resolveTarget(
            snapView,
            index = action.index.takeIf { it >= 0 },
            label = action.label.ifBlank { null },
            viewId = action.viewId.ifBlank { null }
        )
        val el = resolved?.let { r -> snapshot.findByIndex(r.element.index) }
            ?: action.index.takeIf { it >= 0 }?.let { snapshot.findByIndex(it) }
        if (el == null) {
            state.lastActionFeedback = "⚠️ tap_element(${action.index}${if (action.label.isNotBlank()) " '${action.label}'" else ""}) failed: not found on current screen. Try find_element or zoom_inspect."
            state.history.add(state.lastActionFeedback)
            pushState(logEntry = "⚠️ العنصر [${action.index}] غير موجود (${action.label.ifBlank { "بلا تسمية" }})")
            return false
        }
        val tapX = resolved?.tapX ?: el.tapCenterX
        val tapY = resolved?.tapY ?: el.tapCenterY
        val coordCheck = ScreenVerifier.sanitizeCoordinates(tapX.toFloat(), tapY.toFloat(), snapshot.screenWidth, snapshot.screenHeight)
        if (coordCheck.inNavBar || coordCheck.inStatusBar) {
            state.history.add("ℹ️ Note: ${coordCheck.warning}")
        }
        if (!state.allowCallControls && SafetyGuard.isCallControl(el.displayLabel, el.viewId)) {
            state.history.add("⚠️ BLOCKED TAP: element [${el.index}] \"${el.bestLogLabel}\" is a CALL button — the user did NOT ask to call anyone. Pick a different control.")
            pushState(logEntry = "🛡️ Blocked unsolicited call control: [${el.index}] \"${el.bestLogLabel}\"")
            return false
        }
        if (state.goalIsRemoveFriend && LocalVlmClient.isAddFriendControlLabel(el.displayLabel, el.viewId)) {
            state.history.add("⚠️ BLOCKED TAP: element [${el.index}] \"${el.bestLogLabel}\" is an ADD/ACCEPT/FOLLOW control — the goal is to REMOVE, tapping it would add a friend instead. Pick a different control (never Add/Accept/Follow).")
            pushState(logEntry = "🛡️ منع نقر [${el.index}] \"${el.bestLogLabel}\" — زر إضافة/قبول في مهمة إزالة الصداقة (كان سيضيف صديقاً جديداً)")
            return false
        }
        if (SafetyGuard.isDangerousTarget(el.displayLabel, state.prefs.safetyGuardEnabled) ||
            SafetyGuard.isDangerousTarget(action.reason, state.prefs.safetyGuardEnabled)
        ) {
            finishWithAnswer(
                state.appCtx, state.prefs, badge = "Safety Block",
                answer = "Blocked tap on '${el.bestLogLabel}' (sensitive action).",
                logEntry = "🔒 حظر أمني: ${el.bestLogLabel}"
            )
            return true
        }
        if (snapshot.packageName == state.appCtx.packageName &&
            (el.displayLabel.contains("تنفيذ الأمر") || el.viewId.contains("btnRunCommand"))
        ) {
            state.history.add("Blocked tapping LocalSkydive's own Run button — reply directly with answer/done or use an OS tool.")
            pushState(logEntry = "🛡️ منع النقر على زر تطبيقنا نفسه — جاري الرد مباشرة...")
            return false
        }
        checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
        val tapKey = "$screenFp|xy_${coordCheck.clampedX.toInt() / 50}_${coordCheck.clampedY.toInt() / 50}"
        val loopCheck = ScreenVerifier.detectLoop(state.actionHistory, screenFp, tapKey)
        val isBlockedRepeat = state.recentTapKeys.contains(tapKey) &&
            (!state.prefs.actionVerificationEnabled || loopCheck.repeatCount >= 1)
        state.recentTapKeys.addLast(tapKey)
        if (state.recentTapKeys.size > 8) state.recentTapKeys.removeFirst()
        if (isBlockedRepeat) {
            state.lastActionFeedback = "⚠️ LOOP BLOCKED: ${loopCheck.warningMessage.ifBlank { "You already tapped '${el.bestLogLabel}' on this unchanged screen!" }}"
            state.history.add(state.lastActionFeedback)
            pushState(logEntry = "🔄 [Anti-Loop] منع تكرار النقر على [${el.index}] \"${el.bestLogLabel}\" — ${loopCheck.escalation.name}")
            return false
        }
        val matchNote = if (resolved != null && resolved.matchSource != ScreenVerifier.MatchSource.EXACT_INDEX) {
            " (${resolved.note})"
        } else ""
        val learnedTapLabel = if (el.displayLabel.isBlank()) action.reason.take(60).ifBlank { el.bestLogLabel } else el.bestLogLabel
        val tapLearnedStep = LearnedStep("gui_tap", learnedTapLabel, el.viewId)
        if (!state.vdActive && state.prefs.liveAnnotationsEnabled) {
            TapIndicatorOverlay.showTapWithBox(
                state.appCtx, coordCheck.clampedX, coordCheck.clampedY, el.effectiveBounds, el.bestLogLabel.take(26)
            )
            SkydiveOverlays.announce("👆 ${el.bestLogLabel.take(28)}", 1700L)
        }
        if (state.vdActive && VirtualDisplayController.isActive()) {
            VirtualDisplayController.tap(coordCheck.clampedX, coordCheck.clampedY)
        } else {
            state.service.tapAt(coordCheck.clampedX, coordCheck.clampedY)
        }
        onMention(el.displayLabel, action.reason)
        val note = "tap_element([${el.index}] \"${el.bestLogLabel}\" @${coordCheck.clampedX.toInt()},${coordCheck.clampedY.toInt()})$matchNote"
        state.history.add(note)
        pushState(
            isRunning = true, badge = "$tag · ${vlmTotalMs}ms",
            answer = action.reason.ifBlank { el.bestLogLabel },
            logEntry = "👆 [$timingStr] $note"
        )
        verifyScreenChangeImpl(
            state, snapshot, snapView, screenFp, "tap", note, tapKey,
            targetElement = el,
            tapX = coordCheck.clampedX.toInt(), tapY = coordCheck.clampedY.toInt(),
            allowSelfHeal = true, settleMs = 450L,
            learnedStep = tapLearnedStep
        )
        return false
    }

    private suspend fun handleTapCoordImpl(
        state: GuiLoopState,
        action: VlmAction.Tap,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenFp: String,
        preActionGen: Long,
        preActionWinGen: Long,
        tag: String,
        vlmTotalMs: Long,
        timingStr: String,
        onMention: (String, String) -> Unit,
        onLogRunTotals: () -> Unit
    ): Boolean {
        val coordCheck = ScreenVerifier.sanitizeCoordinates(action.x, action.y, snapshot.screenWidth, snapshot.screenHeight)
        if (!coordCheck.isSafe) {
            state.history.add("⚠️ BLOCKED TAP: ${coordCheck.warning}")
            pushState(logEntry = "🛡️ منع نقر غير آمن: ${coordCheck.warning}")
            return false
        }
        if (coordCheck.inNavBar || coordCheck.inStatusBar) {
            state.history.add("ℹ️ Warning: ${coordCheck.warning}")
        }
        val tx = coordCheck.clampedX
        val ty = coordCheck.clampedY
        val hitEl = findElementAtTapPoint(snapshot, tx, ty)
        if (!state.allowCallControls) {
            val callEl = findCallControlAtTapPoint(snapshot, tx, ty)
            if (callEl != null || SafetyGuard.isCallControl(action.reason, null)) {
                val lbl = callEl?.bestLogLabel ?: action.reason.take(40)
                state.history.add("⚠️ BLOCKED TAP at (${action.rawCoord}) — it lands on \"$lbl\", a CALL button; the user did NOT ask to call anyone.")
                pushState(logEntry = "🛡️ منع نقر زر اتصال/مكالمة غير مطلوب: (${action.rawCoord}) \"$lbl\"")
                return false
            }
        }
        if (state.goalIsRemoveFriend) {
            val addEl = findAddFriendControlAtTapPoint(snapshot, tx, ty)
            if (addEl != null) {
                state.history.add("⚠️ BLOCKED TAP at (${action.rawCoord}) — it lands on \"${addEl.bestLogLabel}\", an ADD/ACCEPT/FOLLOW control; the goal is to REMOVE, tapping it would add a friend. Pick a different control (never Add/Accept/Follow).")
                pushState(logEntry = "🛡️ Blocked tap (${action.rawCoord}) on \"${addEl.bestLogLabel}\" — add/accept control")
                return false
            }
        }
        if (SafetyGuard.isDangerousTarget(action.reason, state.prefs.safetyGuardEnabled) ||
            SafetyGuard.isDangerousTarget(hitEl?.displayLabel, state.prefs.safetyGuardEnabled)
        ) {
            finishWithAnswer(
                state.appCtx, state.prefs, badge = "Safety Block",
                answer = "Blocked tap containing a payment/sensitive action (${action.reason}).",
                logEntry = "🔒 تم منع نقر حساس: ${action.reason}"
            )
            return true
        }
        checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
        val tapKey = "$screenFp|xy_${tx.toInt() / 50}_${ty.toInt() / 50}"
        val loopCheck = ScreenVerifier.detectLoop(state.actionHistory, screenFp, tapKey)
        val isBlockedRepeat = state.recentTapKeys.contains(tapKey) &&
            (!state.prefs.actionVerificationEnabled || loopCheck.repeatCount >= 1)
        state.recentTapKeys.addLast(tapKey)
        if (state.recentTapKeys.size > 8) state.recentTapKeys.removeFirst()
        if (isBlockedRepeat) {
            state.lastActionFeedback = "⚠️ LOOP BLOCKED: ${loopCheck.warningMessage.ifBlank { "You already tapped (${action.rawCoord}) on this unchanged screen!" }}"
            state.history.add(state.lastActionFeedback)
            pushState(logEntry = "🔄 [Anti-Loop] منع تكرار النقر على (${action.rawCoord}) — ${loopCheck.escalation.name}")
            return false
        }
        val hitLabel = hitEl?.bestLogLabel.orEmpty()
        val learnedTapLabel = if (hitEl == null || hitEl.displayLabel.isBlank()) action.reason.take(60).ifBlank { hitLabel } else hitLabel
        val tapCoordLearnedStep = LearnedStep("gui_tap", learnedTapLabel, hitEl?.viewId.orEmpty())
        if (!state.vdActive && state.prefs.liveAnnotationsEnabled) {
            TapIndicatorOverlay.showTapWithBox(
                state.appCtx, tx, ty, hitEl?.effectiveBounds, hitLabel.ifBlank { action.reason }.take(26)
            )
            SkydiveOverlays.announce("👆 ${hitLabel.ifBlank { action.reason }.take(28)}", 1700L)
        }
        if (state.vdActive && VirtualDisplayController.isActive()) {
            VirtualDisplayController.tap(tx, ty)
        } else {
            state.service.tapAt(tx, ty)
        }
        onMention(hitEl?.displayLabel.orEmpty(), action.reason)
        val note = "tap(raw=${action.rawCoord} -> px=${tx.toInt()},${ty.toInt()}) - ${action.reason}"
        state.history.add("tap(${action.rawCoord}) ${action.reason}")
        pushState(
            isRunning = true, badge = "$tag · ${vlmTotalMs}ms",
            answer = action.reason, logEntry = "👆 [$timingStr] $note"
        )
        verifyScreenChangeImpl(
            state, snapshot, snapView, screenFp, "tap", note, tapKey,
            targetElement = hitEl, tapX = tx.toInt(), tapY = ty.toInt(),
            allowSelfHeal = true, settleMs = 450L,
            learnedStep = tapCoordLearnedStep
        )
        return false
    }

    private suspend fun handleExtendedGuiImpl(
        state: GuiLoopState,
        action: VlmAction,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenFp: String,
        preActionGen: Long,
        preActionWinGen: Long,
        tag: String,
        vlmTotalMs: Long,
        timingStr: String,
        onMention: (String, String) -> Unit,
        onLogRunTotals: () -> Unit
    ): Boolean {
        when (action) {
            is VlmAction.LongPress -> {
                val resolved = if (action.index >= 0 || action.label.isNotBlank() || action.viewId.isNotBlank()) {
                    ScreenVerifier.resolveTarget(
                        snapView,
                        index = action.index.takeIf { it >= 0 },
                        label = action.label.ifBlank { null },
                        viewId = action.viewId.ifBlank { null }
                    )
                } else null
                val el = resolved?.let { snapshot.findByIndex(it.element.index) }
                val rawX = el?.tapCenterX?.toFloat() ?: action.x
                val rawY = el?.tapCenterY?.toFloat() ?: action.y
                if (rawX < 0f || rawY < 0f) {
                    state.lastActionFeedback = "⚠️ long_press failed: target not found on screen."
                    state.history.add(state.lastActionFeedback)
                    pushState(logEntry = "⚠️ تعذر تحديد هدف long_press")
                    return false
                }
                val coordCheck = ScreenVerifier.sanitizeCoordinates(rawX, rawY, snapshot.screenWidth, snapshot.screenHeight)
                if (!coordCheck.isSafe) {
                    state.history.add("⚠️ BLOCKED long_press: ${coordCheck.warning}")
                    pushState(logEntry = "🛡️ منع ضغط مطول غير آمن: ${coordCheck.warning}")
                    return false
                }
                val hitEl = el ?: findElementAtTapPoint(snapshot, coordCheck.clampedX, coordCheck.clampedY)
                if (!state.allowCallControls && SafetyGuard.isCallControl(hitEl?.displayLabel, hitEl?.viewId)) {
                    state.history.add("⚠️ BLOCKED long_press on CALL control \"${hitEl?.bestLogLabel.orEmpty()}\".")
                    pushState(logEntry = "🛡️ Blocked long press on call control")
                    return false
                }
                if (state.goalIsRemoveFriend && LocalVlmClient.isAddFriendControlLabel(hitEl?.displayLabel, hitEl?.viewId)) {
                    state.history.add("⚠️ BLOCKED long_press on ADD/ACCEPT/FOLLOW control \"${hitEl?.bestLogLabel.orEmpty()}\".")
                    pushState(logEntry = "🛡️ Blocked long press on add/accept control")
                    return false
                }
                if (SafetyGuard.isDangerousTarget(hitEl?.displayLabel, state.prefs.safetyGuardEnabled) ||
                    SafetyGuard.isDangerousTarget(action.reason, state.prefs.safetyGuardEnabled)
                ) {
                    finishWithAnswer(state.appCtx, state.prefs, "حظر أمني", "تم منع الضغط المطول الحساس.", "🔒 حظر ضغط مطول حساس")
                    return true
                }
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                if (!state.vdActive && state.prefs.liveAnnotationsEnabled) {
                    val box = hitEl?.effectiveBounds ?: Rect(
                        (coordCheck.clampedX - 48).toInt(), (coordCheck.clampedY - 48).toInt(),
                        (coordCheck.clampedX + 48).toInt(), (coordCheck.clampedY + 48).toInt()
                    )
                    SkydiveOverlays.highlightRect(box, SkydiveOverlays.COLOR_WARNING, "ضغط مطول", 1200L)
                    SkydiveOverlays.announce("⏳ ضغط مطول (${action.durationMs}ms)", 1800L)
                }
                if (state.vdActive && VirtualDisplayController.isActive()) {
                    VirtualDisplayController.tap(coordCheck.clampedX, coordCheck.clampedY)
                } else {
                    state.service.longPressAt(coordCheck.clampedX, coordCheck.clampedY, action.durationMs)
                }
                val note = "long_press(${hitEl?.bestLogLabel ?: action.rawCoord} @${coordCheck.clampedX.toInt()},${coordCheck.clampedY.toInt()}, ${action.durationMs}ms)"
                val lpLabel = if (hitEl == null || hitEl.displayLabel.isBlank()) {
                    action.reason.take(60).ifBlank { hitEl?.bestLogLabel ?: action.rawCoord }
                } else {
                    hitEl.bestLogLabel
                }
                val lpStep = LearnedStep("gui_long_press", lpLabel, hitEl?.viewId.orEmpty())
                onMention(hitEl?.displayLabel.orEmpty(), action.reason)
                state.history.add(note)
                pushState(logEntry = "⏳ [$timingStr] $note")
                verifyScreenChangeImpl(
                    state, snapshot, snapView, screenFp, "long_press", note,
                    "$screenFp|lp_${coordCheck.clampedX.toInt() / 50}_${coordCheck.clampedY.toInt() / 50}",
                    targetElement = hitEl,
                    tapX = coordCheck.clampedX.toInt(), tapY = coordCheck.clampedY.toInt(),
                    allowSelfHeal = false, settleMs = 500L,
                    learnedStep = lpStep
                )
            }
            is VlmAction.Drag -> {
                val startCheck = ScreenVerifier.sanitizeCoordinates(action.fromX, action.fromY, snapshot.screenWidth, snapshot.screenHeight)
                val endCheck = ScreenVerifier.sanitizeCoordinates(action.toX, action.toY, snapshot.screenWidth, snapshot.screenHeight)
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                if (!state.vdActive && state.prefs.liveAnnotationsEnabled) {
                    SkydiveOverlays.drawStroke(
                        listOf(PointF(startCheck.clampedX, startCheck.clampedY), PointF(endCheck.clampedX, endCheck.clampedY)),
                        color = SkydiveOverlays.COLOR_PRIMARY, widthPx = 10f, durationMs = 1000L
                    )
                    SkydiveOverlays.announce("↕️ سحب وإفلات...", 1500L)
                }
                if (state.vdActive && VirtualDisplayController.isActive()) {
                    VirtualDisplayController.scroll("down", distanceFraction = 0.4f, durationMs = action.durationMs)
                } else {
                    state.service.dragBetween(startCheck.clampedX, startCheck.clampedY, endCheck.clampedX, endCheck.clampedY, durationMs = action.durationMs)
                }
                val note = "drag(${action.rawSpec}, ${action.durationMs}ms)"
                state.history.add(note)
                pushState(logEntry = "🧲 [$timingStr] $note")
                verifyScreenChangeImpl(state, snapshot, snapView, screenFp, "drag", note, "$screenFp|drag_${action.rawSpec}", settleMs = 520L)
            }
            is VlmAction.Type -> {
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                val typeLearnedStep = LearnedStep("gui_type", action.text.take(80))
                val typedOk = if (state.vdActive && VirtualDisplayController.isActive()) {
                    VirtualDisplayController.typeText(action.text)
                } else {
                    if (action.clearFirst) {
                        state.service.sendEditorKey("ctrl+a")
                        delay(80L)
                        state.service.sendEditorKey("backspace")
                        delay(80L)
                    }
                    val ok = state.service.typeText(action.text, allowClipboardFallback = state.prefs.clipboardFallbackEnabled)
                    if (ok && action.pressEnter) {
                        delay(120L)
                        state.service.sendEditorKey("enter")
                    }
                    ok
                }
                onMention(action.text, action.reason)
                val note = "type(\"${action.text}\", ok=$typedOk) - ${action.reason}"
                state.history.add(note)
                if (!typedOk) {
                    state.lastActionFeedback = "⚠️ Typing failed (no editable non-password field focused). Tap the EditText box first."
                }
                pushState(isRunning = true, badge = "$tag · ${vlmTotalMs}ms", answer = "Typing: ${action.text}", logEntry = "⌨️ [$timingStr] $note")
                verifyScreenChangeImpl(
                    state, snapshot, snapView, screenFp, "type", note, "$screenFp|type_${action.text.take(24)}",
                    settleMs = 420L,
                    learnedStep = if (typedOk) typeLearnedStep else null
                )
            }
            is VlmAction.PressKey -> {
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                val k = action.key.trim().lowercase()
                val keyOk = when (k) {
                    "back" -> if (state.vdActive && VirtualDisplayController.isActive()) { VirtualDisplayController.pressBack(); true } else state.service.performGlobalActionSafe("back")
                    "home" -> if (state.vdActive && VirtualDisplayController.isActive()) { VirtualDisplayController.pressHome(); true } else state.service.performGlobalActionSafe("home")
                    "recents", "notifications", "quick_settings", "lock", "screenshot" ->
                        if (state.vdActive) false else state.service.performGlobalActionSafe(k)
                    else -> if (state.vdActive) false else state.service.sendEditorKey(if (k == "cursor_home" || k == "line_home") "home" else k)
                }
                val note = "press_key('$k', ok=$keyOk)"
                state.history.add(note)
                pushState(logEntry = "⌨️ [$timingStr] $note")
                verifyScreenChangeImpl(state, snapshot, snapView, screenFp, "press_key", note, "$screenFp|key_$k", settleMs = 480L)
            }
            is VlmAction.Scroll -> {
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                val scrollLearnedStep = LearnedStep("gui_scroll", action.direction)
                val dist = if (state.inFileExtractionLoop) 0.42f else 0.34f
                val dur = if (state.inFileExtractionLoop) 680L else 320L
                if (state.vdActive && VirtualDisplayController.isActive()) {
                    VirtualDisplayController.scroll(action.direction, distanceFraction = dist, durationMs = dur)
                } else {
                    state.service.scroll(action.direction, distanceFraction = dist, durationMs = dur)
                }
                state.scrolledSinceLastWrite = true
                val note = "scroll(${action.direction})"
                state.history.add(note)
                pushState(isRunning = true, badge = "$tag · ${vlmTotalMs}ms", answer = "Scrolling ${action.direction}", logEntry = "↕️ [$timingStr] $note")
                verifyScreenChangeImpl(
                    state, snapshot, snapView, screenFp, "scroll", note, action.direction,
                    settleMs = 500L, learnedStep = scrollLearnedStep
                )
            }
            is VlmAction.ScrollToText -> {
                var curSnap = snapshot
                var curView = snapView
                var foundHit: ScreenVerifier.ElementSearchHit? = null
                var unchangedCount = 0
                var scrollsDone = 0
                for (attempt in 0..action.maxScrolls) {
                    if (SafetyGuard.isCancelled()) return true
                    val hits = ScreenVerifier.findElements(curView, action.query, maxResults = 3)
                    val top = hits.firstOrNull { it.score >= 0.65 }
                    if (top != null) {
                        foundHit = top
                        break
                    }
                    if (attempt >= action.maxScrolls) break
                    scrollsDone++
                    if (state.vdActive && VirtualDisplayController.isActive()) {
                        VirtualDisplayController.scroll(action.direction, distanceFraction = 0.45f, durationMs = 420L)
                    } else {
                        state.service.scroll(action.direction, distanceFraction = 0.45f, durationMs = 420L)
                    }
                    delay(560L)
                    val nextSnap = captureSnapshotFor(state.service, state.vdActive)
                    val nextView = snapshotToVerifierView(nextSnap)
                    val diff = ScreenVerifier.computeChangeScore(curView, nextView)
                    curSnap = nextSnap
                    curView = nextView
                    if (!diff.changed) {
                        unchangedCount++
                        if (unchangedCount >= 2) break
                    } else {
                        unchangedCount = 0
                    }
                }
                if (foundHit != null) {
                    val el = foundHit.element
                    val realEl = curSnap.findByIndex(el.index)
                    if (!state.vdActive && state.prefs.liveAnnotationsEnabled && realEl != null) {
                        SkydiveOverlays.highlightRect(realEl.effectiveBounds, SkydiveOverlays.COLOR_SUCCESS, el.effectiveLabel.take(24), 2200L)
                        SkydiveOverlays.announce("🔎 وُجد: ${el.effectiveLabel.take(26)}", 2000L)
                    }
                    val msg = "Tool(scroll_to_text '${action.query}') => FOUND after $scrollsDone scroll(s): [${el.index}] \"${el.effectiveLabel}\" @(${(el.bounds.centerX * 1000) / curSnap.screenWidth.coerceAtLeast(1)},${(el.bounds.centerY * 1000) / curSnap.screenHeight.coerceAtLeast(1)}) score=${String.format(Locale.US, "%.2f", foundHit.score)}"
                    state.lastActionFeedback = "✅ $msg"
                    state.history.add(msg)
                    pushState(logEntry = "🔎 [$timingStr] وُجد «${action.query}» بعد $scrollsDone تمرير: [${el.index}]")
                } else {
                    val reasonEnd = if (unchangedCount >= 2) "reached end of scrollable area" else "max_scrolls=${action.maxScrolls} hit"
                    val msg = "Tool(scroll_to_text '${action.query}') => NOT FOUND ($scrollsDone scrolls, $reasonEnd)."
                    state.lastActionFeedback = "⚠️ $msg"
                    state.history.add(msg)
                    pushState(logEntry = "🔎 [$timingStr] لم يُعثر على «${action.query}» ($reasonEnd)")
                }
            }
            is VlmAction.FindElement -> {
                val hits = ScreenVerifier.findElements(snapView, action.query, maxResults = 8)
                val msg = if (hits.isEmpty()) {
                    "Tool(find_element '${action.query}') => No matching elements on current screen (${snapshot.elements.size} scanned across ${snapshot.activeWindowCount} windows)."
                } else {
                    val lines = hits.joinToString("\n") { h ->
                        val nx = (h.element.bounds.centerX * 1000) / snapshot.screenWidth.coerceAtLeast(1)
                        val ny = (h.element.bounds.centerY * 1000) / snapshot.screenHeight.coerceAtLeast(1)
                        "  [${h.element.index}] \"${h.element.effectiveLabel}\" actionable=${h.element.isActionable} @($nx,$ny) score=${String.format(Locale.US, "%.2f", h.score)}"
                    }
                    "Tool(find_element '${action.query}') => ${hits.size} match(es):\n$lines"
                }
                state.history.add(msg)
                pushState(logEntry = "🔍 [$timingStr] find_element('${action.query}') -> ${hits.size} نتيجة")
                state.skipNextScreenshot = true
            }
            is VlmAction.ZoomInspect -> {
                if (!state.prefs.adaptiveZoomEnabled) {
                    state.history.add("Tool(zoom_inspect) => Disabled in user settings (adaptiveZoomEnabled=false). Use the full screenshot or find_element.")
                    pushState(logEntry = "ℹ️ تم تخطي zoom_inspect (التقريب الذكي معطّل من الإعدادات)")
                } else if (state.vdActive) {
                    state.history.add("Tool(zoom_inspect) => Not supported on VirtualDisplay. Use find_element or tap_element.")
                } else {
                    state.pendingZoomRegion = floatArrayOf(action.leftNorm, action.topNorm, action.rightNorm, action.bottomNorm)
                    state.lastZoomReason = action.reason.ifBlank { "Inspect tiny/unlabeled icons" }
                    if (state.prefs.liveAnnotationsEnabled) {
                        val r = Rect(
                            (action.leftNorm * snapshot.screenWidth).toInt(),
                            (action.topNorm * snapshot.screenHeight).toInt(),
                            (action.rightNorm * snapshot.screenWidth).toInt(),
                            (action.bottomNorm * snapshot.screenHeight).toInt()
                        )
                        SkydiveOverlays.highlightRect(r, SkydiveOverlays.COLOR_PRIMARY, "🔍 تقريب", 1200L)
                        SkydiveOverlays.announce("🔍 جاري تقريب المنطقة لفحصها...", 1600L)
                    }
                    state.history.add("Tool(zoom_inspect) => Capturing sharp high-res crop next turn.")
                    pushState(logEntry = "🔍 [$timingStr] zoom_inspect(${(action.leftNorm * 1000).toInt()},${(action.topNorm * 1000).toInt()}..${(action.rightNorm * 1000).toInt()},${(action.bottomNorm * 1000).toInt()})")
                }
            }
            is VlmAction.Annotate -> {
                if (!state.vdActive && state.prefs.liveAnnotationsEnabled) {
                    if (action.clear) {
                        SkydiveOverlays.clearAnnotations()
                    } else {
                        val r = Rect(
                            (action.leftNorm * snapshot.screenWidth).toInt(),
                            (action.topNorm * snapshot.screenHeight).toInt(),
                            (action.rightNorm * snapshot.screenWidth).toInt(),
                            (action.bottomNorm * snapshot.screenHeight).toInt()
                        )
                        SkydiveOverlays.highlightRect(r, SkydiveOverlays.COLOR_PRIMARY, action.label.ifBlank { null }, action.durationMs)
                    }
                }
                state.history.add("Tool(annotate) => ${if (action.clear) "cleared" else "drawn"}")
                state.skipNextScreenshot = true
            }
            is VlmAction.Announce -> {
                if (!state.vdActive && state.prefs.liveAnnotationsEnabled) {
                    SkydiveOverlays.announce(action.text, action.durationMs)
                }
                state.history.add("Tool(announce) => shown \"${action.text.take(60)}\"")
                pushState(logEntry = "💬 [$timingStr] ${action.text}")
                state.skipNextScreenshot = true
            }
            is VlmAction.PointToElement -> {
                val target = resolvePointTarget(action, snapshot, snapView)
                if (target == null) {
                    state.lastActionFeedback =
                        "⚠️ point_to_element(${action.index}${if (action.query.isNotBlank()) " '${action.query}'" else ""}) failed: element not found on current screen."
                    state.history.add(state.lastActionFeedback)
                    pushState(logEntry = "👆 [$timingStr] point_to_element: target not found (${action.query.ifBlank { "index=${action.index}" }})")
                } else if (state.vdActive) {
                    state.history.add("Tool(point_to_element) => Not supported on VirtualDisplay. Describe the location in words instead.")
                    pushState(logEntry = "👆 [$timingStr] point_to_element not supported on VirtualDisplay")
                } else if (!state.prefs.liveAnnotationsEnabled) {
                    state.history.add("Tool(point_to_element) => Disabled: liveAnnotationsEnabled=false.")
                    pushState(logEntry = "👆 [$timingStr] point_to_element disabled in Settings")
                } else {
                    val label = action.query.ifBlank { target.displayLabel }
                        .ifBlank { target.viewId }
                        .ifBlank { "Element [${target.index}]" }
                        .take(PointerOverlay.MAX_LABEL_LENGTH)
                    val shown = PointerOverlay.show(state.appCtx, target.bounds, label, action.durationMs)
                    state.history.add(
                        "Tool(point_to_element) => Pointed to [${target.index}] \"$label\" with an animated halo+arrow+label for ${action.durationMs}ms — NO tap was executed" +
                            (if (shown) "" else " (overlay could not be shown)") +
                            ". Now answer the user's question in words."
                    )
                    pushState(logEntry = "👆 [$timingStr] point_to_element: [${target.index}] \"$label\" (no tap)${if (shown) "" else " — overlay failed"}")
                }
                state.skipNextScreenshot = true
            }
            is VlmAction.Back -> {
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                val backLearnedStep = LearnedStep("gui_back")
                if (state.vdActive && VirtualDisplayController.isActive()) {
                    VirtualDisplayController.pressBack()
                } else {
                    state.service.performGlobalActionSafe("back")
                }
                state.history.add("back")
                pushState(logEntry = "⬅️ [$timingStr] back")
                verifyScreenChangeImpl(
                    state, snapshot, snapView, screenFp, "back", "back", "$screenFp|back",
                    settleMs = 520L, learnedStep = backLearnedStep
                )
            }
            is VlmAction.Home -> {
                checkFreshnessOrShortCircuit(state, preActionGen, preActionWinGen, snapshot.packageName, onLogRunTotals)?.let { return it }
                val homeLearnedStep = LearnedStep("gui_home")
                if (state.vdActive && VirtualDisplayController.isActive()) {
                    VirtualDisplayController.pressHome()
                } else {
                    state.service.performGlobalActionSafe("home")
                }
                state.history.add("home")
                pushState(logEntry = "🏠 [$timingStr] home")
                verifyScreenChangeImpl(
                    state, snapshot, snapView, screenFp, "home", "home", "$screenFp|home",
                    settleMs = 560L, learnedStep = homeLearnedStep
                )
            }
            else -> Unit
        }
        return false
    }

    /**
     * logggg (ملاحظة علاء): قبل تنفيذ نقر Decision2 (el_N) تحقق من لقطة طازجة أن العنصر لسا موجوداً
     * بنفس التسمية/الـviewId وأنه غير مغطى بالكيبورد (IME) — وإلا يُسلَّم الدور للنموذج الرئيسي.
     */
    private fun isDecision2TapTargetStillFresh(
        service: SkydiveAccessibilityService,
        vdActive: Boolean,
        before: ScreenSnapshot,
        el: UiElement
    ): Boolean {
        val fresh = captureSnapshotFor(service, vdActive)
        if (fresh.packageName != before.packageName) return false
        val now = fresh.elements.firstOrNull { it.index == el.index } ?: return false
        if (now.displayLabel != el.displayLabel || now.viewId != el.viewId) return false
        if (el.displayLabel.isBlank() && el.viewId.isBlank()) return now.clickable == el.clickable
        return true
    }

    /** logggg: استُخرجت من حلقة الوكيل (حدّ 64KB لـinvokeSuspend) — نفس سلوك VlmAction.OpenUri تماماً؛ تُرجع ملّي ثانية انتظار (0 = بلا). */
    private suspend fun handleOpenUriAction(
        action: VlmAction.OpenUri,
        goalIsRemoveFriend: Boolean,
        vdActive: Boolean,
        prefs: AgentPreferences,
        toolBox: AndroidToolBox,
        timingStr: String,
        history: MutableList<String>,
        recordedToolSteps: MutableList<LearnedStep>
    ): Long {
        val uri = action.uri.trim()
        val res = if (vdActive && VirtualDisplayController.isActive()) {
            VirtualDisplayController.openUri(uri, prefs.safetyGuardEnabled)
        } else {
            toolBox.openUri(uri, prefs.safetyGuardEnabled)
        }
        if (res.ok) recordedToolSteps.add(LearnedStep("open_uri", uri))
        history.add("Tool(open_uri '$uri') => ${res.output}")
        pushState(logEntry = "🔗 [$timingStr] open_uri: ${res.output}")
        return if (res.openedExternalScreen) 900L else 0L
    }

    /** logggg: استُخرجت من حلقة الوكيل (حدّ 64KB) — نفس سلوك VlmAction.ShizukuShell تماماً؛ تُرجع skipNextScreenshot. */
    private suspend fun handleShizukuShellAction(
        action: VlmAction.ShizukuShell,
        shizukuReady: Boolean,
        timingStr: String,
        history: MutableList<String>,
        recordedToolSteps: MutableList<LearnedStep>
    ): Boolean {
        if (!shizukuReady) {
            history.add("Tool(shizuku_shell) => Error: Shizuku not enabled/granted")
            pushState(logEntry = "⚠️ Shizuku غير مفعّل")
        } else {
            val out = ShizukuBridge.runSafeShell(action.command)
            val succeeded = out.startsWith("exit=0") || out.startsWith("OK (exit=0)")
            if (succeeded) {
                recordedToolSteps.add(LearnedStep("shizuku_shell", action.command))
            }
            val histOut = if (out.length > 3200) {
                out.take(3200) + "\n[truncated: showing 3200 of ${out.length} chars]"
            } else {
                out
            }
            history.add("Tool(shizuku_shell '${action.command}') => $histOut")
            pushState(logEntry = "🐚 [$timingStr] Shizuku: ${action.command} -> ${out.take(280)}")
        }
        return true
    }

    private fun snapshotToVerifierView(snapshot: ScreenSnapshot): ScreenVerifier.SnapshotView =
        ScreenVerifier.SnapshotView(
            packageName = snapshot.packageName,
            screenWidth = snapshot.screenWidth,
            screenHeight = snapshot.screenHeight,
            displayId = snapshot.displayId,
            generation = snapshot.generation,
            windowCount = snapshot.activeWindowCount,
            elements = snapshot.elements.map { el ->
                ScreenVerifier.ElementView(
                    index = el.index,
                    label = el.displayLabel,
                    text = el.text,
                    contentDescription = el.contentDescription,
                    viewId = el.viewId,
                    className = el.className,
                    bounds = ScreenVerifier.BoundsBox(
                        el.bounds.left, el.bounds.top, el.bounds.right, el.bounds.bottom
                    ),
                    clickable = el.clickable,
                    editable = el.editable,
                    scrollable = el.scrollable,
                    isPassword = el.isPassword,
                    clickableAncestorIndex = el.clickableAncestorIndex
                )
            }
        )

    private fun sq(v: Int): Long = v.toLong() * v.toLong()

    // ===== Freedive Phase 2, 3, 5 Helpers =====

    private fun handleDraftEmailAction(
        action: VlmAction.DraftEmail,
        appCtx: Context,
        history: MutableList<String>,
        timingStr: String
    ) {
        val draft = EmailDraftParser.parse(action.subject, action.body)
        if (draft == null) {
            history.add(
                "Tool(draft_email) => Error: invalid subject/body. Provide plain text subject (<=${EmailDraftParser.SUBJECT_LIMIT} chars) " +
                    "and body (<=${EmailDraftParser.BODY_LIMIT} chars, <=${EmailDraftParser.MAX_BODY_LINE_BREAKS} line breaks) with NO header lines."
            )
            pushState(logEntry = "✉️ [$timingStr] draft_email rejected — invalid fields")
        } else {
            val shown = EmailDraftOverlay.show(appCtx, draft)
            if (shown) {
                history.add(
                    "Tool(draft_email) => Draft shown in floating card (subject=\"${draft.subject}\", ${draft.body.length} chars). " +
                        "NOT sent: user can copy or open mail app (mailto: with empty recipient). Finish with a short done text."
                )
                pushState(logEntry = "✉️ [$timingStr] draft_email: \"${draft.subject}\" (floating card · no send)")
            } else {
                history.add("Tool(draft_email) => Error: could not display draft card (overlay/accessibility unavailable).")
                pushState(logEntry = "✉️ [$timingStr] draft_email: could not display card")
            }
        }
    }

    private enum class StepReviewGate { PROCEED, RETRY, REJECTED }

    private fun reviewTargetElement(action: VlmAction, snapshot: ScreenSnapshot): UiElement? = when (action) {
        is VlmAction.TapElement -> {
            snapshot.findByIndex(action.index)
                ?: action.label.takeIf { it.isNotBlank() }?.let { snapshot.findBestMatch(it) }
        }
        is VlmAction.LongPress -> {
            if (action.index >= 0) snapshot.findByIndex(action.index)
            else action.label.takeIf { it.isNotBlank() }?.let { snapshot.findBestMatch(it) }
        }
        else -> null
    }

    private suspend fun reviewStepIfNeeded(
        state: GuiLoopState,
        action: VlmAction,
        snapshot: ScreenSnapshot
    ): Pair<StepReviewGate, VlmAction> {
        val kind = StepReviewPolicy.kindOf(action)
        if (kind.isBlank()) return StepReviewGate.PROCEED to action
        val mode = StepReviewPolicy.normalizeMode(state.prefs.stepReviewMode)
        val detail = StepReviewPolicy.detailOf(action)
        if (!StepReviewPolicy.requiresReview(mode, kind, detail)) return StepReviewGate.PROCEED to action

        val element = reviewTargetElement(action, snapshot)
        val explicitLabel = if (kind == "tap_element" || kind == "tap" || kind == "long_press") detail else ""
        val label = explicitLabel.ifBlank { element?.displayLabel.orEmpty() }
        val description = StepReviewPolicy.describeAction(kind, label, detail)
        val target = StepReviewPolicy.buildTarget(snapshot.packageName, snapshot.windowGeneration, element, label)
        val bounds = element?.effectiveBounds?.let { Rect(it) }
        val targetIndex = StepReviewPolicy.targetIndexOf(action)
        pushState(
            runState = AgentRunState.WAITING_APPROVAL,
            badge = "🛡️ Step review",
            logEntry = "🛡️ Review before executing: $description" +
                (if (target.label.isNotBlank()) " · target: \"${target.label}\"" else "") +
                " (${mode.name})"
        )
        val outcome = StepReviewOverlay.awaitDecision(
            appCtx = state.appCtx,
            request = StepReviewOverlay.Request(
                actionKind = kind,
                description = description,
                targetLabel = target.label,
                packageName = target.packageName,
                windowGeneration = target.windowGeneration,
                targetBounds = bounds,
                targetIndex = targetIndex,
                timeoutMs = StepReviewPolicy.REVIEW_TIMEOUT_MS
            )
        ) { captureSnapshotFor(state.service, state.vdActive) }

        return when (outcome.decision) {
            StepReviewOverlay.Decision.APPROVED -> {
                val fresh = captureSnapshotFor(state.service, state.vdActive)
                val check = StepReviewPolicy.checkFreshness(target, fresh, targetIndex)
                if (!check.allowsExecution) {
                    val reason = StepReviewPolicy.freshnessMessage(check.verdict)
                    pushState(
                        runState = AgentRunState.RUNNING,
                        badge = "⏹️ Approval cancelled",
                        logEntry = "🛡️ Auto-invalidated approval before execution: $reason"
                    )
                    state.history.add(
                        "⚠️ Step review approval discarded before execution (${check.verdict.name}): NOT executed. Re-read the screen."
                    )
                    return StepReviewGate.RETRY to action
                }
                val retargeted = StepReviewPolicy.retargetActionAfterReview(action, check)
                if (check.verdict == StepReviewFreshness.MOVED) {
                    pushState(logEntry = "🎯 Step review: target moved — retargeted to new position")
                }
                state.userTouchedDuringRun.set(false)
                state.reviewInteractionBaseline = state.service.interactionGeneration
                pushState(
                    runState = AgentRunState.RUNNING,
                    badge = "✅ Allowed once — executing",
                    logEntry = "✅ Allow once: $description"
                )
                StepReviewGate.PROCEED to retargeted
            }
            StepReviewOverlay.Decision.INVALIDATED -> {
                val msg = StepReviewPolicy.invalidationMessage(outcome.invalidation)
                pushState(
                    runState = AgentRunState.RUNNING,
                    badge = "⏹️ Approval invalidated",
                    logEntry = "🛡️ Auto-invalidated approval: ${msg.ifBlank { "screen changed / timed out" }}"
                )
                state.history.add(
                    "⚠️ Step review auto-invalidated (${outcome.invalidation.name}): NOT executed — $msg. Re-read the fresh screen."
                )
                StepReviewGate.RETRY to action
            }
            StepReviewOverlay.Decision.REJECTED -> {
                finishWithAnswer(
                    state.appCtx,
                    state.prefs,
                    badge = "⛔ Step denied",
                    answer = "Execution stopped because you denied step: $description",
                    logEntry = "⛔ User denied step: $description — stopped"
                )
                StepReviewGate.REJECTED to action
            }
            StepReviewOverlay.Decision.UNAVAILABLE -> {
                finishWithAnswer(
                    state.appCtx,
                    state.prefs,
                    badge = "⚠️ Review unavailable",
                    answer = "Could not display step review overlay (missing Overlay/Accessibility permission) — cancelled: $description",
                    logEntry = "⚠️ Could not display step review overlay ($kind: $description) — stopped"
                )
                StepReviewGate.REJECTED to action
            }
        }
    }

    private fun resolvePointTarget(
        action: VlmAction.PointToElement,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView
    ): UiElement? {
        if (action.index >= 0) {
            snapshot.findByIndex(action.index)?.let { return it }
        }
        val q = action.query.trim()
        if (q.isNotBlank()) {
            val hits = ScreenVerifier.findElements(snapView, q, maxResults = 3)
            hits.firstOrNull { it.score >= 0.45 }?.let { hit ->
                snapshot.findByIndex(hit.element.index)?.let { return it }
            }
            snapshot.findBestMatch(q)?.let { return it }
        }
        return null
    }

    private suspend fun dispatchDrawVlmAction(
        loopState: GuiLoopState,
        action: VlmAction,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenFp: String,
        timingStr: String
    ): Boolean = when (action) {
        is VlmAction.DrawPath -> DrawingFlowCoordinator.handleDrawStrokesAction(
            loopState, "draw_path", listOf(action.points), action.durationMs,
            "draw_path(${action.rawSpec}) ${action.reason}", screenFp,
            "$screenFp|draw_path_${action.rawSpec}", snapshot, snapView, timingStr
        )
        is VlmAction.DrawPaths -> DrawingFlowCoordinator.handleDrawStrokesAction(
            loopState, "draw_paths", action.paths, action.durationMs,
            "draw_paths(${action.rawSpec}) ${action.reason}", screenFp,
            "$screenFp|draw_paths_${action.rawSpec}", snapshot, snapView, timingStr
        )
        is VlmAction.DrawShape -> DrawingFlowCoordinator.handleDrawStrokesAction(
            loopState, "draw_shape", action.paths, action.durationMs,
            "draw_shape(${action.rawSpec}) ${action.reason}", screenFp,
            "$screenFp|draw_shape_${action.rawSpec}", snapshot, snapView, timingStr
        )
        else -> false
    }

    private suspend fun tryReplayDecisionCacheIfEligible(
        appCtx: Context,
        userGoal: String,
        loopState: GuiLoopState,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        screenFp: String,
        preActionGen: Long,
        preActionWinGen: Long,
        tag: String,
        skipByGuard: Boolean,
        onMention: (String, String) -> Unit,
        onLogRunTotals: () -> Unit
    ): Boolean? {
        if (skipByGuard || snapshot.packageName == appCtx.packageName || loopState.lastTapProducedNoChange) return null
        if (!DecisionCachePolicy.isCacheableGoal(userGoal)) return null
        val goalKey = DecisionCachePolicy.normalizeGoalKey(userGoal)
        val cacheKey = DecisionCacheKey(snapshot.packageName, screenFp, goalKey)
        val cached = DecisionCacheStore.lookup(appCtx, cacheKey) ?: return null
        if (!DecisionCachePolicy.isCacheableAction(cached.actionKind, cached.targetLabel, cached.targetViewId)) {
            DecisionCacheStore.recordFailure(appCtx, cacheKey)
            return null
        }
        val replayAction: VlmAction = when (cached.actionKind) {
            "tap_element" -> {
                val unique = snapshot.elements.filter { el ->
                    (cached.targetViewId.isNotBlank() && el.viewId == cached.targetViewId) ||
                        (cached.targetLabel.isNotBlank() && el.displayLabel.equals(cached.targetLabel, ignoreCase = true))
                }.singleOrNull()
                if (unique == null) {
                    DecisionCacheStore.recordFailure(appCtx, cacheKey)
                    pushState(logEntry = "⚡ [DecisionCache] miss/evict — element missing or ambiguous (${cached.targetLabel.ifBlank { cached.targetViewId }})")
                    return null
                }
                VlmAction.TapElement(
                    index = unique.index,
                    label = unique.displayLabel.ifBlank { cached.targetLabel },
                    reason = "DecisionCache replay: ${unique.bestLogLabel}"
                )
            }
            "scroll_to_text" -> VlmAction.ScrollToText(
                query = cached.targetLabel, direction = "down", maxScrolls = 4,
                reason = "DecisionCache replay: scroll to ${cached.targetLabel}"
            )
            else -> {
                DecisionCacheStore.recordFailure(appCtx, cacheKey)
                return null
            }
        }
        pushState(logEntry = "⚡ [DecisionCache] hit ${cached.actionKind} (${cached.targetLabel.ifBlank { cached.targetViewId }}) · hits=${cached.hitCount}")
        val shouldFinish = handleGuiActionImpl(
            state = loopState, action = replayAction, snapshot = snapshot, snapView = snapView,
            screenFp = screenFp, preActionGen = preActionGen, preActionWinGen = preActionWinGen,
            tag = tag, vlmTotalMs = 0L, timingStr = "cache",
            onMention = onMention, onLogRunTotals = onLogRunTotals
        )
        if (!loopState.lastVerifyChanged) {
            DecisionCacheStore.recordFailure(appCtx, cacheKey)
            pushState(logEntry = "⚡ [DecisionCache] evicted after unverified/aborted replay (${cacheKey.packageName})")
        }
        return shouldFinish
    }

    private fun updateDecisionCacheOutcome(
        appCtx: Context,
        userGoal: String,
        action: VlmAction,
        snapshot: ScreenSnapshot,
        screenFp: String,
        verifiedChanged: Boolean,
        fromDecisionCache: Boolean,
        cacheKeyOverride: DecisionCacheKey?
    ) {
        if (!DecisionCachePolicy.isCacheableGoal(userGoal)) return
        val key = cacheKeyOverride ?: DecisionCacheKey(
            packageName = snapshot.packageName,
            screenFingerprint = screenFp,
            normalizedGoalKey = DecisionCachePolicy.normalizeGoalKey(userGoal)
        )
        if (!verifiedChanged) {
            if (fromDecisionCache) {
                DecisionCacheStore.recordFailure(appCtx, key)
                pushState(logEntry = "⚡ [DecisionCache] evicted after unverified/no-change replay (${key.packageName})")
            }
            return
        }
        val decision = when (action) {
            is VlmAction.TapElement -> {
                val el = snapshot.findByIndex(action.index)
                CachedDecision(
                    actionKind = "tap_element",
                    targetLabel = el?.displayLabel?.ifBlank { action.label } ?: action.label,
                    targetViewId = el?.viewId.orEmpty(),
                    targetIndexHint = action.index
                )
            }
            is VlmAction.ScrollToText -> CachedDecision(
                actionKind = "scroll_to_text",
                targetLabel = action.query,
                targetViewId = "",
                targetIndexHint = -1
            )
            else -> return
        }
        if (DecisionCachePolicy.isCacheableAction(decision.actionKind, decision.targetLabel, decision.targetViewId)) {
            DecisionCacheStore.recordSuccess(appCtx, key, decision)
        }
    }

    private data class SimpleToolOut(val skipNext: Boolean = false, val delayMs: Long = 0L)
    private data class AuxToolOut(val skipNext: Boolean = false, val delayMs: Long = 0L, val updatedMemoryBlock: String? = null)
    private data class WriteFileOut(
        val scrolledSinceLastWrite: Boolean,
        val consecutiveZeroNewLines: Int,
        val resetStagnation: Boolean,
        val skipNextScreenshot: Boolean,
        val delayMs: Long = 0L,
        val finished: Boolean = false
    )
    private data class PickItemsOut(
        val createdLedger: TaskLedger? = null,
        val userSelectionText: String = "",
        val resetLoopState: Boolean = false,
        val skipNextScreenshot: Boolean = false
    )

    private suspend fun handleSimpleOsToolAction(
        appCtx: Context,
        prefs: AgentPreferences,
        toolBox: AndroidToolBox,
        loopState: GuiLoopState,
        action: VlmAction,
        goalIsRemoveFriend: Boolean,
        vdActive: Boolean,
        shizukuReady: Boolean,
        tag: String,
        vlmTotalMs: Long,
        timingStr: String,
        history: MutableList<String>,
        recordedToolSteps: MutableList<LearnedStep>
    ): SimpleToolOut = when (action) {
        is VlmAction.ListApps -> {
            val res = toolBox.listInstalledApps(action.query)
            history.add("Tool(list_apps '${action.query}') => ${res.output.take(1500)}")
            pushState(logEntry = "🧰 [$timingStr] list_apps('${action.query}')")
            SimpleToolOut(skipNext = true)
        }
        is VlmAction.OpenApp -> {
            val res = if (vdActive && VirtualDisplayController.isActive()) {
                VirtualDisplayController.launchApp(appCtx, action.appName)
            } else {
                toolBox.openApp(action.appName)
            }
            if (res.ok) {
                recordedToolSteps.add(LearnedStep("open_app", action.appName))
                loopState.lastActionFeedback = "Opened app '${action.appName}'."
            }
            history.add("Tool(open_app '${action.appName}') => ${res.output}")
            pushState(isRunning = true, badge = "$tag · ${vlmTotalMs}ms", answer = res.output, logEntry = "🚀 [$timingStr] open_app: ${res.output}")
            SimpleToolOut(delayMs = if (res.openedExternalScreen) 900L else 0L)
        }
        is VlmAction.GetAppInfo -> {
            val res = toolBox.getAppInfo(action.appName)
            if (res.ok) recordedToolSteps.add(LearnedStep("get_app_info", action.appName))
            history.add("Tool(get_app_info '${action.appName}') => ${res.output}")
            pushState(logEntry = "🧰 [$timingStr] get_app_info: ${res.output}")
            SimpleToolOut(skipNext = true)
        }
        is VlmAction.GetDeviceInfo -> {
            val res = toolBox.getDeviceInfo()
            recordedToolSteps.add(LearnedStep("get_device_info"))
            history.add("Tool(get_device_info) => ${res.output}")
            pushState(logEntry = "🧰 [$timingStr] get_device_info fetched")
            SimpleToolOut(skipNext = true)
        }
        is VlmAction.OpenUri -> {
            val d = handleOpenUriAction(action, goalIsRemoveFriend, vdActive, prefs, toolBox, timingStr, history, recordedToolSteps)
            SimpleToolOut(delayMs = d)
        }
        is VlmAction.OpenSettings -> {
            val res = toolBox.openSettings(action.section)
            if (res.ok) recordedToolSteps.add(LearnedStep("open_settings", action.section))
            history.add("Tool(open_settings '${action.section}') => ${res.output}")
            pushState(logEntry = "⚙️ [$timingStr] open_settings: ${res.output}")
            SimpleToolOut(delayMs = if (res.openedExternalScreen) 800L else 0L)
        }
        is VlmAction.MediaControl -> {
            val res = toolBox.mediaControl(action.command)
            if (res.ok) recordedToolSteps.add(LearnedStep("media_control", action.command))
            history.add("Tool(media_control '${action.command}') => ${res.output}")
            pushState(logEntry = "🎵 [$timingStr] media: ${res.output}")
            SimpleToolOut(skipNext = true)
        }
        is VlmAction.Clipboard -> {
            val res = toolBox.clipboard(action.op, action.text)
            history.add("Tool(clipboard '${action.op}') => ${res.output}")
            pushState(logEntry = "📋 [$timingStr] clipboard: ${res.output.take(80)}")
            SimpleToolOut(skipNext = true)
        }
        is VlmAction.ReadFile -> {
            val res = toolBox.readFile(action.filename)
            history.add("Tool(read_file '${action.filename}') => ${res.output}")
            pushState(logEntry = "📄 [$timingStr] read_file: ${action.filename}")
            SimpleToolOut(skipNext = true)
        }
        is VlmAction.ShizukuShell -> {
            SimpleToolOut(skipNext = handleShizukuShellAction(action, shizukuReady, timingStr, history, recordedToolSteps))
        }
        else -> SimpleToolOut()
    }

    private suspend fun handleWriteFileAction(
        appCtx: Context,
        prefs: AgentPreferences,
        toolBox: AndroidToolBox,
        service: SkydiveAccessibilityService,
        action: VlmAction.WriteFile,
        timingStr: String,
        history: MutableList<String>,
        filesStartedThisRun: MutableSet<String>,
        scrolledIn: Boolean,
        zeroLinesIn: Int,
        onSavePlaybook: (String) -> Unit,
        onLogTotals: () -> Unit
    ): WriteFileOut {
        var scrolled = scrolledIn
        var zeroLines = zeroLinesIn
        val fileKey = action.filename.trim().lowercase()
        val effectiveAppend = !filesStartedThisRun.add(fileKey)
        if (effectiveAppend && !scrolled) {
            service.scroll("down", distanceFraction = 0.42f, durationMs = 680L)
            scrolled = true
            history.add("auto_scroll(down) before next write")
            pushState(logEntry = "↕️ Auto-scrolling down before reading the next page...")
            return WriteFileOut(scrolled, zeroLines, false, skipNextScreenshot = false, delayMs = 550L)
        }
        val res = toolBox.writeFile(action.filename, action.content, effectiveAppend)
        val zeroAdded = res.ok && effectiveAppend && scrolled &&
            res.output.contains("(+0 new,") && !res.output.contains(", 0 dupes skipped")
        var resetStag = false
        if (zeroAdded) zeroLines++ else if (res.ok) { zeroLines = 0; resetStag = true }
        if (res.ok) scrolled = false
        history.add("Tool(write_file '${action.filename}' append=$effectiveAppend) => ${res.output}")
        pushState(isRunning = true, badge = "💾 Saving File", answer = res.output, logEntry = "💾 [$timingStr] write_file: ${res.output}")
        if (effectiveAppend && zeroLines >= 2) {
            onSavePlaybook(res.output)
            onLogTotals()
            finishWithAnswer(
                appCtx, prefs, badge = "💾 List Complete",
                answer = "Full list saved without duplicates: ${res.output}",
                logEntry = "✅ Reached end of list (0 new lines after scrolling) — save complete"
            )
            return WriteFileOut(scrolled, zeroLines, resetStag, skipNextScreenshot = true, finished = true)
        }
        return if (res.ok && action.scrollAfter.isNotBlank()) {
            service.scroll(action.scrollAfter, distanceFraction = 0.44f, durationMs = 520L)
            scrolled = true
            history.add("scroll(${action.scrollAfter})")
            pushState(logEntry = "↕️ Scrolling (${action.scrollAfter}) for next page...")
            WriteFileOut(scrolled, zeroLines, resetStag, skipNextScreenshot = false, delayMs = 260L)
        } else {
            WriteFileOut(scrolled, zeroLines, resetStag, skipNextScreenshot = res.ok)
        }
    }

    private suspend fun handlePickItemsAction(
        appCtx: Context,
        service: SkydiveAccessibilityService,
        toolBox: AndroidToolBox,
        loopState: GuiLoopState,
        action: VlmAction.PickItems,
        snapshot: ScreenSnapshot,
        trimmed: String,
        goalIsRemoveFriend: Boolean,
        lastForeignPackage: String,
        timingStr: String,
        history: MutableList<String>,
        ledger: TaskLedger?,
        selectedTargetNames: MutableList<String>
    ): PickItemsOut {
        if (ledger != null && ledger.remaining.isNotEmpty()) {
            val remText = ledger.remaining.joinToString(", ")
            history.add("Tool(pick_items) => REJECTED: selected targets are already in Task Ledger. Remaining: [$remText]. Continue handling remaining targets.")
            pushState(logEntry = "📒 Blocked repeat pick_items — ${ledger.remaining.size} target(s) remaining")
            return PickItemsOut(skipNextScreenshot = true)
        }
        var resolvedLabel = action.sourceFile
        var resolvedError = ""
        val items: List<String> = if (action.sourceFile.isNotBlank()) {
            val fileRes = toolBox.readFileLines(action.sourceFile)
            if (fileRes.ok) {
                resolvedLabel = fileRes.resolvedFilename
                fileRes.lines
            } else if (action.items.isNotEmpty()) {
                action.items
            } else {
                resolvedError = fileRes.error
                emptyList()
            }
        } else {
            action.items
        }
        if (items.isEmpty()) {
            val errMsg = resolvedError.ifBlank { "No items available to display in pick_items." }
            history.add("Tool(pick_items '$resolvedLabel') => Error: $errMsg")
            pushState(logEntry = "⚠️ [$timingStr] pick_items failed: $errMsg")
            return PickItemsOut(skipNextScreenshot = true)
        }
        val title = action.title.ifBlank { "Select items" }
        val confirmLabel = action.confirmLabel.ifBlank { "Confirm selection" }
        pushState(isRunning = true, badge = "☑️ Waiting for selection (${items.size} items)...", logEntry = "☑️ [$timingStr] pick_items: showing ${items.size} items")
        val pickRes = ItemPickerBridge.requestSelection(appCtx, PickerRequest(title, items, action.multiSelect, confirmLabel))
        if (SafetyGuard.isCancelled()) return PickItemsOut()
        loopState.userTouchedDuringRun.set(false)
        loopState.consecutiveReobserves = 0
        if (pickRes.cancelled || pickRes.selectedItems.isEmpty()) {
            history.add("Tool(pick_items) => User cancelled or selected 0 items. Stop and confirm cancellation with {\"action\":\"done\",\"text\":\"...\"}.")
            pushState(logEntry = "✖️ User cancelled selection")
            return PickItemsOut(resetLoopState = true, skipNextScreenshot = true)
        }
        val chosenBlock = pickRes.selectedItems.mapIndexed { idx, item -> "${idx + 1}. $item" }.joinToString("\n")
        selectedTargetNames.clear()
        selectedTargetNames.addAll(pickRes.selectedItems)
        val ledgerApp = when {
            snapshot.packageName.isNotBlank() && snapshot.packageName != appCtx.packageName -> snapshot.packageName
            lastForeignPackage.isNotBlank() -> lastForeignPackage
            else -> SkillMemoryStore.detectAppHint(trimmed)
        }
        val ledgerType = SkillMemoryStore.detectTaskType(trimmed).ifBlank { if (goalIsRemoveFriend) "remove_friend" else "" }
        val newLedger = TaskLedger(trimmed, ledgerType, ledgerApp, pickRes.selectedItems.toList(), emptyList(), "", System.currentTimeMillis())
        TaskLedgerStore.save(appCtx, newLedger)
        history.add("Task Ledger created: selected=[${pickRes.selectedItems.joinToString(", ")}], done=[], remaining=[${pickRes.selectedItems.joinToString(", ")}].")
        history.add("Tool(pick_items) => User selected ${pickRes.selectedItems.size} item(s):\n$chosenBlock\nNow execute the user's requested action on ONLY these selected items.")
        pushState(isRunning = true, badge = "✅ Selected ${pickRes.selectedItems.size}", logEntry = "☑️ User selected ${pickRes.selectedItems.size} item(s) | Task Ledger created")
        for (attempt in 0 until 8) {
            delay(150L)
            val fg = service.resolveForegroundPackage()
            if (fg.isNotBlank() && fg != appCtx.packageName) break
        }
        loopState.userTouchedDuringRun.set(false)
        return PickItemsOut(newLedger, "Selected ${pickRes.selectedItems.size} item(s):\n$chosenBlock", resetLoopState = true, skipNextScreenshot = false)
    }

    private suspend fun handleAuxOsToolAction(
        appCtx: Context,
        toolBox: AndroidToolBox,
        action: VlmAction,
        trimmed: String,
        lastForeignPackage: String,
        timingStr: String,
        history: MutableList<String>
    ): AuxToolOut = when (action) {
        is VlmAction.Remember -> {
            val cat = try { MemoryCategory.valueOf(action.category.uppercase()) } catch (_: Exception) { MemoryCategory.GENERAL_FACT }
            val entities = listOfNotNull(lastForeignPackage.takeIf { it.isNotBlank() }, action.subject.takeIf { it.isNotBlank() }, action.obj.takeIf { it.isNotBlank() })
            if (action.fact.isNotBlank()) LongTermMemoryStore.rememberFact(appCtx, action.fact, cat, entities = entities)
            if (action.subject.isNotBlank() && action.predicate.isNotBlank() && action.obj.isNotBlank()) {
                LongTermMemoryStore.rememberRelation(appCtx, action.subject, action.predicate, action.obj)
            }
            val mem = LongTermMemoryStore.queryHybrid(appCtx, trimmed, lastForeignPackage, maxChars = 1100)
            history.add("Tool(remember) => Saved to long-term memory graph.")
            pushState(logEntry = "🕸️ [$timingStr] Saved memory: ${action.fact.ifBlank { "${action.subject}->${action.obj}" }}")
            AuxToolOut(skipNext = true, updatedMemoryBlock = mem)
        }
        is VlmAction.Recall -> {
            val q = action.query.ifBlank { trimmed }
            val recalled = LongTermMemoryStore.queryHybrid(appCtx, q, lastForeignPackage, maxChars = 1400)
            history.add("Tool(recall '$q') => ${recalled.ifBlank { "No matching memories found." }}")
            pushState(logEntry = "🕸️ [$timingStr] recall('$q')")
            AuxToolOut(skipNext = true)
        }
        is VlmAction.McpCall -> {
            val res = ExternalMcpClient.callTool(appCtx, action.server, action.tool, action.arguments)
            history.add("Tool(mcp_call ${action.server}/${action.tool}) => ${res.output}")
            pushState(logEntry = "🔌 [$timingStr] MCP ${action.server}/${action.tool}: ${res.output.take(140)}")
            AuxToolOut(skipNext = true)
        }
        is VlmAction.SetAlarm -> {
            val res = toolBox.setAlarm(action.hour, action.minute, action.message)
            history.add("Tool(set_alarm ${action.hour}:${action.minute}) => ${res.output}")
            pushState(logEntry = "⏰ [$timingStr] ${res.output}")
            AuxToolOut(delayMs = if (res.openedExternalScreen) 700L else 0L)
        }
        is VlmAction.SetTimer -> {
            val res = toolBox.setTimer(action.seconds, action.message)
            history.add("Tool(set_timer ${action.seconds}s) => ${res.output}")
            pushState(logEntry = "⏱️ [$timingStr] ${res.output}")
            AuxToolOut(delayMs = if (res.openedExternalScreen) 700L else 0L)
        }
        is VlmAction.CreateCalendarEvent -> {
            val res = toolBox.createCalendarEvent(action.title, action.description, action.location, action.startMillis)
            history.add("Tool(create_calendar_event) => ${res.output}")
            pushState(logEntry = "📅 [$timingStr] ${res.output}")
            AuxToolOut(delayMs = if (res.openedExternalScreen) 700L else 0L)
        }
        is VlmAction.GetNotifications -> {
            val res = toolBox.getNotifications(filterPkg = action.filterPkg)
            history.add("Tool(get_notifications) => ${res.output.take(1600)}")
            pushState(logEntry = "🔔 [$timingStr] get_notifications(${action.filterPkg})")
            AuxToolOut(skipNext = true)
        }
        else -> AuxToolOut()
    }
}

/** Diagnostic line printed at run start: installed version, build time, and step review mode. */
internal fun versionDiagnosticLine(
    versionName: String,
    versionCode: Long,
    buildTime: String,
    mode: StepReviewMode
): String {
    val modeLabel = when (mode) {
        StepReviewMode.OFF -> "OFF (no review)"
        StepReviewMode.QUICK -> "QUICK (mutating steps)"
        StepReviewMode.STRICT -> "STRICT (every step)"
    }
    return "App v$versionName (build $versionCode) · built $buildTime · step review: $modeLabel"
}
