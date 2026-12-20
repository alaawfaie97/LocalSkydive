package com.localskydive.agent.overlay

import com.localskydive.agent.accessibility.ScreenSnapshot
import kotlin.math.abs

/**
 * Freedive Phase 2 — محرك مواضع بطاقة الإجابة العائمة (Kotlin نقي · قابل للاختبار بدون أندرويد).
 *
 * إعادة تكييف لـ `AnswerPlacement.kt` من مشروع LarryWg/freedive (رخصة MIT) داخل حزمة
 * `com.localskydive.agent.overlay`: يحسب أفضل موضع للبطاقة داخل المنطقة الآمنة فوق التطبيق
 * الحالي بحيث لا تغطي عنصر الـanchor (فهرس SoM [i]) ولا لوحة المفاتيح، وتفضّل عدم تغطية
 * العناصر المهمة (حقول التحرير/المحدَّد) والأزرار عند ازدحام الشاشة.
 */
data class AnswerBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun isEmpty(): Boolean = right <= left || bottom <= top

    /** مساحة التداخل بالبكسل المربع مع صندوق آخر (0 عند عدم التداخل). */
    fun overlap(other: AnswerBox): Int {
        val w = minOf(right, other.right) - maxOf(left, other.left)
        val h = minOf(bottom, other.bottom) - maxOf(top, other.top)
        return if (w > 0 && h > 0) w * h else 0
    }
}

object AnswerPlacementEngine {
    /** منطقة مهمة على الشاشة مع وزن يرفع تكلفة تغطيتها (أعلى = أهم). */
    data class Region(val box: AnswerBox, val weight: Int)

    const val DEFAULT_GAP_PX = 4
    const val WEIGHT_EDITOR_OR_SELECTED = 6
    const val WEIGHT_CLICKABLE = 3
    const val WEIGHT_PLAIN = 2

    /** حصر البطاقة داخل المنطقة الآمنة (مع تقليص الحجم إن تجاوز حدود المنطقة). */
    fun fit(area: AnswerBox, x: Int, y: Int, width: Int, height: Int): AnswerBox {
        val w = width.coerceIn(1, area.width.coerceAtLeast(1))
        val h = height.coerceIn(1, area.height.coerceAtLeast(1))
        val maxX = (area.right - w).coerceAtLeast(area.left)
        val maxY = (area.bottom - h).coerceAtLeast(area.top)
        val x0 = x.coerceIn(area.left, maxX)
        val y0 = y.coerceIn(area.top, maxY)
        return AnswerBox(x0, y0, x0 + w, y0 + h)
    }

    /**
     * تقليص المنطقة الآمنة لتفادي تغطية لوحة المفاتيح: تُختار أكبر مساحة متبقية
     * (فوق/تحت/يمين/يسار الكيبورد) تحقق الحد الأدنى للعرض والارتفاع، أو null إن لم يتبقَّ مكان.
     */
    fun clearOfKeyboard(area: AnswerBox, keyboard: AnswerBox, minWidth: Int, minHeight: Int): AnswerBox? {
        if (area.isEmpty()) return null
        if (area.overlap(keyboard) == 0) return area
        val candidates = listOf(
            AnswerBox(area.left, area.top, area.right, minOf(area.bottom, keyboard.top)),
            AnswerBox(area.left, maxOf(area.top, keyboard.bottom), area.right, area.bottom),
            AnswerBox(area.left, area.top, minOf(area.right, keyboard.left), area.bottom),
            AnswerBox(maxOf(area.left, keyboard.right), area.top, area.right, area.bottom)
        )
        return candidates
            .filter { it.width >= minWidth && it.height >= minHeight }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
    }

    /**
     * أقصى عرض متاح للبطاقة: إذا كان الـanchor في الوسط ولا يوجد فراغ رأسي كافٍ فوقه/تحته
     * (سيُغطّى جزئياً)، يُسمح بجانب أضيق (يمين/يسار العنصر) بدل تغطيته.
     */
    fun maxWidth(area: AnswerBox, anchor: AnswerBox?, minimum: Int, minHeight: Int, gap: Int): Int {
        if (anchor == null || anchor.isEmpty()) return area.width
        if (anchor.top - area.top >= minHeight + gap || area.bottom - anchor.bottom >= minHeight + gap) return area.width
        val side = maxOf(anchor.left - area.left, area.right - anchor.right) - gap
        return if (side in minimum..area.width) side else area.width
    }

    /** أقصى ارتفاع متاح للبطاقة عند وجود anchor: لا تغطيه إن كانت هناك مساحة فوقه أو تحته. */
    fun maxHeight(area: AnswerBox, anchor: AnswerBox?, width: Int, minimum: Int, gap: Int): Int {
        val areaHeight = area.height.coerceAtLeast(1)
        val floor = minimum.coerceIn(1, areaHeight)
        if (anchor == null || anchor.isEmpty()) return areaHeight
        if (anchor.left - area.left >= width + gap || area.right - anchor.right >= width + gap) return areaHeight
        val available = maxOf(anchor.top - area.top, area.bottom - anchor.bottom) - gap
        return available.coerceIn(floor, areaHeight)
    }

    /**
     * اختيار أفضل موضع للبطاقة (w×h) داخل [area]:
     *  1) يُفضّل عدم تغطية [anchor] مطلقاً (أقل تداخل بالبكسل) — فوقه أو تحته أو بجانبه.
     *  2) عند تساوي التداخل مع الـanchor يُقلَّل تداخل [regions] الموزون (حقل تحرير/زر/نص).
     *  3) مسح شبكي محدود (7×11 موضعاً) يضمن نتيجة حتمية حتى مع شجرة مزدحمة.
     */
    fun place(
        area: AnswerBox,
        width: Int,
        height: Int,
        anchor: AnswerBox? = null,
        regions: List<Region> = emptyList(),
        gap: Int = DEFAULT_GAP_PX
    ): AnswerBox {
        val w = width.coerceIn(1, area.width.coerceAtLeast(1))
        val h = height.coerceIn(1, area.height.coerceAtLeast(1))
        val safeAnchor = anchor?.takeUnless { it.isEmpty() }
        val targetX = (safeAnchor?.centerX ?: area.centerX) - w / 2
        val targetY = safeAnchor?.bottom?.plus(gap) ?: (area.top + (area.height - h) * 3 / 5)

        var best = fit(area, targetX, targetY, w, h)
        var leastCovered = Int.MAX_VALUE
        var cost = Double.POSITIVE_INFINITY
        val size = w.toDouble() * h
        val span = (area.width + area.height).coerceAtLeast(1).toDouble()

        fun tryAt(left: Int, top: Int) {
            val card = fit(area, left, top, w, h)
            val covered = safeAnchor?.overlap(card) ?: 0
            if (covered > leastCovered) return
            var score = (abs(card.left - targetX) + abs(card.top - targetY)) * 0.04 / span
            for (region in regions) {
                if (covered == leastCovered && score >= cost) return
                val overlap = card.overlap(region.box)
                if (overlap > 0) {
                    val regionSize = region.box.width.toDouble() * region.box.height
                    score += region.weight * overlap.toDouble() / minOf(size, regionSize).coerceAtLeast(1.0)
                }
            }
            if (covered < leastCovered || score < cost) {
                leastCovered = covered
                best = card
                cost = score
            }
        }

        if (safeAnchor != null) {
            tryAt(targetX, safeAnchor.bottom + gap)
            tryAt(targetX, safeAnchor.top - gap - h)
            tryAt(safeAnchor.left - gap - w, safeAnchor.centerY - h / 2)
            tryAt(safeAnchor.right + gap, safeAnchor.centerY - h / 2)
        }
        // البحث المحدود: 7 أعمدة × 11 صفوف (حتمي وسريع)
        for (col in 0..6) {
            for (row in 0..10) {
                tryAt(area.left + (area.width - w) * col / 6, area.top + (area.height - h) * row / 10)
            }
        }
        return best
    }

    /** صندوق العنصر [anchorIndex] من لقطة الشاشة (أو null إن كان الفهرس غير صالح/صفر المساحة). */
    fun anchorBox(snapshot: ScreenSnapshot?, anchorIndex: Int): AnswerBox? {
        if (snapshot == null || anchorIndex < 0) return null
        val el = snapshot.findByIndex(anchorIndex) ?: return null
        val b = el.bounds
        if (b.right <= b.left || b.bottom <= b.top) return null
        return AnswerBox(b.left, b.top, b.right, b.bottom)
    }

    /** مناطق الشاشة المهمة مع أوزانها (يُستثنى scrollable والـanchor نفسه). */
    fun regionsFor(snapshot: ScreenSnapshot?, anchor: AnswerBox?): List<Region> {
        if (snapshot == null) return emptyList()
        val out = ArrayList<Region>()
        for (el in snapshot.elements) {
            if (el.scrollable) continue
            val b = el.bounds
            if (b.right <= b.left || b.bottom <= b.top) continue
            val box = AnswerBox(b.left, b.top, b.right, b.bottom)
            if (anchor != null && box == anchor) continue
            val weight = when {
                el.isSelected || el.editable -> WEIGHT_EDITOR_OR_SELECTED
                el.clickable || el.isChecked -> WEIGHT_CLICKABLE
                else -> WEIGHT_PLAIN
            }
            out.add(Region(box, weight))
        }
        return out
    }
}

/**
 * سياق «اسأل متابعة…» لبطاقة الإجابة (نقي — قابل للاختبار):
 * يحتفظ فقط بآخر سؤال/إجابة مع بصمة الموديل وقت عرض البطاقة. يُمسح عند إغلاق
 * البطاقة أو عند أي محاولة متابعة بعد تغيّر الموديل/المزوّد (بصمة مختلفة).
 */
object AnswerFollowUpContext {
    const val MAX_QUESTION_CHARS = 300
    const val MAX_ANSWER_CHARS = 1200

    private var question: String = ""
    private var answer: String = ""
    private var signature: String = ""

    fun remember(question: String, answer: String, modelSignature: String) {
        this.question = question.trim().take(MAX_QUESTION_CHARS)
        this.answer = answer.trim().take(MAX_ANSWER_CHARS)
        this.signature = modelSignature
    }

    fun clear() {
        question = ""
        answer = ""
        signature = ""
    }

    fun isActive(): Boolean = answer.isNotBlank()

    fun signature(): String = signature

    /**
     * يبني بلوك السياق المُمرَّر لطلب المتابعة (سؤال/إجابة السابق فقط) إذا كانت البطاقة
     * ما زالت فعّالة وبنفس الموديل؛ وإن تغيّر الموديل يُنظَّف السياق ويعيد null.
     */
    fun buildPrompt(currentModelSignature: String): String? {
        if (answer.isBlank()) return null
        if (signature != currentModelSignature) {
            clear()
            return null
        }
        val q = question.ifBlank { "(غير متوفر)" }
        return "Floating answer-card follow-up: the user typed a follow-up question about the PREVIOUS answer. " +
            "Use ONLY this previous question/answer as context (plus the live screen if needed) — do not assume older topics.\n" +
            "Previous question: \"$q\"\n" +
            "Previous answer: \"$answer\""
    }
}
