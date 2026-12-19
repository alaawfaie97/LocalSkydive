package com.localskydive.agent.accessibility

import kotlin.math.abs

/** عنصر خفيف لترتيب القراءة (بلا اعتماد أندرويد). */
data class ReadingItem(
    val index: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val label: String = ""
)

data class MergedLine(
    val indices: List<Int>,
    val label: String
)

/**
 * v2.1.0 — ترتيب القراءة عربي/إنجليزي + دمج النصوص المكسّرة على نفس السطر.
 *
 * الشجرة (Accessibility) تصل عادة بترتيب العمق لا بترتيب القراءة، وهذا يربك الموديل في
 * Compose/WebView وتطبيقات المحادثة العربية (RTL): «سطر واحد تقطّع لعدة عقد متناثرة».
 * - [sort]: يرتّب حسب قطاع السطر (y) ثم x صاعداً للإنجليزية أو نازلاً للعربية.
 * - [coalesceSameLine]: يدمج العقد المتجاورة على نفس السطر في تسمية واحدة (لجامع القوائم/OCR).
 */
object ReadingOrder {

    fun isRtlChar(c: Char): Boolean = when (c.code) {
        in 0x0590..0x08FF -> true   // Hebrew + Arabic + Syriac... + Arabic Extended
        in 0xFB1D..0xFDFF -> true   // Arabic presentation forms A
        in 0xFE70..0xFEFF -> true   // Arabic presentation forms B
        else -> false
    }

    fun isStrongLtrChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c.code in 0x00C0..0x02AF

    /** true إن كان أول حرف قوي (من الاتجاهين) عربياً/عبرانياً؛ الافتراضي LTR. */
    fun isRtlText(text: String): Boolean {
        for (c in text) {
            if (isRtlChar(c)) return true
            if (isStrongLtrChar(c)) return false
        }
        return false
    }

    /** يكتشف اتجاه الصفحة من أول 8 تسميات غير فارغة (أول حرف قوي يحسم). */
    fun detectRtl(labels: Sequence<String>): Boolean {
        var seen = 0
        for (raw in labels) {
            if (raw.isBlank()) continue
            for (c in raw) {
                if (isRtlChar(c)) return true
                if (isStrongLtrChar(c)) return false
            }
            seen++
            if (seen >= 8) break
        }
        return false
    }

    private fun rowOf(item: ReadingItem): Int = (item.top + item.bottom) / 2
    private fun heightOf(item: ReadingItem): Int = (item.bottom - item.top).coerceAtLeast(1)

    private fun sameLine(a: ReadingItem, b: ReadingItem): Boolean {
        val minH = minOf(heightOf(a), heightOf(b))
        val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (overlap * 10 >= minH * 6) return true
        return abs(rowOf(a) - rowOf(b)) <= minH / 2
    }

    /** يرتّب العناصر بترتيب القراءة: أسطر من الأعلى للأسفل، وداخل السطر LTR (x صاعد) أو RTL (x نازل). */
    fun sort(items: List<ReadingItem>, rtl: Boolean = false): List<ReadingItem> {
        if (items.size <= 1) return items
        val byTop = items.sortedWith(compareBy<ReadingItem> { it.top }.thenBy { it.left })
        val lines = ArrayList<MutableList<ReadingItem>>()
        for (item in byTop) {
            val li = lines.size - 1
            if (li >= 0 && sameLine(lines[li].first(), item)) {
                lines[li].add(item)
            } else {
                lines.add(mutableListOf(item))
            }
        }
        val out = ArrayList<ReadingItem>(items.size)
        for (line in lines) {
            out.addAll(
                line.sortedWith(
                    if (rtl) compareByDescending<ReadingItem> { it.right }.thenByDescending { it.left }
                    else compareBy<ReadingItem> { it.left }.thenBy { it.right }
                )
            )
        }
        return out
    }

    /**
     * يدمج العقد المتجاورة أفقياً على نفس السطر (فرجة ≤ maxGapPx) في [MergedLine] واحدة
     * تحمل كل الفهارس والتسميات بترتيب القراءة (LTR أو RTL). تُستخدم في «جامع القوائم» لبناء اسم كل صف.
     */
    fun coalesceSameLine(items: List<ReadingItem>, maxGapPx: Int = 28, rtl: Boolean = false): List<MergedLine> {
        if (items.isEmpty()) return emptyList()
        val sorted = sort(items, rtl)
        val out = ArrayList<MergedLine>()
        val cur = ArrayList<ReadingItem>()
        fun flush() {
            if (cur.isEmpty()) return
            // يدمج الصف بترتيب القراءة مع تجاهل الكلمات المكرّرة (حاوية + أبناؤها قد يحملون نفس النص).
            val seenTokens = HashSet<String>()
            val mergedTokens = ArrayList<String>()
            for (item in cur) {
                val t = item.label.trim()
                if (t.isBlank()) continue
                for (tok in t.split(Regex("\\s+")).filter { it.isNotBlank() }) {
                    val key = tok.lowercase()
                    if (seenTokens.add(key)) mergedTokens.add(tok)
                }
            }
            out.add(MergedLine(cur.map { it.index }, mergedTokens.joinToString(" ")))
            cur.clear()
        }
        for (item in sorted) {
            val last = cur.lastOrNull()
            if (last != null) {
                val sameRow = sameLine(last, item)
                // فرجة أفقية مطلقة بصرف النظر عن اتجاه القراءة.
                val gap = maxOf(item.left - last.right, last.left - item.right)
                if (!sameRow || gap > maxGapPx) flush()
            }
            cur.add(item)
        }
        flush()
        return out
    }
}
