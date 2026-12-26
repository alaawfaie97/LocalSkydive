package com.localskydive.agent.engine

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import kotlin.math.abs

/**
 * Freedive Phase 3 — وضع مراجعة الخطوة قبل التنفيذ (مبني على ControlPlan.kt / ControlStep.kt من LarryWg/freedive · MIT).
 *
 *  - OFF (الافتراضي · «بدون مراجعة»): لا مراجعة لأي إجراء — صفر شريط مراجعة (type / long_press / drag / press_key / tap …).
 *  - QUICK («سريع»): مراجعة التعديلات/الكتابة/السحب والضغط المطوّل فقط
 *    (type · drag · draw_path(s) · draw_shape · long_press · press_key للحذف/المسح).
 *  - STRICT («كل خطوة»): مراجعة كل خطوة تفاعلية تُغيّر تطبيقاً آخر قبل تنفيذها
 *    (tap_element · tap · long_press · drag · draw_* · type · press_key · scroll · scroll_to_text · back · home).
 *  - الخطوات المعلوماتية البحتة (find_element · zoom_inspect · annotate · announce · point_to_element) لا تُراجَع أبداً.
 *  - «سماح مرة واحدة» = موافقة لخطوة واحدة فقط، وتُبطَل تلقائياً إذا تغيّر التطبيق/النافذة أو اختفى العنصر
 *    المستهدف أو انتهت مهلة 25 ثانية (ControlScreen.canContinue). تحرّك العنصر (نفس التسمية/نفس النافذة)
 *    لا يُبطل الموافقة: أثناء الانتظار تُعاد معايرة حدود الهدف إليه ([pollDuringWait])، وعند الموافقة
 *    يُفحص الطزاجة ([checkFreshness]) ويُنفَّذ على موضعه الجديد — الإلغاء للاختفاء/تغيّر النافذة/الغموض فقط.
 */
enum class StepReviewMode(val id: String) {
    /** بدون مراجعة (الافتراضي) — لا شريط مراجعة لأي خطوة. */
    OFF("off"),

    /** مراجعة التعديلات/الكتابة/السحب والضغط المطوّل فقط. */
    QUICK("quick"),

    /** مراجعة كل خطوة تفاعلية قبل التنفيذ. */
    STRICT("strict");

    companion object {
        /** أي قيمة غير معروفة/فارغة تعود إلى OFF (بدون مراجعة) — لا مراجعة بلا طلب صريح. */
        fun fromId(raw: String?): StepReviewMode = when (raw?.trim()?.lowercase()) {
            STRICT.id -> STRICT
            QUICK.id -> QUICK
            else -> OFF
        }
    }
}

/** سبب إبطال موافقة «سماح مرة واحدة». */
enum class StepReviewInvalidation { NONE, EXPIRED, WINDOW_CHANGED, ELEMENT_GONE, ELEMENT_MOVED }

/** نتيجة فحص طزاجة الهدف على لقطة طازجة لحظة الموافقة (قبل التنفيذ). */
enum class StepReviewFreshness {
    /** العنصر كما هو في نفس التطبيق/النافذة. */
    FRESH,
    /** العنصر نفسه (نفس التسمية/النافذة) تحرّك — يُنفَّذ على موضعه الجديد. */
    MOVED,
    /** أكثر من عنصر مختلف بنفس التسمية بلا فهرس صالح — يُعاد قراءة الشاشة (RETRY بلا توقف صامت). */
    AMBIGUOUS,
    /** اختفى العنصر (لا مطابق للتسمية) — يُلغى التنفيذ ويُعاد قراءة الشاشة (RETRY). */
    ELEMENT_GONE,
    /** تغيّر التطبيق/جيل النافذة — يُلغى التنفيذ ويُعاد قراءة الشاشة (RETRY). */
    WINDOW_CHANGED;

    /** هل يُسمح بالتنفيذ على العنصر المُعاد حلّه؟ (ثابت/متحرّك = نعم · غامض/مختفٍ/نافذة أخرى = لا). */
    val allowsExecution: Boolean
        get() = this == FRESH || this == MOVED
}

/** نتيجة [StepReviewPolicy.checkFreshness] — الحكم + الهدف المُعاد حلّه على اللقطة الطازجة + فهرسه الجديد. */
data class StepReviewFreshnessResult(
    val verdict: StepReviewFreshness,
    val current: ReviewTarget? = null,
    /** فهرس SoM للعنصر المُعاد حلّه في اللقطة الطازجة (أو -1 إن لم يُحلّ عنصر). */
    val resolvedIndex: Int = -1
) {
    val allowsExecution: Boolean get() = verdict.allowsExecution
}

/** نتيجة دورة مراقبة واحدة أثناء انتظار قرار المستخدم: إبطال؟ + الهدف المُعاد ضبط حدوده (إعادة معايرة). */
data class StepReviewPollUpdate(
    val invalidation: StepReviewInvalidation = StepReviewInvalidation.NONE,
    val rebasedTarget: ReviewTarget? = null,
    val moved: Boolean = false
)

/**
 * لقطة مرجعية للهدف المستهدف بالمراجعة (التطبيق + جيل النافذة + حدود العنصر) تُقارن بها الشاشة الحيّة.
 * الحدود كلها صفر = لا عنصر محدد (مثل الرسم على الكانفس) فلا يُفحص الاختفاء/التحرّك.
 */
data class ReviewTarget(
    val label: String,
    val packageName: String,
    val windowGeneration: Long,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val hasBounds: Boolean get() = right > left && bottom > top

    fun movedFrom(other: ReviewTarget, tolerancePx: Int): Boolean =
        abs(left - other.left) > tolerancePx || abs(top - other.top) > tolerancePx ||
            abs(right - other.right) > tolerancePx || abs(bottom - other.bottom) > tolerancePx
}

object StepReviewPolicy {
    const val REVIEW_TIMEOUT_MS = 25_000L
    const val BOUNDS_TOLERANCE_PX = 8
    const val MAX_LABEL_CHARS = 48
    const val MAX_DESCRIPTION_CHARS = 140
    private const val MAX_DETAIL_CHARS = 36

    /** إجراءات تُراجَع في الوضع السريع (تعديلات/كتابة/سحب/ضغط مطوّل). */
    val QUICK_KINDS: Set<String> = setOf("type", "drag", "long_press", "draw_path", "draw_paths", "draw_shape")

    /** مفاتيح press_key التي تُعدّ «تعديلاً» فتُراجَع في الوضع السريع. */
    val QUICK_EDIT_KEYS: Set<String> = setOf("backspace", "delete", "del", "clear")

    /** إجراءات تُراجَع في الوضع الصارم (تفاعلية تغيّر تطبيقاً آخر). */
    val STRICT_KINDS: Set<String> = setOf(
        "tap_element", "tap", "long_press", "drag", "draw_path", "draw_paths", "draw_shape",
        "type", "press_key", "scroll", "scroll_to_text", "back", "home"
    )

    /** إجراءات معلوماتية/على طبقة الوكيل نفسها — لا تُراجَع أبداً. */
    val INFORMATIONAL_KINDS: Set<String> = setOf(
        "find_element", "zoom_inspect", "annotate", "announce", "point_to_element"
    )

    private val UNSAFE_TEXT = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Co}\p{Zl}\p{Zp}]""")
    private val SPACES = Regex("""\s+""")

    fun normalizeMode(raw: String?): StepReviewMode = StepReviewMode.fromId(raw)

    fun isStrict(raw: String?): Boolean = normalizeMode(raw) == StepReviewMode.STRICT

    /**
     * ترحيل التفضيل من الإصدار السابق (كان مفتاحاً ثنائياً STRICT فقط):
     *  - "strict" يبقى STRICT.
     *  - أي شيء آخر (بما فيه "quick" الذي كان القيمة الافتراضية للمفتاح المطفأ، أو قيمة فارغة) يصبح OFF
     *    حتى لا يرى مستخدم قديم شريط مراجعة لم يطلبه.
     * يُستدعى مرة واحدة فقط عند أول تشغيل بعد التحديث (AgentPreferences).
     */
    fun migrateLegacyMode(raw: String?): StepReviewMode =
        if (raw?.trim()?.lowercase() == StepReviewMode.STRICT.id) StepReviewMode.STRICT else StepReviewMode.OFF

    /** نوع الإجراء (كما تُمرَّر لـ[requiresReview]) من [VlmAction]؛ نص فارغ للإجراءات غير المدرجة. */
    fun kindOf(action: VlmAction): String = when (action) {
        is VlmAction.TapElement -> "tap_element"
        is VlmAction.Tap -> "tap"
        is VlmAction.LongPress -> "long_press"
        is VlmAction.Drag -> "drag"
        is VlmAction.DrawPath -> "draw_path"
        is VlmAction.DrawPaths -> "draw_paths"
        is VlmAction.DrawShape -> "draw_shape"
        is VlmAction.Type -> "type"
        is VlmAction.PressKey -> "press_key"
        is VlmAction.Scroll -> "scroll"
        is VlmAction.ScrollToText -> "scroll_to_text"
        is VlmAction.Back -> "back"
        is VlmAction.Home -> "home"
        else -> ""
    }

    /** Policy/tool action identifier for every VlmAction subclass. */
    fun policyKindOf(action: VlmAction): String {
        val base = kindOf(action)
        if (base.isNotBlank()) return base
        return when (action) {
            is VlmAction.DrawInk -> "draw_ink"
            is VlmAction.ListApps -> "list_apps"
            is VlmAction.GetAppInfo -> "get_app_info"
            is VlmAction.GetDeviceInfo -> "get_device_info"
            is VlmAction.OpenApp -> "open_app"
            is VlmAction.OpenUri -> "open_uri"
            is VlmAction.OpenSettings -> "open_settings"
            is VlmAction.MediaControl -> "media_control"
            is VlmAction.Clipboard -> "clipboard"
            is VlmAction.WriteFile -> "write_file"
            is VlmAction.ReadFile -> "read_file"
            is VlmAction.ListDownloads -> "list_downloads"
            is VlmAction.ReadDocument -> "read_document"
            is VlmAction.OcrScreen -> "ocr_screen"
            is VlmAction.PickItems -> "pick_items"
            is VlmAction.ShizukuShell -> "shizuku_shell"
            is VlmAction.CollectList -> "collect_list"
            is VlmAction.FindElement -> "find_element"
            is VlmAction.ZoomInspect -> "zoom_inspect"
            is VlmAction.Annotate -> "annotate"
            is VlmAction.Announce -> "announce"
            is VlmAction.PointToElement -> "point_to_element"
            is VlmAction.DraftEmail -> "draft_email"
            is VlmAction.RequestHandoff -> "request_handoff"
            is VlmAction.Remember -> "remember"
            is VlmAction.Recall -> "recall"
            is VlmAction.SearchHistory -> "search_history"
            is VlmAction.McpCall -> "mcp_call"
            is VlmAction.SetAlarm -> "set_alarm"
            is VlmAction.SetTimer -> "set_timer"
            is VlmAction.CreateCalendarEvent -> "create_calendar_event"
            is VlmAction.GetNotifications -> "get_notifications"
            is VlmAction.AskUser -> "ask_user"
            is VlmAction.ListSkills -> "list_skills"
            is VlmAction.ReadSkill -> "read_skill"
            is VlmAction.SaveSkill -> "save_skill"
            is VlmAction.Reflect -> "reflect"
            is VlmAction.ReadArtifact -> "read_artifact"
            is VlmAction.ToolBatch -> "tool_batch"
            is VlmAction.WebSearch -> "web_search"
            is VlmAction.FetchUrl -> "fetch_url"
            is VlmAction.VaultLookup -> "vault_lookup"
            is VlmAction.RunPython -> "run_python"
            is VlmAction.RunLinux -> "run_linux"
            is VlmAction.SandboxExport -> "sandbox_export"
            is VlmAction.DelegateHarness -> "delegate_harness"
            is VlmAction.Answer -> "answer"
            is VlmAction.Done -> "done"
            is VlmAction.Error -> "error"
            else -> ""
        }
    }

    /** تفصيل الإجراء (النص المكتوب/المفتاح/الاتجاه/الاستعلام/التسمية) للعرض والتصنيف. */
    fun detailOf(action: VlmAction): String = when (action) {
        is VlmAction.Type -> action.text
        is VlmAction.PressKey -> action.key
        is VlmAction.Scroll -> action.direction
        is VlmAction.ScrollToText -> action.query
        is VlmAction.TapElement -> action.label
        is VlmAction.Tap -> action.label
        is VlmAction.LongPress -> action.label
        is VlmAction.Clipboard -> action.op
        is VlmAction.WriteFile -> action.filename
        is VlmAction.ShizukuShell -> action.command
        is VlmAction.OpenUri -> action.uri
        is VlmAction.OpenApp -> action.appName
        is VlmAction.OpenSettings -> action.section
        is VlmAction.McpCall -> "${action.server}/${action.tool}"
        is VlmAction.AskUser -> action.question
        is VlmAction.ListSkills -> action.query
        is VlmAction.ReadSkill -> action.name
        is VlmAction.SaveSkill -> action.name
        is VlmAction.Reflect -> action.reason
        is VlmAction.ReadArtifact -> action.id
        is VlmAction.ToolBatch -> "${action.calls.size} calls"
        is VlmAction.WebSearch -> action.query
        is VlmAction.FetchUrl -> action.url
        is VlmAction.VaultLookup -> action.query
        is VlmAction.RunPython -> "python (${action.code.length} chars)"
        is VlmAction.RunLinux -> action.command
        is VlmAction.SandboxExport -> action.srcPath.ifBlank { action.destFilename }
        is VlmAction.DelegateHarness -> action.driver
        else -> ""
    }

    /** فهرس العنصر المستهدف (SoM) إن كان الإجراء موجّهاً لفهرس — وإلا -1. */
    fun targetIndexOf(action: VlmAction): Int = when (action) {
        is VlmAction.TapElement -> action.index
        is VlmAction.LongPress -> action.index
        else -> -1
    }

    /** هل تستوجب هذه الخطوة مراجعةً قبل التنفيذ حسب [mode]؟ (OFF = صفر مراجعة دائماً). */
    fun requiresReview(mode: StepReviewMode, actionKind: String, detail: String = ""): Boolean {
        val kind = actionKind.trim().lowercase()
        if (kind.isEmpty()) return false
        return when (mode) {
            StepReviewMode.OFF -> false
            StepReviewMode.STRICT -> kind in STRICT_KINDS
            StepReviewMode.QUICK ->
                kind in QUICK_KINDS || (kind == "press_key" && detail.trim().lowercase() in QUICK_EDIT_KEYS)
        }
    }

    /** تنظيف نص للعرض: بلا محارف تحكم/اتجاه، مسافات مضغوطة، طول محدود. */
    fun sanitizeText(raw: String?, maxChars: Int): String {
        if (raw.isNullOrEmpty()) return ""
        val clean = SPACES.replace(UNSAFE_TEXT.replace(raw, " "), " ").trim()
        if (clean.isEmpty()) return ""
        return if (clean.length > maxChars) clean.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…" else clean
    }

    /** وصف عربي قصير للخطوة يُعرض في شريط المراجعة. */
    fun describeAction(actionKind: String, targetLabel: String = "", detail: String = ""): String {
        val label = sanitizeText(targetLabel, MAX_LABEL_CHARS)
        val cleanDetail = sanitizeText(detail, MAX_DETAIL_CHARS)
        val base = when (actionKind.trim().lowercase()) {
            "tap_element", "tap" -> when {
                label.isNotBlank() -> "النقر على «$label»"
                cleanDetail.isNotBlank() -> "النقر على «$cleanDetail»"
                else -> "نقر على الشاشة"
            }
            "long_press" -> when {
                label.isNotBlank() -> "ضغط مطوّل على «$label»"
                cleanDetail.isNotBlank() -> "ضغط مطوّل على «$cleanDetail»"
                else -> "ضغط مطوّل على الشاشة"
            }
            "type" -> when {
                cleanDetail.isNotBlank() && label.isNotBlank() -> "كتابة «$cleanDetail» في «$label»"
                cleanDetail.isNotBlank() -> "كتابة «$cleanDetail»"
                else -> "كتابة نص في الحقل"
            }
            "drag" -> "سحب بالإصبع"
            "draw_path", "draw_paths", "draw_shape" -> "الرسم على الشاشة"
            "press_key" -> if (cleanDetail.isNotBlank()) "ضغط المفتاح «$cleanDetail»" else "ضغط مفتاح"
            "scroll" -> when (cleanDetail.lowercase()) {
                "down" -> "تمرير للأسفل"
                "up" -> "تمرير للأعلى"
                "left" -> "تمرير لليسار"
                "right" -> "تمرير لليمين"
                else -> "تمرير الشاشة"
            }
            "scroll_to_text" -> if (cleanDetail.isNotBlank()) "تمرير حتى ظهور «$cleanDetail»" else "تمرير للبحث عن عنصر"
            "back" -> "الرجوع للخلف (Back)"
            "home" -> "العودة للشاشة الرئيسية"
            "ask_user" -> if (cleanDetail.isNotBlank()) "سؤال المستخدم: «$cleanDetail»" else "سؤال المستخدم"
            "list_skills" -> if (cleanDetail.isNotBlank()) "عرض المهارات: «$cleanDetail»" else "عرض المهارات"
            "read_skill" -> if (cleanDetail.isNotBlank()) "قراءة مهارة: «$cleanDetail»" else "قراءة مهارة"
            "save_skill" -> if (cleanDetail.isNotBlank()) "حفظ مهارة: «$cleanDetail»" else "حفظ مهارة"
            "reflect" -> if (cleanDetail.isNotBlank()) "مراجعة ذاتية: «$cleanDetail»" else "مراجعة ذاتية"
            "read_artifact" -> if (cleanDetail.isNotBlank()) "قراءة مخرجات «$cleanDetail»" else "قراءة مخرجات محفوظة"
            "tool_batch" -> if (cleanDetail.isNotBlank()) "دفعة أدوات متوازية ($cleanDetail)" else "دفعة أدوات متوازية"
            "web_search" -> if (cleanDetail.isNotBlank()) "بحث ويب: «$cleanDetail»" else "بحث ويب"
            "fetch_url" -> if (cleanDetail.isNotBlank()) "جلب صفحة ويب: «$cleanDetail»" else "جلب صفحة ويب"
            "vault_lookup" -> if (cleanDetail.isNotBlank()) "بحث في الخزنة الشخصية: «$cleanDetail»" else "بحث في الخزنة الشخصية"
            "run_python" -> if (cleanDetail.isNotBlank()) "تشغيل Python ($cleanDetail)" else "تشغيل Python في الساندبوكس"
            "run_linux" -> if (cleanDetail.isNotBlank()) "أمر Linux: «$cleanDetail»" else "تشغيل أمر Linux"
            "sandbox_export" -> if (cleanDetail.isNotBlank()) "تصدير ملف من الساندبوكس: «$cleanDetail»" else "تصدير ملف من الساندبوكس"
            "delegate_harness" -> if (cleanDetail.isNotBlank()) "تفويض CLI هارنس: «$cleanDetail»" else "تفويض CLI هارنس"
            else -> "خطوة: ${sanitizeText(actionKind, MAX_DETAIL_CHARS)}"
        }
        return if (base.length > MAX_DESCRIPTION_CHARS) base.take(MAX_DESCRIPTION_CHARS - 1).trimEnd() + "…" else base
    }

    /** يبني الهدف المرجعي من لقطة الشاشة والعنصر المستهدف (أو بلا حدود إن لم يوجد عنصر). */
    fun buildTarget(packageName: String, windowGeneration: Long, element: UiElement?, label: String): ReviewTarget {
        val cleanLabel = sanitizeText(label.ifBlank { element?.displayLabel.orEmpty() }, MAX_LABEL_CHARS)
        val b = element?.effectiveBounds
        return ReviewTarget(
            label = cleanLabel,
            packageName = packageName,
            windowGeneration = windowGeneration,
            left = b?.left ?: 0,
            top = b?.top ?: 0,
            right = b?.right ?: 0,
            bottom = b?.bottom ?: 0
        )
    }

    /**
     * يبحث عن العنصر المستهدف في لقطة طازجة ويعيد هدفاً محدّثاً:
     *  - تغيّر التطبيق/جيل النافذة → يعيد هدفاً ببيانات جديدة (فيُبلَّغ [StepReviewInvalidation.WINDOW_CHANGED]).
     *  - اختفاء العنصر (لا تسمية مطابقة) → null (فيُبلَّغ [StepReviewInvalidation.ELEMENT_GONE]).
     *  - بدون حدود (بلا عنصر) أو بلا تسمية (حقل فارغ بلا وصف) → يعيد [target] نفسه ما دام التطبيق/النافذة كما هما.
     *  - العنصر نفسه في مكان جديد → يعيد هدفاً بحدوده الجديدة (إعادة معايرة — ليس إبطالاً).
     */
    fun findCurrentTarget(target: ReviewTarget, snapshot: ScreenSnapshot, index: Int = -1): ReviewTarget? {
        if (snapshot.packageName != target.packageName || snapshot.windowGeneration != target.windowGeneration) {
            return target.copy(packageName = snapshot.packageName, windowGeneration = snapshot.windowGeneration)
        }
        if (!target.hasBounds) return target
        val key = labelKey(target.label)
        // بلا تسمية لا يمكن التحقق من العنصر بالتسمية → لا إبطال زائف (المهلة 25 ثانية تحسم).
        if (key.isEmpty()) return target
        val byIndex = if (index >= 0) snapshot.findByIndex(index) else null
        val indexHit = byIndex?.takeIf { !it.isPassword && it.displayLabel.isNotBlank() && labelKey(it.displayLabel) == key }
        val el = indexHit ?: snapshot.elements
            .filter { !it.isPassword && it.displayLabel.isNotBlank() && labelKey(it.displayLabel) == key }
            .minByOrNull { rectDistance(it.effectiveBounds, target) }
            ?: return null
        val b = el.effectiveBounds
        return target.copy(left = b.left, top = b.top, right = b.right, bottom = b.bottom)
    }

    /**
     * دورة مراقبة أثناء **انتظار قرار المستخدم** (تستدعيها [com.localskydive.agent.overlay.StepReviewOverlay] كل 500ms):
     *  - تغيّر التطبيق/جيل النافذة → [StepReviewInvalidation.WINDOW_CHANGED].
     *  - اختفاء العنصر (لا مطابق للتسمية) → [StepReviewInvalidation.ELEMENT_GONE].
     *  - العنصر نفسه (نفس التسمية/النافذة) تحرّك → **لا إبطال**: يُعاد ضبط الحدود إلى موضعه الحالي
     *    (`rebasedTarget` + `moved=true`) ويستمر الانتظار.
     * الإبطال التلقائي أثناء الانتظار يبقى فقط للاختفاء أو تغيّر النافذة أو انتهاء المهلة (25 ثانية).
     */
    fun pollDuringWait(target: ReviewTarget, snapshot: ScreenSnapshot, index: Int = -1): StepReviewPollUpdate {
        if (snapshot.packageName != target.packageName || snapshot.windowGeneration != target.windowGeneration) {
            return StepReviewPollUpdate(invalidation = StepReviewInvalidation.WINDOW_CHANGED)
        }
        val current = findCurrentTarget(target, snapshot, index)
            ?: return StepReviewPollUpdate(invalidation = StepReviewInvalidation.ELEMENT_GONE)
        val moved = target.hasBounds && current.hasBounds && current.movedFrom(target, BOUNDS_TOLERANCE_PX)
        return StepReviewPollUpdate(
            invalidation = StepReviewInvalidation.NONE,
            rebasedTarget = current,
            moved = moved
        )
    }

    /**
     * فحص الطزاجة بعد موافقة المستخدم («سماح مرة واحدة») وقبل التنفيذ على لقطة طازجة:
     *  - تغيّر التطبيق/جيل النافذة → [StepReviewFreshness.WINDOW_CHANGED].
     *  - لا عنصر مطابق للتسمية → [StepReviewFreshness.ELEMENT_GONE].
     *  - أكثر من عنصر مختلف بنفس التسمية بلا فهرس صالح → [StepReviewFreshness.AMBIGUOUS] (إعادة قراءة بدل تخمين).
     *  - العنصر نفسه في مكان جديد → [StepReviewFreshness.MOVED] (يُنفَّذ على موضعه الجديد).
     *  - كما هو → [StepReviewFreshness.FRESH].
     * العناصر المتراكبة/المتطابقة الموضع بنفس التسمية (صف + نصّه داخل نفس الحدود) عنصر واحد وليست غموضاً.
     */
    fun checkFreshness(
        target: ReviewTarget,
        snapshot: ScreenSnapshot,
        index: Int = -1,
        tolerancePx: Int = BOUNDS_TOLERANCE_PX
    ): StepReviewFreshnessResult {
        if (snapshot.packageName != target.packageName || snapshot.windowGeneration != target.windowGeneration) {
            return StepReviewFreshnessResult(
                StepReviewFreshness.WINDOW_CHANGED,
                target.copy(packageName = snapshot.packageName, windowGeneration = snapshot.windowGeneration)
            )
        }
        if (!target.hasBounds) return StepReviewFreshnessResult(StepReviewFreshness.FRESH, target)
        val key = labelKey(target.label)
        if (key.isEmpty()) return StepReviewFreshnessResult(StepReviewFreshness.FRESH, target)
        val byIndex = if (index >= 0) snapshot.findByIndex(index) else null
        val indexHit = byIndex?.takeIf { !it.isPassword && it.displayLabel.isNotBlank() && labelKey(it.displayLabel) == key }
        val el: UiElement = if (indexHit != null) {
            indexHit
        } else {
            val matches = distinctSameLabelElements(
                snapshot.elements.filter { !it.isPassword && it.displayLabel.isNotBlank() && labelKey(it.displayLabel) == key }
            )
            when (matches.size) {
                0 -> return StepReviewFreshnessResult(StepReviewFreshness.ELEMENT_GONE, null)
                1 -> matches[0]
                else -> return StepReviewFreshnessResult(StepReviewFreshness.AMBIGUOUS, target)
            }
        }
        val b = el.effectiveBounds
        val current = target.copy(left = b.left, top = b.top, right = b.right, bottom = b.bottom)
        val verdict = if (target.movedFrom(current, tolerancePx)) StepReviewFreshness.MOVED else StepReviewFreshness.FRESH
        return StepReviewFreshnessResult(verdict, current, resolvedIndex = el.index)
    }

    /**
     * إعادة توجيه الإجراء بعد موافقة المراجعة إلى العنصر/الموضع الجديد (خصوصاً عند [StepReviewFreshness.MOVED]):
     *  - [VlmAction.TapElement]: `index` ← [StepReviewFreshnessResult.resolvedIndex] (إن ≥ 0) و`label` ← تسمية الهدف إن كان فارغاً.
     *  - [VlmAction.LongPress]: إن كان موجّهاً بفهرس (`index >= 0`) يُحدَّث الفهرس والتسمية الفارغة؛ وإن كان بإحداثيات خام يُنقل إلى مركز الحدود الجديدة.
     *  - [VlmAction.Tap]: يُنقل `x, y` إلى مركز الحدود الجديدة (عند وجود حدود).
     * لا تُعاد التوجيه إلا عند MOVED (FRESH/غير المسموح وبلا حدود/غيرها يعيد نفس الإجراء بلا تغيير).
     */
    fun retargetActionAfterReview(action: VlmAction, check: StepReviewFreshnessResult): VlmAction {
        if (check.verdict != StepReviewFreshness.MOVED) return action
        val current = check.current ?: return action
        val resolvedIndex = check.resolvedIndex
        val labelForBlank = current.label
        return when (action) {
            is VlmAction.TapElement -> {
                val idx = if (resolvedIndex >= 0) resolvedIndex else action.index
                val lbl = action.label.ifBlank { labelForBlank }
                if (idx == action.index && lbl == action.label) action else action.copy(index = idx, label = lbl)
            }
            is VlmAction.LongPress -> {
                if (action.index >= 0) {
                    val idx = if (resolvedIndex >= 0) resolvedIndex else action.index
                    val lbl = action.label.ifBlank { labelForBlank }
                    if (idx == action.index && lbl == action.label) action else action.copy(index = idx, label = lbl)
                } else if (current.hasBounds) {
                    action.copy(
                        x = ((current.left + current.right) / 2).toFloat(),
                        y = ((current.top + current.bottom) / 2).toFloat()
                    )
                } else {
                    action
                }
            }
            is VlmAction.Tap -> if (current.hasBounds) {
                action.copy(
                    x = ((current.left + current.right) / 2).toFloat(),
                    y = ((current.top + current.bottom) / 2).toFloat()
                )
            } else {
                action
            }
            else -> action
        }
    }

    /** رسالة عربية لنتيجة فحص الطزاجة عند الموافقة (تُسجَّل في اللوج والـHistory عند الإلغاء/التحرّك). */
    fun freshnessMessage(verdict: StepReviewFreshness): String = when (verdict) {
        StepReviewFreshness.FRESH -> ""
        StepReviewFreshness.MOVED -> "تحرّك العنصر المستهدف — يُنفَّذ على موضعه الجديد"
        StepReviewFreshness.AMBIGUOUS -> "أكثر من عنصر بنفس التسمية — يُعاد قراءة الشاشة لاختيار عنصر محدد"
        StepReviewFreshness.ELEMENT_GONE -> invalidationMessage(StepReviewInvalidation.ELEMENT_GONE)
        StepReviewFreshness.WINDOW_CHANGED -> invalidationMessage(StepReviewInvalidation.WINDOW_CHANGED)
    }

    /** يدمج العناصر المتراكبة/المتطابقة الموضع (نفس المركز ±8px) في عنصر واحد حتى لا تُحتسب غموضاً. */
    private fun distinctSameLabelElements(matches: List<UiElement>): List<UiElement> {
        val distinct = ArrayList<UiElement>(matches.size)
        for (m in matches) {
            val b = m.effectiveBounds
            val cx = (b.left + b.right) / 2
            val cy = (b.top + b.bottom) / 2
            val sameSpot = distinct.any { d ->
                val db = d.effectiveBounds
                abs((db.left + db.right) / 2 - cx) <= BOUNDS_TOLERANCE_PX &&
                    abs((db.top + db.bottom) / 2 - cy) <= BOUNDS_TOLERANCE_PX
            }
            if (!sameSpot) distinct.add(m)
        }
        return distinct
    }

    /** مقارنة الهدف المرجعي بالهدف الحالي (بلا فحص المهلة): تغيّر نافذة/اختفاء/تحرّك. */
    fun targetChanged(target: ReviewTarget, current: ReviewTarget?): StepReviewInvalidation {
        if (current == null) return StepReviewInvalidation.ELEMENT_GONE
        if (current.packageName != target.packageName || current.windowGeneration != target.windowGeneration) {
            return StepReviewInvalidation.WINDOW_CHANGED
        }
        if (target.hasBounds && current.movedFrom(target, BOUNDS_TOLERANCE_PX)) {
            return StepReviewInvalidation.ELEMENT_MOVED
        }
        return StepReviewInvalidation.NONE
    }

    /** الإبطال الكامل: المهلة (25 ثانية) أو تغيّر النافذة/العنصر. */
    fun invalidate(target: ReviewTarget, nowMs: Long, deadlineMs: Long, current: ReviewTarget?): StepReviewInvalidation {
        if (nowMs >= deadlineMs) return StepReviewInvalidation.EXPIRED
        return targetChanged(target, current)
    }

    /** رسالة عربية لسبب الإبطال. */
    fun invalidationMessage(reason: StepReviewInvalidation): String = when (reason) {
        StepReviewInvalidation.EXPIRED -> "انتهت مهلة الموافقة (25 ثانية) — أُلغيت الخطوة"
        StepReviewInvalidation.WINDOW_CHANGED -> "تغيّرت النافذة النشطة/التطبيق — أُلغيت الموافقة"
        StepReviewInvalidation.ELEMENT_GONE -> "اختفى العنصر المستهدف من الشاشة — أُلغيت الموافقة"
        StepReviewInvalidation.ELEMENT_MOVED -> "تحرّك العنصر المستهدف — أُلغيت الموافقة"
        StepReviewInvalidation.NONE -> ""
    }

    private fun labelKey(raw: String): String = SPACES.replace(raw.trim().lowercase(), " ")

    private fun rectDistance(r: Rect, t: ReviewTarget): Long =
        abs(r.left - t.left).toLong() + abs(r.top - t.top) + abs(r.right - t.right) + abs(r.bottom - t.bottom)
}
