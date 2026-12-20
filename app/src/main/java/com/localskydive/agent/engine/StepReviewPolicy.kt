package com.localskydive.agent.engine

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import kotlin.math.abs

/**
 * Freedive Phase 3 — وضع مراجعة الخطوة قبل التنفيذ (مبني على ControlPlan.kt / ControlStep.kt من LarryWg/freedive · MIT).
 *
 *  - QUICK (الافتراضي): مراجعة التعديلات/الكتابة/السحب والضغط المطوّل فقط
 *    (type · drag · draw_path(s) · draw_shape · long_press · press_key للحذف/المسح).
 *  - STRICT: مراجعة كل خطوة تفاعلية تُغيّر تطبيقاً آخر قبل تنفيذها
 *    (tap_element · tap · long_press · drag · draw_* · type · press_key · scroll · scroll_to_text · back · home).
 *  - الخطوات المعلوماتية البحتة (find_element · zoom_inspect · annotate · announce · point_to_element) لا تُراجَع أبداً.
 *  - «سماح مرة واحدة» = موافقة لخطوة واحدة فقط، وتُبطَل تلقائياً إذا تغيّر التطبيق/النافذة أو اختفى العنصر
 *    المستهدف أو تحرّك (أكثر من 8px) أو انتهت مهلة 25 ثانية (ControlScreen.canContinue).
 */
enum class StepReviewMode(val id: String) {
    /** مراجعة التعديلات/الكتابة/السحب والضغط المطوّل فقط (الافتراضي). */
    QUICK("quick"),

    /** مراجعة كل خطوة تفاعلية قبل التنفيذ. */
    STRICT("strict");

    companion object {
        fun fromId(raw: String?): StepReviewMode =
            if (raw?.trim()?.lowercase() == STRICT.id) STRICT else QUICK
    }
}

/** سبب إبطال موافقة «سماح مرة واحدة». */
enum class StepReviewInvalidation { NONE, EXPIRED, WINDOW_CHANGED, ELEMENT_GONE, ELEMENT_MOVED }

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

    /** نوع الإجراء (كما تُمرَّر لـ[requiresReview]) من [VlmAction]؛ نص فارغ للإجراءات غير المدرجة. */
    fun kindOf(action: VlmAction): String = when (action) {
        is VlmAction.TapElement -> "tap_element"
        is VlmAction.Tap -> "tap"
        is VlmAction.LongPress -> "long_press"
        is VlmAction.Drag -> "drag"
        is VlmAction.Type -> "type"
        is VlmAction.PressKey -> "press_key"
        is VlmAction.Scroll -> "scroll"
        is VlmAction.ScrollToText -> "scroll_to_text"
        is VlmAction.Back -> "back"
        is VlmAction.Home -> "home"
        else -> ""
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
        else -> ""
    }

    /** فهرس العنصر المستهدف (SoM) إن كان الإجراء موجّهاً لفهرس — وإلا -1. */
    fun targetIndexOf(action: VlmAction): Int = when (action) {
        is VlmAction.TapElement -> action.index
        is VlmAction.LongPress -> action.index
        else -> -1
    }

    /** هل تستوجب هذه الخطوة مراجعةً قبل التنفيذ حسب [mode]؟ */
    fun requiresReview(mode: StepReviewMode, actionKind: String, detail: String = ""): Boolean {
        val kind = actionKind.trim().lowercase()
        if (kind.isEmpty()) return false
        return when (mode) {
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
     *  - بدون حدود (بلا عنصر) → يعيد [target] نفسه ما دام التطبيق/النافذة كما هما.
     */
    fun findCurrentTarget(target: ReviewTarget, snapshot: ScreenSnapshot, index: Int = -1): ReviewTarget? {
        if (snapshot.packageName != target.packageName || snapshot.windowGeneration != target.windowGeneration) {
            return target.copy(packageName = snapshot.packageName, windowGeneration = snapshot.windowGeneration)
        }
        if (!target.hasBounds) return target
        val key = labelKey(target.label)
        val byIndex = if (index >= 0) snapshot.findByIndex(index) else null
        val indexHit = byIndex?.takeIf {
            key.isNotEmpty() && !it.isPassword && it.displayLabel.isNotBlank() && labelKey(it.displayLabel) == key
        }
        val el = indexHit ?: if (key.isEmpty()) null else snapshot.elements
            .filter { !it.isPassword && it.displayLabel.isNotBlank() && labelKey(it.displayLabel) == key }
            .minByOrNull { rectDistance(it.effectiveBounds, target) }
        if (el == null) return null
        val b = el.effectiveBounds
        return target.copy(left = b.left, top = b.top, right = b.right, bottom = b.bottom)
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
