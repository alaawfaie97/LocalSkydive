package com.localskydive.agent.ink

import kotlin.math.hypot

/**
 * Freedive Phase 5 — الرسم الحي بالبث (Pip Ink)
 * مبني على `InkDrawing.kt` من مشروع LarryWg/freedive (رخصة MIT) وأعيد تكييفه داخل
 * `com.localskydive.agent.ink` كـ**Kotlin نقي قابل للاختبار** (بلا أي تبعية على android.*).
 *
 * - [InkPoint]: نقطة على صفحة معيارية 100×100 — في النمطين الافتراضي/العريض وحدات صحيحة 0..100، وفي نمط
 *   «دقيق/تفصيلي» (v2.1.5) أعشار 0.0..100.0 (0..1000) لدقة إحداثيات أعلى.
 * - [InkStroke]: ضربة قلم واحدة = لون + عرض + نقاط (2..حد النمط)؛ [coordScale] = 100 للنمطين الافتراضي/العريض
 *   أو 1000 للدقيق (يحدد كيف تُفسَّر الإحداثيات عند الرسم)؛ `closed` عند إغلاق الكنتور بإعادة النقطة الأولى؛
 *   [trace] يحوّل النقاط لمنحنيات Cubic Bézier بمماسّ ناعم (bisector) لتسييل الرسم.
 * - [InkDrawing]: صفحة رسم كاملة (نمط [InkStyle] · 1..حد الضربات · ≤حد النقاط) مع مُحقِّق صارم يرفض أي ضربة
 *   خارجة عن حدود النمط (لون/عرض/إحداثيات/طول صف) — تُستخدم نفس الحدود للبث المباشر وللتحليل النهائي.
 *   حدود النمط الافتراضي (64 ضربة · 768 نقطة · 64 نقطة/ضربة · 8 ألوان · 0..100) محفوظة كما هي حرفياً.
 */
data class InkPoint(val x: Int, val y: Int)

data class InkStroke(
    val colorIndex: Int,
    val width: Int,
    val points: List<InkPoint>,
    /** مجال الإحداثيات: [InkDrawing.COORD_SCALE_DEFAULT] (0..100) أو [InkDrawing.COORD_SCALE_FINE] (أعشار 0..1000). */
    val coordScale: Int = InkDrawing.COORD_SCALE_DEFAULT
) {
    /** كنوتر مغلق: النقطة الأخيرة تساوي الأولى (يتطلب >3 نقاط). */
    val closed: Boolean get() = points.size > 3 && points.first() == points.last()

    // The tangent bisects the two pen directions, even at uneven point spacing.
    fun trace(cubic: (Float, Float, Float, Float, Float, Float) -> Unit) = trace(coordScale, cubic)

    /** نسخة واعية بمجال الإحداثيات — الحد الأعلى لضبط نقاط التحكّم هو [maxCoord] (100 أو 1000). */
    fun trace(maxCoord: Int, cubic: (Float, Float, Float, Float, Float, Float) -> Unit) {
        fun distance(a: InkPoint, b: InkPoint) = hypot((b.x - a.x).toFloat(), (b.y - a.y).toFloat())
        fun control(v: Int, offset: Float) = (v + offset).coerceIn(0f, maxCoord.toFloat())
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
                b.x.toFloat(),
                b.y.toFloat()
            )
        }
    }
}

/** كل صف = ضربة قلم واحدة (pen-down) على صفحة 100×100 بترتيب الرسم: `[color, width, x1, y1, x2, y2, ...]`. */
class InkDrawing private constructor(
    val strokes: List<InkStroke>,
    val style: InkStyle = InkStyle.DEFAULT
) {
    val strokeCount: Int get() = strokes.size
    val pointCount: Int get() = strokes.sumOf { it.points.size }

    /**
     * هل تطابق الضربات [preview] (من بث SSE) بداية هذا الرسم النهائي بالضبط؟
     * يُستخدم لاستكمال نفس صفحة الرسم بدل إعادة الرسم من الصفر — أي اختلاف يُرفض.
     */
    fun matchesPreview(preview: List<InkStroke>): Boolean =
        preview.size <= strokes.size && preview.indices.all { preview[it] == strokes[it] }

    // Apply the same row and page limits to previews and final drawings.
    class Builder(private val style: InkStyle = InkStyle.DEFAULT) {
        private val strokes = mutableListOf<InkStroke>()
        private var total = 0

        /** الضربات المقبولة حتى الآن (للبث المباشر). */
        val preview: List<InkStroke> get() = strokes.toList()

        fun add(row: List<Int>): InkStroke? {
            if (strokes.size >= style.maxStrokes) return null
            if (row.size !in InkDrawing.MIN_ROW..style.maxRow || row.size % 2 != 0) return null
            if (row[0] !in 0..style.maxColorIndex || row[1] !in style.minWidth..style.maxWidth) return null
            val pointCount = (row.size - 2) / 2
            if (total + pointCount > style.maxPoints) return null
            val points = (2 until row.size step 2).map { i ->
                if (row[i] !in InkDrawing.MIN_COORD..style.maxCoord ||
                    row[i + 1] !in InkDrawing.MIN_COORD..style.maxCoord
                ) return null
                InkPoint(row[i], row[i + 1])
            }
            total += points.size
            return InkStroke(row[0], row[1], points, style.coordScale).also { strokes.add(it) }
        }

        fun finish(): InkDrawing? = if (strokes.isEmpty()) null else InkDrawing(strokes.toList(), style)
    }

    companion object {
        // حدود النمط الافتراضي (DEFAULT) — محفوظة حرفياً للتوافق الخلفي والاختبارات القائمة.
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

        /** مجال إحداثيات النمط الافتراضي/العريض (وحدات صحيحة 0..100). */
        const val COORD_SCALE_DEFAULT = 100

        /** مجال إحداثيات نمط «دقيق/تفصيلي» (أعشار 0.0..100.0 — دقة 0.1). */
        const val COORD_SCALE_FINE = 1000

        /** لوحة الألوان الثمانية الأساسية (ARGB) بنفس ترتيب Freedive: حبر · مرجاني · ذهبي · أخضر · أزرق · بنفسجي · وردي · أبيض. */
        val COLORS: IntArray = intArrayOf(
            0xFF352737.toInt(), 0xFFF75D38.toInt(), 0xFFED9E1B.toInt(), 0xFF269C78.toInt(),
            0xFF387BDC.toInt(), 0xFF8D59CF.toInt(), 0xFFEA5684.toInt(), 0xFFFFFFFF.toInt()
        )

        /** v2.1.5 — ألوان إضافية لنمط «دقيق/تفصيلي» فقط (الفهارس 8..11): بشرة · بني · رمادي · سماوي (لا تغيّر ترتيب 0..7). */
        val FINE_EXTRA_COLORS: IntArray = intArrayOf(
            0xFFE8B58C.toInt(), // 8 بشرة
            0xFF8B5E3C.toInt(), // 9 بني
            0xFF8A94A6.toInt(), // 10 رمادي
            0xFF35B9D6.toInt()  // 11 سماوي
        )

        /** كل الألوان بترتيب الفهارس: 0..7 الأساسية ثم 8..11 الإضافية. */
        val ALL_COLORS: IntArray get() = COLORS + FINE_EXTRA_COLORS

        /** لون الفهرس المطلوب (0..11) — خارج المجال يرجع آخر لون أساسي (نفس السلوك القديم). */
        fun colorAt(index: Int): Int = when {
            index in COLORS.indices -> COLORS[index]
            index - COLORS.size in FINE_EXTRA_COLORS.indices -> FINE_EXTRA_COLORS[index - COLORS.size]
            else -> COLORS[COLORS.lastIndex]
        }

        /**
         * v2.1.5 — معامل سماحية القلم (nib) بالوحدة المعيارية 0..100:
         * - الافتراضي/العريض: `0.24 + 0.17 × العرض` (كما كان حرفياً).
         * - «دقيق/تفصيلي»: العروض 1..3 أنحف — `0.11 + 0.10 × العرض` (≈ نصف السمك) — والعروض 4..8 كما هي.
         */
        fun nibFactor(width: Int, coordScale: Int): Float =
            if (coordScale == COORD_SCALE_FINE && width <= 3) 0.11f + 0.10f * width
            else 0.24f + 0.17f * width

        /** رسم كامل من صفوف بوحدات النمط [style] — أي صف غير صالح يُسقط الرسم كله (رفض الرسم المبتور/الخارج). */
        fun from(rows: List<List<Int>>, style: InkStyle = InkStyle.DEFAULT): InkDrawing? {
            if (rows.isEmpty()) return null
            val drawing = Builder(style)
            for (row in rows) drawing.add(row) ?: return null
            return drawing.finish()
        }
    }
}
