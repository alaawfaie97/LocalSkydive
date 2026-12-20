package com.localskydive.agent.ink

import kotlin.math.hypot

/**
 * Freedive Phase 5 — الرسم الحي بالبث (Pip Ink)
 * مبني على `InkDrawing.kt` من مشروع LarryWg/freedive (رخصة MIT) وأعيد تكييفه داخل
 * `com.localskydive.agent.ink` كـ**Kotlin نقي قابل للاختبار** (بلا أي تبعية على android.*).
 *
 * - [InkPoint]: نقطة على صفحة معيارية 100×100.
 * - [InkStroke]: ضربة قلم واحدة = لون (0..7) + عرض (1..8) + نقاط (2..64)؛ `closed` عند إغلاق الكنتور
 *   بإعادة النقطة الأولى؛ [trace] يحوّل النقاط لمنحنيات Cubic Bézier بمماسّ ناعم (bisector) لتسييل الرسم.
 * - [InkDrawing]: صفحة رسم كاملة (1..64 ضربة · ≤768 نقطة) مع مُحقِّق صارم يرفض أي ضربة خارجة عن
 *   الحدود (لون/عرض/إحداثيات/طول صف) — تُستخدم نفس الحدود للبث المباشر وللتحليل النهائي.
 */
data class InkPoint(val x: Int, val y: Int)

data class InkStroke(val colorIndex: Int, val width: Int, val points: List<InkPoint>) {
    /** كنوتر مغلق: النقطة الأخيرة تساوي الأولى (يتطلب >3 نقاط). */
    val closed: Boolean get() = points.size > 3 && points.first() == points.last()

    // The tangent bisects the two pen directions, even at uneven point spacing.
    fun trace(cubic: (Float, Float, Float, Float, Float, Float) -> Unit) {
        fun distance(a: InkPoint, b: InkPoint) = hypot((b.x - a.x).toFloat(), (b.y - a.y).toFloat())
        fun control(v: Int, offset: Float) = (v + offset).coerceIn(0f, 100f)
        val last = points.lastIndex
        for (i in 0 until last) {
            val a = points[i]
            val b = points[i + 1]
            val length = distance(a, b)
            if (length == 0f) continue
            val before = points.getOrNull(i - 1) ?: if (closed) points[last - 1] else a
            val after = points.getOrNull(i + 2) ?: if (closed) points[1] else b
            val incoming = length / distance(before, a).coerceAtLeast(1f)
            val outgoing = length / distance(b, after).coerceAtLeast(1f)
            val dx = b.x - a.x
            val dy = b.y - a.y
            cubic(
                control(a.x, (dx + (a.x - before.x) * incoming) / 6f),
                control(a.y, (dy + (a.y - before.y) * incoming) / 6f),
                control(b.x, -(dx + (after.x - b.x) * outgoing) / 6f),
                control(b.y, -(dy + (after.y - b.y) * outgoing) / 6f),
                b.x.toFloat(), b.y.toFloat()
            )
        }
    }
}

/** كل صف = ضربة قلم واحدة (pen-down) على صفحة 100×100 بترتيب الرسم: `[color, width, x1, y1, x2, y2, ...]`. */
class InkDrawing private constructor(val strokes: List<InkStroke>) {
    val strokeCount: Int get() = strokes.size
    val pointCount: Int get() = strokes.sumOf { it.points.size }

    /**
     * هل تطابق الضربات [preview] (من بث SSE) بداية هذا الرسم النهائي بالضبط؟
     * يُستخدم لاستكمال نفس صفحة الرسم بدل إعادة الرسم من الصفر — أي اختلاف يُرفض.
     */
    fun matchesPreview(preview: List<InkStroke>): Boolean =
        preview.size <= strokes.size && preview.indices.all { preview[it] == strokes[it] }

    // Apply the same row and page limits to previews and final drawings.
    class Builder {
        private val strokes = mutableListOf<InkStroke>()
        private var total = 0

        /** الضربات المقبولة حتى الآن (للبث المباشر). */
        val preview: List<InkStroke> get() = strokes.toList()

        fun add(row: List<Int>): InkStroke? {
            if (strokes.size >= InkDrawing.MAX_STROKES) return null
            if (row.size !in InkDrawing.MIN_ROW..InkDrawing.MAX_ROW || row.size % 2 != 0) return null
            if (row[0] !in 0..InkDrawing.MAX_COLOR_INDEX || row[1] !in InkDrawing.MIN_WIDTH..InkDrawing.MAX_WIDTH) return null
            val pointCount = (row.size - 2) / 2
            if (total + pointCount > InkDrawing.MAX_POINTS) return null
            val points = (2 until row.size step 2).map { i ->
                if (row[i] !in InkDrawing.MIN_COORD..InkDrawing.MAX_COORD ||
                    row[i + 1] !in InkDrawing.MIN_COORD..InkDrawing.MAX_COORD
                ) return null
                InkPoint(row[i], row[i + 1])
            }
            total += points.size
            return InkStroke(row[0], row[1], points).also { strokes.add(it) }
        }

        fun finish(): InkDrawing? = if (strokes.isEmpty()) null else InkDrawing(strokes.toList())
    }

    companion object {
        const val MAX_STROKES = 64
        const val MAX_POINTS = 768
        const val MAX_POINTS_PER_STROKE = 64
        const val MAX_ROW = 2 + 2 * MAX_POINTS_PER_STROKE
        const val MIN_ROW = 2 + 2 * 2
        const val COLOR_COUNT = 8
        const val MAX_COLOR_INDEX = COLOR_COUNT - 1
        const val MIN_WIDTH = 1
        const val MAX_WIDTH = 8
        const val MIN_COORD = 0
        const val MAX_COORD = 100

        /** لوحة الألوان الثمانية (ARGB) بنفس ترتيب Freedive: حبر · مرجاني · ذهبي · أخضر · أزرق · بنفسجي · وردي · أبيض. */
        val COLORS: IntArray = intArrayOf(
            0xFF352737.toInt(), 0xFFF75D38.toInt(), 0xFFED9E1B.toInt(), 0xFF269C78.toInt(),
            0xFF387BDC.toInt(), 0xFF8D59CF.toInt(), 0xFFEA5684.toInt(), 0xFFFFFFFF.toInt()
        )

        /** رسم كامل من صفوف صحيحة — أي صف غير صالح يُسقط الرسم كله (رفض الرسم المبتور/الخارج). */
        fun from(rows: List<List<Int>>): InkDrawing? {
            if (rows.isEmpty()) return null
            val drawing = Builder()
            for (row in rows) drawing.add(row) ?: return null
            return drawing.finish()
        }
    }
}
