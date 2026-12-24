package com.localskydive.agent

import com.localskydive.agent.engine.DrawingMacro
import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.VlmAction
import com.localskydive.agent.ink.InkDrawing
import com.localskydive.agent.ink.InkPoint
import com.localskydive.agent.ink.InkStreamParser
import com.localskydive.agent.ink.InkStroke
import com.localskydive.agent.ink.InkStrokeSink
import com.localskydive.agent.ink.InkStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1.5 — اختبارات أنماط الرسم (Drawing Styles) لـ`draw_ink`:
 *  1) حدود كل نمط: DEFAULT (64/768/64 · 0..7 · 1..8 · 0..100 صحيحة) مطابق للثوابت القديمة ·
 *     FINE (128/2048/160 · 0..11 · 10 ألوان · 0..100 عشرية) · BOLD (32 ضربة · عرض 5..8).
 *  2) تحليل/تقريب/رفض الإحداثيات: FINE يقبل عشرات (12.5→125) ويقرّب (42.24→422) ويرفض خارج المجال (100.1 · -0.1)؛
 *     DEFAULT يبقى بسلوك الاقتطاع القديم (12.5→12) ويرفض اللون 8؛ الإحداثيات الصحيحة 0..100 تبقى صالحة في كل الأنماط.
 *  3) اختيار النمط من نص الأمر + النمط المحفوظ (InkStyle.fromCommand / resolve) + معرّفات صف الإعدادات.
 *  4) محلّل البث SSE بالنمط (عشرات FINE · رفض ما فوق الحدود · DEFAULT كما هو).
 *  5) البرومبت: كتل المعرفة/المسار/سطر الأداة لكل نمط + المثالان الجديدان صالحان وقابلان للبث.
 *  6) الهندسة: nib أنحف FINE للعرض 1..3 · trace واعٍ بمجال الإحداثيات 1000.
 */
class DrawingStylesTest {

    private fun row(vararg values: Int): List<Int> = values.toList()

    // ===== (1) حدود الأنماط =====

    @Test
    fun styleLimits_defaultMirrorsLegacyConstants_fineAndBoldMatchSpec() {
        // DEFAULT = الثوابت القديمة حرفياً
        assertEquals(64, InkStyle.DEFAULT.maxStrokes)
        assertEquals(InkDrawing.MAX_STROKES, InkStyle.DEFAULT.maxStrokes)
        assertEquals(768, InkStyle.DEFAULT.maxPoints)
        assertEquals(InkDrawing.MAX_POINTS, InkStyle.DEFAULT.maxPoints)
        assertEquals(64, InkStyle.DEFAULT.maxPointsPerStroke)
        assertEquals(InkDrawing.MAX_POINTS_PER_STROKE, InkStyle.DEFAULT.maxPointsPerStroke)
        assertEquals(InkDrawing.MAX_ROW, InkStyle.DEFAULT.maxRow)
        assertEquals(1, InkStyle.DEFAULT.minWidth)
        assertEquals(8, InkStyle.DEFAULT.maxWidth)
        assertEquals(8, InkStyle.DEFAULT.colorCount)
        assertEquals(7, InkStyle.DEFAULT.maxColorIndex)
        assertEquals(100, InkStyle.DEFAULT.coordScale)
        assertFalse(InkStyle.DEFAULT.decimals)
        assertEquals("default", InkStyle.DEFAULT.id)

        // FINE = حدود أعلى + ألوان 0..11 + عشرات
        assertEquals("fine", InkStyle.FINE.id)
        assertEquals(128, InkStyle.FINE.maxStrokes)
        assertEquals(2048, InkStyle.FINE.maxPoints)
        assertEquals(160, InkStyle.FINE.maxPointsPerStroke)
        assertEquals(322, InkStyle.FINE.maxRow)
        assertEquals(1, InkStyle.FINE.minWidth)
        assertEquals(8, InkStyle.FINE.maxWidth)
        assertEquals(12, InkStyle.FINE.colorCount)
        assertEquals(11, InkStyle.FINE.maxColorIndex)
        assertEquals(1000, InkStyle.FINE.coordScale)
        assertTrue(InkStyle.FINE.decimals)

        // BOLD = خطوط عريضة 5..8 · ≤32 ضربة · ألوان 0..7 · إحداثيات صحيحة 0..100
        assertEquals("bold", InkStyle.BOLD.id)
        assertEquals(32, InkStyle.BOLD.maxStrokes)
        assertEquals(5, InkStyle.BOLD.minWidth)
        assertEquals(8, InkStyle.BOLD.maxWidth)
        assertEquals(7, InkStyle.BOLD.maxColorIndex)
        assertEquals(100, InkStyle.BOLD.coordScale)
        assertFalse(InkStyle.BOLD.decimals)
        assertEquals(128, InkStyle.MAX_STROKES_ANY)

        // لوحة الألوان: 8 الأساسية كما هي (لا يتغيّر ترتيبها/حجم COLORS) + 4 إضافية للدقيق
        assertEquals(8, InkDrawing.COLORS.size)
        assertEquals(4, InkDrawing.FINE_EXTRA_COLORS.size)
        assertEquals(12, InkDrawing.ALL_COLORS.size)
        for (i in 0..7) assertEquals(InkDrawing.COLORS[i], InkDrawing.colorAt(i))
        for (i in 0..7) assertEquals(InkDrawing.COLORS[i], InkDrawing.ALL_COLORS[i])
        for (i in 0..3) assertEquals(InkDrawing.FINE_EXTRA_COLORS[i], InkDrawing.ALL_COLORS[8 + i])
        assertEquals(InkDrawing.FINE_EXTRA_COLORS[0], InkDrawing.colorAt(8))
        assertEquals(InkDrawing.FINE_EXTRA_COLORS[3], InkDrawing.colorAt(11))
        // خارج المجال: آخر لون أساسي (نفس السلوك القديم coerceIn)
        assertEquals(InkDrawing.COLORS[7], InkDrawing.colorAt(99))
        assertEquals(InkDrawing.COLORS[7], InkDrawing.colorAt(-3))
    }

    // ===== (2) Builder حدود الأنماط =====

    @Test
    fun fineBuilder_accepts100StrokesAndMaxPointsPerStroke_whileDefaultStaysStrict() {
        // FINE: 100 ضربة (كل صف لون 8 بشرة · عرض 1 · إحداثيات أعشار 0..1000)
        val fine = InkDrawing.Builder(InkStyle.FINE)
        repeat(100) { assertNotNull(fine.add(row(8, 1, 125, 420, 990, 50))) }
        val d100 = fine.finish()
        assertNotNull(d100)
        assertEquals(100, d100!!.strokeCount)
        assertEquals(200, d100.pointCount)
        assertEquals(InkStyle.FINE, d100.style)
        assertTrue(d100.strokes.all { it.coordScale == InkDrawing.COORD_SCALE_FINE })
        // حتى 128 ضربة ثم رفض 129
        repeat(28) { assertNotNull(fine.add(row(0, 2, 10, 10, 20, 20))) }
        assertEquals(128, fine.preview.size)
        assertNull(fine.add(row(0, 2, 10, 10, 20, 20)))

        // FINE: 160 نقطة/ضربة (MAX_ROW=322) مقبولة و161 مرفوضة
        val perStroke = InkDrawing.Builder(InkStyle.FINE)
        val maxRow = row(9, 2) + List(320) { 500 } // 160 نقطة
        assertEquals(322, maxRow.size)
        val stroke160 = perStroke.add(maxRow)
        assertNotNull(stroke160)
        assertEquals(160, stroke160!!.points.size)
        assertNotNull(perStroke.finish())
        assertNull(InkDrawing.Builder(InkStyle.FINE).add(row(9, 2) + List(322) { 500 })) // 161 نقطة

        // FINE: ≤2048 نقطة إجمالاً — 12×160=1920 ثم 128 (المجموع 2048) مقبول ثم أي نقطة تُرفض
        val total = InkDrawing.Builder(InkStyle.FINE)
        repeat(12) { assertNotNull(total.add(maxRow)) }
        assertNotNull(total.add(row(0, 1) + List(256) { 20 })) // 128 نقطة → 2048
        assertNull(total.add(row(0, 1, 10, 20, 30, 40)))
        val totalDrawing = total.finish()
        assertNotNull(totalDrawing)
        assertEquals(2048, totalDrawing!!.pointCount)

        // DEFAULT كما هو حرفياً: 64 ضربة/768 نقطة/64 نقطة للضربة
        val def = InkDrawing.Builder()
        repeat(64) { assertNotNull(def.add(row(1, 2, 10, 10, 20, 20))) }
        assertNull(def.add(row(1, 2, 10, 10, 20, 20)))
        assertNull(InkDrawing.Builder().add(row(0, 1) + List(130) { 10 })) // 65 نقطة > MAX_ROW 130
        val defPoints = InkDrawing.Builder()
        val defMaxRow = row(0, 1) + List(128) { 20 } // 64 نقطة
        repeat(12) { assertNotNull(defPoints.add(defMaxRow)) }
        assertNull(defPoints.add(row(0, 1, 10, 10, 20, 20)))
        assertEquals(768, defPoints.finish()!!.pointCount)
    }

    @Test
    fun boldBuilder_requiresWidths5to8_andMax32Strokes() {
        assertNull(InkDrawing.Builder(InkStyle.BOLD).add(row(1, 4, 10, 20, 30, 40)))
        assertNull(InkDrawing.Builder(InkStyle.BOLD).add(row(1, 9, 10, 20, 30, 40)))
        assertNull(InkDrawing.Builder(InkStyle.BOLD).add(row(1, 0, 10, 20, 30, 40)))
        for (w in 5..8) assertNotNull(InkDrawing.Builder(InkStyle.BOLD).add(row(1, w, 10, 20, 30, 40)))
        assertNull(InkDrawing.Builder(InkStyle.BOLD).add(row(8, 5, 10, 20, 30, 40))) // لون 8 خارج 0..7

        val b = InkDrawing.Builder(InkStyle.BOLD)
        repeat(32) { assertNotNull(b.add(row(4, 6, 10, 20, 30, 40))) }
        assertNull(b.add(row(4, 6, 10, 20, 30, 40)))
        val drawing = b.finish()
        assertNotNull(drawing)
        assertEquals(InkStyle.BOLD, drawing!!.style)
        assertTrue(drawing.strokes.all { it.width in 5..8 })
        assertTrue(drawing.strokes.all { it.coordScale == InkDrawing.COORD_SCALE_DEFAULT })
    }

    // ===== (3) تحليل/تقريب/رفض الإحداثيات =====

    @Test
    fun parseActionJson_fineDecimalsRoundedAndOutOfRangeRejected() {
        val client = LocalVlmClient()
        // ألوان إضافية 8/11 · عشرات تُقرَّب لأقرب عُشر (42.24→422 · 0.5→5 · 50.56→506 · 49.44→494)
        val fine = client.parseActionJson(
            """{"action":"draw_ink","strokes":[[8,1,12.5,42.24,99.9,0.5],[11,2,100,0,50.56,49.44]]}""",
            1080, 2400, inkStyle = InkStyle.FINE
        ) as? VlmAction.DrawInk
        assertNotNull(fine)
        assertEquals(InkStyle.FINE, fine!!.drawing.style)
        assertEquals(2, fine.drawing.strokeCount)
        val s0 = fine.drawing.strokes[0]
        assertEquals(8, s0.colorIndex)
        assertEquals(1, s0.width)
        assertEquals(1000, s0.coordScale)
        assertEquals(InkPoint(125, 422), s0.points[0])
        assertEquals(InkPoint(999, 5), s0.points[1])
        val s1 = fine.drawing.strokes[1]
        assertEquals(11, s1.colorIndex)
        assertEquals(InkPoint(1000, 0), s1.points[0]) // 100.0 = الحد الأعلى مقبول
        assertEquals(InkPoint(506, 494), s1.points[1])

        // نصوص عشرية وعشرية مقبولة أيضاً (string → double → أعشار)
        val str = client.parseActionJson(
            """{"action":"draw_ink","strokes":[[9,2,"10.5","20.0","30","40"]]}""",
            1080, 2400, inkStyle = InkStyle.FINE
        ) as? VlmAction.DrawInk
        assertNotNull(str)
        assertEquals(listOf(InkPoint(105, 200), InkPoint(300, 400)), str!!.drawing.strokes[0].points)

        // خارج المجال في FINE: 100.1→1001 · -0.1→-1 · غير رقمي
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,100.1,20,30,40]]}""", 1080, 2400, inkStyle = InkStyle.FINE) is VlmAction.Error)
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,-0.1,20,30,40]]}""", 1080, 2400, inkStyle = InkStyle.FINE) is VlmAction.Error)
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,abc,20,30,40]]}""", 1080, 2400, inkStyle = InkStyle.FINE) is VlmAction.Error)
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[8,1,10.0,20.0,30.0,40.0]]}""", 1080, 2400, inkStyle = InkStyle.DEFAULT) is VlmAction.Error)

        // DEFAULT بسلوك الاقتطاع القديم حرفياً: 12.5 → 12 · 50.9 → 50 · اللون 8 مرفوض
        val def = client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,12.5,20,30,40]]}""", 1080, 2400) as? VlmAction.DrawInk
        assertNotNull(def)
        assertEquals(listOf(InkPoint(12, 20), InkPoint(30, 40)), def!!.drawing.strokes[0].points)
        assertEquals(InkDrawing.COORD_SCALE_DEFAULT, def.drawing.strokes[0].coordScale)

        // BOLD: عرض 4 مرفوض · عرض 5 مقبول
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,4,10,20,30,40]]}""", 1080, 2400, inkStyle = InkStyle.BOLD) is VlmAction.Error)
        val bold = client.parseActionJson("""{"action":"draw_ink","strokes":[[4,5,10,20,30,40]]}""", 1080, 2400, inkStyle = InkStyle.BOLD) as? VlmAction.DrawInk
        assertNotNull(bold)
        assertEquals(InkStyle.BOLD, bold!!.drawing.style)

        // حدود الضربات في التحليل: FINE يقبل 100 ضربة ويرفض 129 · DEFAULT يرفض 65 (كما كان)
        val rows100 = List(100) { "[8,1,12.5,10.0,20.0,20.0]" }.joinToString(",")
        val parsed100 = client.parseActionJson("""{"action":"draw_ink","strokes":[$rows100]}""", 1080, 2400, inkStyle = InkStyle.FINE)
        assertTrue(parsed100 is VlmAction.DrawInk)
        assertEquals(100, (parsed100 as VlmAction.DrawInk).drawing.strokeCount)
        val rows129 = List(129) { "[1,2,10.0,10.0,20.0,20.0]" }.joinToString(",")
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[$rows129]}""", 1080, 2400, inkStyle = InkStyle.FINE) is VlmAction.Error)
        val rows65 = List(65) { "[1,2,10,10,20,20]" }.joinToString(",")
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[$rows65]}""", 1080, 2400, inkStyle = InkStyle.FINE) is VlmAction.DrawInk) // 65 ≤ 128 في fine
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[$rows65]}""", 1080, 2400) is VlmAction.Error) // default: 65 > 64
    }

    @Test
    fun legacyIntDrawings_remainValidInEveryStyle_withStyleScale() {
        val client = LocalVlmClient()
        val legacy = """{"action":"draw_ink","strokes":[[1,3,10,20,30,40],[4,2,50,50,60,70,80,90]]}"""
        val expected = listOf(InkPoint(10, 20), InkPoint(30, 40), InkPoint(50, 50), InkPoint(60, 70), InkPoint(80, 90))

        // DEFAULT: كما كان (0..100 وحدات)
        val def = client.parseActionJson(legacy, 1080, 2400) as? VlmAction.DrawInk
        assertNotNull(def)
        assertEquals(expected, def!!.drawing.strokes.flatMap { it.points })
        assertEquals(InkDrawing.COORD_SCALE_DEFAULT, def.drawing.strokes[0].coordScale)

        // FINE: نفس الرسم القديم (أعداد صحيحة 0..100) يُفهم بنفس المواضع 0.0..100.0 → أعشار ×10
        val fine = client.parseActionJson(legacy, 1080, 2400, inkStyle = InkStyle.FINE) as? VlmAction.DrawInk
        assertNotNull(fine)
        assertEquals(expected.map { InkPoint(it.x * 10, it.y * 10) }, fine!!.drawing.strokes.flatMap { it.points })
        assertEquals(InkDrawing.COORD_SCALE_FINE, fine.drawing.strokes[0].coordScale)

        // FINE: المثال القديم للحوت (13 ضربة · ألوان 0..7 · عروض 1..4 · إحداثيات صحيحة) يبقى صالحاً
        val whaleFine = client.parseActionJson(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE, 1080, 2400, inkStyle = InkStyle.FINE) as? VlmAction.DrawInk
        assertNotNull(whaleFine)
        assertEquals(13, whaleFine!!.drawing.strokeCount)
        // أول نقطة في المثال (78,46) → في fine (780,460)
        assertEquals(InkPoint(780, 460), whaleFine.drawing.strokes[0].points[0])
        val whaleDef = client.parseActionJson(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE, 1080, 2400) as VlmAction.DrawInk
        assertEquals(InkPoint(78, 46), whaleDef.drawing.strokes[0].points[0])

        // BOLD: إحداثيات صحيحة قديمة مع عروض 5..8 صالحة؛ العرض 3 القديم مرفوض (حد النمط 5..8)
        val boldLegacy = """{"action":"draw_ink","strokes":[[4,5,10,20,30,40],[2,8,50,50,60,70]]}"""
        val bold = client.parseActionJson(boldLegacy, 1080, 2400, inkStyle = InkStyle.BOLD) as? VlmAction.DrawInk
        assertNotNull(bold)
        assertEquals(listOf(InkPoint(10, 20), InkPoint(30, 40), InkPoint(50, 50), InkPoint(60, 70)), bold!!.drawing.strokes.flatMap { it.points })
        assertTrue(bold.drawing.strokes.all { it.width in 5..8 })
        assertTrue(client.parseActionJson(legacy, 1080, 2400, inkStyle = InkStyle.BOLD) is VlmAction.Error)
    }

    // ===== (4) محلّل البث بالنمط =====

    private class RecordingSink : InkStrokeSink {
        val all = mutableListOf<InkStroke>()
        override fun onInkStrokes(strokes: List<InkStroke>) { all.addAll(strokes) }
    }

    @Test
    fun streamParser_fineStreamsDecimalTokensAndEnforcesStyleLimits() {
        val sink = RecordingSink()
        val parser = InkStreamParser(sink, InkStyle.FINE)
        parser.feed("""{"action":"draw_ink","strokes":[[11,8,12.5,42.3,100.0,0.0],[8,1,50,50,60,60]],"reason":"ok"}""")
        assertEquals(2, parser.previewStrokes.size)
        assertEquals(InkStroke(11, 8, listOf(InkPoint(125, 423), InkPoint(1000, 0)), 1000), parser.previewStrokes[0])
        assertEquals(InkStroke(8, 1, listOf(InkPoint(500, 500), InkPoint(600, 600)), 1000), parser.previewStrokes[1])
        assertEquals(2, sink.all.size)
        assertTrue(parser.stopped)

        // رفض خارج المجال 100.1 وإحداثية بخانتين عشريتين 12.34 (نمط الصيغة) — توقف بلا معاينة
        val badRange = InkStreamParser(null, InkStyle.FINE)
        badRange.feed("""{"action":"draw_ink","strokes":[[1,2,100.1,20.0,30.0,40.0]]}""")
        assertEquals(0, badRange.previewStrokes.size)
        assertTrue(badRange.stopped)
        val twoDecimals = InkStreamParser(null, InkStyle.FINE)
        twoDecimals.feed("""{"action":"draw_ink","strokes":[[1,2,12.34,20.0,30.0,40.0]]}""")
        assertEquals(0, twoDecimals.previewStrokes.size)
        assertTrue(twoDecimals.stopped)

        // FINE: 100 ضربة كلها تُعرض (فوق حد DEFAULT 64)
        val rows100 = List(100) { "[8,1,12.5,10.0,20.0,20.0]" }.joinToString(",")
        val p100 = InkStreamParser(null, InkStyle.FINE)
        p100.feed("""{"action":"draw_ink","strokes":[$rows100]}""")
        assertEquals(100, p100.previewStrokes.size)
        assertTrue(p100.stopped)
        // FINE: 129 ضربة → 128 فقط ثم توقف
        val rows129 = List(129) { "[1,2,10.0,10.0,20.0,20.0]" }.joinToString(",")
        val p129 = InkStreamParser(null, InkStyle.FINE)
        p129.feed("""{"action":"draw_ink","strokes":[$rows129]}""")
        assertEquals(128, p129.previewStrokes.size)
        assertTrue(p129.stopped)

        // BOLD: عرض 4 يُرفض في البث · عرض 6 يُقبل
        val boldBad = InkStreamParser(null, InkStyle.BOLD)
        boldBad.feed("""{"action":"draw_ink","strokes":[[1,4,10,20,30,40]]}""")
        assertEquals(0, boldBad.previewStrokes.size)
        assertTrue(boldBad.stopped)
        val boldOk = InkStreamParser(null, InkStyle.BOLD)
        boldOk.feed("""{"action":"draw_ink","strokes":[[1,6,10,20,30,40]]}""")
        assertEquals(1, boldOk.previewStrokes.size)
        assertEquals(6, boldOk.previewStrokes[0].width)

        // DEFAULT كما هو: العشرات 10.5 مرفوضة (أعداد صحيحة فقط)
        val defDec = InkStreamParser(null)
        defDec.feed("""{"action":"draw_ink","strokes":[[1,2,10.5,20,30,40]]}""")
        assertEquals(0, defDec.previewStrokes.size)
        assertTrue(defDec.stopped)
        val defOk = InkStreamParser(null)
        defOk.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,30,40]]}""")
        assertEquals(1, defOk.previewStrokes.size)
        assertEquals(100, defOk.previewStrokes[0].coordScale)
    }

    // ===== (5) اختيار النمط من النص + صف الإعدادات =====

    @Test
    fun inkStyle_fromCommandText_andSavedDefaultResolution() {
        // «بأسلوب دقيق/تفصيلي/ناعم/واقعي/نظيف» → FINE
        for (cmd in listOf(
            "ارسم حوت بأسلوب دقيق",
            "ارسم حوت بأسلوب تفصيلي",
            "ارسم حوت تفصيلي",
            "ارسم حوت ناعم",
            "ارسم حوت واقعي",
            "ارسم حوت نظيف",
            "ارسم حوت بأسلوبٍ دَقيق",
            "draw a whale realistic",
            "draw a detailed whale"
        )) assertEquals(cmd, InkStyle.FINE, InkStyle.fromCommand(cmd))

        // «بأسلوب عريض/كرتوني/بسيط» → BOLD
        for (cmd in listOf(
            "ارسم حوت بأسلوب عريض",
            "ارسم قطة كرتوني",
            "ارسم قطة كرتونية",
            "ارسم بيت بسيط",
            "ارسم بيت بسيطة",
            "draw bold cat",
            "draw a cartoon cat"
        )) assertEquals(cmd, InkStyle.BOLD, InkStyle.fromCommand(cmd))

        // بلا ذكر → null (يُستخدم المحفوظ) · استعلامات ليست رسمًا لا تُطابق
        for (cmd in listOf("ارسم حوت وفوقه نجوم", "ارسم دائرة", "ارسم حوت", "", "   ")) {
            assertNull(cmd, InkStyle.fromCommand(cmd))
        }
        assertNull(InkStyle.fromCommand(null))
        assertNull(InkStyle.fromCommand("دقيقة واحدة فقط"))

        // النفي يُتجاهل («واقعي مو عريض» → fine · «غير دقيق» → null) وآخر ذكر يتقدّم
        assertEquals(InkStyle.FINE, InkStyle.fromCommand("ارسم حوت واقعي مو عريض"))
        assertEquals(InkStyle.BOLD, InkStyle.fromCommand("ارسم حوت عريض مو دقيق"))
        assertNull(InkStyle.fromCommand("ارسم حوت غير دقيق"))
        assertEquals(InkStyle.BOLD, InkStyle.fromCommand("ارسم حوت دقيق بعدين عريض"))

        // «النمط بالكلام يخص الأمر الحالي فقط»: resolve لا يغيّر المحفوظ
        assertEquals(InkStyle.FINE, InkStyle.resolve("ارسم حوت بأسلوب دقيق", InkStyle.BOLD))
        assertEquals(InkStyle.BOLD, InkStyle.resolve("ارسم حوت بأسلوب عريض", InkStyle.FINE))
        assertEquals(InkStyle.FINE, InkStyle.resolve("ارسم حوت", InkStyle.FINE))
        assertEquals(InkStyle.DEFAULT, InkStyle.resolve("ارسم حوت", InkStyle.DEFAULT))
        assertEquals(InkStyle.BOLD, InkStyle.resolve("ارسم حوت", InkStyle.BOLD))
        assertEquals(InkStyle.DEFAULT, InkStyle.resolve(null, InkStyle.DEFAULT))
    }

    @Test
    fun inkStyle_settingsRowIds_roundTripAndFallbackToDefault() {
        // صف الإعدادات «أسلوب الرسم الافتراضي» يخزّن id: default / fine / bold
        assertEquals(InkStyle.DEFAULT, InkStyle.fromId("default"))
        assertEquals(InkStyle.FINE, InkStyle.fromId("fine"))
        assertEquals(InkStyle.BOLD, InkStyle.fromId("bold"))
        assertEquals(InkStyle.FINE, InkStyle.fromId(" FINE "))
        assertEquals(InkStyle.BOLD, InkStyle.fromId("Bold"))
        // أي قيمة فارغة/غير معروفة → الافتراضي (الحالي) — لا يتعطّل التطبيق
        assertEquals(InkStyle.DEFAULT, InkStyle.fromId(null))
        assertEquals(InkStyle.DEFAULT, InkStyle.fromId(""))
        assertEquals(InkStyle.DEFAULT, InkStyle.fromId("ultra"))
        assertNull(InkStyle.fromIdOrNull("ultra"))
        assertNull(InkStyle.fromIdOrNull(null))
        assertEquals(InkStyle.BOLD, InkStyle.fromIdOrNull("bold"))
        // كل نمط له id/label صالحان ويعود لنفسه
        for (style in InkStyle.values()) {
            assertTrue(style.id.isNotBlank())
            assertEquals(style.id, style.id.lowercase())
            assertTrue(style.labelAr.isNotBlank())
            assertEquals(style, InkStyle.fromId(style.id))
        }
        // التسميات العربية المطلوبة في الصف
        assertEquals("الحالي", InkStyle.DEFAULT.labelAr)
        assertTrue(InkStyle.FINE.labelAr.contains("دقيق"))
        assertTrue(InkStyle.FINE.labelAr.contains("تفصيلي"))
        assertTrue(InkStyle.BOLD.labelAr.contains("عريض"))
        assertTrue(InkStyle.BOLD.labelAr.contains("كرتوني"))
    }

    // ===== (6) البرومبت: الحدود والألوان والأمثلة لكل نمط =====

    @Test
    fun macroPromptBlocks_exposeStyleLimits_andDefaultIsUnchanged() {
        // DEFAULT = النص الأصلي حرفياً (بلا ذكر الأنماط الجديدة)
        val defKnowledge = DrawingMacro.drawInkKnowledgeBlock()
        assertEquals(defKnowledge, DrawingMacro.drawInkKnowledgeBlock(InkStyle.DEFAULT))
        assertTrue(defKnowledge.contains(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE))
        assertTrue(defKnowledge.contains("ألوان 0..7") || defKnowledge.contains("اللون 0..7"))
        assertTrue(defKnowledge.contains("0..100"))
        assertTrue(defKnowledge.contains("1..64 ضربة"))
        assertTrue(defKnowledge.contains("≤768 نقطة"))
        assertFalse(defKnowledge.contains("60..100"))
        assertFalse(defKnowledge.contains("0..11"))
        val defRoute = DrawingMacro.drawInkRouteBlock()
        assertEquals(defRoute, DrawingMacro.drawInkRouteBlock(inkOnly = false, style = InkStyle.DEFAULT))
        assertFalse(defRoute.contains("أسلوب الرسم المحدد"))
        val defSpec = DrawingMacro.drawInkActionSpec()
        assertTrue(defSpec.contains("integer coords 0..100 ONLY"))
        assertTrue(defSpec.contains("8 colours 0 ink 1 coral"))
        assertTrue(defSpec.contains("1..64 strokes"))
        assertTrue(defSpec.contains("≤768 points total"))
        assertTrue(defSpec.contains("\"target\":\"canvas\""))
        assertEquals(defSpec, DrawingMacro.drawInkActionSpec(InkStyle.DEFAULT))

        // FINE: ألوان 0..11 + عشرات + توزيع 60..100 ضربة + تظليل هاتش + الحدود + المثال
        val fine = DrawingMacro.drawInkKnowledgeBlock(InkStyle.FINE)
        assertTrue(fine.contains("دقيق/تفصيلي"))
        assertTrue(fine.contains("60..100 ضربة"))
        assertTrue(fine.contains("اللون 0..11"))
        assertTrue(fine.contains("8 بشرة") && fine.contains("9 بني") && fine.contains("10 رمادي") && fine.contains("11 سماوي"))
        assertTrue(fine.contains("42.5"))
        assertTrue(fine.contains("1..128 ضربة"))
        assertTrue(fine.contains("2..160 نقطة"))
        assertTrue(fine.contains("≤2048 نقطة"))
        assertTrue(fine.contains("هاتش"))
        assertTrue(fine.contains("14000"))
        assertTrue(fine.contains(DrawingMacro.DRAW_INK_FINE_EXAMPLE))
        val fineRoute = DrawingMacro.drawInkRouteBlock(inkOnly = false, style = InkStyle.FINE)
        assertTrue(fineRoute.contains("DRAWING ROUTE"))
        assertTrue(fineRoute.contains("أسلوب الرسم المحدد لهذا الأمر: fine"))
        assertTrue(fineRoute.contains("دقيق/تفصيلي"))
        assertTrue(fineRoute.contains(DrawingMacro.DRAW_INK_FINE_EXAMPLE))
        val fineSpec = DrawingMacro.drawInkActionSpec(InkStyle.FINE)
        assertTrue(fineSpec.contains("STYLE FOR THIS REQUEST: FINE"))
        assertTrue(fineSpec.contains("12 colours 0 ink 1 coral 2 gold 3 green 4 blue 5 purple 6 pink 7 white 8 skin 9 brown 10 gray 11 cyan"))
        assertTrue(fineSpec.contains("DECIMAL coords 0..100"))
        assertTrue(fineSpec.contains("60..100 strokes"))
        assertTrue(fineSpec.contains("1..128 strokes"))
        assertTrue(fineSpec.contains("2..160 points per stroke"))
        assertTrue(fineSpec.contains("≤2048 points total"))
        assertTrue(fineSpec.contains("14000"))

        // BOLD: عرض 5..8 فقط · ≤32 ضربة · ألوان 0..7 · إحداثيات صحيحة + المثال
        val bold = DrawingMacro.drawInkKnowledgeBlock(InkStyle.BOLD)
        assertTrue(bold.contains("عريض/كرتوني"))
        assertTrue(bold.contains("5..8 فقط"))
        assertTrue(bold.contains("≤32 ضربة"))
        assertTrue(bold.contains("1..32 ضربة"))
        assertTrue(bold.contains("اللون 0..7"))
        assertTrue(bold.contains("صحيحة 0..100"))
        assertTrue(bold.contains(DrawingMacro.DRAW_INK_BOLD_EXAMPLE))
        val boldRoute = DrawingMacro.drawInkRouteBlock(inkOnly = true, style = InkStyle.BOLD)
        assertTrue(boldRoute.contains("أسلوب الرسم المحدد لهذا الأمر: bold"))
        assertTrue(boldRoute.contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
        val boldSpec = DrawingMacro.drawInkActionSpec(InkStyle.BOLD)
        assertTrue(boldSpec.contains("STYLE FOR THIS REQUEST: BOLD"))
        assertTrue(boldSpec.contains("widths 5..8 ONLY"))
        assertTrue(boldSpec.contains("≤32 strokes"))
        assertTrue(boldSpec.contains("integer coords 0..100 ONLY"))
        assertTrue(boldSpec.contains("1..32 strokes, 2..64 points per stroke, ≤768 points total"))

        // v2.1.5 — ميزانية الرد: المحرك المحلي (1536 توكن ≈ 5500 حرف · ضربات قصيرة 3..8) مقابل الخارجي (4096 ≈ 14000 حرف) — fine فقط
        val fineLocal = DrawingMacro.drawInkKnowledgeBlock(InkStyle.FINE, localEngine = true)
        assertTrue(fineLocal.contains("1536") && fineLocal.contains("5500") && fineLocal.contains("3..8"))
        assertFalse(fineLocal.contains("14000"))
        assertTrue(fine.contains("14000"))
        assertFalse(fine.contains("5500"))
        val fineLocalSpec = DrawingMacro.drawInkActionSpec(InkStyle.FINE, localEngine = true)
        assertTrue(fineLocalSpec.contains("1536 tokens") && fineLocalSpec.contains("5500") && fineLocalSpec.contains("3..8 points"))
        assertFalse(fineLocalSpec.contains("14000"))
        val fineLocalRoute = DrawingMacro.drawInkRouteBlock(style = InkStyle.FINE, localEngine = true)
        assertTrue(fineLocalRoute.contains("5500") && fineLocalRoute.contains("المحرك المحلي"))
        assertFalse(fineLocalRoute.contains("14000"))
        // DEFAULT/BOLD لا يتأثران بخيار المحرك المحلي (نصهما القديم حرفياً)
        assertEquals(DrawingMacro.drawInkKnowledgeBlock(), DrawingMacro.drawInkKnowledgeBlock(InkStyle.DEFAULT, localEngine = true))
        assertEquals(DrawingMacro.drawInkKnowledgeBlock(InkStyle.BOLD), DrawingMacro.drawInkKnowledgeBlock(InkStyle.BOLD, localEngine = true))
        assertEquals(DrawingMacro.drawInkActionSpec(), DrawingMacro.drawInkActionSpec(InkStyle.DEFAULT, localEngine = true))
        assertEquals(DrawingMacro.drawInkActionSpec(InkStyle.BOLD), DrawingMacro.drawInkActionSpec(InkStyle.BOLD, localEngine = true))
        assertEquals(DrawingMacro.drawInkRouteBlock(), DrawingMacro.drawInkRouteBlock(localEngine = true))

        // رسائل الرفض لكل نمط (default = النص القديم)
        val defErr = DrawingMacro.drawInkLimitError()
        assertTrue(defErr.contains("ألوان 0..7") && defErr.contains("وعرض 1..8") && defErr.contains("0..100"))
        assertTrue(defErr.contains("1..64 ضربة") && defErr.contains("≤768 نقطة"))
        assertFalse(defErr.contains("[fine]") || defErr.contains("[bold]"))
        val fineErr = DrawingMacro.drawInkLimitError(InkStyle.FINE)
        assertTrue(fineErr.contains("draw_ink [fine]") && fineErr.contains("ألوان 0..11") && fineErr.contains("42.5"))
        assertTrue(fineErr.contains("1..128 ضربة") && fineErr.contains("2..160 نقطة") && fineErr.contains("≤2048 نقطة"))
        val boldErr = DrawingMacro.drawInkLimitError(InkStyle.BOLD)
        assertTrue(boldErr.contains("draw_ink [bold]") && boldErr.contains("وعرض 5..8") && boldErr.contains("1..32 ضربة"))
    }

    @Test
    fun fineAndBoldExamples_validStreamableAndColoured() {
        val client = LocalVlmClient()

        // مثال FINE: عين بتفاصيل وتظليل هاتش — ألوان 8/9/10/11 · عشرات · 21 ضربة
        val fineRaw = DrawingMacro.DRAW_INK_FINE_EXAMPLE
        assertTrue(fineRaw.startsWith("""{"action":"draw_ink","strokes":[["""))
        assertTrue(fineRaw.contains("42")) // عشرات في النص
        assertTrue(fineRaw.contains("."))
        val fineParsed = client.parseActionJson(fineRaw, 1080, 2400, inkStyle = InkStyle.FINE) as? VlmAction.DrawInk
        assertNotNull(fineParsed)
        val fineDrawing = fineParsed!!.drawing
        assertEquals(InkStyle.FINE, fineDrawing.style)
        assertEquals(21, fineDrawing.strokeCount)
        assertTrue(fineDrawing.strokeCount in 1..InkStyle.FINE.maxStrokes)
        assertTrue(fineDrawing.pointCount in 1..InkStyle.FINE.maxPoints)
        val fineColors = fineDrawing.strokes.map { it.colorIndex }.toSet()
        assertTrue(fineColors.any { it >= 8 }) // يستخدم الألوان الإضافية
        assertTrue(fineColors.containsAll(listOf(8, 9, 10, 11)))
        assertTrue(fineDrawing.strokes.any { it.width == 1 } && fineDrawing.strokes.any { it.width == 3 })
        assertTrue(fineDrawing.strokes.any { it.closed })
        fineDrawing.strokes.forEach { s ->
            assertTrue(s.width in 1..8)
            assertEquals(1000, s.coordScale)
            s.points.forEach { p ->
                assertTrue(p.x in 0..1000 && p.y in 0..1000)
            }
        }
        // قابل للبث الحيّ: كل الضربات تُعرض في FINE
        val fineSink = RecordingSink()
        val fineStream = InkStreamParser(fineSink, InkStyle.FINE)
        fineStream.feed(fineRaw)
        assertEquals(fineDrawing.strokeCount, fineStream.previewStrokes.size)
        assertTrue(fineStream.previewStrokes.any { it.closed })
        assertEquals(fineDrawing.strokes, fineStream.previewStrokes)
        // صالح تحت FINE فقط (ألوان 8..11 مرفوضة في DEFAULT · العروض <5 مرفوضة في BOLD)
        assertTrue(client.parseActionJson(fineRaw, 1080, 2400) is VlmAction.Error)
        assertTrue(client.parseActionJson(fineRaw, 1080, 2400, inkStyle = InkStyle.BOLD) is VlmAction.Error)

        // مثال BOLD: قطة كرتونية — عروض 5..8 فقط · 13 ضربة · ألوان 0..7
        val boldRaw = DrawingMacro.DRAW_INK_BOLD_EXAMPLE
        assertTrue(boldRaw.startsWith("""{"action":"draw_ink","strokes":[["""))
        val boldParsed = client.parseActionJson(boldRaw, 1080, 2400, inkStyle = InkStyle.BOLD) as? VlmAction.DrawInk
        assertNotNull(boldParsed)
        val boldDrawing = boldParsed!!.drawing
        assertEquals(InkStyle.BOLD, boldDrawing.style)
        assertEquals(13, boldDrawing.strokeCount)
        assertTrue(boldDrawing.strokeCount in 1..InkStyle.BOLD.maxStrokes)
        assertTrue(boldDrawing.strokes.all { it.width in 5..8 })
        assertTrue(boldDrawing.strokes.all { it.colorIndex in 0..7 })
        assertTrue(boldDrawing.strokes.any { it.closed })
        boldDrawing.strokes.forEach { s ->
            s.points.forEach { p -> assertTrue(p.x in 0..100 && p.y in 0..100) }
            assertEquals(100, s.coordScale)
        }
        val boldStream = InkStreamParser(null, InkStyle.BOLD)
        boldStream.feed(boldRaw)
        assertEquals(boldDrawing.strokeCount, boldStream.previewStrokes.size)
    }

    // ===== (7) الهندسة: nib أنحف + مجال trace =====

    @Test
    fun nibFactor_fineThinnerOnlyForWidths1to3_andTraceRespectsScale() {
        // DEFAULT/العريض: 0.24 + 0.17×العرض (كما كان حرفياً)
        assertEquals(0.41f, InkDrawing.nibFactor(1, 100), 0.0001f)
        assertEquals(0.75f, InkDrawing.nibFactor(3, 100), 0.0001f)
        assertEquals(0.92f, InkDrawing.nibFactor(4, 100), 0.0001f)
        assertEquals(1.60f, InkDrawing.nibFactor(8, 100), 0.0001f)
        // FINE: العروض 1..3 أنحف من الافتراضي · العروض 4..8 كما هي
        assertEquals(0.21f, InkDrawing.nibFactor(1, 1000), 0.0001f)
        assertEquals(0.31f, InkDrawing.nibFactor(2, 1000), 0.0001f)
        assertEquals(0.41f, InkDrawing.nibFactor(3, 1000), 0.0001f)
        for (w in 1..3) assertTrue(InkDrawing.nibFactor(w, 1000) < InkDrawing.nibFactor(w, 100))
        for (w in 4..8) assertEquals(InkDrawing.nibFactor(w, 100), InkDrawing.nibFactor(w, 1000), 0.0001f)

        // trace الافتراضي (المقياس 100) محفوظ
        val legacyStroke = InkStroke(1, 3, listOf(InkPoint(10, 10), InkPoint(40, 20), InkPoint(80, 70)))
        var lastX = -1f
        var lastY = -1f
        var segments = 0
        legacyStroke.trace { _, _, _, _, x, y ->
            segments++
            assertTrue(x in 0f..100f && y in 0f..100f)
            lastX = x
            lastY = y
        }
        assertEquals(2, segments)
        assertEquals(80f, lastX, 0.001f)
        assertEquals(70f, lastY, 0.001f)

        // trace في FINE: أعشار 0..1000 (بلا قصّ عند 100)
        val fineStroke = InkStroke(9, 2, listOf(InkPoint(100, 200), InkPoint(500, 300), InkPoint(900, 400)), 1000)
        var fineLastX = -1f
        var fineLastY = -1f
        var fineSegments = 0
        fineStroke.trace { _, _, _, _, x, y ->
            fineSegments++
            assertTrue(x in 0f..1000f && y in 0f..1000f)
            fineLastX = x
            fineLastY = y
        }
        assertEquals(2, fineSegments)
        assertEquals(900f, fineLastX, 0.001f)
        assertEquals(400f, fineLastY, 0.001f)
        // الحدّ الأقصى في trace للـfine هو 1000 (نقاط تحكّم قد تتجاوزه نظرياً فتُقصّ إلى 1000)
        val edgeStroke = InkStroke(0, 1, listOf(InkPoint(990, 10), InkPoint(1000, 20), InkPoint(995, 990)), 1000)
        edgeStroke.trace { a, b, c, d, x, y ->
            assertTrue(a in 0f..1000f && b in 0f..1000f && c in 0f..1000f && d in 0f..1000f)
            assertTrue(x in 0f..1000f && y in 0f..1000f)
        }
    }
}
