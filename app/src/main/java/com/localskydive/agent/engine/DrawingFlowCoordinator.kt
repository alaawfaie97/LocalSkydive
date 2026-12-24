package com.localskydive.agent.engine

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
import com.localskydive.agent.BuildConfig
import com.localskydive.agent.R
import com.localskydive.agent.accessibility.ListCollectStopReason
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.accessibility.SkydiveGesture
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
import com.localskydive.agent.mcp.ExternalMcpClient
import com.localskydive.agent.memory.LearnedStep
import com.localskydive.agent.memory.LongTermMemoryStore
import com.localskydive.agent.memory.MemoryCategory
import com.localskydive.agent.memory.SkillMemoryStore
import com.localskydive.agent.memory.TaskLedger
import com.localskydive.agent.memory.TaskLedgerStore
import com.localskydive.agent.overlay.AnswerFollowUpContext
import com.localskydive.agent.overlay.EmailDraftOverlay
import com.localskydive.agent.overlay.FloatingAnswerOverlay
import com.localskydive.agent.overlay.PointerOverlay
import com.localskydive.agent.overlay.FloatingOverlayService
import com.localskydive.agent.overlay.SkydiveOverlays
import com.localskydive.agent.overlay.StepReviewOverlay
import com.localskydive.agent.overlay.TapIndicatorOverlay
import com.localskydive.agent.safety.HandoffReason
import com.localskydive.agent.safety.SafetyGuard
import com.localskydive.agent.tools.AndroidToolBox
import com.localskydive.agent.tools.EmailDraftParser
import com.localskydive.agent.tools.ShizukuBridge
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Drawing / Ink / Stylus orchestration helpers extracted from [AgentOrchestrator]
 * to keep the orchestrator cohesive and readable.
 */
internal object DrawingFlowCoordinator {

    /** أقصى عدد ردود غير draw_ink تُرفض أثناء التحويل القسري بعد فشل الكانفس (قبل ترك الرد يُعالَج طبيعيًا). */
    internal const val INK_SWITCH_MAX_REJECTS = 2

    /** أقصى عدد مرات إعادة توجيه في مسار draw_ink الافتراضي (open_app Notes/PENUP أو draw_shape/draw_path) قبل ترك التصعيد الطبيعي. */
    internal const val INK_DEFAULT_MAX_REDIRECTS = 2

    /**
     * v2.1.3 — بعد أول «رسم بلا أثر/بلا فائدة» داخل Notes/PENUP (طلب كانفس صريح): الجولة التالية يجب أن
     * تكون `draw_ink` (صفحة LocalSkydive العائمة). أي إجراء آخر يُرفض بلا تنفيذ مع توجيه واضح (بحد أقصى
     * [INK_SWITCH_MAX_REJECTS] مرات) — تحويل واحد بلا تكرار محاولات على الكانفس.
     * يعيد true إذا رُفض الإجراء (على الحلقة `continue` بلا تنفيذ).
     */
    internal fun rejectNonInkWhileSwitchPending(state: AgentOrchestrator.GuiLoopState, action: VlmAction, timingStr: String): Boolean {
        if (!state.switchToInkPending || action is VlmAction.DrawInk) return false
        if (state.inkSwitchRejects >= INK_SWITCH_MAX_REJECTS) {
            state.switchToInkPending = false
            state.inkSwitchRejects = 0
            return false
        }
        state.inkSwitchRejects++
        val msg = "${DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE} أعد الرد الآن بـ draw_ink فقط " +
            "(بدون target=\"canvas\") لرسم نفس الطلب على صفحة الرسم العائمة في LocalSkydive — " +
            "لا تكرر draw_path/draw_paths/draw_shape ولا فتح Notes/PENUP."
        state.lastActionFeedback = msg
        state.skipStagnationOnce = true
        val actionName = action.javaClass.simpleName
        state.history.add("⛔ [تحويل الرسم لصفحة LocalSkydive] رُفض $actionName — $msg")
        AgentOrchestrator.pushState(logEntry = "⛔ [$timingStr] ${DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE} — انتظار draw_ink (رفض $actionName ${state.inkSwitchRejects}/$INK_SWITCH_MAX_REJECTS)")
        return true
    }

    /**
     * v2.1.3 — أول «رسم بلا أثر/بلا فائدة» داخل Notes/PENUP لأمر رسم على الكانفس صراحةً:
     *  - يطبع رسالة واضحة للمستخدم (لوج + إعلان عائم): «إيماءات stylus عبر Shizuku ما رسمت داخل Notes/PENUP — ارسم بصفحة LocalSkydive؟» (v2.1.6)
     *  - يمنع أي ضربة أخرى على الكانفس لبقية التشغيل ([AgentOrchestrator.GuiLoopState.canvasAutoDrawBlocked])
     *  - يطلب من النموذج في الجولة التالية draw_ink (صفحة LocalSkydive العائمة) مرة واحدة بلا تكرار محاولات.
     * يعيد false إذا لم يكن السياق طلب كانفس صريحًا داخل تطبيق رسم (فيُكمل السلوك القديم).
     */
    internal fun noteCanvasDrawNoBenefit(
        state: AgentOrchestrator.GuiLoopState,
        pkg: String,
        actionDesc: String,
        bboxNote: String,
        tinyTrace: Boolean,
        executedStrokes: Int,
        attempts: Int
    ): Boolean {
        if (!DrawingMacro.shouldSwitchToInkAfterCanvasFailure(pkg, drawingConfirmed = false, canvasRouteRequested = state.canvasRouteRequested)) {
            return false
        }
        state.canvasAutoDrawBlocked = true
        state.switchToInkPending = true
        state.inkSwitchRejects = 0
        state.skipStagnationOnce = true
        val appLabel = inkAppLabel(pkg)
        val attemptsNote = if (attempts > 1) " · محاولتان (أساسية + بديلة)" else " · محاولة واحدة"
        val kindNote = if (tinyTrace) "أثر ضئيل تحت العتبة (بلا فائدة)" else "صفر أثر"
        val msg = DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE
        state.lastActionFeedback = "$msg — $kindNote داخل bbox بعد $executedStrokes خط$attemptsNote ($bboxNote) في $appLabel. " +
            "لا تُوهم النجاح ولا تكرر draw_path/draw_paths/draw_shape داخل Notes/PENUP: " +
            "استخدم draw_ink (صفحة LocalSkydive العائمة) بدون target=\"canvas\" لرسم نفس الطلب الآن."
        state.history.add(
            "⛔ ${actionDesc.replace('\n', ' ').take(70)} → $msg ($kindNote · $bboxNote) — " +
                "تحويل مرة واحدة إلى draw_ink بلا تكرار محاولات على الكانفس"
        )
        if (state.prefs.liveAnnotationsEnabled) {
            SkydiveOverlays.announce("⚠️ $msg", 3200L)
        }
        AgentOrchestrator.pushState(
            logEntry = "⛔ [الرسم على $appLabel] $msg — $kindNote داخل bbox · أُرسل $executedStrokes خط$attemptsNote · $bboxNote — " +
                "توقف الرسم على الكانفس؛ التحويل مرة واحدة إلى draw_ink (صفحة LocalSkydive العائمة)"
        )
        return true
    }

    /**
     * 🖌️ v2.1.2 — تنفيذ إيماءة/إيماءات رسم (draw_path / draw_paths / draw_shape):
     * - v2.1.3: أمر رسم افتراضي (بلا ذكر Notes/PENUP صراحةً) ⇒ رفض draw_path/draw_paths/draw_shape نهائيًا
     *   هنا (المسار الافتراضي draw_ink على صفحة LocalSkydive). أمر كانفس صريح: بعد أول «رسم بلا أثر/بلا فائدة»
     *   تُطبع الرسالة الواضحة ويُحوَّل مرة واحدة لـdraw_ink بلا تكرار محاولات.
     * - فحص ما قبل الرسم: لوحة أدوات/ألوان تغطي bbox الإيماءة أو أداة غير القلم محدَّدة → لا نرسم أعمى.
     * - يلتقط لقطة بكسل «قبل» (128×128) + إطار تشخيص محفوظ (360px).
     * - المحاولة الأساسية: نقاط مكثّفة كل ~10px + مدة ≥1200ms؛ إن لم يظهر أثر **داخل bbox** → محاولة بديلة
     *   واحدة فقط: بسط حركة (Chaikin) + تكثيف ~8px + مدة ≥2200ms + startTime=120ms (لا تكرار إن نجحت الأولى).
     * - يحفظ before/after JPEG (360px) + إحصاء bbox لآخر 3 إيماءات في filesDir/run_debug ويطبع مسارها باللوج.
     */
    internal suspend fun handleDrawStrokesAction(
        state: AgentOrchestrator.GuiLoopState,
        actionKind: String,
        paths: List<List<Pair<Float, Float>>>,
        durationMs: Long,
        note: String,
        screenFp: String,
        targetKey: String,
        snapshot: ScreenSnapshot,
        snapView: ScreenVerifier.SnapshotView,
        timingStr: String
    ): Boolean {
        if (state.vdActive) {
            val msg = "⚠️ $actionKind: الرسم غير مدعوم على الشاشة الافتراضية — استخدم الشاشة الرئيسية."
            state.lastActionFeedback = msg
            state.history.add(msg)
            AgentOrchestrator.pushState(logEntry = "⚠️ [$timingStr] $note — VirtualDisplay")
            return false
        }
        // v2.1.3 — مسار الرسم الافتراضي = draw_ink (صفحة LocalSkydive العائمة): لا draw_path/draw_paths/draw_shape
        // على كانفس أي تطبيق لمجرد «ارسم …» (بلا ذكر Notes/PENUP صراحةً) — تحويل إجباري للنموذج بلا تنفيذ.
        if (state.drawingInkDefault) {
            // v2.1.6 — إن كان السبب غياب Shizuku لطلب كانفس صريح، الرسالة الواضحة الخاصة بالقلم؛ وإلا رسالة المسار الافتراضي.
            val msg = if (state.canvasStylusUnavailable) {
                DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE +
                    " ارسم الآن بـdraw_ink (بدون target=\"canvas\") على صفحة LocalSkydive بدل $actionKind."
            } else DrawingMacro.INK_DEFAULT_REJECT_MESSAGE
            state.lastActionFeedback = msg
            state.inkDefaultRejects++
            if (state.inkDefaultRejects <= INK_DEFAULT_MAX_REDIRECTS) state.skipStagnationOnce = true
            state.history.add("⛔ $actionKind مرفوض: $msg")
            AgentOrchestrator.pushState(logEntry = "⛔ [$timingStr] $actionKind — مسار الرسم الافتراضي draw_ink (بلا كانفس/بلا draw_shape تلقائي)")
            return false
        }
        val w = snapshot.screenWidth
        val h = snapshot.screenHeight
        // v2.1.6 — إيماءات stylus عبر Shizuku: تُستخدم فقط داخل تطبيق رسم (Notes/PENUP) مع Shizuku جاهز وصلاحية Shell.
        val stylusEligible = CanvasStylusInjector.isEligible(
            snapshot.packageName, state.prefs.shizukuToolsEnabled, ShizukuBridge.isStylusShellReady()
        )
        // طلب كانفس صريح (أو الإعداد مفعّل) بينما Shizuku فقد جاهزيته قبل التنفيذ: لا لمس آلي أعمى —
        // رسالة واضحة + تحويل لـdraw_ink (نفس مسار switchToInkPending).
        if (state.canvasRouteRequested && DrawingMacro.isDrawingAppPackage(snapshot.packageName) && !stylusEligible) {
            state.canvasAutoDrawBlocked = true
            state.switchToInkPending = true
            state.inkSwitchRejects = 0
            state.skipStagnationOnce = true
            val msg = DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE
            state.lastActionFeedback = "$msg — استخدم draw_ink (بدون target=\"canvas\") على صفحة LocalSkydive لرسم نفس الطلب الآن."
            state.history.add("⚠️ $actionKind → $msg")
            AgentOrchestrator.pushState(logEntry = "⚠️ [$timingStr] $actionKind: $msg — تحويل لـdraw_ink")
            return false
        }
        val safePaths = paths.mapNotNull { path ->
            if (path.size < DrawingPresets.MIN_PATH_POINTS) null
            else path.take(DrawingPresets.MAX_PATH_POINTS).map { (x, y) ->
                val c = ScreenVerifier.sanitizeCoordinates(x, y, w, h)
                c.clampedX to c.clampedY
            }
        }.take(DrawingPresets.MAX_PATHS)
        if (safePaths.isEmpty()) {
            val msg = "⚠️ $actionKind: لا مسارات صالحة (كل مسار يحتاج ≥${DrawingPresets.MIN_PATH_POINTS} نقطة)."
            state.lastActionFeedback = msg
            state.history.add(msg)
            AgentOrchestrator.pushState(logEntry = "⚠️ [$timingStr] $note — لا مسارات صالحة")
            return false
        }
        // v2.1.3 — بعد أول «رسم بلا أثر/بلا فائدة» داخل Notes/PENUP (طلب كانفس صريح): لا مزيد من الضربات هناك؛
        // الجولة التالية تُلزم النموذج بـdraw_ink (صفحة LocalSkydive العائمة) مرة واحدة بلا تكرار محاولات.
        if (state.canvasAutoDrawBlocked && DrawingMacro.isDrawingAppPackage(snapshot.packageName)) {
            val msg = DrawingMacro.CANVAS_AUTO_DRAW_BLOCKED_MESSAGE
            state.lastActionFeedback = msg
            state.switchToInkPending = true
            state.skipStagnationOnce = true
            state.history.add("⛔ $actionKind في Notes/PENUP مرفوض: $msg")
            AgentOrchestrator.pushState(logEntry = "⛔ [$timingStr] ${DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE} — لا تكرار draw_path/draw_shape؛ التحويل مرة واحدة لـdraw_ink")
            return false
        }
        // 🖌️ v2.1.2 — فحص ما قبل الرسم: لوحة أدوات/ألوان مفتوحة تغطي منطقة الإيماءة أو أداة ليست القلم.
        // (لوق PENUP كان يعبث بـ Hide tools / Show colour sets / Hide brush options حول نفس الخطوات.)
        val drawBox = DrawingMacro.bboxOfPaths(safePaths)
        if (drawBox != null) {
            val preflight = DrawingMacro.preDrawIssue(
                packageName = snapshot.packageName,
                elements = snapshot.elements.map { el ->
                    val b = el.effectiveBounds
                    DrawingMacro.PreDrawElement(
                        label = el.displayLabel,
                        viewId = el.viewId,
                        box = DrawingMacro.Box(b.left, b.top, b.right, b.bottom),
                        selected = el.isSelected || el.isChecked,
                        clickable = el.clickable
                    )
                },
                bbox = drawBox,
                screenWidth = w,
                screenHeight = h
            )
            if (preflight != null) {
                state.skipStagnationOnce = true
                state.lastActionFeedback = preflight.message
                state.history.add(preflight.message)
                AgentOrchestrator.pushState(logEntry = "🛡️ [$timingStr] $note — ${preflight.message}")
                return false
            }
        }
        val beforeThumb = if (state.prefs.actionVerificationEnabled) {
            state.service.captureVerificationThumb(
                sampleWidth = PixelVerifier.DRAWING_THUMB_SAMPLE_SIZE,
                sampleHeight = PixelVerifier.DRAWING_THUMB_SAMPLE_SIZE
            )
        } else null
        // 🖌️ v2.1.1 — منطقة الرسم: bbox نقاط الإيماءة (بكسل الشاشة) → أعمدة/صفوف الـthumbnail (+هامش)
        // فتُحسب نسبة التغيّر داخل منطقة الرسم فقط (نجمة 0.16 كانت تذوب < 2% في مقارنة الشاشة كاملةً).
        val drawRegion = beforeThumb?.let { thumb ->
            PixelVerifier.drawRegionForPaths(safePaths, w, h, thumb.width, thumb.height)
        }
        // 🖌️ v2.1.2 — إطار تشخيص «قبل» (360px) يُحفظ مع «بعد» لآخر 3 إيماءات في filesDir/run_debug.
        val debugStampMs = System.currentTimeMillis()
        val debugBefore = state.service.captureDrawDebugFrame()
        // إيماءة رسم فعلية → صفّر عدّاد فتح/إغلاق إعدادات القلم
        DrawingMacro.clearPenSettingsToggles(state.penSettingsToggleCounts)
        if (state.prefs.liveAnnotationsEnabled) {
            for (path in safePaths.take(4)) {
                SkydiveOverlays.drawStroke(
                    path.map { PointF(it.first, it.second) },
                    color = SkydiveOverlays.COLOR_PRIMARY, widthPx = 8f, durationMs = 800L
                )
            }
            SkydiveOverlays.announce("🖌️ رسم...", 1200L)
        }
        // المحاولة 1: نقاط مكثّفة كل ~10px + مدة محسوبة (≥1200ms) — أو إيماءات stylus عبر Shizuku عند توفره.
        var attempts = 1
        var executed = dispatchDrawPass(
            state, safePaths, durationMs, fallback = false,
            stylusEligible = stylusEligible, screenW = w, screenH = h
        )
        // t_c367c780: تسجيل إيماءة الرسم الفعلية في timeline.jsonl (النمط/عدد النقاط/الوصف/المنفّذ)
        RunTrace.noteAction(
            kind = actionKind,
            text = "${paths.size} path(s) / ${paths.sumOf { it.size }} pts",
            ok = executed > 0,
            note = "executed=$executed · ${note.take(160)}"
        )
        if (SafetyGuard.isCancelled()) return true
        if (stylusEligible && executed == 0) {
            // v2.1.6 — فشل تنفيذ أوامر الشل (Shizuku/الصلاحية) قبل أي ضربة: رسالة واضحة + تحويل لـdraw_ink بلا تكرار.
            state.canvasAutoDrawBlocked = true
            state.switchToInkPending = true
            state.inkSwitchRejects = 0
            state.skipStagnationOnce = true
            val msg = "⚠️ [Stylus] تعذّر تنفيذ ضربات القلم عبر Shizuku (0/${safePaths.size} ضربة) — راجع أسطر 🖊️ [Stylus] باللوج؛ سيُستخدم draw_ink."
            state.lastActionFeedback = msg
            state.history.add(msg)
            AgentOrchestrator.pushState(logEntry = "⚠️ [$timingStr] $msg")
            return false
        }
        // فحص داخلي سريع: هل ظهر أثر **داخل bbox** الإيماءة؟ إن نعم لا نُعيد الخطوط أبدًا (منع تكرار الأشكال).
        if (state.prefs.actionVerificationEnabled && beforeThumb != null && drawRegion != null && executed > 0) {
            delay(420L)
            val midThumb = state.service.captureVerificationThumb(beforeThumb.width, beforeThumb.height)
            val midResult = if (midThumb != null) {
                PixelVerifier.compare(beforeThumb, midThumb, region = drawRegion.thumb)
            } else null
            // لا نُعيد الخطوط إلا عند قياس فعلي بأن داخل bbox شبه صفر أثر (< 2px متغيّر) —
            // أي أثر ملموس (≥2px) يعني أن الحبر وصل الكانفس (وإن كان تحت العتبة) فلا نكرر (منع تكرار الأشكال)،
            // وإن تعذّر القياس (midResult == null) لا نكرر أعمى.
            val midNoInk = midResult != null && midResult.changedPixels < PixelVerifier.REGION_MIN_CHANGED_PIXELS
            if (midNoInk) {
                val m = midResult!!
                val midNote = "داخل ${m.changedPixels}/${m.comparedPixels}px (${m.percentText()}%) · خارج ${m.outsideChangedPixels}/${m.outsideComparedPixels}px (${m.outsidePercentText()}%)"
                val retryNote = if (stylusEligible) {
                    "إعادة الإرسال بالقلم (stylus عبر Shizuku) بنمط بديل: بسط الحركة (Chaikin) + نقاط كل ~8px"
                } else {
                    "نمط بديل: بسط الحركة + نقاط كل ~8px + مدة ≥${DrawingPresets.DRAWING_FALLBACK_MIN_DURATION_MS}ms + startTime=${DrawingPresets.DRAWING_FALLBACK_START_MS}ms"
                }
                AgentOrchestrator.pushState(
                    logEntry = "🖌️ [إعادة محاولة رسم] لم يظهر أثر داخل bbox بعد المحاولة 1 ($midNote) — $retryNote"
                )
                attempts = 2
                executed += dispatchDrawPass(
                    state, safePaths, durationMs, fallback = true,
                    stylusEligible = stylusEligible, screenW = w, screenH = h
                )
                if (SafetyGuard.isCancelled()) return true
            }
        }
        val noteFull = "$note → نفّذ $executed/${safePaths.size} خط" +
            if (attempts > 1) " · محاولتان (أساسية + بديلة)" else ""
        state.history.add(noteFull)
        AgentOrchestrator.pushState(logEntry = "🖌️ [$timingStr] $noteFull")
        AgentOrchestrator.verifyScreenChangeImpl(
            state, snapshot, snapView, screenFp, actionKind, noteFull, targetKey,
            settleMs = 460L, beforePixelThumb = beforeThumb,
            pixelRegion = drawRegion, executedDrawStrokes = executed, drawAttempts = attempts
        )
        // 🖌️ v2.1.2 — تشخيص محفوظ: لقطة «بعد» (360px) + إحصاء bbox → filesDir/run_debug/draw_<ts>_before|after.jpg
        val debugAfter = state.service.captureDrawDebugFrame()
        saveDrawDebugDiagnostic(
            state, snapshot.packageName, actionKind, debugStampMs, executed, attempts,
            safePaths, w, h, debugBefore, debugAfter
        )
        return false
    }

    /**
     * يرسل سلسلة مسارات الرسم: نقاط مكثّفة + مدة محسوبة (المحاولة الأساسية أو البديلة). يُرجع عدد الخطوط المنفَّذة.
     * v2.1.6 — عند [stylusEligible] (تطبيق رسم + Shizuku جاهز) تُنفَّذ كل ضربة عبر [CanvasStylusRunner]
     * (`input stylus motionevent …` / `input stylus swipe` للخط المستقيم القصير) بدل dispatchGesture؛
     * يُطبع زمن كل ضربة وعدد move + ملخص إجمالي بالسجل. أي خروج عن 0 يُعتبر فشلاً لتلك الضربة.
     */
    internal suspend fun dispatchDrawPass(
        state: AgentOrchestrator.GuiLoopState,
        safePaths: List<List<Pair<Float, Float>>>,
        requestedDurationMs: Long,
        fallback: Boolean,
        stylusEligible: Boolean = false,
        screenW: Int = 0,
        screenH: Int = 0
    ): Int {
        var executed = 0
        var totalMoves = 0
        var totalMs = 0L
        val passLabel = if (fallback) "بديلة" else "أساسية"
        for ((idx, path) in safePaths.withIndex()) {
            if (SafetyGuard.isCancelled()) break
            val prepared = if (fallback) {
                DrawingPresets.prepareFallbackStroke(path)
            } else {
                DrawingPresets.preparePrimaryStroke(path)
            }
            if (stylusEligible) {
                val res = CanvasStylusRunner.injectPath(
                    points = prepared,
                    screenW = screenW,
                    screenH = screenH,
                    label = "الرسم ($passLabel) ${idx + 1}/${safePaths.size}",
                    log = { line -> AgentOrchestrator.pushState(logEntry = line) }
                )
                totalMoves += res.moves
                totalMs += res.elapsedMs
                if (res.ok) executed++
            } else {
                val strokeMs = DrawingPresets.strokeDurationMs(requestedDurationMs, prepared, fallback)
                val startMs = if (fallback) DrawingPresets.DRAWING_FALLBACK_START_MS else 0L
                if (state.service.swipePath(prepared, strokeMs, addAntiFlingSettle = false, startTimeMs = startMs)) {
                    executed++
                }
            }
            delay(60L)
        }
        if (stylusEligible && (totalMoves > 0 || totalMs > 0L)) {
            val perMove = if (totalMoves > 0) totalMs / totalMoves else 0L
            AgentOrchestrator.pushState(
                logEntry = "🖊️ [Stylus] إجمالي الدفعة ($passLabel): $executed/${safePaths.size} ضربة · $totalMoves move · ${totalMs}ms (${perMove}ms/move)"
            )
        }
        return executed
    }

    /**
     * 🖌️ v2.1.2 — يحفظ تشخيص آخر إيماءة رسم: before/after JPEG (360px) + إحصاء bbox (داخل/خارج) في
     * `filesDir/run_debug/` ويُبقي آخر 3 إيماءات فقط، ثم يطبع المسارات باللوج. فشل الحفظ لا يُفشل الرسم.
     */
    internal fun saveDrawDebugDiagnostic(
        state: AgentOrchestrator.GuiLoopState,
        packageName: String,
        actionKind: String,
        stampMs: Long,
        executedStrokes: Int,
        attempts: Int,
        safePaths: List<List<Pair<Float, Float>>>,
        screenWidth: Int,
        screenHeight: Int,
        before: DrawDebugRecorder.Frame?,
        after: DrawDebugRecorder.Frame?
    ) {
        if (before == null && after == null) return
        try {
            val frame = before ?: after!!
            val debugRegion = PixelVerifier.drawRegionForPaths(safePaths, screenWidth, screenHeight, frame.width, frame.height)
            val comparison = if (before != null && after != null) {
                PixelVerifier.compare(before.thumb(), after.thumb(), region = debugRegion?.thumb)
            } else null
            val stats = DrawDebugRecorder.GestureStats(
                stampMs = stampMs,
                packageName = packageName,
                actionKind = actionKind,
                strokesExecuted = executedStrokes,
                attempts = attempts,
                region = debugRegion,
                comparison = comparison,
                frameWidth = frame.width,
                frameHeight = frame.height
            )
            val dir = DrawDebugRecorder.dirFor(state.appCtx.filesDir)
            val saved = DrawDebugRecorder.save(dir, stats, before, after) ?: return
            val prunedNote = if (saved.pruned.isNotEmpty()) " · حُذفت ${saved.pruned.size} ملف أقدم" else ""
            AgentOrchestrator.pushState(
                logEntry = "🗂️ [تشخيص رسم محفوظ] ${stats.bboxText()} · $executedStrokes خط/$attempts محاولة · " +
                    (if (stats.confirmed) "أثر مؤكَّد داخل bbox" else "لا أثر مؤكَّد داخل bbox") +
                    " · before=${saved.beforeFile} · after=${saved.afterFile} · stats=${saved.statsFile}$prunedNote"
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * Freedive Phase 5 — تنفيذ `draw_ink` (رسم حبر أصلي بضربات):
     *  - الوضع الافتراضي (بلا target): صفحة رسم عائمة (Pip Ink) فوق التطبيق الحالي مع حركة قلم سلسة
     *    + «💾 حفظ» PNG إلى `Pictures/LocalSkydive/` عبر MediaStore + «✕ إغلاق». إن كانت ضربات SSE قد
     *    عُرضت مسبقاً يُكمَل عليها بعد التحقق من مطابقتها للرسم النهائي وإلا تُمسح وتُعرض من جديد.
     *  - v2.1.3: أي `draw_ink` بـ`target=canvas` في مسار الرسم الافتراضي (أو بعد فشل الكانفس/التحويل)
     *    يُنفَّذ على صفحة LocalSkydive العائمة — لا كانفس تلقائيًا لمجرد «ارسم …».
     *  - `target=canvas`: الرسم داخل كانفس تطبيق رسم مفتوح (Samsung Notes/PENUP) عبر إيماءات القلم مع
     *    تحقق من منطقة مرئية غير محجوبة + موافقة المستخدم على عدد الضربات + إعادة فحص النافذة قبل كل
     *    ضربة (توقف فوري عند الكيبورد/تغيّر التطبيق أو النافذة/قفل الشاشة).
     */
    internal suspend fun handleDrawInkAction(
        appCtx: Context,
        state: AgentOrchestrator.GuiLoopState,
        action: VlmAction.DrawInk,
        snapshot: ScreenSnapshot,
        timingStr: String,
        onLogRunTotals: () -> Unit
    ) {
        // v2.1.3 — لا كانفس تلقائي في مسار draw_ink الافتراضي: target="canvas" يُحوَّل لصفحة LocalSkydive
        // العائمة (وكذلك بعد فشل الكانفس/التحويل القسري) — حتى لا يُفتح/يُرسم في Notes/PENUP بلا طلب صريح.
        val effective = if (action.canvas && (state.drawingInkDefault || state.switchToInkPending || state.canvasAutoDrawBlocked || state.canvasStylusUnavailable)) {
            AgentOrchestrator.pushState(logEntry = "🎨 [$timingStr] draw_ink(canvas) في مسار الصفحة العائمة — يُنفَّذ على صفحة LocalSkydive بلا كانفس")
            action.copy(canvas = false, canvasRect = emptyList())
        } else {
            action
        }
        if (effective.canvas) {
            // إزالة أي معاينة بث عائمة قبل الرسم داخل الكانفس (حتى لا تبقى الصفحة فوق التطبيق عند الإلغاء).
            InkOverlayController.clear()
            drawInkOnCanvas(appCtx, state, effective, snapshot, timingStr, onLogRunTotals)
            return
        }
        // أي تنفيذ على الصفحة العائمة يُنهي حالة التحويل القسري (switchToInkPending) — الثقيل أدناه إن فشل العرض يُنهي التشغيل.
        if (state.switchToInkPending) {
            state.switchToInkPending = false
            state.inkSwitchRejects = 0
        }
        val drawing = effective.drawing
        val strokeCount = drawing.strokeCount
        val pointCount = drawing.pointCount
        // v2.1.5 — سطر اللوج يحمل النمط عند اختياره («🎨 draw_ink [fine]: …»)؛ النمط الافتراضي يبقى بنفس السطر القديم حرفياً.
        val style = state.inkStyle
        val styleTag = if (style == InkStyle.DEFAULT) "" else " [${style.id}]"
        val styleAnswer = if (style == InkStyle.DEFAULT) "" else " بأسلوب ${style.labelAr}"
        if (state.vdActive) {
            onLogRunTotals()
            AgentOrchestrator.finishWithAnswer(
                appCtx, state.prefs,
                badge = "⚠️ رسم الحبر غير مدعوم",
                answer = "صفحة رسم الحبر العائمة غير مدعومة على الشاشة الافتراضية — استخدم الشاشة الرئيسية.",
                logEntry = "⚠️ [$timingStr] draw_ink على VirtualDisplay — مرفوض"
            )
            return
        }
        val shown = InkOverlayController.show(appCtx, drawing, onLog = { entry -> AgentOrchestrator.pushState(logEntry = entry) })
        onLogRunTotals()
        if (shown) {
            AgentOrchestrator.finishWithAnswer(
                appCtx, state.prefs,
                badge = "🎨 رسم الحبر · $strokeCount ضربة",
                answer = "تم رسم $strokeCount ضربة ($pointCount نقطة)$styleAnswer على صفحة الرسم العائمة فوق الشاشة. اضغط «💾 حفظ» لحفظ PNG في Pictures/LocalSkydive أو «✕ إغلاق» للإغلاق.",
                logEntry = "🎨 [$timingStr] draw_ink$styleTag: $strokeCount ضربة · $pointCount نقطة (صفحة رسم عائمة Pip Ink)",
                allowFloatingCard = false
            )
        } else {
            val reason = InkOverlayController.lastShowError.ifBlank { "صلاحية Overlay أو خدمة إمكانية الوصول غير متاحة" }
            AgentOrchestrator.finishWithAnswer(
                appCtx, state.prefs,
                badge = "❌ تعذّر عرض صفحة الرسم",
                answer = "تعذّر عرض صفحة الرسم العائمة: $reason",
                logEntry = "❌ [$timingStr] draw_ink: تعذّر عرض صفحة الرسم العائمة — $reason",
                allowFloatingCard = false
            )
        }
    }

    /** Freedive Phase 5 — الرسم داخل كانفس تطبيق رسم خارجي (Canvas) عبر إيماءات القلم. */
    internal suspend fun drawInkOnCanvas(
        appCtx: Context,
        state: AgentOrchestrator.GuiLoopState,
        action: VlmAction.DrawInk,
        snapshot: ScreenSnapshot,
        timingStr: String,
        onLogRunTotals: () -> Unit
    ) {
        val service = state.service
        val drawing = action.drawing
        val strokeCount = drawing.strokeCount
        val appLabel = inkAppLabel(snapshot.packageName)
        fun abort(badge: String, answer: String, log: String) {
            onLogRunTotals()
            AgentOrchestrator.finishWithAnswer(appCtx, state.prefs, badge = badge, answer = answer, logEntry = "[$timingStr] $log")
        }
        if (state.vdActive) {
            abort(
                "⚠️ رسم الكانفس غير مدعوم",
                "الرسم داخل تطبيق عبر إيماءات القلم غير مدعوم على الشاشة الافتراضية — استخدم الشاشة الرئيسية.",
                "⚠️ draw_ink(canvas) على VirtualDisplay — مرفوض"
            )
            return
        }
        if (!DrawingMacro.isDrawingAppPackage(snapshot.packageName)) {
            abort(
                "⚠️ افتح تطبيق رسم أولاً",
                "الرسم داخل تطبيق (target=canvas) يتطلب كانفس تطبيق رسم مفتوحاً (Samsung Notes / PENUP). استخدم draw_ink بدون target للرسم على صفحة LocalSkydive العائمة، أو draw_path/draw_shape للرسم على كانفس.",
                "⚠️ draw_ink(canvas): التطبيق الحالي «${snapshot.packageName}» ليس تطبيق رسم"
            )
            return
        }
        // v2.1.6 — إيماءات stylus عبر Shizuku لهذه الضربات (تطبيق رسم + Shizuku حيّ وصلاحية Shell ممنوحة).
        val stylusEligible = CanvasStylusInjector.isEligible(
            snapshot.packageName, state.prefs.shizukuToolsEnabled, ShizukuBridge.isStylusShellReady()
        )
        // طلب كانفس صريح (أو الإعداد مفعّل) بينما Shizuku فقد جاهزيته بعد قرار المسار: لا dispatchGesture
        // أعمى على الكانفس — رسالة واضحة + تحويل لـdraw_ink (يبقى switchToInkPending=true فيُكمل الوكيل بـdraw_ink).
        if (state.canvasRouteRequested && !stylusEligible) {
            state.canvasAutoDrawBlocked = true
            state.switchToInkPending = true
            state.inkSwitchRejects = 0
            state.skipStagnationOnce = true
            val msg = DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE
            state.lastActionFeedback = "$msg — استخدم draw_ink (بدون target=\"canvas\") على صفحة LocalSkydive لرسم نفس الطلب الآن."
            state.history.add("⚠️ draw_ink(canvas) → $msg")
            if (state.prefs.liveAnnotationsEnabled) {
                SkydiveOverlays.announce("⚠️ $msg", 3200L)
            }
            AgentOrchestrator.pushState(logEntry = "⚠️ [$timingStr] draw_ink(canvas): $msg — تحويل لـdraw_ink")
            return
        }
        if (snapshot.imeVisible) {
            abort(
                "⏹️ لوحة المفاتيح مفتوحة",
                "توقف الرسم قبل البدء: لوحة المفاتيح مفتوحة وتغطي منطقة الرسم — أغلقها ثم أعد المحاولة.",
                "⏹️ draw_ink(canvas): لوحة المفاتيح ظاهرة قبل البدء — توقف"
            )
            return
        }
        val area = InkOverlayController.resolveCanvasArea(service, snapshot, action.canvasRect)
        if (area == null) {
            abort(
                "⚠️ لا توجد منطقة رسم مرئية",
                "لم تُعثر على منطقة رسم مرئية غير محجوبة بحجم كافٍ داخل التطبيق — افتح كانفس الرسم وتأكد أن مساحة كافية ظاهرة.",
                "⚠️ draw_ink(canvas): لا منطقة رسم صالحة (طلب=${action.canvasRect})"
            )
            return
        }
        val initialProbe = InkOverlayController.probeCanvasWindow(service, area)
        val baseline = InkCanvasBaseline(snapshot.packageName, initialProbe.windowId)
        val initialStop = inkCanvasStop(baseline, initialProbe, area)
        if (initialStop != InkCanvasStop.NONE) {
            abort(
                "⏹️ منطقة الرسم غير جاهزة",
                "توقف الرسم قبل البدء: ${inkCanvasStopMessage(initialStop)} — أعد فتح كانفس الرسم وحاول مرة أخرى.",
                "⏹️ draw_ink(canvas): فحص أولي فشل (${initialStop.name}) — ${inkCanvasStopMessage(initialStop)}"
            )
            return
        }
        // مسح أي معاينة بث سابقة قبل الرسم الحقيقي على الكانفس + بناء الخطوط والتأكد أنها ليست نقاطاً/نقرات.
        InkOverlayController.clear()
        val page = RectF(area.left.toFloat(), area.top.toFloat(), area.right.toFloat(), area.bottom.toFloat())
        val lines = drawing.strokes.map { InkLine(it, page) }
        val slop = ViewConfiguration.get(appCtx).scaledTouchSlop * 1.5f
        if (lines.any { !it.movesPast(slop) }) {
            abort(
                "⚠️ ضربات قصيرة جداً",
                "تعذّر الرسم: إحدى الضربات قصيرة جداً (تلامس/نقطة) وقد تُفسَّر كنقرة — ولّد ضربات أطول (≥ 8 وحدات) بنقاط متباعدة.",
                "⚠️ draw_ink(canvas): ضربة قصيرة (أقل من حدود اللمس) — مرفوض قبل التنفيذ"
            )
            return
        }
        // موافقة المستخدم على عدد الضربات (تُلغى تلقائياً عند تغيّر النافذة/الكيبورد أو 25 ثانية).
        AgentOrchestrator.pushState(
            runState = AgentRunState.WAITING_APPROVAL,
            badge = "🖌️ موافقة الرسم ($strokeCount ضربة)",
            logEntry = "🖌️ [$timingStr] draw_ink(canvas): بانتظار الموافقة على $strokeCount ضربة داخل $appLabel (منطقة ${area.left},${area.top}-${area.right},${area.bottom})"
        )
        val decision = InkOverlayController.awaitCanvasApproval(appCtx, strokeCount, appLabel) {
            inkCanvasStop(baseline, InkOverlayController.probeCanvasWindow(service, area), area)
        }
        if (decision != InkOverlayController.InkApprovalDecision.APPROVED) {
            when (decision) {
                InkOverlayController.InkApprovalDecision.REJECTED ->
                    abort(
                        "⛔ أُلغي الرسم",
                        "تم إلغاء الرسم بناءً على رفضك — لم تُنفَّذ أي ضربة.",
                        "⛔ رفض المستخدم رسم $strokeCount ضربة على $appLabel"
                    )
                InkOverlayController.InkApprovalDecision.INVALIDATED ->
                    abort(
                        "⏹️ أُلغيت الموافقة",
                        "أُلغيت موافقة الرسم تلقائياً (تغيّر التطبيق/النافذة أو ظهرت لوحة المفاتيح أو انتهت 25 ثانية) — لم تُنفَّذ أي ضربة.",
                        "⏹️ إبطال تلقائي لموافقة الرسم (${decision.name})"
                    )
                else ->
                    abort(
                        "⚠️ تعذّر عرض الموافقة",
                        "تعذّر عرض شريط موافقة الرسم فوق الشاشة (صلاحية Overlay/إمكانية الوصول) — لم تُنفَّذ أي ضربة.",
                        "⚠️ تعذّر عرض شريط موافقة الرسم"
                    )
            }
            return
        }
        // تحقق أخير على نافذة حيّة بعد الموافقة وقبل أول ضربة.
        val approvedStop = inkCanvasStop(baseline, InkOverlayController.probeCanvasWindow(service, area), area)
        if (approvedStop != InkCanvasStop.NONE) {
            abort(
                "⏹️ توقف الرسم قبل البدء",
                "توقف الرسم قبل أول ضربة: ${inkCanvasStopMessage(approvedStop)}.",
                "⏹️ draw_ink(canvas): فحص بعد الموافقة فشل (${approvedStop.name})"
            )
            return
        }
        AgentOrchestrator.pushState(
            runState = AgentRunState.RUNNING,
            badge = "🖌️ جاري الرسم… (0/$strokeCount)",
            logEntry = "🖌️ [$timingStr] draw_ink(canvas): بدء رسم $strokeCount ضربة داخل $appLabel"
        )
        state.userTouchedDuringRun.set(false)
        state.reviewInteractionBaseline = service.interactionGeneration
        val beforeThumb = if (state.prefs.actionVerificationEnabled) service.captureVerificationThumb() else null
        var drawn = 0
        var stop = InkCanvasStop.NONE
        var dispatchFailed = false
        var stylusMoves = 0
        var stylusMs = 0L
        for ((lineIdx, line) in lines.withIndex()) {
            if (SafetyGuard.isCancelled()) break
            // إعادة فحص النافذة قبل كل ضربة: كيبورد ظهر / تغيّر التطبيق أو النافذة / الشاشة قفلت / حُجبت المنطقة → توقف فوراً.
            val probe = InkOverlayController.probeCanvasWindow(service, area)
            stop = inkCanvasStop(baseline, probe, area)
            if (stop != InkCanvasStop.NONE) break
            val ok = if (stylusEligible) {
                // v2.1.6 — الضربة بالقلم (stylus) عبر شل Shizuku: `input stylus motionevent DOWN …; MOVE …; UP …`.
                val res = CanvasStylusRunner.injectPath(
                    points = stylusPointsForInkLine(line),
                    screenW = snapshot.screenWidth,
                    screenH = snapshot.screenHeight,
                    label = "draw_ink(canvas) ${lineIdx + 1}/$strokeCount",
                    log = { entry -> AgentOrchestrator.pushState(logEntry = entry) }
                )
                stylusMoves += res.moves
                stylusMs += res.elapsedMs
                res.ok
            } else {
                service.inkStrokePath(line.path, line.gestureDuration)
            }
            if (!ok) {
                dispatchFailed = true
                break
            }
            drawn++
            AgentOrchestrator.pushState(badge = "🖌️ جاري الرسم… ($drawn/$strokeCount)")
            delay(90L)
        }
        if (stylusEligible && (stylusMoves > 0 || stylusMs > 0L)) {
            val perMove = if (stylusMoves > 0) stylusMs / stylusMoves else 0L
            AgentOrchestrator.pushState(
                logEntry = "🖊️ [Stylus] إجمالي draw_ink(canvas): $drawn/$strokeCount ضربة · $stylusMoves move · ${stylusMs}ms (${perMove}ms/move)"
            )
        }
        val afterThumb = if (state.prefs.actionVerificationEnabled && drawn > 0) service.captureVerificationThumb() else null
        // v2.1.3 — دليل البكسل داخل منطقة الكانفس (bbox) فقط: تغيّر لوحة/شريط خارجها لا يُحتسب رسمًا.
        val canvasRegion = beforeThumb?.let { thumb ->
            val sw = snapshot.screenWidth.coerceAtLeast(1)
            val sh = snapshot.screenHeight.coerceAtLeast(1)
            val l = (area.left.toFloat() / sw * thumb.width).toInt().coerceIn(0, thumb.width - 1)
            val r = (area.right.toFloat() / sw * thumb.width).toInt().coerceIn(0, thumb.width - 1)
            val t = (area.top.toFloat() / sh * thumb.height).toInt().coerceIn(0, thumb.height - 1)
            val b = (area.bottom.toFloat() / sh * thumb.height).toInt().coerceIn(0, thumb.height - 1)
            PixelVerifier.ThumbRegion(minOf(l, r), minOf(t, b), maxOf(l, r), maxOf(t, b))
        }
        val pixelCmp = if (beforeThumb != null && afterThumb != null) {
            PixelVerifier.compare(beforeThumb, afterThumb, skipTopFraction = 0f, region = canvasRegion)
        } else null
        val pixelNote = pixelCmp?.let { " 🖌️ تغيّر بكسل ${it.percentText()}%" }.orEmpty()
        val areaNote = "منطقة ${area.left},${area.top}-${area.right},${area.bottom} · $drawn/$strokeCount ضربة$pixelNote"
        onLogRunTotals()
        // v2.1.3 — رسم داخل الكانفس ضمن طلب كانفس صريح لكن بلا أثر مؤكَّد على الشاشة (تحت العتبة/صفر):
        // لا نوهم النجاح — رسالة واضحة + تحويل مرة واحدة لـdraw_ink على صفحة LocalSkydive (بلا تكرار محاولات على الكانفس).
        if (dispatchFailed.not() && stop == InkCanvasStop.NONE && drawn == strokeCount &&
            state.canvasRouteRequested && pixelCmp != null && !pixelCmp.changed
        ) {
            state.canvasAutoDrawBlocked = true
            state.switchToInkPending = true
            state.inkSwitchRejects = 0
            state.skipStagnationOnce = true
            val bboxNote = "تغيّر بكسل ${pixelCmp.percentText()}% (${pixelCmp.changedPixels}/${pixelCmp.comparedPixels}px)"
            val msg = DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE
            state.lastActionFeedback = "$msg — رسم داخل الكانفس بلا أثر مؤكَّد ($bboxNote) في $appLabel بعد $drawn/$strokeCount ضربة. " +
                "لا تُوهم النجاح ولا تكرر draw_path/draw_paths/draw_shape/draw_ink(canvas) داخل Notes/PENUP: " +
                "استخدم draw_ink (صفحة LocalSkydive العائمة) بدون target=\"canvas\" لرسم نفس الطلب الآن."
            state.history.add("⛔ draw_ink(canvas) → $msg ($bboxNote) — تحويل مرة واحدة إلى draw_ink بلا تكرار محاولات على الكانفس")
            if (state.prefs.liveAnnotationsEnabled) {
                SkydiveOverlays.announce("⚠️ $msg", 3200L)
            }
            AgentOrchestrator.pushState(
                logEntry = "⛔ [الرسم على $appLabel] $msg — $bboxNote · $drawn/$strokeCount ضربة — " +
                    "توقف الرسم على الكانفس؛ التحويل مرة واحدة إلى draw_ink (صفحة LocalSkydive العائمة)"
            )
            return
        }
        when {
            dispatchFailed -> AgentOrchestrator.finishWithAnswer(
                appCtx, state.prefs,
                badge = "⚠️ فشل تنفيذ ضربة",
                answer = "تعذّر تنفيذ إحدى ضربات القلم (${if (stylusEligible) "stylus عبر Shizuku" else "إمكانية الوصول"}) بعد $drawn من $strokeCount ضربة — لم يكتمل الرسم. ($areaNote)",
                logEntry = "⚠️ [$timingStr] draw_ink(canvas): فشل تنفيذ الضربة (${if (stylusEligible) "stylus" else "dispatchGesture"}) بعد $drawn ضربة · $areaNote"
            )
            stop != InkCanvasStop.NONE -> AgentOrchestrator.finishWithAnswer(
                appCtx, state.prefs,
                badge = "⏹️ توقف الرسم",
                answer = "توقف الرسم بعد $drawn من $strokeCount ضربة: ${inkCanvasStopMessage(stop)}. ($areaNote)",
                logEntry = "⏹️ [$timingStr] draw_ink(canvas): توقف مبكر (${stop.name}) — ${inkCanvasStopMessage(stop)} · $areaNote"
            )
            drawn == strokeCount -> {
                state.history.add("draw_ink(canvas) => drew $drawn/$strokeCount strokes in $appLabel ($areaNote)")
                val style = state.inkStyle
                val styleTag = if (style == InkStyle.DEFAULT) "" else " [${style.id}]"
                val styleAnswer = if (style == InkStyle.DEFAULT) "" else " بأسلوب ${style.labelAr}"
                AgentOrchestrator.finishWithAnswer(
                    appCtx, state.prefs,
                    badge = "🎨 رسم داخل التطبيق · $strokeCount ضربة",
                    answer = "تم رسم $strokeCount ضربة$styleAnswer داخل $appLabel عبر إيماءات القلم$pixelNote — راجع الكانفس.",
                    logEntry = "🎨 [$timingStr] draw_ink$styleTag(canvas): $drawn/$strokeCount ضربة داخل $appLabel · $areaNote"
                )
            }
            else -> AgentOrchestrator.finishWithAnswer(
                appCtx, state.prefs,
                badge = "⏹️ توقف الرسم",
                answer = "توقف الرسم بعد $drawn من $strokeCount ضربة.",
                logEntry = "⏹️ [$timingStr] draw_ink(canvas): أُوقف بعد $drawn/$strokeCount ضربة · $areaNote"
            )
        }
    }

    /** v2.1.6 — عدد عيّنات ضربة الحبر لتمريرها إلى قلم stylus (تُكثَّف/تُقطَّع في CanvasStylusInjector). */
    internal const val STYLUS_INK_LINE_SAMPLES = 96

    /**
     * v2.1.6 — عيّنات نقاط ضربة الحبر [line] بالبكسل (96 عيّنة متساوية على المنحنى عبر InkLine.point) لتمريرها
     * إلى [CanvasStylusRunner] (إيماءات stylus عبر Shizuku). يكثّفها [CanvasStylusInjector] إلى نقاط كل ~10px
     * ويقطّعها لقطع ≤96 نقطة، فلا يعتمد الرسم على dispatchGesture إطلاقاً عندما يكون Shizuku جاهزاً.
     */
    internal fun stylusPointsForInkLine(line: InkLine): List<Pair<Float, Float>> {
        val samples = STYLUS_INK_LINE_SAMPLES
        val out = ArrayList<Pair<Float, Float>>(samples + 1)
        val pos = FloatArray(2)
        for (i in 0..samples) {
            line.point(i.toFloat() / samples.toFloat(), pos)
            out.add(pos[0] to pos[1])
        }
        return out
    }

    /** اسم مختصر لتطبيق الرسم المستهدف في رسائل موافقة الرسم على الكانفس. */
    internal fun inkAppLabel(pkg: String): String = when (pkg.trim().lowercase()) {
        DrawingMacro.SAMSUNG_NOTES_PACKAGE -> "Samsung Notes"
        DrawingMacro.PENUP_PACKAGE -> "PENUP"
        else -> pkg.ifBlank { "التطبيق الحالي" }
    }
}
