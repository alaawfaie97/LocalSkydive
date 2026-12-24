package com.localskydive.agent.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * v2.1.0 — مكتبة أشكال الرسم (Drawing Presets) — إحداثيات 0..1000 (نفس فضاء أوامر الرسم).
 *
 * ليست ماكرو واجهة ولا إحداثيات شاشة: هي **إيماءات كانفس** (مسارات متصلة) يختار النموذج
 * استخدامها بنفسه عبر `draw_shape` (مثل `draw_shape(name="whale", cx=500, cy=500, scale=0.2)`)،
 * فتُنفَّذ كسلسلة `swipePath` على شاشة الرسم الحالية. كل المسارات مغلقة/ضمن الحدود 0..1000
 * وبعدد نقاط مسموح (2..200 لكل مسار، ≤30 مسارًا).
 */
object DrawingPresets {

    const val MIN_SCALE = 0.05f
    const val MAX_SCALE = 0.60f
    const val DEFAULT_SCALE = 0.22f

    const val MIN_PATH_POINTS = 2
    const val MAX_PATH_POINTS = 200
    const val MAX_PATHS = 30

    const val MIN_DURATION_MS = 200L
    const val MAX_DURATION_MS = 3000L
    const val DEFAULT_DURATION_MS = 650L

    /** توحيد أسماء الأشكال (عربي/إنجليزي) إلى whale | star | heart. */
    fun normalizeShapeName(raw: String): String {
        val n = raw.trim().lowercase()
        return when {
            n.contains("whale") || n.contains("حوت") || n.contains("سمك") || n.contains("سمكة") || n.contains("دولفين") -> "whale"
            n.contains("star") || n.contains("نجم") || n.contains("نجمة") || n.contains("نجمه") || n.contains("نجوم") -> "star"
            n.contains("heart") || n.contains("قلب") -> "heart"
            else -> n
        }
    }

    fun clampScale(scale: Float): Float =
        if (scale.isNaN() || scale <= 0f) DEFAULT_SCALE else scale.coerceIn(MIN_SCALE, MAX_SCALE)

    fun clampDuration(ms: Long): Long =
        if (ms <= 0L) DEFAULT_DURATION_MS else ms.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

    /** يحوّل نقطة معيارية (nx,ny) حول (cx,cy) بمقياس scale إلى إحداثيات 0..1000. */
    private fun point(cx: Float, cy: Float, nx: Float, ny: Float, scale: Float): Pair<Float, Float> {
        val half = clampScale(scale) * 500f
        val x = (cx + nx * half).coerceIn(0f, 1000f)
        val y = (cy + ny * half).coerceIn(0f, 1000f)
        return x to y
    }

    /** نجمة خمسة رؤوس — مسار مغلق من 10 نقاط متناوبة (خارجية/داخلية) + العودة للبداية. */
    fun star(cx: Float, cy: Float, scale: Float = DEFAULT_SCALE): List<List<Pair<Float, Float>>> {
        val pts = ArrayList<Pair<Float, Float>>(11)
        for (i in 0 until 10) {
            val radius = if (i % 2 == 0) 1f else 0.40f
            val angle = (-PI / 2.0) + i * (PI / 5.0)
            pts.add(
                point(
                    cx, cy,
                    (cos(angle) * radius).toFloat(),
                    (sin(angle) * radius).toFloat(),
                    scale
                )
            )
        }
        pts.add(pts.first())
        return listOf(pts)
    }

    /** قلب — منحنى بارامتري مغلق (33 نقطة). */
    fun heart(cx: Float, cy: Float, scale: Float = DEFAULT_SCALE): List<List<Pair<Float, Float>>> {
        val pts = ArrayList<Pair<Float, Float>>(33)
        for (i in 0..32) {
            val t = (i / 32.0) * 2.0 * PI
            val hx = 16.0 * sin(t) * sin(t) * sin(t)
            val hy = -(13.0 * cos(t) - 5.0 * cos(2.0 * t) - 2.0 * cos(3.0 * t) - cos(4.0 * t))
            pts.add(point(cx, cy, (hx / 17.0).toFloat(), (hy / 17.0).toFloat(), scale))
        }
        return listOf(pts)
    }

    /**
     * حوت: جسم بيضاوي مغلق + ذيل + عين (نقطة) + نافورة ماء فوق الرأس (خط عمودي + رشّتان).
     * 6 مسارات — كلها إيماءات pen على الكانفس.
     */
    fun whale(cx: Float, cy: Float, scale: Float = DEFAULT_SCALE): List<List<Pair<Float, Float>>> {
        val paths = ArrayList<List<Pair<Float, Float>>>()

        // 1) الجسم: بيضاوي مغلق (16 نقطة + العودة للبداية)
        val body = ArrayList<Pair<Float, Float>>(17)
        for (i in 0 until 16) {
            val angle = (i / 16.0) * 2.0 * PI
            body.add(
                point(
                    cx, cy,
                    (cos(angle) * 0.85 - 0.10).toFloat(),
                    (sin(angle) * 0.42).toFloat(),
                    scale
                )
            )
        }
        body.add(body.first())
        paths.add(body)

        // 2) الذيل: من الطرف الأيمن للجسم إلى أعلى/أسفل (زعنفتان)
        paths.add(
            listOf(
                point(cx, cy, 0.72f, -0.04f, scale),
                point(cx, cy, 1.05f, -0.42f, scale),
                point(cx, cy, 0.86f, 0.02f, scale),
                point(cx, cy, 1.05f, 0.42f, scale)
            )
        )

        // 3) العين: نقطة قصيرة قرب مقدمة الرأس
        paths.add(
            listOf(
                point(cx, cy, -0.55f, -0.08f, scale),
                point(cx, cy, -0.51f, -0.05f, scale)
            )
        )

        // 4) نافورة الماء: خط عمودي فوق الرأس + رشّتان
        paths.add(
            listOf(
                point(cx, cy, -0.25f, -0.40f, scale),
                point(cx, cy, -0.25f, -0.75f, scale)
            )
        )
        paths.add(
            listOf(
                point(cx, cy, -0.25f, -0.75f, scale),
                point(cx, cy, -0.44f, -0.92f, scale)
            )
        )
        paths.add(
            listOf(
                point(cx, cy, -0.25f, -0.75f, scale),
                point(cx, cy, -0.06f, -0.92f, scale)
            )
        )
        return paths
    }

    /** يُرجع مسارات الشكل المطلوب بإحداثيات 0..1000، أو null إن كان الاسم غير معروف. */
    fun pathsFor(name: String, cx: Float, cy: Float, scale: Float = DEFAULT_SCALE): List<List<Pair<Float, Float>>>? =
        when (normalizeShapeName(name)) {
            "whale" -> whale(cx, cy, scale)
            "star" -> star(cx, cy, scale)
            "heart" -> heart(cx, cy, scale)
            else -> null
        }

    /** هل كل المسارات صالحة للتنفيذ (عدد نقاط 2..200، ≤30 مسارًا، إحداثيات 0..1000)؟ */
    fun allPathsValid(paths: List<List<Pair<Float, Float>>>): Boolean {
        if (paths.isEmpty() || paths.size > MAX_PATHS) return false
        return paths.all { path ->
            path.size in MIN_PATH_POINTS..MAX_PATH_POINTS &&
                path.all { it.first.isFinite() && it.second.isFinite() && it.first in 0f..1000f && it.second in 0f..1000f }
        }
    }

    // ===== v2.1.2 — تحضير إيماءة الرسم: نقاط أكثف + بسط الحركة + مدة أطول + بداية متأخرة =====

    /** المسافة القصوى بين نقطتين متتاليتين بعد التكثيف (بكسل الشاشة) — المحاولة الأساسية. */
    const val DRAWING_PRIMARY_STEP_PX = 10f

    /** المسافة القصوى في المحاولة البديلة (أكثف). */
    const val DRAWING_FALLBACK_STEP_PX = 8f

    /** أقصى عدد نقاط بعد التكثيف/البسط (حماية من مسار ضخم). */
    const val DRAWING_DENSE_MAX_POINTS = 480

    /** أدنى مدة لضربة رسم (المحاولة الأساسية) — PENUP قد يتجاهل الضربات السريعة جدًا (500–800ms). */
    const val DRAWING_PRIMARY_MIN_DURATION_MS = 1200L

    /** أقصى مدة للمحاولة الأساسية. */
    const val DRAWING_PRIMARY_MAX_DURATION_MS = 2400L

    /** أدنى مدة للمحاولة البديلة (بعد عدم ظهور أي أثر داخل bbox). */
    const val DRAWING_FALLBACK_MIN_DURATION_MS = 2200L

    /** أقصى مدة للمحاولة البديلة. */
    const val DRAWING_FALLBACK_MAX_DURATION_MS = 2900L

    /** سرعة القلم القصوى أثناء الرسم (بكسل/مللي ثانية) — مدة الضربة تتناسب مع طول المسار. */
    const val DRAWING_MAX_SPEED_PX_PER_MS = 1.25f

    /** تأخير بداية الضربة في المحاولة البديلة (ms) — يترك حركة إغلاق/فتح أي لوحة تهدأ قبل الحبر. */
    const val DRAWING_FALLBACK_START_MS = 120L

    /** طول المسار المتعدد القطع بالبكسل (مجموع أطوال القطع). */
    fun polylineLengthPx(points: List<Pair<Float, Float>>): Float {
        if (points.size < 2) return 0f
        var total = 0.0
        for (i in 0 until points.size - 1) {
            val dx = (points[i + 1].first - points[i].first).toDouble()
            val dy = (points[i + 1].second - points[i].second).toDouble()
            total += kotlin.math.sqrt(dx * dx + dy * dy)
        }
        return total.toFloat()
    }

    /**
     * يكثّف المسار بإدراج نقاط على استقامة كل قطعة بخطوة ≤ [maxStepPx] (الرؤوس والنهايتان محفوظة).
     * Path بأجزاء مستقيمة قليلة النقاط كان يرسل MOVE نادرة جدًا للكانفس؛ النقاط الأكثف تعطي تسليمًا أدق.
     */
    fun densifyPolyline(
        points: List<Pair<Float, Float>>,
        maxStepPx: Float = DRAWING_PRIMARY_STEP_PX,
        maxPoints: Int = DRAWING_DENSE_MAX_POINTS
    ): List<Pair<Float, Float>> {
        if (points.size < 2) return points
        val step = if (maxStepPx.isNaN() || maxStepPx < 2f) 2f else maxStepPx
        val cap = maxPoints.coerceAtLeast(2)
        val out = ArrayList<Pair<Float, Float>>(points.size * 4)
        out.add(points[0])
        for (i in 0 until points.size - 1) {
            val (x0, y0) = points[i]
            val (x1, y1) = points[i + 1]
            val dx = x1 - x0
            val dy = y1 - y0
            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
            if (!dist.isFinite() || dist <= step) {
                out.add(x1 to y1)
                continue
            }
            val segs = kotlin.math.ceil(dist / step).toInt().coerceAtLeast(1)
            for (k in 1 until segs) {
                val t = k.toFloat() / segs.toFloat()
                out.add((x0 + dx * t) to (y0 + dy * t))
            }
            out.add(x1 to y1)
        }
        if (out.size <= cap) return out
        return subsampleKeepingEnds(out, cap)
    }

    /**
     * بسط الحركة (Chaikin مرة واحدة): يقرّب الزوايا الحادة قليلًا ويولّد مسارًا أنعم (نقاط أكثر).
     * المستقيمات تبقى مستقيمة (النقاط الجديدة على استقامتها)، والمسار المغلق يبقى مغلقًا.
     */
    fun smoothPolyline(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        if (points.size < 3) return points
        val closed = points.size >= 4 && points.first() == points.last()
        val base = if (closed) points.dropLast(1) else points
        if (base.size < 3) return points
        val out = ArrayList<Pair<Float, Float>>(base.size * 2 + 2)
        out.add(base.first())
        for (i in 0 until base.size - 1) {
            val (ax, ay) = base[i]
            val (bx, by) = base[i + 1]
            out.add((ax * 0.75f + bx * 0.25f) to (ay * 0.75f + by * 0.25f))
            out.add((ax * 0.25f + bx * 0.75f) to (ay * 0.25f + by * 0.75f))
        }
        out.add(base.last())
        if (closed) out.add(out.first())
        return out
    }

    private fun subsampleKeepingEnds(
        points: List<Pair<Float, Float>>,
        maxPoints: Int
    ): List<Pair<Float, Float>> {
        if (points.size <= maxPoints || maxPoints < 2) return points
        val out = ArrayList<Pair<Float, Float>>(maxPoints)
        val step = (points.size - 1).toFloat() / (maxPoints - 1).toFloat()
        for (k in 0 until maxPoints) {
            val idx = kotlin.math.round(k * step).toInt().coerceIn(0, points.size - 1)
            out.add(points[idx])
        }
        return out
    }

    /** مسار المحاولة الأساسية: تكثيف كل 10px بلا بسط. */
    fun preparePrimaryStroke(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> =
        densifyPolyline(points, DRAWING_PRIMARY_STEP_PX)

    /** مسار المحاولة البديلة: بسط الحركة (Chaikin) ثم تكثيف كل 8px. */
    fun prepareFallbackStroke(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> =
        densifyPolyline(smoothPolyline(points), DRAWING_FALLBACK_STEP_PX)

    /**
     * مدة ضربة الرسم = max(المطلوبة، طول المسار ÷ [DRAWING_MAX_SPEED_PX_PER_MS]، الحد الأدنى للمحاولة)
     * مقصوصة على سقف المحاولة: الضربات القصيرة تُمدّ إلى 1200ms (2200ms للبديلة) والطويلة تُمنح وقتًا
     * يتناسب مع طولها — لأن PENUP قد يتجاهل الحركة السريعة (500–800ms).
     */
    fun strokeDurationMs(
        requestedMs: Long,
        pointsPx: List<Pair<Float, Float>>,
        fallback: Boolean = false
    ): Long {
        val length = polylineLengthPx(pointsPx)
        val bySpeed = (length / DRAWING_MAX_SPEED_PX_PER_MS).toLong()
        val floor = if (fallback) DRAWING_FALLBACK_MIN_DURATION_MS else DRAWING_PRIMARY_MIN_DURATION_MS
        val ceiling = if (fallback) DRAWING_FALLBACK_MAX_DURATION_MS else DRAWING_PRIMARY_MAX_DURATION_MS
        return maxOf(requestedMs, bySpeed, floor).coerceIn(floor, ceiling)
    }
}
