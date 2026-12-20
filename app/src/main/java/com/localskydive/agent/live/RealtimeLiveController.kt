package com.localskydive.agent.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.safety.PromptInjectionSanitizer
import com.localskydive.agent.safety.SafetyGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Freedive Phase 7 — منسّق «وضع Realtime عبر WebSocket» (Live Mode) في LocalSkydive.
 *
 * يربط [RealtimeWsClient] بخدمة إمكانية الوصول:
 *  - يبث النص الجزئي للكلام (`onPartial`) وتحديثات شجرة الواجهة + صورة مصغّرة **عند تغيّر الشاشة فقط**
 *    (تُلتقط الشجرة من `captureScreenSnapshot()` وتُعقَّم عبر [PromptInjectionSanitizer]).
 *  - **يستثني دائماً:** شاشة تطبيق LocalSkydive نفسها + شاشات البنوك/المحافظ ([SafetyGuard]) +
 *    النوافذ الحساسة (كلمة مرور/OTP/CAPTCHA/صلاحيات) عبر [SafetyGuard.detectSensitiveHandoff].
 *  - **إغلاق تلقائي:** Pause ([onPaused]) · Stop ([stop]) · إغلاق الشريط ([RealtimeCloseReason.OVERLAY_CLOSED])
 *    · تبديل الموديل/المزوّد (فحص بصمة [RealtimeBaseline] كل 600ms) · أمر إيقاف · اكتشاف طلب مسودة إيميل
 *    (في [RealtimeOutbox.speech]) · قفل/إطفاء الشاشة · انقطاع خدمة إمكانية الوصول · مهلة 5 دقائق.
 *  - عند صياغة الطلب النهائي ([onFinal]) يرسل `ask` واحداً للنموذج الحي؛ البث الجزئي للرد يُمرَّر إلى [UiListener.onLiveDelta].
 */
object RealtimeLiveController : RealtimeWsClient.Listener {

    interface UiListener {
        fun onLiveState(text: String) {}
        fun onLiveDelta(delta: String, accumulated: String) {}
        fun onLiveAnswer(text: String, ok: Boolean) {}
        fun onLiveClosed(reason: RealtimeCloseReason) {}
    }

    private const val TICK_MS = 600L
    private const val MAX_FEED_ELEMENTS = 40
    private const val FEED_MAX_LABEL = 80
    private const val IMAGE_MAX_WIDTH = 540
    private const val IMAGE_JPEG_QUALITY = 60

    private val main = Handler(Looper.getMainLooper())
    private var client: RealtimeWsClient? = null
    private var prefs: AgentPreferences? = null
    private var appContext: Context? = null
    private var scope: CoroutineScope? = null
    private var ui: UiListener? = null
    private var baseline: RealtimeBaseline? = null
    private var attachedService: SkydiveAccessibilityService? = null
    private var lastText: String? = null
    private var lastImage: String? = null
    private var lastPkg: String = ""
    private var lastImageAt: Long = 0L
    private var feedDirty: Boolean = true
    private var capturing: Boolean = false

    private val serviceListener = object : SkydiveAccessibilityService.ServiceEventListener {
        override fun onWindowChanged(windowGeneration: Long, packageName: String) {
            feedDirty = true
        }

        override fun onScreenOff(generation: Long) {
            main.post { stop(RealtimeCloseReason.SCREEN_LOCKED) }
        }

        override fun onServiceDisconnected() {
            main.post { stop(RealtimeCloseReason.SERVICE_LOST) }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val c = client ?: return
            val p = prefs ?: return
            val b = baseline ?: return
            if (!c.isActive) return
            val current = RealtimeBaseline.of(
                p.liveRealtimeEnabled, p.activeBaseUrl(), p.activeModelName(), p.liveToken()
            )
            if (!current.enabled) {
                stop(RealtimeCloseReason.DISABLED)
                return
            }
            if (current != b) {
                stop(RealtimeCloseReason.MODEL_CHANGED)
                return
            }
            if (attachedService == null) {
                SkydiveAccessibilityService.instance?.let {
                    it.addServiceEventListener(serviceListener)
                    attachedService = it
                }
            }
            refreshFeed(p, c)
            if (client === c) main.postDelayed(this, TICK_MS)
        }
    }

    fun isActive(): Boolean = client?.isActive == true

    /**
     * يبدأ البث الحي (يتطلب `liveRealtimeEnabled` + مفتاح OpenAI أو نموذج `realtime/<model>`).
     * إن كان نشطاً بالفعل يعيد true ويحدّث مستمع الواجهة.
     */
    fun begin(context: Context, ui: UiListener? = null): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { begin(context, ui) }
            return false
        }
        val existing = client
        if (existing != null && existing.isActive) {
            if (ui != null) this.ui = ui
            return true
        }
        val app = context.applicationContext
        val p = AgentPreferences(app)
        if (!p.liveRealtimeEnabled) return false
        val config = RealtimeConfig.resolve(
            useExternal = p.useExternalApi,
            baseUrl = p.activeBaseUrl(),
            model = p.activeModelName(),
            activeKey = p.activeApiKey(),
            openAiBucketKey = p.getKeyForUrl("https://api.openai.com/v1"),
            supportsVision = p.activeSendVision()
        )
        if (config == null) {
            ui?.onLiveState("🔴 البث الحي: يحتاج مفتاح OpenAI (أو نموذج realtime/<name> على خادم مخصص)")
            AgentOrchestrator.logEvent("🔴 [Live] تعذّر بدء البث الحي: لا يوجد مفتاح OpenAI")
            return false
        }
        appContext = app
        prefs = p
        this.ui = ui
        baseline = RealtimeBaseline.of(p.liveRealtimeEnabled, p.activeBaseUrl(), p.activeModelName(), p.liveToken())
        lastText = null
        lastImage = null
        lastPkg = ""
        lastImageAt = 0L
        feedDirty = true
        capturing = false
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope
        val created = RealtimeWsClient(config, this)
        client = created
        SkydiveAccessibilityService.instance?.let {
            it.addServiceEventListener(serviceListener)
            attachedService = it
        }
        AgentOrchestrator.logEvent("🔴 [Live] بدء البث الحي (Realtime WebSocket · ${config.model})")
        ui?.onLiveState("🔴 البث الحي نشط — ${config.model}")
        main.removeCallbacks(tick)
        main.postDelayed(tick, 300L)
        return created.isActive
    }

    /** نص جزئي أثناء كلام المستخدم — يُبثّ فوراً (أو يُغلق عند أمر/مسودة إيميل). */
    fun onPartial(text: String?) {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return
        val c = client ?: return
        if (!c.isActive) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            c.speech(clean)
        } else {
            main.post { c.speech(clean) }
        }
    }

    /** النص النهائي للأمر: يطلب رداً حياً واحداً من النموذج (بث deltas عبر [UiListener]). */
    fun onFinal(text: String?) {
        val goal = text?.trim().orEmpty()
        if (goal.isEmpty()) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onFinal(goal) }
            return
        }
        val c = client ?: return
        if (!c.isActive) return
        val screen = lastText
        val image = if (screen != null) lastImage else null
        val askDenied = !c.ask(goal, screen, image) { outcome ->
            main.post { deliverAnswer(outcome) }
        }
        if (askDenied) {
            ui?.onLiveState("🔴 البث الحي: الطلب السابق لم يكتمل بعد")
        }
    }

    private fun deliverAnswer(outcome: RealtimeProtocol.RealtimeOutcome) {
        val listener = ui ?: return
        when (outcome) {
            is RealtimeProtocol.RealtimeOutcome.Completed ->
                listener.onLiveAnswer(outcome.text.trim(), true)
            is RealtimeProtocol.RealtimeOutcome.Failed ->
                listener.onLiveAnswer(outcome.message, false)
            is RealtimeProtocol.RealtimeOutcome.Invalid ->
                listener.onLiveAnswer(RealtimeProtocol.errorMessageAr("invalid_reply"), false)
            RealtimeProtocol.RealtimeOutcome.Cancelled -> Unit
        }
    }

    /** الإيقاف المؤقت للوكيل يُغلق البث الحي. */
    fun onPaused() = stop(RealtimeCloseReason.PAUSED)

    /** إغلاق البث الحي بسبب واضح (idempotent — آمن من أي خيط). */
    fun stop(reason: RealtimeCloseReason) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { stop(reason) }
            return
        }
        val c = client ?: return
        if (!c.isActive) {
            cleanup(c, c.closeReason ?: reason)
            return
        }
        c.stop(reason)
    }

    // ===== RealtimeWsClient.Listener =====

    override fun onStateChanged(open: Boolean) {
        if (open) main.post { ui?.onLiveState("🔴 البث الحي متصل") }
    }

    override fun onDelta(delta: String, accumulated: String) {
        main.post { ui?.onLiveDelta(delta, accumulated) }
    }

    override fun onAnswer(outcome: RealtimeProtocol.RealtimeOutcome) {
        main.post { deliverAnswer(outcome) }
    }

    override fun onClosed(reason: RealtimeCloseReason) {
        main.post {
            val c = client ?: return@post
            if (c.closeReason != null) cleanup(c, reason)
        }
    }

    private fun cleanup(c: RealtimeWsClient, reason: RealtimeCloseReason) {
        if (client !== c) return
        client = null
        prefs = null
        appContext = null
        val listener = ui
        ui = null
        attachedService?.removeServiceEventListener(serviceListener)
        attachedService = null
        scope?.cancel()
        scope = null
        main.removeCallbacks(tick)
        lastText = null
        lastImage = null
        lastPkg = ""
        feedDirty = true
        capturing = false
        AgentOrchestrator.logEvent("🔴 [Live] $reason → ${realtimeCloseReasonMessage(reason)}")
        try {
            listener?.onLiveClosed(reason)
        } catch (_: Throwable) {
        }
    }

    // ===== تغذية الشاشة =====

    private fun refreshFeed(p: AgentPreferences, c: RealtimeWsClient) {
        val svc = SkydiveAccessibilityService.instance
        if (svc == null) {
            c.clearScreen()
            lastText = null
            lastImage = null
            lastPkg = ""
            feedDirty = false
            return
        }
        val pkg = svc.currentPackageName
        val snapshot = try {
            svc.captureScreenSnapshot()
        } catch (_: Throwable) {
            null
        }
        val handoff = snapshot != null && SafetyGuard.detectSensitiveHandoff(
            snapshot,
            enabled = p.otpHandoffEnabled,
            blockSystemInstallers = p.blockSystemInstallersEnabled
        ) != null
        val ownPackage = appContext?.packageName ?: "com.localskydive.agent"
        if (!RealtimeFeedPolicy.shouldShare(pkg, ownPackage, handoff)) {
            c.clearScreen()
            lastText = null
            lastImage = null
            lastPkg = ""
            feedDirty = false
            return
        }
        val text = buildFeedText(snapshot, p.antiPromptInjectionEnabled) ?: run {
            c.clearScreen()
            lastText = null
            lastImage = null
            lastPkg = ""
            feedDirty = false
            return
        }
        val changed = text != lastText || pkg != lastPkg
        if (!feedDirty && !changed) return
        feedDirty = false
        lastText = text
        lastPkg = pkg
        val now = SystemClock.elapsedRealtime()
        val wantImage = p.activeSendVision()
        if (wantImage && !capturing && now - lastImageAt >= TICK_MS) {
            capturing = true
            val targetText = text
            val activeScope = scope ?: return
            activeScope.launch {
                val base64 = try {
                    svc.captureRawScreenshotBase64(maxWidth = IMAGE_MAX_WIDTH, jpegQuality = IMAGE_JPEG_QUALITY)
                } catch (_: Throwable) {
                    null
                }
                main.post {
                    capturing = false
                    if (client !== c || !c.isActive) return@post
                    lastImageAt = SystemClock.elapsedRealtime()
                    val image = base64?.takeIf { it.isNotBlank() }?.let { "data:image/jpeg;base64,$it" }
                    val currentText = lastText
                    if (currentText == targetText) {
                        lastImage = image
                        c.screen(targetText, image)
                    } else if (currentText != null) {
                        // تغيّرت الشاشة أثناء التقاط الصورة — لا تربط صورة قديمة بنص أحدث.
                        lastImage = null
                        c.screen(currentText, null)
                    }
                }
            }
        } else {
            lastImage = null
            c.screen(text, null)
        }
    }

    private fun buildFeedText(snapshot: ScreenSnapshot?, antiInjection: Boolean): String? {
        if (snapshot == null) return null
        val rows = JSONArray()
        var count = 0
        for (el in snapshot.elements) {
            if (count >= MAX_FEED_ELEMENTS) break
            val label = el.displayLabel.trim()
            if (label.isEmpty() && !el.clickable && !el.editable) continue
            val row = JSONObject()
            row.put("i", el.index)
            if (label.isNotEmpty()) row.put("t", label.take(FEED_MAX_LABEL))
            if (el.clickable) row.put("c", true)
            if (el.editable) row.put("e", true)
            rows.put(row)
            count++
        }
        val appName = appLabel(snapshot.packageName)
        val raw = JSONObject().put("app", appName).put("screen", rows).toString()
        if (raw.length > RealtimeProtocol.MAX_TEXT_CHARS) return null
        val sanitized = PromptInjectionSanitizer.sanitizeScreenText(raw, enabled = antiInjection)
        return sanitized.text.takeIf { it.isNotBlank() && it.length <= RealtimeProtocol.MAX_TEXT_CHARS }
    }

    private fun appLabel(pkg: String): String {
        val ctx = appContext ?: return pkg
        return runCatching {
            @Suppress("DEPRECATION")
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }
}
