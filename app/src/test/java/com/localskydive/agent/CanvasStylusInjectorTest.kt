package com.localskydive.agent

import com.localskydive.agent.engine.CanvasStylusInjector
import com.localskydive.agent.engine.DrawingMacro
import com.localskydive.agent.engine.DrawingRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1.6 — اختبارات وحدة للرسم على كانفس Notes/PENUP بإيماءات **stylus** عبر Shizuku (بطاقة t_13c5fda6):
 *  - تحويل النقاط إلى أوامر `input stylus motionevent DOWN/MOVE/UP` (شل واحد لكل ضربة/قطعة)
 *    و`input stylus swipe` للخط المستقيم القصير فقط (ممنوع `input swipe` العادي بلا stylus).
 *  - التقطيع: كل قطعة ≥2 نقطة و≤96 نقطة (نقطة الحد مشتركة) + سقف النقاط الكلي (MAX_DENSE_POINTS).
 *  - حصر الإحداثيات داخل الشاشة وإسقاط NaN.
 *  - سلوك غياب Shizuku: لا أهلية (isEligible=false)، المسار الفعّال يرجع لـdraw_ink + رسالة واضحة،
 *    والافتراضي العام يبقى draw_ink (إعداد «الرسم على كانفس» مطفأ افتراضياً).
 *  - قراءة رمز الخروج من مخرجات الشل (OK (exit=0) / exit=N / Error…).
 */
class CanvasStylusInjectorTest {

    private val sw = 1440
    private val sh = 3120

    // ===== (1) تحويل النقاط إلى أوامر motionevent =====

    @Test
    fun motionCommand_buildsDownMoveUpInSingleShellString() {
        val cmd = CanvasStylusInjector.motionCommand(listOf(100 to 200, 110 to 200, 110 to 210))
        assertEquals(
            "input stylus motionevent DOWN 100 200; " +
                "input stylus motionevent MOVE 110 200; " +
                "input stylus motionevent UP 110 210",
            cmd
        )
        assertFalse(cmd.contains("\n"))
        // نقطتان → DOWN + UP فقط
        assertEquals(
            "input stylus motionevent DOWN 5 6; input stylus motionevent UP 7 8",
            CanvasStylusInjector.motionCommand(listOf(5 to 6, 7 to 8))
        )
        // أقل من نقطتين → فارغ
        assertEquals("", CanvasStylusInjector.motionCommand(listOf(5 to 6)))
        // لا وجود لـ`input swipe` أو `input motionevent` بلا stylus في أي أمر
        assertFalse(cmd.contains("input swipe"))
        assertFalse(cmd.contains("input motionevent"))
    }

    @Test
    fun planForPath_densifiesEveryAbout10px_andClampsInsideScreen() {
        // مستقيم 400px (أطول من حد swipe القصير 160) → motionevent بنقاط كل ~10px (8..12)
        val plan = CanvasStylusInjector.planForPath(listOf(500f to 300f, 900f to 300f), sw, sh)
        assertFalse(plan.isEmpty)
        assertFalse(plan.usesSwipe)
        assertEquals(1, plan.chunks.size)
        val chunk = plan.chunks[0]
        assertEquals(500 to 300, chunk.points.first())
        assertEquals(900 to 300, chunk.points.last())
        assertEquals(41, chunk.points.size) // 400/10 + 1
        assertEquals(39, plan.moveCount)
        assertEquals(41, plan.totalPoints)
        assertTrue(chunk.points.all { it.second == 300 })
        for (i in 1 until chunk.points.size) {
            val step = chunk.points[i].first - chunk.points[i - 1].first
            assertTrue("step=$step", step in 8..12)
        }
        assertTrue(chunk.command.startsWith("input stylus motionevent DOWN 500 300; "))
        assertTrue(chunk.command.endsWith("; input stylus motionevent UP 900 300"))
        assertEquals(39, Regex("input stylus motionevent MOVE ").findAll(chunk.command).count())

        // حصر خارج الشاشة: لا إحداثيات سالبة/خارج الحدود
        val clamped = CanvasStylusInjector.planForPath(listOf(-500f to -50f, 5000f to 9999f), sw, sh)
        assertFalse(clamped.isEmpty)
        assertEquals(0 to 0, clamped.chunks.first().points.first())
        assertEquals((sw - 1) to (sh - 1), clamped.chunks.last().points.last())
        assertTrue(clamped.chunks.all { c -> c.points.all { it.first in 0 until sw && it.second in 0 until sh } })
        assertTrue(clamped.chunks.all { it.command.startsWith("input stylus motionevent DOWN ") })

        // NaN/غير المحدود يُسقط؛ أقل من نقطتين صالحتين → خطة فارغة
        assertTrue(CanvasStylusInjector.planForPath(listOf(Float.NaN to 1f, 2f to 3f), sw, sh).isEmpty)
        assertTrue(CanvasStylusInjector.planForPath(listOf(1f to Float.POSITIVE_INFINITY, 2f to 3f), sw, sh).isEmpty)
        assertTrue(CanvasStylusInjector.planForPath(emptyList(), sw, sh).isEmpty)
        assertTrue(CanvasStylusInjector.planForPath(listOf(5f to 5f), sw, sh).isEmpty)
    }

    // ===== (2) swipe للخط المستقيم القصير فقط =====

    @Test
    fun shortStraightLine_usesStylusSwipeOnly_curvedOrLongUseMotionEvents() {
        // مستقيم قصير 100px → أمر واحد `input stylus swipe` فقط
        val shortLine = CanvasStylusInjector.planForPath(listOf(200f to 300f, 300f to 300f), sw, sh)
        assertEquals(1, shortLine.chunks.size)
        assertTrue(shortLine.usesSwipe)
        assertEquals(0, shortLine.moveCount)
        val cmd = shortLine.chunks[0].command
        assertEquals("input stylus swipe 200 300 300 300 250", cmd)
        assertFalse(cmd.contains("motionevent"))
        assertFalse(cmd.startsWith("input swipe "))
        val dur = cmd.substringAfterLast(' ').toInt()
        assertTrue(dur in CanvasStylusInjector.SHORT_SWIPE_MIN_MS..CanvasStylusInjector.SHORT_SWIPE_MAX_MS)
        assertEquals(dur, shortLine.chunks[0].let { CanvasStylusInjector.swipeCommand(200 to 300, 300 to 300, dur).substringAfterLast(' ').toInt() })

        // مستقيم قصير أطول (150px) → مدة أكبر ضمن الحدود
        val longer = CanvasStylusInjector.planForPath(listOf(200f to 300f, 350f to 300f), sw, sh)
        assertTrue(longer.usesSwipe)
        val longerDur = longer.chunks[0].command.substringAfterLast(' ').toInt()
        assertTrue(longerDur >= 250 && longerDur <= 800)

        // منحنى قصير (غير مستقيم) → motionevent وليس swipe
        val curved = CanvasStylusInjector.planForPath(listOf(200f to 300f, 250f to 340f, 300f to 300f), sw, sh)
        assertFalse(curved.usesSwipe)
        assertTrue(curved.chunks[0].command.startsWith("input stylus motionevent DOWN 200 300"))
        assertTrue(curved.moveCount > 0)

        // مستقيم طويل 400px (> 160) → motionevent (swipe للقصير فقط)
        val longLine = CanvasStylusInjector.planForPath(listOf(200f to 300f, 600f to 300f), sw, sh)
        assertFalse(longLine.usesSwipe)
        assertTrue(longLine.chunks[0].command.contains("input stylus motionevent MOVE "))

        // isShortStraightLine مباشرة
        assertTrue(CanvasStylusInjector.isShortStraightLine(listOf(10f to 10f, 60f to 10f, 110f to 10f)))
        assertFalse(CanvasStylusInjector.isShortStraightLine(listOf(10f to 10f, 60f to 40f, 110f to 10f)))
        assertFalse(CanvasStylusInjector.isShortStraightLine(listOf(10f to 10f, 300f to 10f)))
        assertFalse(CanvasStylusInjector.isShortStraightLine(listOf(10f to 10f, 10f to 10f)))
    }

    // ===== (3) التقطيع: كل قطعة ≥2 نقطة + حد أقصى للنقاط =====

    @Test
    fun chunkPoints_splitsIntoChunksEachAtLeastTwoPoints_underMaxCap() {
        val pts = (0 until 250).map { it.toFloat() to (it * 2).toFloat() }
        val chunks = CanvasStylusInjector.chunkPoints(pts, 96)
        assertEquals(3, chunks.size)
        assertEquals(listOf(96, 96, 60), chunks.map { it.size })
        assertTrue(chunks.all { it.size in 2..96 })
        // نقطة الحد مشتركة (لا انقطاع في المسار)
        assertEquals(chunks[0].last(), chunks[1].first())
        assertEquals(chunks[1].last(), chunks[2].first())
        assertEquals(pts.first(), chunks.first().first())
        assertEquals(pts.last(), chunks.last().last())
        var covered = 0
        for (c in chunks) covered += c.size - 1
        assertEquals(pts.size - 1, covered)

        // بالضبط السقف → قطعة واحدة؛ سقف + 1 → قطعتان (الثانية بنقطتين على الأقل)
        assertEquals(1, CanvasStylusInjector.chunkPoints(pts.take(96), 96).size)
        val plusOne = CanvasStylusInjector.chunkPoints(pts.take(97), 96)
        assertEquals(listOf(96, 2), plusOne.map { it.size })
        assertEquals(plusOne[0].last(), plusOne[1].first())

        // أقل من نقطتين → لا قطع
        assertTrue(CanvasStylusInjector.chunkPoints(emptyList(), 96).isEmpty())
        assertTrue(CanvasStylusInjector.chunkPoints(listOf(1f to 1f), 96).isEmpty())
        // سقف أصغر من 3 يُرفع لـ3 (تبقى كل قطعة ≥2 نقطة)
        val tiny = CanvasStylusInjector.chunkPoints(listOf(1f to 1f, 2f to 2f, 3f to 3f, 4f to 4f), 1)
        assertTrue(tiny.isNotEmpty() && tiny.all { it.size in 2..3 })
    }

    @Test
    fun buildDenseChunks_capsAtMaxDensePoints_andSplitsLongPathsWithSharedBoundaries() {
        // مستقيم 1000px → 101 نقطة (نقطة كل 10px) → قطعتان [96, 6] بنقطة حد مشتركة
        val chunks = CanvasStylusInjector.buildDenseChunks(listOf(100f to 100f, 1100f to 100f))
        assertEquals(listOf(96, 6), chunks.map { it.size })
        assertEquals(chunks[0].last(), chunks[1].first())
        assertEquals(100f to 100f, chunks.first().first())
        assertEquals(1100f to 100f, chunks.last().last())
        assertTrue(chunks.all { it.size in 2..CanvasStylusInjector.MAX_POINTS_PER_CHUNK })

        // مسار متعرج ضخم (> 720 نقطة بعد التكثيف) → يتوقف التوليد عند سقف MAX_DENSE_POINTS ثم يُقطَّع
        val zigzag = ArrayList<Pair<Float, Float>>()
        for (i in 0..200) {
            zigzag.add((10 + (i % 2) * 600).toFloat() to (10 + i * 12).toFloat())
        }
        val dense = CanvasStylusInjector.buildDenseChunks(zigzag)
        val unique = dense.sumOf { it.size } - (dense.size - 1).coerceAtLeast(0)
        assertEquals(CanvasStylusInjector.MAX_DENSE_POINTS, unique)
        assertEquals(8, dense.size) // 7 قطع ممتلئة (96) + قطعة أخيرة (55)
        assertTrue(dense.all { it.size in 2..CanvasStylusInjector.MAX_POINTS_PER_CHUNK })
        for (i in 1 until dense.size) assertEquals(dense[i - 1].last(), dense[i].first())

        // الخطة الكاملة: ≤ سقف النقاط، كل قطعة أمر DOWN…MOVE…UP في شل واحد، ولا swipe
        val plan = CanvasStylusInjector.planForPath(zigzag, sw, sh)
        assertEquals(CanvasStylusInjector.MAX_DENSE_POINTS, plan.totalPoints)
        assertEquals(8, plan.chunks.size)
        assertFalse(plan.usesSwipe)
        assertTrue(plan.moveCount > 0)
        assertEquals(plan.chunks.sumOf { it.moveCount }, plan.moveCount)
        for (c in plan.chunks) {
            assertFalse(c.swipe)
            assertEquals(1, Regex("input stylus motionevent DOWN ").findAll(c.command).count())
            assertEquals(1, Regex("input stylus motionevent UP ").findAll(c.command).count())
            assertTrue(c.command.contains("; input stylus motionevent MOVE "))
            assertFalse(c.command.contains("\n"))
            assertEquals(c.points.size - 2, c.moveCount)
        }
    }

    // ===== (4) قراءة رمز الخروج من مخرجات الشل =====

    @Test
    fun parseShellExit_readsExitCodeOnlyFromRealShellOutput() {
        assertEquals(0, CanvasStylusInjector.parseShellExit("OK (exit=0)"))
        assertEquals(0, CanvasStylusInjector.parseShellExit("exit=0"))
        assertEquals(0, CanvasStylusInjector.parseShellExit("exit=0\n"))
        assertEquals(0, CanvasStylusInjector.parseShellExit("exit=0\nsome warning"))
        assertEquals(1, CanvasStylusInjector.parseShellExit("exit=1\nError: something"))
        assertNull(CanvasStylusInjector.parseShellExit("Error: Shizuku is not running or permission not granted."))
        assertNull(CanvasStylusInjector.parseShellExit("Blocked by SafetyGuard: destructive shell command rejected."))
        assertNull(CanvasStylusInjector.parseShellExit("Shizuku exec error: NoSuchMethodException: newProcess"))
        assertNull(CanvasStylusInjector.parseShellExit(""))
        assertNull(CanvasStylusInjector.parseShellExit(null))
        assertNull(CanvasStylusInjector.parseShellExit("random output without exit code"))
    }

    // ===== (5) سلوك غياب Shizuku + المسار الافتراضي =====

    @Test
    fun eligibility_requiresShizukuAvailabilityAndDrawingAppPackage() {
        // الحزمة الصحيحة لـSamsung Notes (إصلاح ثابت الحزمة القديم com.samsung.android.app.note)
        assertEquals("com.samsung.android.app.notes", DrawingMacro.SAMSUNG_NOTES_PACKAGE)
        assertTrue(CanvasStylusInjector.isEligible("com.samsung.android.app.notes", true, true))
        assertTrue(CanvasStylusInjector.isEligible("com.sec.penup", true, true))
        // ليس تطبيق رسم → لا قلم
        assertFalse(CanvasStylusInjector.isEligible("com.whatsapp", true, true))
        assertFalse(CanvasStylusInjector.isEligible("", true, true))
        // Shizuku غير مصرَّح/غير شغّال (hasPermission=false) → لا قلم حتى لو التطبيق رسم
        assertFalse(CanvasStylusInjector.isEligible("com.samsung.android.app.notes", true, false))
        assertFalse(CanvasStylusInjector.isEligible("com.sec.penup", true, false))
        // خيار Shizuku Shell مطفأ في الإعدادات → لا قلم
        assertFalse(CanvasStylusInjector.isEligible("com.samsung.android.app.notes", false, true))
        assertFalse(CanvasStylusInjector.isEligible("com.sec.penup", false, false))
    }

    @Test
    fun missingShizuku_fallsBackToInkWithClearMessage_andCanvasSettingStaysDefaultOff() {
        val notesCmd = "ارسم حوت في Samsung Notes"
        val penupCmd = "ارسم حوت في PENUP"
        val plain = "ارسم حوت وفوقه نجوم زرقا"

        // (أ) طلب Notes/PENUP صريح + Shizuku جاهز → كانفس بالقلم
        assertEquals(DrawingRoute.CANVAS_NOTES, DrawingMacro.effectiveDrawingRoute(notesCmd, stylusReady = true))
        assertEquals(DrawingRoute.CANVAS_PENUP, DrawingMacro.effectiveDrawingRoute(penupCmd, stylusReady = true))
        assertFalse(DrawingMacro.stylusCanvasUnavailable(notesCmd, stylusReady = true))
        assertFalse(DrawingMacro.isInkOnlyDrawingGoal(notesCmd, stylusReady = true))

        // (ب) طلب صريح + Shizuku غير جاهز → draw_ink + رسالة واضحة (لا كانفس بلا قلم)
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.effectiveDrawingRoute(notesCmd, stylusReady = false))
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.effectiveDrawingRoute(penupCmd, stylusReady = false))
        assertTrue(DrawingMacro.stylusCanvasUnavailable(notesCmd, stylusReady = false))
        assertTrue(DrawingMacro.stylusCanvasUnavailable(penupCmd, stylusReady = false))
        assertTrue(DrawingMacro.isInkOnlyDrawingGoal(notesCmd, stylusReady = false))
        assertTrue(DrawingMacro.isInkOnlyDrawingGoal(penupCmd, stylusReady = false))
        val unavailablePrompt = DrawingMacro.drawInkRouteBlock(canvasStylusUnavailable = true)
        assertTrue(unavailablePrompt.contains(DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE))
        assertTrue(unavailablePrompt.contains("draw_ink"))
        assertTrue(unavailablePrompt.contains("Shizuku"))
        assertFalse(unavailablePrompt.contains("ممنوع open_app"))

        // (ج) الافتراضي العام يبقى draw_ink: أمر عادي + الإعداد مطفأ (حتى مع Shizuku جاهز)
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.effectiveDrawingRoute(plain, canvasSettingEnabled = false, stylusReady = true))
        assertTrue(DrawingMacro.isInkOnlyDrawingGoal(plain, canvasSettingEnabled = false, stylusReady = true))
        assertFalse(DrawingMacro.stylusCanvasUnavailable(plain, canvasSettingEnabled = false, stylusReady = true))

        // (د) إعداد «الرسم على كانفس» مفعّل + Shizuku جاهز → كانفس (Samsung Notes افتراضياً)
        assertEquals(DrawingRoute.CANVAS_NOTES, DrawingMacro.effectiveDrawingRoute(plain, canvasSettingEnabled = true, stylusReady = true))
        assertFalse(DrawingMacro.isInkOnlyDrawingGoal(plain, canvasSettingEnabled = true, stylusReady = true))
        assertFalse(DrawingMacro.stylusCanvasUnavailable(plain, canvasSettingEnabled = true, stylusReady = true))
        // وذكر التطبيق صراحةً يحتفظ بمساره (PENUP)
        assertEquals(DrawingRoute.CANVAS_PENUP, DrawingMacro.effectiveDrawingRoute(penupCmd, canvasSettingEnabled = true, stylusReady = true))

        // (هـ) الإعداد مفعّل + Shizuku غير جاهز → draw_ink + رسالة واضحة
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.effectiveDrawingRoute(plain, canvasSettingEnabled = true, stylusReady = false))
        assertTrue(DrawingMacro.stylusCanvasUnavailable(plain, canvasSettingEnabled = true, stylusReady = false))
        assertTrue(DrawingMacro.isInkOnlyDrawingGoal(plain, canvasSettingEnabled = true, stylusReady = false))

        // (و) inkOnly (تحويل قسري بعد فشل الكانفس) يفرض الصفحة العائمة دائماً ولا يطلق رسالة الشيزوكو
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.effectiveDrawingRoute(notesCmd, inkOnly = true, stylusReady = true))
        assertFalse(DrawingMacro.stylusCanvasUnavailable(notesCmd, inkOnly = true, stylusReady = false))

        // (ز) أوامر ليست رسمًا لا تُوجَّه للكانفس ولا تُطلق رسالة القلم
        val notDrawing = "غيّر لون الخلفية للوضع الداكن"
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.effectiveDrawingRoute(notDrawing, canvasSettingEnabled = true, stylusReady = true))
        assertFalse(DrawingMacro.stylusCanvasUnavailable(notDrawing, canvasSettingEnabled = true, stylusReady = false))
        assertFalse(DrawingMacro.isInkOnlyDrawingGoal(notDrawing, canvasSettingEnabled = true, stylusReady = false))

        // (ط) drawingRouteFlags (حساب موحّد لأعلام الحلقة) يوافق الدوال الثلاث
        val fNotesDown = DrawingMacro.drawingRouteFlags(notesCmd, stylusReady = false)
        assertTrue(fNotesDown.inkOnlyRoute)
        assertFalse(fNotesDown.canvasRequested)
        assertTrue(fNotesDown.stylusUnavailable)
        val fNotesUp = DrawingMacro.drawingRouteFlags(notesCmd, stylusReady = true)
        assertFalse(fNotesUp.inkOnlyRoute)
        assertTrue(fNotesUp.canvasRequested)
        assertFalse(fNotesUp.stylusUnavailable)
        val fPlainDefault = DrawingMacro.drawingRouteFlags(plain, canvasSettingEnabled = false, stylusReady = true)
        assertTrue(fPlainDefault.inkOnlyRoute)
        assertFalse(fPlainDefault.canvasRequested)
        assertFalse(fPlainDefault.stylusUnavailable)
        val fPlainCanvas = DrawingMacro.drawingRouteFlags(plain, canvasSettingEnabled = true, stylusReady = true)
        assertFalse(fPlainCanvas.inkOnlyRoute)
        assertTrue(fPlainCanvas.canvasRequested)
        assertFalse(fPlainCanvas.stylusUnavailable)

        // (ح) knowledgeBlock: الحقيقة الجديدة (stylus عبر Shizuku يرسم) + رسالة غياب Shizuku — والنص القديم أُزيل
        val kb = DrawingMacro.knowledgeBlock()
        assertTrue(kb.contains("stylus"))
        assertTrue(kb.contains("Shizuku"))
        assertTrue(kb.contains(DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE))
        assertTrue(kb.contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
        assertFalse(kb.contains("اللمس الآلي ما يرسم"))
        assertTrue(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE.contains("stylus"))
        assertTrue(DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE.contains("Shizuku"))
        assertTrue(DrawingMacro.STYLUS_CANVAS_UNAVAILABLE_MESSAGE.contains("draw_ink"))
    }
}
