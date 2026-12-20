package com.localskydive.agent

import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.VlmAction
import com.localskydive.agent.ink.DEFAULT_CANVAS_RECT_1000
import com.localskydive.agent.ink.InkBox
import com.localskydive.agent.ink.InkCanvasBaseline
import com.localskydive.agent.ink.InkCanvasProbe
import com.localskydive.agent.ink.InkCanvasStop
import com.localskydive.agent.ink.InkDrawing
import com.localskydive.agent.ink.InkPoint
import com.localskydive.agent.ink.InkSse
import com.localskydive.agent.ink.InkStreamParser
import com.localskydive.agent.ink.InkStroke
import com.localskydive.agent.ink.InkStrokeSink
import com.localskydive.agent.ink.inkCanvasArea
import com.localskydive.agent.ink.inkCanvasStop
import com.localskydive.agent.ink.inkCanvasStopMessage
import com.localskydive.agent.ink.inkDrawingFileName
import com.localskydive.agent.ink.inkPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * Freedive Phase 5 — اختبارات الرسم الحي بالبث (Pip Ink):
 *  1) نموذج الرسم (InkDrawing): الألوان الثمانية/العرض/الإحداثيات المعيارية 0..100/حدود الضربات والنقاط.
 *  2) محلّل بث SSE (InkStreamParser): البث الجزئي المقسّم، 8 ألوان، رفض الضربات التالفة/الخارجة/المبتورة،
 *     حدود 64 ضربة و768 نقطة، وأحداث SSE.
 *  3) تحليل draw_ink في LocalVlmClient + وضع target=canvas + عدم كسر draw_path/draw_shape القديمة.
 *  4) مواضع صفحة الرسم (inkPlacement) وحارس كانفس التطبيقات الخارجية (inkCanvasArea/inkCanvasStop).
 */
class InkStreamAndValidationTest {

    private fun row(vararg values: Int): List<Int> = values.toList()

    private class RecordingSink : InkStrokeSink {
        val batches = mutableListOf<List<InkStroke>>()
        val all: List<InkStroke> get() = batches.flatten()
        override fun onInkStrokes(strokes: List<InkStroke>) {
            batches.add(strokes)
        }
    }

    // ===== (1) InkDrawing — النموذج الصارم =====

    @Test
    fun model_acceptsValidStroke_andClosedFlag() {
        val builder = InkDrawing.Builder()
        val open = builder.add(row(4, 3, 10, 20, 30, 40, 50, 60))
        assertNotNull(open)
        assertEquals(4, open!!.colorIndex)
        assertEquals(3, open.width)
        assertEquals(listOf(InkPoint(10, 20), InkPoint(30, 40), InkPoint(50, 60)), open.points)
        assertFalse(open.closed)

        val closed = builder.add(row(1, 2, 10, 10, 30, 10, 30, 30, 10, 10))
        assertNotNull(closed)
        assertTrue(closed!!.closed)

        val drawing = builder.finish()
        assertNotNull(drawing)
        assertEquals(2, drawing!!.strokeCount)
        assertEquals(7, drawing.pointCount)
        assertTrue(InkDrawing.COLORS.size == 8)
    }

    @Test
    fun model_rejectsOutOfRangeColorWidthCoordsAndRowShape() {
        // لون خارج 0..7
        assertNull(InkDrawing.Builder().add(row(8, 2, 10, 10, 20, 20)))
        assertNull(InkDrawing.Builder().add(row(-1, 2, 10, 10, 20, 20)))
        // عرض خارج 1..8
        assertNull(InkDrawing.Builder().add(row(1, 0, 10, 10, 20, 20)))
        assertNull(InkDrawing.Builder().add(row(1, 9, 10, 10, 20, 20)))
        // إحداثيات خارج 0..100
        assertNull(InkDrawing.Builder().add(row(1, 2, 10, 10, 101, 20)))
        assertNull(InkDrawing.Builder().add(row(1, 2, -1, 10, 20, 20)))
        assertNull(InkDrawing.Builder().add(row(1, 2, 10, 10, 20, 100).let { it + listOf(101) }))
        // طول صف غير زوجي / أقل من نقطتين / أكبر من 64 نقطة
        assertNull(InkDrawing.Builder().add(row(1, 2, 10, 10, 20)))
        assertNull(InkDrawing.Builder().add(row(1, 2, 10, 10)))
        val tooLong = row(0, 1) + List(130) { 10 } // 65 نقطة → 132 قيمة > MAX_ROW(130)
        assertNull(InkDrawing.Builder().add(tooLong))
        // الحدود المسموحة بالضبط: 64 نقطة (صف بطول MAX_ROW=130)
        val maxRow = row(0, 1) + List(128) { 50 }
        assertEquals(InkDrawing.MAX_ROW, maxRow.size)
        assertNotNull(InkDrawing.Builder().add(maxRow))
    }

    @Test
    fun model_enforcesMaxStrokes64_andMaxPoints768() {
        val builder = InkDrawing.Builder()
        repeat(InkDrawing.MAX_STROKES) {
            assertNotNull(builder.add(row(1, 2, 10, 10, 20, 20)))
        }
        // الضربة 65 مرفوضة
        assertNull(builder.add(row(1, 2, 10, 10, 20, 20)))
        assertNotNull(builder.finish())

        // 768 نقطة = 12 ضربة × 64 نقطة (كل صف 130 قيمة)
        val fullRow = row(0, 1) + List(128) { 20 }
        val pointsBuilder = InkDrawing.Builder()
        repeat(12) { assertNotNull(pointsBuilder.add(fullRow)) }
        // أي نقطة إضافية تتجاوز 768 مرفوضة
        assertNull(pointsBuilder.add(row(0, 1, 10, 10, 20, 20)))
        val drawing = pointsBuilder.finish()
        assertNotNull(drawing)
        assertEquals(768, drawing!!.pointCount)
    }

    @Test
    fun model_fromRejectsWholeDrawingWhenAnyRowInvalid_andMatchesPreview() {
        val validRows = listOf(
            row(1, 3, 10, 20, 30, 40),
            row(4, 2, 50, 50, 60, 70, 80, 90),
            row(2, 1, 5, 5, 15, 15)
        )
        val drawing = InkDrawing.from(validRows)
        assertNotNull(drawing)
        assertEquals(3, drawing!!.strokeCount)
        assertNull(InkDrawing.from(emptyList()))
        assertNull(InkDrawing.from(listOf(validRows[0], row(9, 2, 10, 10, 20, 20), validRows[2])))

        val strokes = drawing.strokes
        assertTrue(drawing.matchesPreview(strokes.take(1)))
        assertTrue(drawing.matchesPreview(strokes.take(2)))
        assertTrue(drawing.matchesPreview(emptyList()))
        assertTrue(drawing.matchesPreview(strokes))
        // ضربة مختلفة في المنتصف → لا تطابق
        val changed = listOf(strokes[0], InkStroke(4, 2, listOf(InkPoint(50, 50), InkPoint(60, 70))), strokes[2])
        assertFalse(drawing.matchesPreview(changed))
        // معاينة أطول من الرسم النهائي → لا تطابق
        assertFalse(drawing.matchesPreview(strokes + strokes[0]))
    }

    @Test
    fun strokeTrace_emitsCubicPerSegment() {
        val stroke = InkStroke(1, 3, listOf(InkPoint(10, 10), InkPoint(40, 20), InkPoint(80, 70), InkPoint(10, 10)))
        var segments = 0
        var lastX = -1f
        var lastY = -1f
        stroke.trace { _, _, _, _, x, y ->
            segments++
            lastX = x
            lastY = y
        }
        assertTrue(stroke.closed)
        assertEquals(stroke.points.size - 1, segments)
        assertEquals(10f, lastX, 0.001f)
        assertEquals(10f, lastY, 0.001f)
    }

    // ===== (2) InkStreamParser — بث SSE خطاً بخط =====

    private val fullJson =
        """{"action":"draw_ink","strokes":[[1,3,10,20,30,40],[4,2,50,50,60,70,80,90]],"reason":"ok"}"""

    @Test
    fun stream_parsesAllRowsInOneChunk_asSingleEmission() {
        val sink = RecordingSink()
        val parser = InkStreamParser(sink)
        parser.feed(fullJson)
        assertEquals(1, sink.batches.size)
        assertEquals(2, sink.all.size)
        assertEquals(2, parser.previewStrokes.size)
        assertEquals(InkPoint(10, 20), parser.previewStrokes[0].points[0])
        assertEquals(4, parser.previewStrokes[1].colorIndex)
        assertTrue(parser.stopped)
        // لا ضربات إضافية بعد توقف البث
        parser.feed(", [1,1,1,1,1,1]")
        assertEquals(2, parser.previewStrokes.size)
        assertEquals(1, sink.batches.size)
    }

    @Test
    fun stream_fragmentedDeltas_emitOnlyCompleteStrokes() {
        val sink = RecordingSink()
        val parser = InkStreamParser(sink)
        val splitBeforeFirstClose = """{"action":"draw_ink","strokes":[[1,3,10,20,30,40"""
        parser.feed(splitBeforeFirstClose)
        assertEquals(0, parser.previewStrokes.size)
        assertEquals(0, sink.batches.size)
        assertFalse(parser.stopped)

        // 1) أغلق الضربة الأولى
        parser.feed("]")
        assertEquals(1, parser.previewStrokes.size)
        assertEquals(1, sink.batches.size)

        // 2) الجزء الثاني مقسّم عبر عدة deltas (في وسط الأرقام والقوائم)
        val rest = """,[4,2,50,50,60,70,80,90]],"reason":"ok"}"""
        var i = 0
        while (i < rest.length) {
            val step = if (i % 3 == 0) 1 else 2
            parser.feed(rest.substring(i, minOf(rest.length, i + step)))
            i += step
        }
        assertEquals(2, parser.previewStrokes.size)
        assertEquals(4, parser.previewStrokes[1].colorIndex)
        assertEquals(3, parser.previewStrokes[1].points.size)
        assertTrue(parser.stopped)
        // الإرسال حدث على دفعات (أول ضربة ثم الثانية عند اكتمالها)
        assertEquals(2, sink.batches.size)
    }

    @Test
    fun stream_allowsWhitespaceAndNewlinesBetweenTokens() {
        val sink = RecordingSink()
        val parser = InkStreamParser(sink)
        parser.feed(
            "{ \"action\" : \"draw_ink\" ,\n \"strokes\" : [\n  [1, 2, 10, 20, 30, 40] ,\n  [ 4 , 2 , 50 , 50 , 60 , 70 ]\n ]\n}"
        )
        assertEquals(2, parser.previewStrokes.size)
        assertEquals(2, parser.previewStrokes[0].width)
        assertEquals(listOf(InkPoint(50, 50), InkPoint(60, 70)), parser.previewStrokes[1].points)
        assertTrue(parser.stopped)
    }

    @Test
    fun stream_rejectsMalformedAndOutOfRangeStrokes_stopsPreview() {
        // اللون 9 خارج 0..7 → الضربة الثانية تالفة: تتوقف المعاينة عندها فقط وتُرفض هي وما بعدها
        val badColorSink = RecordingSink()
        val p1 = InkStreamParser(badColorSink)
        p1.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,30,40],[9,2,10,20,30,40],[1,2,20,20,30,40]]}""")
        assertEquals(1, p1.previewStrokes.size)
        assertTrue(p1.stopped)
        assertFalse(p1.previewStrokes.any { it.colorIndex == 9 })

        // إحداثية 101 خارج 0..100 في الضربة الأولى
        val p2 = InkStreamParser(null)
        p2.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,101,40],[1,2,20,20,30,40]]}""")
        assertEquals(0, p2.previewStrokes.size)
        assertTrue(p2.stopped)

        // عدد قيم فردي / أقل من نقطتين
        val p3 = InkStreamParser(null)
        p3.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,30]]}""")
        assertEquals(0, p3.previewStrokes.size)
        assertTrue(p3.stopped)
        val p4 = InkStreamParser(null)
        p4.feed("""{"action":"draw_ink","strokes":[[1,2,10,20]]}""")
        assertEquals(0, p4.previewStrokes.size)
        assertTrue(p4.stopped)

        // قيمة سالبة/غير رقمية في الصف
        val p5 = InkStreamParser(null)
        p5.feed("""{"action":"draw_ink","strokes":[[1,2,10,-20,30,40]]}""")
        assertEquals(0, p5.previewStrokes.size)
        assertTrue(p5.stopped)
        val p6 = InkStreamParser(null)
        p6.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,abc,40]]}""")
        assertEquals(0, p6.previewStrokes.size)
        assertTrue(p6.stopped)
    }

    @Test
    fun stream_truncatedStrokeNeverEmitted_andCompleteRowResumes() {
        val sink = RecordingSink()
        val parser = InkStreamParser(sink)
        parser.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,30,40],[2,""")
        assertEquals(1, parser.previewStrokes.size)
        assertFalse(parser.stopped)
        // مقطع مقطوع في وسط النقطة (بلا قوس إغلاق) لا يُعرض شيء
        parser.feed("3,50")
        assertEquals(1, parser.previewStrokes.size)
        assertEquals(1, sink.batches.size)
        // إكمال الصف يعرضه
        parser.feed(",60,70,80]")
        assertEquals(2, parser.previewStrokes.size)
        assertEquals(InkStroke(2, 3, listOf(InkPoint(50, 60), InkPoint(70, 80))), parser.previewStrokes[1])

        // بث مبتور ينتهي قبل إغلاق الصف الأخير: لا ضربة ناقصة تُعرض
        val truncated = InkStreamParser(null)
        truncated.feed("""{"action":"draw_ink","strokes":[[1,2,10,20,30,40],[4,2,50,50,60""")
        assertEquals(1, truncated.previewStrokes.size)
        assertFalse(truncated.previewStrokes.any { it.colorIndex == 4 })
    }

    @Test
    fun stream_ignoresOtherActionsAndWrongKeyOrder() {
        val sink = RecordingSink()
        val answer = InkStreamParser(sink)
        answer.feed("""{"action":"answer","text":"no [draw] here","reason":"x"}""")
        assertEquals(0, answer.previewStrokes.size)
        assertEquals(0, sink.batches.size)
        assertTrue(answer.stopped)

        // ترتيب مختلف للمفاتيح: لا معاينة (لكن التحليل النهائي يقبله) — البث لا يُخطئ
        val reordered = InkStreamParser(sink)
        reordered.feed("""{"strokes":[[1,2,10,20,30,40]],"action":"draw_ink"}""")
        assertEquals(0, reordered.previewStrokes.size)
        assertTrue(reordered.stopped)
        assertEquals(0, sink.batches.size)
    }

    @Test
    fun stream_stopsAfter64Strokes_andAfter768Points() {
        val rows64 = List(65) { "[1,2,10,10,20,20]" }.joinToString(",")
        val p64 = InkStreamParser(null)
        p64.feed("""{"action":"draw_ink","strokes":[$rows64]}""")
        assertEquals(InkDrawing.MAX_STROKES, p64.previewStrokes.size)
        assertTrue(p64.stopped)

        val bigRow = "[0,1," + List(128) { "20" }.joinToString(",") + "]"
        val rowsPoints = List(13) { bigRow }.joinToString(",")
        val p768 = InkStreamParser(null)
        p768.feed("""{"action":"draw_ink","strokes":[$rowsPoints]}""")
        assertEquals(12, p768.previewStrokes.size)
        assertEquals(InkDrawing.MAX_POINTS, p768.previewStrokes.sumOf { it.points.size })
        assertTrue(p768.stopped)
    }

    // ===== SSE helpers =====

    @Test
    fun sse_helpers_parseDataLinesDeltasFinishReasonAndUsage() {
        assertNull(InkSse.dataOf(""))
        assertNull(InkSse.dataOf(": keep-alive"))
        assertNull(InkSse.dataOf("event: message"))
        assertEquals("{}", InkSse.dataOf("data: {}"))
        assertEquals("[DONE]", InkSse.dataOf("  data: [DONE]  "))
        assertTrue(InkSse.isDone("[DONE]"))
        assertFalse(InkSse.isDone("{}"))

        val chunk = """{"choices":[{"delta":{"content":"{\"action\":"},"finish_reason":null}]}"""
        assertEquals("{\"action\":", InkSse.deltaContent(chunk))
        assertNull(InkSse.finishReason(chunk))
        val last = """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"completion_tokens":321}}"""
        assertNull(InkSse.deltaContent(last))
        assertEquals("stop", InkSse.finishReason(last))
        assertEquals(321, InkSse.completionTokens(last))
        assertEquals(0, InkSse.completionTokens(chunk))
        // أحداث usage بلا choices / JSON تالف / [DONE] → لا انهيار
        assertNull(InkSse.deltaContent("""{"choices":[],"usage":{"completion_tokens":5}}"""))
        assertNull(InkSse.deltaContent("not json"))
        assertNull(InkSse.deltaContent("[DONE]"))
        assertNull(InkSse.finishReason("not json"))
    }

    // ===== (3) parseActionJson — draw_ink =====

    @Test
    fun parseActionJson_drawInk_validOverlayDrawing() {
        val client = LocalVlmClient()
        val action = client.parseActionJson(fullJson, 1080, 2400) as? VlmAction.DrawInk
        assertNotNull(action)
        assertEquals(2, action!!.drawing.strokeCount)
        assertEquals(5, action.drawing.pointCount)
        assertFalse(action.canvas)
        assertTrue(action.canvasRect.isEmpty())
        assertEquals("ok", action.reason)

        // يقبل الأسماء البديلة للفعل drawing كحقل بدل strokes
        val alt = client.parseActionJson(
            """{"action":"ink","drawing":[[3,1,10,10,80,80]]}""", 1080, 2400
        )
        assertTrue(alt is VlmAction.DrawInk)
    }

    @Test
    fun parseActionJson_drawInk_canvasTargetAndRect() {
        val client = LocalVlmClient()
        val byTarget = client.parseActionJson(
            """{"action":"draw_ink","strokes":[[4,3,10,20,30,40,50,60]],"target":"canvas","canvas_rect":[100,200,900,800]}""",
            1080, 2400
        ) as? VlmAction.DrawInk
        assertNotNull(byTarget)
        assertTrue(byTarget!!.canvas)
        assertEquals(listOf(100f, 200f, 900f, 800f), byTarget.canvasRect)

        val byFlag = client.parseActionJson(
            """{"action":"draw_ink","strokes":[[4,3,10,20,30,40]],"canvas":true}""", 1080, 2400
        ) as? VlmAction.DrawInk
        assertNotNull(byFlag)
        assertTrue(byFlag!!.canvas)
        assertTrue(byFlag.canvasRect.isEmpty())

        // canvas_rect غير صالح الطول/القيم → يُتجاهل ويعود فارغاً (يُستخدم الوسط الافتراضي)
        val badRect = client.parseActionJson(
            """{"action":"draw_ink","strokes":[[4,3,10,20,30,40]],"canvas":true,"canvas_rect":[100,200]}""", 1080, 2400
        ) as? VlmAction.DrawInk
        assertNotNull(badRect)
        assertTrue(badRect!!.canvasRect.isEmpty())
    }

    @Test
    fun parseActionJson_drawInk_rejectsInvalidAndTruncatedDrawings() {
        val client = LocalVlmClient()
        // لون 8 خارج اللوحة
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[8,2,10,20,30,40]]}""", 1080, 2400) is VlmAction.Error)
        // إحداثية >100
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,10,20,101,40]]}""", 1080, 2400) is VlmAction.Error)
        // عرض 0
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,0,10,20,30,40]]}""", 1080, 2400) is VlmAction.Error)
        // بلا strokes
        assertTrue(client.parseActionJson("""{"action":"draw_ink","reason":"x"}""", 1080, 2400) is VlmAction.Error)
        // strokes ليست مصفوفة صفوف
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":"oops"}""", 1080, 2400) is VlmAction.Error)
        // صف فردي العدد / قصير
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,10,20,30]]}""", 1080, 2400) is VlmAction.Error)
        assertTrue(client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,10,20]]}""", 1080, 2400) is VlmAction.Error)
        // ضربة مبتورة (JSON مقطوع) → ليس DrawInk
        assertTrue(
            client.parseActionJson("""{"action":"draw_ink","strokes":[[1,2,10,20,30,40],[2,2,50""", 1080, 2400) !is VlmAction.DrawInk
        )
        // 65 ضربة → مرفوضة
        val rows65 = List(65) { "[1,2,10,10,20,20]" }.joinToString(",")
        assertTrue(
            client.parseActionJson("""{"action":"draw_ink","strokes":[$rows65]}""", 1080, 2400) is VlmAction.Error
        )
    }

    @Test
    fun parseActionJson_existingDragActionUnchanged() {
        val client = LocalVlmClient()
        val drag = client.parseActionJson("""{"action":"drag","from":[100,100],"to":[900,900]}""", 1080, 2400)
        assertTrue(drag is VlmAction.Drag)
    }

    // ===== (4) inkPlacement + حارس الكانفس =====

    @Test
    fun placement_centersInSafeArea() {
        val safe = InkBox(0, 100, 1080, 2300)
        val placed = inkPlacement(safe, 600, 700, null, emptyList(), 0)
        assertNotNull(placed)
        assertEquals(InkBox(240, 850, 840, 1550), placed)
    }

    @Test
    fun placement_avoidsOccupiedObstacle() {
        val safe = InkBox(0, 0, 1000, 2000)
        val obstacle = InkBox(300, 800, 700, 1200) // في المنتصف تماماً (موضع صفحة الرسم المثالي)
        val placed = inkPlacement(safe, 400, 400, null, listOf(obstacle), 16)
        assertNotNull(placed)
        val p = placed!!
        assertTrue(p.left >= safe.left && p.top >= safe.top && p.right <= safe.right && p.bottom <= safe.bottom)
        val intersects = p.intersect(obstacle).let { !it.isEmpty }
        assertFalse("يجب ألا تغطي الصفحة العائق", intersects)
        // تحترم الفجوة 16px
        val gapOk = p.bottom <= obstacle.top - 16 || p.top >= obstacle.bottom + 16 ||
            p.right <= obstacle.left - 16 || p.left >= obstacle.right + 16
        assertTrue(gapOk)
    }

    @Test
    fun placement_returnsNullWhenTooLargeOrAnchorOutside() {
        val safe = InkBox(0, 0, 500, 800)
        assertNull(inkPlacement(safe, 600, 400, null, emptyList(), 0))
        assertNull(inkPlacement(safe, 0, 400, null, emptyList(), 0))
        assertNull(inkPlacement(safe, 300, 400, null, emptyList(), -1))
        assertNull(inkPlacement(safe, 300, 400, InkBox(400, 400, 600, 600), emptyList(), 0))
        val ok = inkPlacement(safe, 300, 400, null, emptyList(), 0)
        assertNotNull(ok)
        assertEquals(300, ok!!.width)
        assertEquals(400, ok.height)
    }

    @Test
    fun canvasArea_defaultCenterAndClippedToSafeArea() {
        // الشاشة 1080×2400، شريط حالة 80، شريط ملاحة 120 → الآمن y ∈ [80, 2280]
        val def = inkCanvasArea(1080, 2400, 80, 120, null)
        assertNotNull(def)
        // 120..880 من 1080 = 129..950 · 200..800 من 2400 = 480..1920
        assertEquals(InkBox(129, 480, 950, 1920), def)
        assertEquals(DEFAULT_CANVAS_RECT_1000, listOf(120f, 200f, 880f, 800f))

        val full = inkCanvasArea(1080, 2400, 80, 120, listOf(0f, 0f, 1000f, 1000f))
        assertEquals(InkBox(0, 80, 1080, 2280), full)

        // منطقة أصغر من الحد الأدنى → null
        assertNull(inkCanvasArea(1080, 2400, 80, 120, listOf(400f, 400f, 500f, 500f)))
        // أبعاد شاشة/قائمة طلب غير صالحة
        assertNull(inkCanvasArea(0, 2400, 0, 0, null))
        val wrongLength = inkCanvasArea(1080, 2400, 80, 120, listOf(100f, 100f, 900f))
        assertEquals(def, wrongLength)
    }

    @Test
    fun canvasStop_ordersReasonsAndStopsCorrectly() {
        val area = InkBox(100, 500, 900, 1500)
        val baseline = InkCanvasBaseline("com.samsung.android.app.note", 11)
        fun probe(
            pkg: String = "com.samsung.android.app.note",
            win: Int = 11,
            interactive: Boolean = true,
            keyboard: Boolean = false,
            focused: Boolean = true,
            within: Boolean = true,
            covered: Boolean = false
        ) = InkCanvasProbe(pkg, win, interactive, keyboard, focused, within, covered)

        assertEquals(InkCanvasStop.NONE, inkCanvasStop(baseline, probe(), area))
        // ترتيب الفحوص: قفل الشاشة ثم الكيبورد ثم تغيّر التطبيق ثم النافذة ثم المنطقة
        assertEquals(InkCanvasStop.SCREEN_OFF, inkCanvasStop(baseline, probe(interactive = false, keyboard = true, pkg = "x"), area))
        assertEquals(InkCanvasStop.KEYBOARD_OPEN, inkCanvasStop(baseline, probe(keyboard = true, pkg = "x"), area))
        assertEquals(InkCanvasStop.APP_CHANGED, inkCanvasStop(baseline, probe(pkg = "com.android.chrome"), area))
        assertEquals(InkCanvasStop.APP_CHANGED, inkCanvasStop(baseline, probe(pkg = ""), area))
        assertEquals(InkCanvasStop.WINDOW_CHANGED, inkCanvasStop(baseline, probe(focused = false), area))
        assertEquals(InkCanvasStop.WINDOW_CHANGED, inkCanvasStop(baseline, probe(win = 12), area))
        assertEquals(InkCanvasStop.AREA_BLOCKED, inkCanvasStop(baseline, probe(within = false), area))
        assertEquals(InkCanvasStop.AREA_BLOCKED, inkCanvasStop(baseline, probe(covered = true), area))
        assertEquals(InkCanvasStop.AREA_BLOCKED, inkCanvasStop(baseline, probe(), InkBox(10, 10, 10, 200)))

        // رسالة عربية لكل سبب (عدا NONE)
        assertTrue(inkCanvasStopMessage(InkCanvasStop.NONE).isEmpty())
        for (stop in InkCanvasStop.values()) {
            if (stop != InkCanvasStop.NONE) assertTrue(inkCanvasStopMessage(stop).isNotBlank())
        }
    }

    @Test
    fun pngFileName_isShortAsciiWithStamp() {
        val name = inkDrawingFileName(LocalDateTime.of(2026, 12, 19, 23, 5, 9))
        assertEquals("LocalSkydive_ink_20261219_230509.png", name)
    }
}
