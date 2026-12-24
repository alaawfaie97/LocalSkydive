package com.localskydive.agent.ink

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.localskydive.agent.R
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Freedive Phase 5 — الرسم الحي بالبث (Pip Ink):
 *  - [InkOverlayController] صفحة رسم عائمة فوق التطبيق الحالي بدون تعديله: ضربات حبر متحركة بسنّ قلم
 *    سلس ([InkOverlayView]) + زر **«💾 حفظ»** يحفظ PNG (2048×2048) في `Pictures/LocalSkydive/` عبر
 *    MediaStore + زر **«✕ إغلاق»** — داكنة RTL بنفس هوية التطبيق.
 *  - وضع البث: [onInkStrokes] (مستقبِل [InkStrokeSink]) يضيف الضربات تباعاً كلما وصلت من SSE، ثم
 *    [show] يتحقق أن المعاينة تطابق الرسم النهائي ويكمل الباقي (أو يمسح ويعيد العرض).
 *  - الرسم داخل كانفس تطبيق رسم خارجي (Samsung Notes/PENUP): [resolveCanvasArea] (منطقة مرئية داخل
 *    المنطقة الآمنة) · [probeCanvasWindow] (نافذة التطبيق النشطة + تغطية النوافذ الأعلى + الكيبورد) ·
 *    [awaitCanvasApproval] (موافقة المستخدم على عدد الضربات — تنتهي تلقائياً عند تغيّر النافذة أو
 *    25 ثانية) — ثم يعيد المنفّذ فحص [probeCanvasWindow] قبل كل ضربة عبر [inkCanvasStop].
 *  - مبني على `PipInkOverlay.kt` + `PipInkExport.kt` + `InkPlacement.kt` من LarryWg/freedive (رخصة MIT).
 */

/** أبعاد صورة PNG المصدَّرة (مربعة). */
const val INK_EXPORT_SIZE = 2048

/** مجلد الحفظ تحت `Pictures/`. */
const val INK_PICTURES_SUBDIR = "LocalSkydive"

private const val INK_APPROVAL_TIMEOUT_MS = 25_000L
private const val INK_APPROVAL_POLL_MS = 500L

/** اسم ملف PNG آمن (أرقام لاتينية قصيرة — بلا أسماء طويلة أو رموز). */
fun inkDrawingFileName(time: LocalDateTime): String =
    "LocalSkydive_ink_" + time.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)) + ".png"

/**
 * يرسم الرسم فقط (بلا أي عناصر واجهة) كصورة PNG مربعة بخلفية ورق دافئة — يُستدعى خارج الخيط الرئيسي.
 * يعيد true إذا كُتبت الصورة بنجاح.
 */
fun InkDrawing.writePng(output: OutputStream): Boolean {
    val image = Bitmap.createBitmap(INK_EXPORT_SIZE, INK_EXPORT_SIZE, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(image)
        val sheet = RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())
        val page = RectF(sheet).apply { inset(width() * 0.075f, height() * 0.075f) }
        val brush = Paint(Paint.ANTI_ALIAS_FLAG)
        brush.shader = LinearGradient(
            sheet.left, sheet.top, sheet.right, sheet.bottom,
            0xFFFFFEFA.toInt(), 0xFFFFF5EB.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRect(sheet, brush)
        brush.shader = null
        for (stroke in strokes) InkLine(stroke, page).paint(canvas, brush, 1f)
        return image.compress(Bitmap.CompressFormat.PNG, 100, output)
    } finally {
        image.recycle()
    }
}

/**
 * v2.1.3 — نتيجة حفظ PNG عبر MediaStore: لا ابتلاع أخطاء — كل فشل يحمل سببه النصي (يُعرض في الـToast
 * وسطر الحالة ويُسجَّل في لوج الوكيل عبر callback).
 */
sealed class InkSaveResult {
    data class Saved(val fileName: String) : InkSaveResult()
    data class Failed(val reason: String) : InkSaveResult()
}

/**
 * يحفظ الرسم PNG في `Pictures/LocalSkydive/` عبر MediaStore (بلا أذونات تخزين على API 29+ — Android 14
 * scoped storage: insert خاص بالتطبيق + IS_PENDING=1 ثم كتابة ثم IS_PENDING=0). يُستدعى خارج الخيط الرئيسي.
 * أي فشل (insert/فتح المجرى/ترميز PNG/نشر العنصر/استثناء) يعيد [InkSaveResult.Failed] بسببه ويُنظّف العنصر المعلّق.
 */
fun saveInkPng(context: Context, drawing: InkDrawing): InkSaveResult {
    val resolver = context.applicationContext.contentResolver
    val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val fileName = inkDrawingFileName(LocalDateTime.now())
    val details = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$INK_PICTURES_SUBDIR")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    var pending: Uri? = null
    var published = false
    try {
        val item = resolver.insert(images, details)
            ?: return InkSaveResult.Failed("MediaStore insert أعاد null (التخزين غير متاح؟)")
        pending = item
        val stream = resolver.openOutputStream(item, "w")
            ?: return InkSaveResult.Failed("openOutputStream أعاد null (تعذّر فتح مجرى الكتابة)")
        val encoded = stream.use { drawing.writePng(it) }
        if (!encoded) return InkSaveResult.Failed("فشل ترميز PNG (Bitmap.compress أعاد false)")
        details.clear()
        details.put(MediaStore.Images.Media.IS_PENDING, 0)
        published = resolver.update(item, details, null, null) == 1
        return if (published) InkSaveResult.Saved(fileName)
        else InkSaveResult.Failed("تعذّر إتمام نشر الصورة في MediaStore (update != 1)")
    } catch (t: Exception) {
        return InkSaveResult.Failed("${t.javaClass.simpleName}: ${t.message ?: "بلا تفاصيل"}")
    } finally {
        if (pending != null && !published) {
            try {
                resolver.delete(pending, null, null)
            } catch (_: Exception) {
                // MediaStore will expire the unpublished item if storage went away.
            }
        }
    }
}

object InkOverlayController : InkStrokeSink {

    /** قرار موافقة المستخدم على الرسم داخل كانفس تطبيق خارجي. */
    enum class InkApprovalDecision { APPROVED, REJECTED, INVALIDATED, UNAVAILABLE }

    private const val MAX_PAGE_WIDTH_DP = 420
    private const val MIN_PAGE_WIDTH_DP = 150
    private const val PAGE_EXTRA_HEIGHT_DP = 122

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Accessed on main thread only.
    private var session: InkSession? = null
    private var approval: ApprovalSession? = null

    /**
     * v2.1.3 — سبب آخر فشل في [show] (لا ابتلاع أخطاء): يُعرض في إجابة الوكيل وسطر اللوج
     * بدل رسالة عامة «تعذّر عرض صفحة الرسم». يُملأ من resolveWindow/createSession/addView.
     */
    @Volatile
    var lastShowError: String = ""
        private set

    /** سبب آخر فشل حفظ PNG (يُعرض في سطر الحالة + Toast). */
    @Volatile
    var lastSaveError: String = ""
        private set

    fun isShowing(): Boolean = session != null || approval != null

    // ===== البث المباشر (SSE) =====

    /**
     * يُنادى من خيط الشبكة أثناء بث الرد: يضيف الضربات المكتملة إلى صفحة رسم معاينة (تُنشأ تلقائياً
     * عند أول ضربة) فتُرسم مباشرة قبل وصول الرسم النهائي.
     */
    override fun onInkStrokes(strokes: List<InkStroke>) {
        if (strokes.isEmpty()) return
        mainHandler.post {
            val svc = SkydiveAccessibilityService.instance ?: return@post
            val active = session ?: run {
                val target = resolveWindow(svc.applicationContext) ?: return@post
                createSession(target, null, streaming = true)?.also { session = it }
            }
            val s = active ?: return@post
            if (!s.streaming) return@post
            var added = false
            for (stroke in strokes) {
                if (s.view.append(stroke)) added = true
            }
            if (added) refreshHint(s)
        }
    }

    // ===== عرض صفحة الرسم =====

    /**
     * يعرض [drawing] على صفحة الرسم العائمة (أو يُكمل صفحة المعاينة من البث إن طابقت الرسم النهائي).
     * يعيد false إذا تعذّر إنشاء النافذة (لا خدمة إمكانية وصول ولا إذن Overlay) — والسبب في [lastShowError].
     * [onLog] callback اختياري لسطر لوج الوكيل (نجاح/فشل الحفظ) حتى لا يُبتلع أي خطأ بصمت.
     */
    fun show(
        context: Context,
        drawing: InkDrawing,
        onFinished: (() -> Unit)? = null,
        onLog: ((String) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext
        return if (Looper.myLooper() === Looper.getMainLooper()) {
            showOnMain(appCtx, drawing, onFinished, onLog)
        } else {
            mainHandler.post { showOnMain(appCtx, drawing, onFinished, onLog) }
            true
        }
    }

    /** يغلق صفحة الرسم/المعاينة ويُلغي أي شريط موافقة قائم. */
    fun clear() {
        if (Looper.myLooper() === Looper.getMainLooper()) clearOnMain()
        else mainHandler.post { clearOnMain() }
    }

    private fun showOnMain(
        appCtx: Context,
        drawing: InkDrawing,
        onFinished: (() -> Unit)?,
        onLog: ((String) -> Unit)?
    ): Boolean {
        lastShowError = ""
        val active = session
        if (active != null) {
            if (active.streaming) {
                val accepted = active.view.complete(drawing) { markFinished(active) }
                if (accepted) {
                    active.drawing = drawing
                    active.streaming = false
                    active.onFinished = onFinished
                    active.log = onLog ?: active.log
                    refreshHint(active)
                    return true
                }
            }
            clearSession(active)
        }
        val target = resolveWindow(appCtx)
        if (target == null) {
            if (lastShowError.isBlank()) lastShowError = "لا نافذة متاحة لصفحة الرسم (خدمة إمكانية الوصول غير متصلة ولا إذن Overlay)"
            return false
        }
        val fresh = createSession(target, drawing, streaming = false, onLog = onLog)
        if (fresh == null) {
            if (lastShowError.isBlank()) lastShowError = "تعذّر إنشاء نافذة صفحة الرسم"
            return false
        }
        fresh.drawing = drawing
        fresh.onFinished = onFinished
        session = fresh
        refreshHint(fresh)
        fresh.view.play { markFinished(fresh) }
        return true
    }

    private fun clearOnMain() {
        session?.let { clearSession(it) }
        cancelApprovalOnMain()
    }

    private fun clearSession(s: InkSession) {
        if (s.closed) return
        s.closed = true
        if (session === s) session = null
        try {
            s.view.cancel()
        } catch (_: Throwable) {
        }
        try {
            if (s.root.parent != null) s.wm.removeViewImmediate(s.root)
        } catch (_: Throwable) {
        }
    }

    private fun markFinished(s: InkSession) {
        if (s.closed) return
        s.finished = true
        refreshHint(s)
        s.onFinished?.invoke()
    }

    private fun refreshHint(s: InkSession) {
        val count = s.drawing?.strokeCount ?: s.view.lines.size
        s.hint.text = when {
            s.saved -> "✅ حُفظت الصورة في Pictures/$INK_PICTURES_SUBDIR/${s.savedName}"
            s.saving -> "⏳ جاري حفظ PNG في Pictures/$INK_PICTURES_SUBDIR…"
            s.saveError.isNotBlank() -> "⚠️ تعذّر الحفظ: ${s.saveError} — اضغط «💾 حفظ» للمحاولة مرة أخرى"
            s.finished -> "✅ اكتمل الرسم ($count ضربة) — اضغط «حفظ» لحفظ PNG في Pictures/$INK_PICTURES_SUBDIR"
            s.streaming -> "🎨 يرسم الآن… ${s.view.lines.size} ضربة"
            else -> "🎨 صفحة رسم LocalSkydive — «حفظ» يحفظ PNG في Pictures/$INK_PICTURES_SUBDIR"
        }
        val saveReady = s.finished && !s.saved && !s.saving
        s.saveButton.isEnabled = saveReady
        s.saveButton.alpha = if (saveReady) 1f else 0.45f
    }

    private fun onSaveClicked(s: InkSession) {
        if (s.closed || s.saved || s.saving || !s.finished) return
        val drawing = s.drawing
        if (drawing == null) {
            s.saveError = "لا يوجد رسم محفوظ في الصفحة"
            lastSaveError = s.saveError
            s.log?.invoke("❌ [draw_ink] تعذّر الحفظ: ${s.saveError}")
            refreshHint(s)
            return
        }
        s.saving = true
        s.saveError = ""
        s.saveButton.isEnabled = false
        s.saveButton.alpha = 0.45f
        s.saveButton.text = "⏳ جاري الحفظ…"
        refreshHint(s)
        val ctx = s.appCtx
        ioScope.launch {
            val result = saveInkPng(ctx, drawing)
            mainHandler.post {
                if (s.closed) return@post
                s.saving = false
                s.saveButton.text = "💾 حفظ"
                when (result) {
                    is InkSaveResult.Saved -> {
                        s.saved = true
                        s.savedName = result.fileName
                        s.saveError = ""
                        lastSaveError = ""
                        val msg = "✅ حُفظت الصورة في Pictures/$INK_PICTURES_SUBDIR/${result.fileName}"
                        s.log?.invoke("💾 [draw_ink] $msg")
                        toast(ctx, msg)
                    }
                    is InkSaveResult.Failed -> {
                        s.saveError = result.reason
                        lastSaveError = result.reason
                        val msg = "⚠️ تعذّر حفظ الصورة: ${result.reason}"
                        s.log?.invoke("❌ [draw_ink] $msg")
                        toast(ctx, msg.take(200))
                    }
                }
                refreshHint(s)
            }
        }
    }

    private fun toast(ctx: Context, text: String) {
        try {
            Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
            // اللوج/سطر الحالة يحملان النص بالفعل — فشل Toast وحده لا يخفي السبب.
        }
    }

    private data class WindowTarget(val context: Context, val wm: WindowManager, val type: Int)

    private fun resolveWindow(appCtx: Context): WindowTarget? {
        return try {
            val svc: SkydiveAccessibilityService? = SkydiveAccessibilityService.instance
            if (svc != null) {
                val wm = svc.getSystemService(WindowManager::class.java)
                if (wm == null) {
                    lastShowError = "WindowManager غير متاح من خدمة إمكانية الوصول"
                    return null
                }
                return WindowTarget(svc, wm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            }
            if (!Settings.canDrawOverlays(appCtx)) {
                lastShowError = "خدمة إمكانية الوصول غير متصلة ولا إذن «الظهور فوق التطبيقات» (Settings.canDrawOverlays=false)"
                return null
            }
            val wm = appCtx.getSystemService(WindowManager::class.java)
            if (wm == null) {
                lastShowError = "WindowManager غير متاح من سياق التطبيق"
                return null
            }
            WindowTarget(appCtx, wm, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        } catch (t: Throwable) {
            lastShowError = "resolveWindow: ${t.javaClass.simpleName}: ${t.message ?: "بلا تفاصيل"}"
            null
        }
    }

    private fun createSession(
        target: WindowTarget,
        drawing: InkDrawing?,
        streaming: Boolean,
        onLog: ((String) -> Unit)? = null
    ): InkSession? {
        val winCtx = target.context
        val wm = target.wm
        val appCtx = winCtx.applicationContext ?: winCtx
        val metrics = try {
            wm.currentWindowMetrics
        } catch (_: Throwable) {
            null
        }
        val screenW = metrics?.bounds?.width() ?: winCtx.resources.displayMetrics.widthPixels
        val screenH = metrics?.bounds?.height() ?: winCtx.resources.displayMetrics.heightPixels
        val insets = try {
            metrics?.windowInsets?.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.navigationBars()
            )
        } catch (_: Throwable) {
            null
        }
        val outerInset = dp(winCtx, 12)
        val safe = InkBox(
            outerInset + (insets?.left ?: 0),
            outerInset + (insets?.top ?: 0),
            screenW - outerInset - (insets?.right ?: 0),
            screenH - outerInset - (insets?.bottom ?: 0)
        )
        val pad = dp(winCtx, 10)
        val extraH = dp(winCtx, PAGE_EXTRA_HEIGHT_DP)
        val side = minOf(
            safe.width - 2 * pad,
            safe.height - 2 * pad - extraH,
            dp(winCtx, MAX_PAGE_WIDTH_DP)
        )
        if (side < dp(winCtx, MIN_PAGE_WIDTH_DP)) {
            lastShowError = "الشاشة أصغر من الحد الأدنى لصفحة الرسم (side=${side}px < ${dp(winCtx, MIN_PAGE_WIDTH_DP)}px)"
            return null
        }
        val cardW = side + 2 * pad
        val cardH = side + 2 * pad + extraH
        val box = inkPlacement(safe, cardW, cardH, null, emptyList(), 0)
        if (box == null) {
            lastShowError = "تعذّر إيجاد موضع لصفحة الرسم (${cardW}×${cardH}px) داخل المنطقة الآمنة"
            return null
        }

        val colorCard = ContextCompat.getColor(winCtx, R.color.bg_card)
        val colorInput = ContextCompat.getColor(winCtx, R.color.bg_input)
        val colorPrimary = ContextCompat.getColor(winCtx, R.color.text_primary)
        val colorSecondary = ContextCompat.getColor(winCtx, R.color.text_secondary)
        val colorGreen = ContextCompat.getColor(winCtx, R.color.accent_green)
        val colorBlue = ContextCompat.getColor(winCtx, R.color.accent_blue)
        val colorDark = ContextCompat.getColor(winCtx, R.color.bg_primary)
        val density = winCtx.resources.displayMetrics.density

        val paper = RectF(0f, 0f, side.toFloat(), side.toFloat())
        val page = RectF(paper).apply { inset(width() * 0.075f, height() * 0.075f) }
        val inkView = InkOverlayView(winCtx, drawing, page, paper, streaming)

        val container = LinearLayout(winCtx).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(colorCard)
                cornerRadius = 18f * density
                setStroke((1.5f * density).toInt().coerceAtLeast(1), colorBlue)
            }
            elevation = 10f * density
        }
        container.addView(inkView, LinearLayout.LayoutParams(side, side))

        val hint = TextView(winCtx).apply {
            textSize = 12f
            setTextColor(colorSecondary)
            typeface = Typeface.DEFAULT
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(winCtx, 2), dp(winCtx, 6), dp(winCtx, 2), 0)
        }
        container.addView(hint)

        val row = LinearLayout(winCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
        }
        val saveButton = actionButton(winCtx, "💾 حفظ", colorGreen, colorDark)
        val closeButton = actionButton(winCtx, "✕ إغلاق", colorInput, colorPrimary)
        row.addView(
            saveButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(winCtx, 8)
                marginEnd = dp(winCtx, 4)
            }
        )
        row.addView(
            closeButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(winCtx, 8)
                marginStart = dp(winCtx, 4)
            }
        )
        container.addView(
            row,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val params = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            target.type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = box.left
            y = box.top
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "LocalSkydive Ink"
        }
        try {
            wm.addView(container, params)
        } catch (t: Exception) {
            lastShowError = "WindowManager.addView فشل (${if (target.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) "TYPE_ACCESSIBILITY_OVERLAY" else "TYPE_APPLICATION_OVERLAY"}): ${t.javaClass.simpleName}: ${t.message ?: "بلا تفاصيل"}"
            return null
        }
        val s = InkSession(appCtx, wm, container, inkView, hint, saveButton, closeButton)
        s.streaming = streaming
        s.log = onLog
        inkView.detached = { if (session === s) session = null }
        saveButton.setOnClickListener { onSaveClicked(s) }
        closeButton.setOnClickListener { clearSession(s) }
        refreshHint(s)
        return s
    }

    private fun actionButton(ctx: Context, label: String, bg: Int, fg: Int): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(fg)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 6), dp(ctx, 10), dp(ctx, 6), dp(ctx, 10))
        isClickable = true
        isFocusable = true
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bg)
            cornerRadius = 12f * ctx.resources.displayMetrics.density
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(if (v > 0) 1 else 0)

    // ===== الرسم داخل تطبيق رسم خارجي (Canvas) =====

    /**
     * يحسب منطقة الرسم بالبكسل: مستطيل [requested1000] المعياري (أو الوسط الافتراضي للكانفس) محصوراً
     * داخل المنطقة الآمنة للشاشة (بعد شريط الحالة وشريط الملاحة). يعيد null إن كانت أصغر من الحد الأدنى.
     */
    fun resolveCanvasArea(
        service: SkydiveAccessibilityService,
        snapshot: ScreenSnapshot,
        requested1000: List<Float> = emptyList()
    ): InkBox? {
        val fallback = try {
            service.getScreenSize()
        } catch (_: Throwable) {
            snapshot.screenWidth to snapshot.screenHeight
        }
        val sw = if (snapshot.screenWidth > 0) snapshot.screenWidth else fallback.first
        val sh = if (snapshot.screenHeight > 0) snapshot.screenHeight else fallback.second
        val (top, bottom) = overlayInsets(service)
        return inkCanvasArea(sw, sh, top, bottom, requested1000.ifEmpty { null })
    }

    private fun overlayInsets(ctx: Context): Pair<Int, Int> {
        return try {
            val wm = ctx.getSystemService(WindowManager::class.java)
            val insets = wm?.currentWindowMetrics?.windowInsets?.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.navigationBars()
            )
            if (insets == null) 0 to 0 else insets.top to insets.bottom
        } catch (_: Throwable) {
            0 to 0
        }
    }

    /**
     * قراءة لحظية لحالة النافذة قبل بدء الرسم وقبل كل ضربة:
     *  - نافذة التطبيق النشطة/المركّزة (غير PiP) وحزمة تطبيقها.
     *  - «منطقة الرسم داخل نافذة التطبيق»: عبر Region فرق البكسل عن منطقة نافذة التطبيق.
     *  - «محجوبة بنافذة أعلى»: أي نافذة أخرى على نفس الشاشة بطبقة ≥ طبقة التطبيق تتقاطع مع المنطقة
     *    (تُستثنى نوافذ إمكانية الوصول العائمة الخاصة بنا — لا تحجب اللمس عن التطبيقات).
     *  - لوحة المفاتيح: وجود نافذة `TYPE_INPUT_METHOD` في قائمة النوافذ.
     */
    fun probeCanvasWindow(service: SkydiveAccessibilityService, area: InkBox): InkCanvasProbe {
        val interactive = try {
            service.isScreenInteractive()
        } catch (_: Throwable) {
            true
        }
        val wins: List<AccessibilityWindowInfo> = try {
            service.windows ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val keyboard = wins.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val app = wins.firstOrNull { win ->
            win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                win.displayId == Display.DEFAULT_DISPLAY &&
                win.isActive && win.isFocused && !win.isInPictureInPictureMode
        } ?: return InkCanvasProbe(
            packageName = "", windowId = -1, screenInteractive = interactive, keyboardVisible = keyboard,
            appFocused = false, areaWithinOwner = false, areaCoveredByHigher = false
        )
        val pkg = windowPackage(app)
        val pixels = Region(area.left, area.top, area.right, area.bottom)
        val owner = Region()
        val gotOwner = try {
            app.getRegionInScreen(owner)
            true
        } catch (_: Throwable) {
            false
        }
        val within = if (gotOwner) {
            try {
                val remainder = Region(pixels)
                remainder.op(pixels, owner, Region.Op.DIFFERENCE)
                remainder.isEmpty
            } catch (_: Throwable) {
                false
            }
        } else false
        var covered = false
        if (within) {
            for (win in wins) {
                if (win.id == app.id) continue
                if (win.displayId != Display.DEFAULT_DISPLAY) continue
                if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val layer = try {
                    win.layer
                } catch (_: Throwable) {
                    0
                }
                if (layer < app.layer) continue
                val reg = Region()
                try {
                    win.getRegionInScreen(reg)
                } catch (_: Throwable) {
                    continue
                }
                try {
                    val inter = Region(pixels)
                    inter.op(pixels, reg, Region.Op.INTERSECT)
                    if (!inter.isEmpty) {
                        covered = true
                        break
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return InkCanvasProbe(
            packageName = pkg, windowId = app.id, screenInteractive = interactive,
            keyboardVisible = keyboard, appFocused = true,
            areaWithinOwner = within, areaCoveredByHigher = covered
        )
    }

    private fun windowPackage(win: AccessibilityWindowInfo): String {
        val root = try {
            win.root
        } catch (_: Throwable) {
            null
        }
        return try {
            root?.packageName?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        } finally {
            try {
                @Suppress("DEPRECATION")
                root?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * شريط موافقة عائم داكن RTL: «سيتم رسم N ضربة على كانفس التطبيق…» + «✅ ارسم N ضربة» / «⛔ إلغاء».
     * يتحقق دورياً (كل 500ms عبر [verify]) أن النافذة/المنطقة ما زالت صالحة — تغيّر التطبيق أو النافذة
     * أو ظهور الكيبورد أو انتهاء 25 ثانية يُلغي الطلب تلقائياً ([InkApprovalDecision.INVALIDATED]).
     * تعذّر العرض → [InkApprovalDecision.UNAVAILABLE] (fail-closed).
     */
    suspend fun awaitCanvasApproval(
        appCtx: Context,
        strokeCount: Int,
        appLabel: String,
        verify: () -> InkCanvasStop
    ): InkApprovalDecision {
        val ctx = appCtx.applicationContext
        val target = resolveWindow(ctx) ?: return InkApprovalDecision.UNAVAILABLE
        return suspendCancellableCoroutine { cont ->
            var created: ApprovalSession? = null
            val s = ApprovalSession(target, ctx, strokeCount, appLabel, verify) { decision ->
                if (approval === created) approval = null
                if (cont.isActive) cont.resume(decision)
            }
            created = s
            approval = s
            cont.invokeOnCancellation { s.cancel() }
            if (Looper.myLooper() === Looper.getMainLooper()) s.start() else mainHandler.post { s.start() }
        }
    }

    private fun cancelApprovalOnMain() {
        approval?.cancel()
    }

    // ===== الحالات الداخلية =====

    private class InkSession(
        val appCtx: Context,
        val wm: WindowManager,
        val root: LinearLayout,
        val view: InkOverlayView,
        val hint: TextView,
        val saveButton: TextView,
        val closeButton: TextView
    ) {
        var drawing: InkDrawing? = null
        var streaming: Boolean = false
        var finished: Boolean = false
        var saving: Boolean = false
        var saved: Boolean = false
        var savedName: String = ""
        var saveError: String = ""
        var log: ((String) -> Unit)? = null
        var closed: Boolean = false
        var onFinished: (() -> Unit)? = null
    }

    private class ApprovalSession(
        private val target: WindowTarget,
        private val appCtx: Context,
        private val strokeCount: Int,
        private val appLabel: String,
        private val verify: () -> InkCanvasStop,
        private val onDone: (InkApprovalDecision) -> Unit
    ) {
        private val ctx: Context = target.context
        private val wm: WindowManager = target.wm
        private val handler = Handler(Looper.getMainLooper())
        private val density = ctx.resources.displayMetrics.density
        private var closed = false
        private var bar: View? = null
        private var deadlineAt = 0L

        private fun dp(v: Int): Int = (v * density).toInt().coerceAtLeast(if (v > 0) 1 else 0)

        private val timeoutRunnable = Runnable {
            if (!closed) finish(InkApprovalDecision.INVALIDATED)
        }
        private val pollRunnable = object : Runnable {
            override fun run() {
                if (closed) return
                if (System.currentTimeMillis() >= deadlineAt) {
                    finish(InkApprovalDecision.INVALIDATED)
                    return
                }
                val stop = try {
                    verify()
                } catch (_: Throwable) {
                    InkCanvasStop.AREA_BLOCKED
                }
                if (stop != InkCanvasStop.NONE) {
                    finish(InkApprovalDecision.INVALIDATED)
                    return
                }
                handler.postDelayed(this, INK_APPROVAL_POLL_MS)
            }
        }

        fun start() {
            if (closed) return
            val view = buildBar()
            if (!attachBar(view)) {
                finish(InkApprovalDecision.UNAVAILABLE)
                return
            }
            bar = view
            deadlineAt = System.currentTimeMillis() + INK_APPROVAL_TIMEOUT_MS
            handler.postDelayed(timeoutRunnable, INK_APPROVAL_TIMEOUT_MS)
            handler.postDelayed(pollRunnable, INK_APPROVAL_POLL_MS)
        }

        private fun attachBar(view: View): Boolean {
            val metrics = try {
                wm.currentWindowMetrics
            } catch (_: Throwable) {
                null
            }
            val screenW = metrics?.bounds?.width() ?: ctx.resources.displayMetrics.widthPixels
            val widthPx = (screenW - dp(24)).coerceAtMost(dp(384)).coerceAtLeast(dp(220))
            val topInset = try {
                metrics?.windowInsets?.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                )?.top ?: 0
            } catch (_: Throwable) {
                0
            }
            val params = WindowManager.LayoutParams(
                widthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                target.type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = topInset + dp(10)
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "LocalSkydive Ink Approval"
            }
            return try {
                wm.addView(view, params)
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun buildBar(): View {
            val colorText = ContextCompat.getColor(ctx, R.color.text_primary)
            val colorBlue = ContextCompat.getColor(ctx, R.color.accent_blue)
            val colorMuted = ContextCompat.getColor(ctx, R.color.text_muted)
            val colorGreen = ContextCompat.getColor(ctx, R.color.accent_green)
            val colorRed = ContextCompat.getColor(ctx, R.color.accent_red_deep)
            val colorDark = ContextCompat.getColor(ctx, R.color.bg_primary)
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(ContextCompat.getColor(ctx, R.color.bg_card))
                    cornerRadius = 16f * density
                    setStroke((1.5f * density).toInt().coerceAtLeast(1), colorBlue)
                }
                elevation = 10f * density
            }
            card.addView(makeText("🖌️ رسم داخل التطبيق — موافقة", 13f, colorBlue, bold = true, maxLines = 1))
            val label = appLabel.ifBlank { "التطبيق الحالي" }
            card.addView(
                makeText(
                    "سيتم رسم $strokeCount ضربة على كانفس «$label» عبر إيماءات القلم.", 14f, colorText,
                    bold = true, maxLines = 3
                ).apply { setPadding(0, dp(6), 0, 0) }
            )
            card.addView(
                makeText(
                    "⏱️ يتوقف الرسم فوراً إذا ظهرت لوحة المفاتيح أو تغيّر التطبيق/النافذة — الموافقة صالحة 25 ثانية.",
                    11f, colorMuted, bold = false, maxLines = 3
                ).apply { setPadding(0, dp(6), 0, 0) }
            )
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                gravity = Gravity.CENTER_VERTICAL
            }
            val approve = actionButton("✅ ارسم $strokeCount ضربة", colorGreen, colorDark)
            approve.setOnClickListener { if (!closed) finish(InkApprovalDecision.APPROVED) }
            val reject = actionButton("⛔ إلغاء", colorRed, colorText)
            reject.setOnClickListener { if (!closed) finish(InkApprovalDecision.REJECTED) }
            row.addView(
                approve,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = dp(10)
                    marginEnd = dp(4)
                }
            )
            row.addView(
                reject,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = dp(10)
                    marginStart = dp(4)
                }
            )
            card.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            return card
        }

        private fun makeText(text: String, size: Float, color: Int, bold: Boolean, maxLines: Int): TextView =
            TextView(ctx).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                this.maxLines = maxLines
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }

        private fun actionButton(label: String, bg: Int, fg: Int): TextView = TextView(ctx).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(10), dp(6), dp(10))
            isClickable = true
            isFocusable = true
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(bg)
                cornerRadius = 12f * density
            }
        }

        fun cancel() {
            if (Looper.myLooper() === Looper.getMainLooper()) {
                finish(InkApprovalDecision.INVALIDATED)
            } else {
                handler.post { finish(InkApprovalDecision.INVALIDATED) }
            }
        }

        private fun finish(decision: InkApprovalDecision) {
            if (closed) return
            closed = true
            handler.removeCallbacksAndMessages(null)
            try {
                bar?.let { if (it.parent != null) wm.removeViewImmediate(it) }
            } catch (_: Throwable) {
            }
            bar = null
            onDone(decision)
        }
    }
}
