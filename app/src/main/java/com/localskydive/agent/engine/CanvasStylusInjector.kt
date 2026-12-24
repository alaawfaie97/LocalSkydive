package com.localskydive.agent.engine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * v2.1.6 — بناء أوامر الرسم بالقلم (**stylus**) عبر شل Shizuku لتطبيقات الرسم (Samsung Notes / PENUP).
 *
 * الاكتشاف الميداني عبر ADB (20/12): تطبيقات الرسم ترسم بإيماءات من نوع **stylus** فقط، لا باللمس
 * الاصطناعي العادي (finger):
 *  - `input swipe` (touchscreen) → 0 بكسل تغيّر في Notes.
 *  - `input stylus swipe …` → خط أزرق فعلي ✅.
 *  - `input stylus motionevent DOWN 500 1600; …; MOVE 600 1600; …; UP 950 1600` → منحنى ناعم ✅
 *    (شل واحد بسرعة: 10 أوامر ≈ 0.45s).
 *  - `dispatchGesture` (Accessibility) لا يستطيع تحديد toolType=stylus، بينما الشل (Shizuku · UID 2000)
 *    عبر `input stylus …` ينفّذه فعلياً.
 *
 * هذا الكائن **Kotlin نقي** (بلا Android — قابل للاختبار على JVM) ويبني لكل ضربة:
 *  - مسار مُكثَّف بنقاط كل ~[MOVE_STEP_PX] (8..12px)، ومحصور داخل حدود الشاشة.
 *  - أمر شل واحد لكل قطعة (الضربة العادية = قطعة واحدة؛ الطويلة تُقطَّع لقطع كل منها ≥2 نقطة و≤[MAX_POINTS_PER_CHUNK]):
 *      `input stylus motionevent DOWN x y; input stylus motionevent MOVE …; …; input stylus motionevent UP x y`
 *  - **استثناء واحد:** الخط المستقيم القصير (≤[SHORT_LINE_MAX_PX]) → `input stylus swipe x1 y1 x2 y2 dur`
 *    (أسرع وأخف)؛ ممنوع `input swipe` العادي (بلا stylus) في أي مسار.
 *
 * التنفيذ الفعلي (ShizukuBridge.runSafeShell → Shizuku.newProcess) وقياس الزمن في [CanvasStylusRunner].
 */
object CanvasStylusInjector {

    /** المسافة القصوى بين نقاط MOVE المتتالية (بكسل) — 8..12px حسب القياس الميداني. */
    const val MOVE_STEP_PX = 10f

    /** أقصى عدد نقاط (DOWN + MOVEs + UP) في أمر شل واحد؛ فوقها تُقطَّع الضربة لعدة قطع. */
    const val MAX_POINTS_PER_CHUNK = 96

    /** أقصى عدد نقاط بعد التكثيف قبل التقطيع (حماية من مسار ضخم). */
    const val MAX_DENSE_POINTS = 720

    /** الخط المستقيم القصير (≤ هذا الطول) يُنفَّذ بـ`input stylus swipe` بدل motionevent. */
    const val SHORT_LINE_MAX_PX = 160f

    /** سرعة swipe القصير (بكسل/مللي ثانية) وحدود مدته. */
    const val SHORT_SWIPE_SPEED_PX_PER_MS = 0.8f
    const val SHORT_SWIPE_MIN_MS = 250
    const val SHORT_SWIPE_MAX_MS = 800

    /** مصدر الإدخال في أمر `input` — قلم stylus (لا الشاشة اللمسية). */
    const val STYLUS_SOURCE = "stylus"

    /** أقصى انحراف عن الخط المستقيم (px) يُعتبر معه المسار مستقيماً (لـswipe القصير). */
    private const val STRAIGHT_TOLERANCE_PX = 1.5f

    /** قطعة تنفيذ واحدة: نقاط بكسل + أمر الشل الجاهز. */
    data class Chunk(
        val points: List<Pair<Int, Int>>,
        val command: String,
        val swipe: Boolean,
        val moveCount: Int
    )

    /** خطة تنفيذ ضربة كاملة (قطعة واحدة أو أكثر). */
    data class Plan(
        val chunks: List<Chunk>,
        val moveCount: Int,
        val usesSwipe: Boolean,
        val totalPoints: Int
    ) {
        val isEmpty: Boolean get() = chunks.isEmpty()

        fun summary(): String = when {
            isEmpty -> "بلا نقاط"
            usesSwipe -> "stylus swipe · ${chunks.size} أمر"
            chunks.size > 1 -> "stylus motionevent · $totalPoints نقطة · ${chunks.size} قطع"
            else -> "stylus motionevent · $totalPoints نقطة"
        }
    }

    /** حصر نقطة داخل حدود الشاشة (بكسل) بعد التقريب؛ null للنقطة غير المحدودة. */
    fun clampPoint(x: Float, y: Float, screenW: Int, screenH: Int): Pair<Int, Int>? {
        if (!x.isFinite() || !y.isFinite()) return null
        val w = screenW.coerceAtLeast(1)
        val h = screenH.coerceAtLeast(1)
        return x.roundToInt().coerceIn(0, w - 1) to y.roundToInt().coerceIn(0, h - 1)
    }

    /** ينظّف النقاط: يسقط غير المحدود ويحصر الباقي داخل الشاشة (بلا تغيير لشكل المسار داخل الحدود). */
    fun sanitizePoints(
        points: List<Pair<Float, Float>>,
        screenW: Int,
        screenH: Int
    ): List<Pair<Float, Float>> {
        if (points.isEmpty()) return emptyList()
        val maxX = (screenW.coerceAtLeast(1) - 1).toFloat()
        val maxY = (screenH.coerceAtLeast(1) - 1).toFloat()
        val out = ArrayList<Pair<Float, Float>>(points.size)
        for ((x, y) in points) {
            if (!x.isFinite() || !y.isFinite()) continue
            out.add(x.coerceIn(0f, maxX) to y.coerceIn(0f, maxY))
        }
        return out
    }

    /** تكثيف المسار بنقاط على استقامة القطع كل ≤[stepPx] (نفس دالة DrawingPresets) مع سقف [maxPoints]. */
    fun densify(
        points: List<Pair<Float, Float>>,
        stepPx: Float = MOVE_STEP_PX,
        maxPoints: Int = MAX_DENSE_POINTS
    ): List<Pair<Float, Float>> = DrawingPresets.densifyPolyline(points, stepPx, maxPoints)

    /**
     * يقطّع نقاط المسار إلى قطع كل منها **≥2 نقطة** و≤[maxPoints] نقطة (نقطة الحد مشتركة بين القطعتين
     * فلا ينقطع المسار). مسار أقل من نقطتين → قائمة فارغة. [maxPoints] يجب أن يكون ≥3 (أقل منها يُرفع لـ3).
     */
    fun chunkPoints(
        points: List<Pair<Float, Float>>,
        maxPoints: Int = MAX_POINTS_PER_CHUNK
    ): List<List<Pair<Float, Float>>> {
        if (points.size < 2) return emptyList()
        val cap = maxPoints.coerceAtLeast(3)
        if (points.size <= cap) return listOf(points)
        val out = ArrayList<List<Pair<Float, Float>>>()
        var start = 0
        while (points.size - start > cap) {
            out.add(points.subList(start, start + cap))
            start += cap - 1
        }
        // ما تبقّى ≥ 2 نقطة دائماً: شرط الخروج (size-start ≤ cap) مع cap ≥ 3 وكل قطعة تستهلك cap-1.
        out.add(points.subList(start, points.size))
        return out
    }

    /**
     * هل المسار خط مستقيم **قصير** (طوله ≤[SHORT_LINE_MAX_PX] وكل نقاطه على استقامة القطعة الأولى
     * بانحراف ≤[STRAIGHT_TOLERANCE_PX])؟ حينها فقط يُستخدم `input stylus swipe`.
     */
    fun isShortStraightLine(points: List<Pair<Float, Float>>): Boolean {
        if (points.size < 2) return false
        val (fx, fy) = points.first()
        val (lx, ly) = points.last()
        val dx = lx - fx
        val dy = ly - fy
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (!len.isFinite() || len <= 0.5f || len > SHORT_LINE_MAX_PX) return false
        for (i in 1 until points.size - 1) {
            val px = points[i].first - fx
            val py = points[i].second - fy
            val cross = abs(px * dy - py * dx) / len
            if (!cross.isFinite() || cross > STRAIGHT_TOLERANCE_PX) return false
        }
        return true
    }

    /** مدة `input stylus swipe` للخط المستقيم القصير (تتناسب مع الطول وتُحصر 250..800ms). */
    fun shortSwipeDurationMs(points: List<Pair<Float, Float>>): Int {
        val len = DrawingPresets.polylineLengthPx(points)
        return (len / SHORT_SWIPE_SPEED_PX_PER_MS).roundToInt()
            .coerceIn(SHORT_SWIPE_MIN_MS, SHORT_SWIPE_MAX_MS)
    }

    /** يحوّل نقاط بكسل عشرية إلى أزواج بكسل صحيحة (يسقط المكرر المتتالي ويضمن ≥2 نقطة). */
    fun toPixelPoints(
        points: List<Pair<Float, Float>>,
        screenW: Int,
        screenH: Int
    ): List<Pair<Int, Int>> {
        if (points.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Int, Int>>(points.size)
        for ((x, y) in points) {
            val p = clampPoint(x, y, screenW, screenH) ?: continue
            if (out.isEmpty() || out.last() != p) out.add(p)
        }
        if (out.size == 1) out.add(out[0])
        return out
    }

    /**
     * أمر تسلسل motionevent لقلم stylus في شل واحد:
     * `input stylus motionevent DOWN x0 y0; input stylus motionevent MOVE x1 y1; …; input stylus motionevent UP xN yN`.
     * أقل من نقطتين → نص فارغ.
     */
    fun motionCommand(points: List<Pair<Int, Int>>): String {
        if (points.size < 2) return ""
        val prefix = "input $STYLUS_SOURCE motionevent "
        val sb = StringBuilder(points.size * 40)
        sb.append(prefix).append("DOWN ").append(points.first().first).append(' ').append(points.first().second)
        for (i in 1 until points.size - 1) {
            sb.append("; ").append(prefix).append("MOVE ").append(points[i].first).append(' ').append(points[i].second)
        }
        sb.append("; ").append(prefix).append("UP ").append(points.last().first).append(' ').append(points.last().second)
        return sb.toString()
    }

    /** أمر `input stylus swipe` (يُستخدم للخط المستقيم القصير فقط). */
    fun swipeCommand(from: Pair<Int, Int>, to: Pair<Int, Int>, durationMs: Int): String =
        "input $STYLUS_SOURCE swipe ${from.first} ${from.second} ${to.first} ${to.second} " +
            durationMs.coerceIn(50, 10_000)

    /**
     * يبني خطة تنفيذ الضربة من نقاط بالبكسل (أي مسار: نقاط shape أو عينات InkLine):
     *  1) خط مستقيم قصير (≤[SHORT_LINE_MAX_PX]) → أمر `input stylus swipe` واحد.
     *  2) غير ذلك → يمشي على القطع ويولّد نقطة كل ~[MOVE_STEP_PX] (8..12px) **مباشرة داخل قطع**، كل قطعة
     *     2..[MAX_POINTS_PER_CHUNK] نقطة (نقطة الحد مشتركة) وأمرها `input stylus motionevent DOWN/MOVE/UP`.
     * سقف [MAX_DENSE_POINTS] نقطة لكل ضربة (حماية من مسار شاذ) — بعده يتوقف التوليد بهدوء.
     */
    fun planForPath(
        points: List<Pair<Float, Float>>,
        screenW: Int,
        screenH: Int
    ): Plan {
        val clean = sanitizePoints(points, screenW, screenH)
        if (clean.size < 2) return Plan(emptyList(), 0, false, 0)
        if (isShortStraightLine(clean)) {
            val pix = toPixelPoints(clean, screenW, screenH)
            if (pix.size >= 2) {
                val dur = shortSwipeDurationMs(clean)
                val chunk = Chunk(
                    points = pix,
                    command = swipeCommand(pix.first(), pix.last(), dur),
                    swipe = true,
                    moveCount = 0
                )
                return Plan(listOf(chunk), 0, true, clean.size)
            }
        }
        val denseChunks = buildDenseChunks(clean, MAX_POINTS_PER_CHUNK, MOVE_STEP_PX, MAX_DENSE_POINTS)
        if (denseChunks.isEmpty()) return Plan(emptyList(), 0, false, 0)
        val chunks = ArrayList<Chunk>(denseChunks.size)
        var moves = 0
        for (raw in denseChunks) {
            val pix = toPixelPoints(raw, screenW, screenH)
            if (pix.size < 2) continue
            val mv = (pix.size - 2).coerceAtLeast(0)
            chunks.add(
                Chunk(
                    points = pix,
                    command = motionCommand(pix),
                    swipe = false,
                    moveCount = mv
                )
            )
            moves += mv
        }
        return Plan(chunks, moves, false, denseChunks.sumOf { it.size } - (denseChunks.size - 1).coerceAtLeast(0))
    }

    /**
     * تكثيف + تقطيع مباشر: يمشي على القطع ويُضيف نقطة كل ≤[stepPx]، وكلما امتلأت قطعة ([maxPoints]) يبدأ
     * قطعة جديدة بنقطة الحد نفسها (فلا ينقطع المسار)، ويتوقف بعد [maxDensePoints] نقطة جديدة.
     * كل قطعة 2..[maxPoints] نقطة (نقطة الحد مشتركة)؛ المسار الثابت (كل نقاطه متطابقة) → قطعة [p, p].
     */
    fun buildDenseChunks(
        points: List<Pair<Float, Float>>,
        maxPoints: Int = MAX_POINTS_PER_CHUNK,
        stepPx: Float = MOVE_STEP_PX,
        maxDensePoints: Int = MAX_DENSE_POINTS
    ): List<List<Pair<Float, Float>>> {
        if (points.size < 2) return emptyList()
        val cap = maxPoints.coerceAtLeast(3)
        val step = if (stepPx.isNaN() || stepPx < 1f) 1f else stepPx
        val budget = maxDensePoints.coerceAtLeast(2)
        val out = ArrayList<List<Pair<Float, Float>>>()
        var current = ArrayList<Pair<Float, Float>>()
        var emitted = 0
        var stopped = false
        fun append(p: Pair<Float, Float>) {
            if (stopped) return
            if (current.isNotEmpty() && current.last() == p) return
            if (current.size >= cap) {
                val boundary = current.last()
                out.add(current)
                current = arrayListOf(boundary)
            }
            current.add(p)
            emitted++
            if (emitted >= budget) stopped = true
        }
        append(points[0])
        for (i in 0 until points.size - 1) {
            if (stopped) break
            val (x0, y0) = points[i]
            val (x1, y1) = points[i + 1]
            val dx = x1 - x0
            val dy = y1 - y0
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (!dist.isFinite() || dist <= 0f) continue
            val segs = kotlin.math.ceil(dist / step).toInt().coerceAtLeast(1)
            for (k in 1..segs) {
                if (stopped) break
                val p = if (k == segs) {
                    x1 to y1
                } else {
                    val t = k.toFloat() / segs.toFloat()
                    (x0 + dx * t) to (y0 + dy * t)
                }
                append(p)
            }
        }
        if (current.size >= 2) {
            out.add(current)
        } else if (out.isEmpty() && current.size == 1) {
            // كل النقاط متطابقة (ضربة صفرية الطول): قطعة من نقطتين متطابقتين.
            out.add(listOf(current[0], current[0]))
        }
        // إن بقي ذيل بنقطة واحدة (نقطة الحد فقط بعد قطعة ممتلئة) يُسقط — نقطة الحد مختومة بآخر قطعة.
        return out
    }

    /** اختصار أمر طويل لسطر اللوج مع ذكر عدد الأحرف المحذوفة. */
    fun commandPreview(command: String, maxChars: Int = 180): String {
        val limit = maxChars.coerceAtLeast(16)
        return if (command.length <= limit) command
        else command.take(limit) + "… (+${command.length - limit} حرفًا)"
    }

    /**
     * يقرأ رمز خروج أمر الشل من مخرجات [com.localskydive.agent.tools.ShizukuBridge.runSafeShell]:
     *  - `OK (exit=0)` → 0 · `exit=0\n…` → 0 · `exit=1\n…` → 1
     *  - أي رسالة `Error…`/`Blocked…`/نص بلا رمز → null (لا يُعتبر تنفيذاً ناجحاً).
     */
    fun parseShellExit(shellOutput: String?): Int? {
        val text = shellOutput?.trim().orEmpty()
        if (text.isEmpty()) return null
        Regex("""^OK \(exit=(-?\d+)\)$""").find(text)?.let { m ->
            return m.groupValues[1].toIntOrNull()
        }
        val head = text.lineSequence().firstOrNull().orEmpty()
        return Regex("""^exit=(-?\d+)$""").find(head)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    /**
     * شرط استخدام القلم (stylus) لهذا الإجراء:
     *  - التطبيق الحالي تطبيق رسم (Samsung Notes / PENUP) — [DrawingMacro.isDrawingAppPackage].
     *  - خيار Shizuku مفعّل في الإعدادات (أداة Shizuku Shell) **و** صلاحية Shell ممنوحة فعلاً
     *    (Shizuku حيّ). أي شرط غير متحقق → false (يرجع المسار القديم/الافتراضي draw_ink بلا كسر).
     */
    fun isEligible(
        packageName: String,
        shizukuToolsEnabled: Boolean,
        shizukuShellPermitted: Boolean
    ): Boolean = shizukuToolsEnabled && shizukuShellPermitted && DrawingMacro.isDrawingAppPackage(packageName)
}
