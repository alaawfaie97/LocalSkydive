package com.localskydive.agent

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.engine.DrawingMacro
import com.localskydive.agent.engine.DrawingPresets
import com.localskydive.agent.engine.DrawingRoute
import com.localskydive.agent.engine.DrawDebugRecorder
import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.PixelVerifier
import com.localskydive.agent.engine.ScreenVerifier
import com.localskydive.agent.engine.TurnVerifier
import com.localskydive.agent.engine.VlmAction
import com.localskydive.agent.ink.InkDrawing
import com.localskydive.agent.ink.InkStreamParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.1.0 — اختبارات وحدة لميزة الرسم (Samsung Notes / PENUP):
 *  - تحقق البكسل النقي (PixelVerifier) + اعتماده في TurnVerifier (🖌️)
 *  - تحليل draw_path / draw_paths / draw_shape وحدود النقاط والمدة
 *  - برستات الأشكال (نجمة/قلب/حوت) ضمن 0..1000
 *  - حارس دوران Pen mode / Close pen settings + حارس Undo/Reset canvas/Clear أثناء الرسم
 */
class DrawingFeaturesTest {

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    private fun solidThumb(w: Int, h: Int, color: Int): PixelVerifier.Thumb =
        PixelVerifier.thumbFromArgb(IntArray(w * h) { color }, w, h)

    // ===== (1) PixelVerifier — الدالة النقية =====

    @Test
    fun pixelVerifier_identicalIsZero_andModifiedRegionGivesRatio() {
        val before = solidThumb(8, 8, black)
        val after = solidThumb(8, 8, black)

        val same = PixelVerifier.compare(before, after, skipTopFraction = 0f)
        assertNotNull(same)
        assertEquals(0.0, same!!.changedRatio, 0.0001)
        assertEquals(0.0, same.meanAbsDiff, 0.0001)
        assertFalse(same.changed)
        assertEquals(0, same.changedPixels)
        assertEquals(64, same.comparedPixels)
        assertEquals(0, same.skippedTopRows)

        // تعديل مربع 2×2 (4 بكسل) أسفل الصورة → النسبة 4/64 وفرق الإضاءة 255
        val pixels = IntArray(64) { black }
        for (y in 5..6) for (x in 5..6) pixels[y * 8 + x] = white
        val modified = PixelVerifier.thumbFromArgb(pixels, 8, 8)
        val diff = PixelVerifier.compare(before, modified, skipTopFraction = 0f)!!
        assertEquals(4, diff.changedPixels)
        assertEquals(64, diff.comparedPixels)
        assertEquals(4.0 / 64.0, diff.changedRatio, 0.0001)
        assertEquals((4.0 * 255.0) / 64.0, diff.meanAbsDiff, 0.0001)
        assertTrue(diff.changed)
        assertEquals("6.3", diff.percentText())
        // نفس النسبة عبر الدالة المختصرة
        assertEquals(4.0 / 64.0, PixelVerifier.changedRatio(before, modified, skipTopFraction = 0f), 0.0001)
    }

    @Test
    fun pixelVerifier_skipsTopStatusBarRows() {
        val before = solidThumb(8, 8, black)
        // تغيير الصفّين العلويين فقط (شريط الحالة: الساعة/البطارية)
        val topChanged = IntArray(64) { black }
        for (y in 0..1) for (x in 0 until 8) topChanged[y * 8 + x] = white
        val topThumb = PixelVerifier.thumbFromArgb(topChanged, 8, 8)
        // استثناء أعلى 25% = صفّان → لا فرق ملحوظ
        val skipped = PixelVerifier.compare(before, topThumb, skipTopFraction = 0.25f)!!
        assertEquals(2, skipped.skippedTopRows)
        assertEquals(0, skipped.changedPixels)
        assertEquals(48, skipped.comparedPixels)
        assertEquals(0.0, skipped.changedRatio, 0.0001)
        assertFalse(skipped.changed)

        // تغيير بكسل واحد أسفل المنطقة المقارنة → 1/48 ≈ 2.08% ≥ 2% → changed
        val bottomChanged = IntArray(64) { black }
        bottomChanged[7 * 8 + 0] = white
        val bottomThumb = PixelVerifier.thumbFromArgb(bottomChanged, 8, 8)
        val res = PixelVerifier.compare(before, bottomThumb, skipTopFraction = 0.25f)!!
        assertEquals(1, res.changedPixels)
        assertEquals(1.0 / 48.0, res.changedRatio, 0.0001)
        assertTrue(res.changed)
    }

    @Test
    fun pixelVerifier_dimensionMismatchAndSmallDeltaAndThreshold() {
        val before = solidThumb(8, 8, black)
        val other = solidThumb(4, 4, black)
        assertNull(PixelVerifier.compare(before, other))

        // فرق بسيط 10 < 24 → لا يُعتبر تغيّرًا رغم meanAbsDiff=10
        val smallDelta = PixelVerifier.thumbFromArgb(IntArray(64) { 0xFF0A0A0A.toInt() }, 8, 8)
        val small = PixelVerifier.compare(before, smallDelta, skipTopFraction = 0f)!!
        assertEquals(0, small.changedPixels)
        assertEquals(0.0, small.changedRatio, 0.0001)
        assertEquals(10.0, small.meanAbsDiff, 0.01)
        assertFalse(small.changed)

        // فوق العتبة 2%: بكسلان من 64 = 3.125% → changed
        val two = IntArray(64) { black }
        two[0] = white; two[1] = white
        val res = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(two, 8, 8), skipTopFraction = 0f)!!
        assertEquals(2.0 / 64.0, res.changedRatio, 0.0001)
        assertTrue(res.changed)

        // تحت العتبة: بكسل واحد من 64 = 1.5625% → ليس changed
        val one = IntArray(64) { black }
        one[0] = white
        val resOne = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(one, 8, 8), skipTopFraction = 0f)!!
        assertEquals(1.0 / 64.0, resOne.changedRatio, 0.0001)
        assertFalse(resOne.changed)
    }

    @Test
    fun pixelVerifier_isDrawingGestureKinds() {
        listOf("drag", "swipe_path", "draw_path", "draw_paths", "draw_shape", "DRAW_PATH").forEach {
            assertTrue(it, PixelVerifier.isDrawingGesture(it))
        }
        listOf("tap", "long_press", "type", "scroll", "back", "").forEach {
            assertFalse(it, PixelVerifier.isDrawingGesture(it))
        }
        assertEquals(0.02, PixelVerifier.DRAWING_PIXEL_CHANGE_THRESHOLD, 0.0)
    }

    // ===== (1b) v2.1.1 — تحقق بكسل واعٍ بمنطقة الرسم (bbox) =====

    private val screenW = 1440
    private val screenH = 3120

    /** يحوّل مسارات 0..1000 (DrawingPresets) إلى بكسل الشاشة كما يفعل LocalVlmClient. */
    private fun toScreenPaths(paths: List<List<Pair<Float, Float>>>): List<List<Pair<Float, Float>>> =
        paths.map { path -> path.map { (x, y) -> (x * screenW / 1000f) to (y * screenH / 1000f) } }

    /**
     * يرسم المسارات على thumbnail بخلفية بيضاء بخط أسود (Bresenham) — يحاكي أثر القلم بعد التصغير
     * بنفس تحويل createScaledBitmap: العمود x بـ size/screenW والصف y بـ size/screenH.
     * [thickness] يحاكي سُمك ضربة القلم (الحوت في اللوق غطّى 6–12%).
     */
    private fun paintPathsOnThumb(
        screenPaths: List<List<Pair<Float, Float>>>,
        size: Int,
        thickness: Int = 1
    ): PixelVerifier.Thumb {
        val px = IntArray(size * size) { white }
        fun plot(x: Int, y: Int, ox: Int, oy: Int) {
            val xx = x + ox
            val yy = y + oy
            if (xx in 0 until size && yy in 0 until size) px[yy * size + xx] = black
        }
        fun line(x0: Int, y0: Int, x1: Int, y1: Int) {
            var x = x0
            var y = y0
            val dx = kotlin.math.abs(x1 - x0)
            val sx = if (x0 < x1) 1 else -1
            val dy = -kotlin.math.abs(y1 - y0)
            val sy = if (y0 < y1) 1 else -1
            var err = dx + dy
            while (true) {
                for (ox in 0 until thickness) for (oy in 0 until thickness) plot(x, y, ox, oy)
                if (x == x1 && y == y1) break
                val e2 = 2 * err
                if (e2 >= dy) { err += dy; x += sx }
                if (e2 <= dx) { err += dx; y += sy }
            }
        }
        for (path in screenPaths) {
            for (i in 0 until path.size - 1) {
                val x0 = (path[i].first * size / screenW).toInt().coerceIn(0, size - 1)
                val y0 = (path[i].second * size / screenH).toInt().coerceIn(0, size - 1)
                val x1 = (path[i + 1].first * size / screenW).toInt().coerceIn(0, size - 1)
                val y1 = (path[i + 1].second * size / screenH).toInt().coerceIn(0, size - 1)
                line(x0, y0, x1, y1)
            }
        }
        return PixelVerifier.thumbFromArgb(px, size, size)
    }

    @Test
    fun pixelVerifier_smallStarDiff_rejectedFullScreenButDetectedInDrawRegion() {
        val starPaths = toScreenPaths(DrawingPresets.star(350f, 270f, 0.16f))
        for (size in listOf(64, 128)) {
            val before = solidThumb(size, size, white)
            val after = paintPathsOnThumb(starPaths, size)

            // العيب القديم (توثيق): مقارنة الشاشة كاملةً ترفض النجمة 0.16 — أثرها < 2% من الشاشة
            val full = PixelVerifier.compare(before, after, region = null)!!
            assertFalse("size=$size full ratio=${full.changedRatio}", full.changed)
            assertTrue("size=$size", full.changedRatio < PixelVerifier.DRAWING_PIXEL_CHANGE_THRESHOLD)
            assertFalse(full.inRegion())

            // الإصلاح: المقارنة داخل منطقة الرسم (bbox + هامش) تُكتشف النجمة
            val region = PixelVerifier.drawRegionForPaths(starPaths, screenW, screenH, size, size)
            assertNotNull("size=$size", region)
            val scoped = PixelVerifier.compare(before, after, region = region!!.thumb)!!
            assertTrue("size=$size region ratio=${scoped.changedRatio}", scoped.changed)
            assertTrue(scoped.inRegion())
            assertEquals(scoped.comparedPixels, scoped.regionPixels)
            assertEquals(region.thumb.pixelCount, scoped.comparedPixels)
            assertTrue(scoped.changedPixels >= PixelVerifier.REGION_MIN_CHANGED_PIXELS)
            assertTrue(scoped.changedRatio >= PixelVerifier.DRAWING_PIXEL_CHANGE_THRESHOLD)
            assertTrue(scoped.changedRatio > full.changedRatio)
            // bbox ببكسل الشاشة يغطي النجمة: عرض ~220px وارتفاع ~450px (النجمة 0.16 من 1000×1.44 و1000×3.12)
            assertTrue("w=${region.screenWidthPx}", region.screenWidthPx in 200..240)
            assertTrue("h=${region.screenHeightPx}", region.screenHeightPx in 430..480)
        }
    }

    @Test
    fun pixelVerifier_regionZeroDiffAndInvalidInputs_areNotChanged() {
        val starPaths = toScreenPaths(DrawingPresets.star(350f, 270f, 0.16f))
        val before = solidThumb(128, 128, white)
        val after = solidThumb(128, 128, white)
        val region = PixelVerifier.drawRegionForPaths(starPaths, screenW, screenH, 128, 128)!!

        // فرق صفر داخل المنطقة ⇒ لا تغيير
        val res = PixelVerifier.compare(before, after, region = region.thumb)!!
        assertFalse(res.changed)
        assertEquals(0, res.changedPixels)
        assertEquals(region.thumb.pixelCount, res.comparedPixels)
        assertEquals(0.0, res.changedRatio, 0.0001)
        assertTrue(res.inRegion())

        // بكسل واحد متغيّر داخل منطقة كبيرة: النسبة ضئيلة + أقل من الحد الأدنى المطلق ⇒ ليس تغييراً
        val one = before.argb.copyOf()
        one[(region.thumb.top + 1) * 128 + (region.thumb.left + 1)] = black
        val resOne = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(one, 128, 128), region = region.thumb)!!
        assertEquals(1, resOne.changedPixels)
        assertFalse(resOne.changed)

        // الحد الأدنى المطلق: منطقة بكسل واحد متغيّر → النسبة 100% لكن changedPixels=1 < 2 ⇒ ليس تغييراً
        val single = PixelVerifier.ThumbRegion(64, 64, 64, 64)
        val onePx = before.argb.copyOf()
        onePx[64 * 128 + 64] = black
        val tiny = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(onePx, 128, 128), region = single)!!
        assertEquals(1, tiny.changedPixels)
        assertEquals(1.0, tiny.changedRatio, 0.0001)
        assertFalse(tiny.changed)
        // مع إلغاء الحد الأدنى المطلق (0) → النسبة وحدها ≥ 2% ⇒ تغيير
        val relaxed = PixelVerifier.compare(
            before, PixelVerifier.thumbFromArgb(onePx, 128, 128), region = single, regionMinChangedPixels = 0
        )!!
        assertTrue(relaxed.changed)

        // مدخلات غير صالحة ⇒ null (لا منطقة)
        assertNull(PixelVerifier.drawRegionForPaths(emptyList(), screenW, screenH, 128, 128))
        assertNull(PixelVerifier.drawRegionForPaths(listOf(listOf(1f to 1f)), 0, screenH, 128, 128))
        assertNull(PixelVerifier.drawRegionForPaths(listOf(listOf(Float.NaN to 1f)), screenW, screenH, 128, 128))

        // منطقة تقع كلها داخل صفوف شريط الحالة المستثناة ⇒ null (لا دليل بديل)
        val topOnly = PixelVerifier.drawRegionForPaths(
            listOf(listOf(500f to 10f, 600f to 50f)), screenW, screenH, 128, 128, padFraction = 0f
        )!!
        assertNull(PixelVerifier.compare(before, after, region = topOnly.thumb))
    }

    @Test
    fun pixelVerifier_bigWhaleDiff_detectedFullScreenAndInRegion() {
        val whalePaths = toScreenPaths(DrawingPresets.whale(500f, 580f, 0.42f))
        for (size in listOf(64, 128)) {
            val before = solidThumb(size, size, white)
            val after = paintPathsOnThumb(whalePaths, size, thickness = 2)
            val region = PixelVerifier.drawRegionForPaths(whalePaths, screenW, screenH, size, size)!!
            val full = PixelVerifier.compare(before, after, region = null)!!
            val scoped = PixelVerifier.compare(before, after, region = region.thumb)!!
            assertTrue("size=$size full ratio=${full.changedRatio}", full.changed)
            assertTrue("size=$size region ratio=${scoped.changedRatio}", scoped.changed)
            assertTrue(scoped.changedRatio >= full.changedRatio)
            assertTrue("w=${region.screenWidthPx}", region.screenWidthPx >= 550)
            assertTrue("h=${region.screenHeightPx}", region.screenHeightPx >= 800)
        }
    }

    @Test
    fun pixelVerifier_plainTapOnStaticScreen_reportsNoChange() {
        // النقر العادي (tap) ليس إيماءة رسم → لا يُمرَّر region إطلاقاً (مقارنة الشاشة كاملةً كما هي)
        assertFalse(PixelVerifier.isDrawingGesture("tap"))
        val before = solidThumb(64, 64, white)
        val after = solidThumb(64, 64, white)
        val static = PixelVerifier.compare(before, after)!!
        assertFalse(static.changed)
        assertEquals(0, static.changedPixels)
        assertFalse(static.inRegion())
        // شاشة ثابتة + بكسل واحد متغيّر (وميض/ضجيج) لا يكفي لإثبات تغيير
        val one = before.argb.copyOf()
        one[40 * 64 + 30] = black
        val resOne = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(one, 64, 64))!!
        assertEquals(1, resOne.changedPixels)
        assertFalse(resOne.changed)
    }

    // ===== (2) تحليل draw_path / draw_paths / draw_shape =====

    @Test
    fun drawPathParser_mapsPointsAndClampsDuration() {
        val client = LocalVlmClient()
        val parsed = client.parseActionJson(
            """{"action":"draw_path","points":[[100,200],[300,400],[500,600]],"duration_ms":99999,"reason":"خط منحني"}""",
            1000, 2000
        )
        assertTrue(parsed is VlmAction.DrawPath)
        val dp = parsed as VlmAction.DrawPath
        assertEquals(3, dp.points.size)
        assertEquals(100f, dp.points[0].first, 0.01f)
        assertEquals(400f, dp.points[0].second, 0.01f)
        assertEquals(500f, dp.points[2].first, 0.01f)
        assertEquals(1200f, dp.points[2].second, 0.01f)
        assertEquals(3000L, dp.durationMs)
        assertEquals("3pts", dp.rawSpec)
        assertEquals("خط منحني", dp.reason)

        val shortDur = client.parseActionJson(
            """{"action":"draw_path","points":[[0,0],[1000,1000]],"duration_ms":5}""",
            1000, 2000
        ) as VlmAction.DrawPath
        assertEquals(200L, shortDur.durationMs)

        // شكل مسطّح [x1,y1,x2,y2] وكائنات {"x","y"} ونص "x,y" كلها تُقبل
        val flat = client.parseActionJson(
            """{"action":"draw_path","points":[100,100,200,200,300,300]}""", 1000, 1000
        ) as VlmAction.DrawPath
        assertEquals(3, flat.points.size)
        val objs = client.parseActionJson(
            """{"action":"draw_path","points":[{"x":100,"y":100},{"x":200,"y":200}]}""", 1000, 1000
        ) as VlmAction.DrawPath
        assertEquals(2, objs.points.size)
        val strings = client.parseActionJson(
            """{"action":"draw_path","points":["100,100","200,200"]}""", 1000, 1000
        ) as VlmAction.DrawPath
        assertEquals(2, strings.points.size)
    }

    @Test
    fun drawPathParser_pointCountBounds() {
        val client = LocalVlmClient()
        // أقل من نقطتين → خطأ
        val one = client.parseActionJson("""{"action":"draw_path","points":[[100,100]]}""", 1000, 1000)
        assertTrue(one is VlmAction.Error)
        val empty = client.parseActionJson("""{"action":"draw_path","points":[]}""", 1000, 1000)
        assertTrue(empty is VlmAction.Error)
        val missing = client.parseActionJson("""{"action":"draw_path","reason":"بلا نقاط"}""", 1000, 1000)
        assertTrue(missing is VlmAction.Error)

        // أكثر من 200 نقطة → تقصّ إلى 200
        val many = (0 until 250).joinToString(",") { i -> "[${(i * 4) % 1000},${(i * 3) % 1000}]" }
        val capped = client.parseActionJson("""{"action":"draw_path","points":[$many]}""", 1000, 1000)
        assertTrue(capped is VlmAction.DrawPath)
        assertEquals(DrawingPresets.MAX_PATH_POINTS, (capped as VlmAction.DrawPath).points.size)
        assertEquals(200, DrawingPresets.MAX_PATH_POINTS)
        assertEquals(2, DrawingPresets.MIN_PATH_POINTS)
        assertEquals(30, DrawingPresets.MAX_PATHS)
        assertEquals(200L, DrawingPresets.MIN_DURATION_MS)
        assertEquals(3000L, DrawingPresets.MAX_DURATION_MS)
    }

    @Test
    fun drawPathsParser_multiplePathsAndLimits() {
        val client = LocalVlmClient()
        val parsed = client.parseActionJson(
            """{"action":"draw_paths","paths":[[[100,100],[200,200]],[[300,300],[400,400],[500,500]]],"duration_ms":600}""",
            1000, 1000
        )
        assertTrue(parsed is VlmAction.DrawPaths)
        val dps = parsed as VlmAction.DrawPaths
        assertEquals(2, dps.paths.size)
        assertEquals(2, dps.paths[0].size)
        assertEquals(3, dps.paths[1].size)
        assertEquals(600L, dps.durationMs)
        assertEquals("2paths", dps.rawSpec)

        // المسار غير الصالح (نقطة واحدة) يُسقط؛ إن لم يبق مسار → Error
        val mixed = client.parseActionJson(
            """{"action":"draw_paths","paths":[[[100,100]],[[300,300],[400,400]]]}""", 1000, 1000
        ) as VlmAction.DrawPaths
        assertEquals(1, mixed.paths.size)
        val allBad = client.parseActionJson(
            """{"action":"draw_paths","paths":[[[100,100]],[]]}""", 1000, 1000
        )
        assertTrue(allBad is VlmAction.Error)
        val none = client.parseActionJson("""{"action":"draw_paths"}""", 1000, 1000)
        assertTrue(none is VlmAction.Error)

        // >30 مسار → 30 كحد أقصى
        val manyPaths = (0 until 40).joinToString(",") { "[[100,100],[200,200]]" }
        val capped = client.parseActionJson("""{"action":"draw_paths","paths":[$manyPaths]}""", 1000, 1000) as VlmAction.DrawPaths
        assertEquals(DrawingPresets.MAX_PATHS, capped.paths.size)
    }

    @Test
    fun drawShapeParser_whaleStarHeart_andUnknownError() {
        val client = LocalVlmClient()
        val whale = client.parseActionJson(
            """{"action":"draw_shape","name":"whale","cx":500,"cy":580,"scale":0.42,"duration_ms":500,"reason":"حوت"}""",
            1000, 2000
        )
        assertTrue(whale is VlmAction.DrawShape)
        val ws = whale as VlmAction.DrawShape
        assertEquals("whale", ws.shapeName)
        assertEquals(DrawingPresets.whale(500f, 580f, 0.42f).size, ws.paths.size)
        assertTrue(ws.paths.size >= 4)
        ws.paths.forEach { path ->
            assertTrue(path.size in 2..200)
            path.forEach { (x, y) ->
                assertTrue("x=$x", x in 0f..1000f)
                assertTrue("y=$y", y in 0f..2000f)
            }
        }
        assertEquals(500L, ws.durationMs)
        assertTrue(ws.rawSpec.startsWith("whale@"))

        val starAr = client.parseActionJson(
            """{"action":"draw_shape","name":"نجمة","cx":350,"cy":270,"scale":0.16}""", 1440, 3120
        ) as VlmAction.DrawShape
        assertEquals("star", starAr.shapeName)
        assertEquals(1, starAr.paths.size)
        assertEquals(11, starAr.paths[0].size)

        val heart = client.parseActionJson(
            """{"action":"draw_shape","shape":"قلب","x":500,"y":500}""", 1000, 1000
        ) as VlmAction.DrawShape
        assertEquals("heart", heart.shapeName)
        assertEquals(1, heart.paths.size)
        assertEquals(33, heart.paths[0].size)

        val unknown = client.parseActionJson("""{"action":"draw_shape","name":"dragon"}""", 1000, 1000)
        assertTrue(unknown is VlmAction.Error)
        val noName = client.parseActionJson("""{"action":"draw_shape"}""", 1000, 1000)
        assertTrue(noName is VlmAction.Error)

        // حد المقياس: 0.99 → 0.6، 0.01 → 0.05
        val big = client.parseActionJson("""{"action":"draw_shape","name":"star","scale":0.99}""", 1000, 1000) as VlmAction.DrawShape
        assertTrue(big.rawSpec.contains("x0.6"))
        val tiny = client.parseActionJson("""{"action":"draw_shape","name":"star","scale":0.01}""", 1000, 1000) as VlmAction.DrawShape
        assertTrue(tiny.rawSpec.contains("x0.05"))
    }

    @Test
    fun drawingPresets_allShapesInBoundsAndValid() {
        listOf("whale", "star", "heart", "حوت", "نجمة", "قلب").forEach { name ->
            val paths = DrawingPresets.pathsFor(name, 500f, 500f, 0.2f)
            assertNotNull("name=$name", paths)
            assertTrue("name=$name", DrawingPresets.allPathsValid(paths!!))
            paths.forEach { path ->
                path.forEach { (x, y) ->
                    assertTrue("$name x=$x", x in 0f..1000f)
                    assertTrue("$name y=$y", y in 0f..1000f)
                }
            }
        }
        val star = DrawingPresets.star(500f, 500f, 0.2f)
        assertEquals(1, star.size)
        assertEquals(11, star[0].size)
        assertEquals(star[0].first(), star[0].last()) // مغلقة

        val whale = DrawingPresets.whale(500f, 500f, 0.2f)
        assertEquals(6, whale.size)
        // العين مسار قصير من نقطتين؛ نافورة الماء 3 مسارات فوق الرأس
        assertEquals(2, whale[2].size)
        assertTrue(whale[3].first().second < 500f)
        assertTrue(whale[4].first().second < whale[3].first().second)

        assertNull(DrawingPresets.pathsFor("dragon", 500f, 500f, 0.2f))
        assertEquals("heart", DrawingPresets.normalizeShapeName("قلب"))
        assertEquals("whale", DrawingPresets.normalizeShapeName("حوت"))
        assertEquals("star", DrawingPresets.normalizeShapeName("نجوم"))
        assertEquals(0.05f, DrawingPresets.clampScale(0.001f))
        assertEquals(0.60f, DrawingPresets.clampScale(5f))
        assertEquals(3000L, DrawingPresets.clampDuration(99999L))
    }

    // ===== (3) حُرّاس الرسم =====

    @Test
    fun drawingMacro_penSettingsGuard_allowsTwoCyclesThenBlocks() {
        val counts = mutableMapOf<String, Int>()
        // دورة 1: Pen mode + Close pen settings
        assertNull(DrawingMacro.penSettingsToggleGuardMessage(counts, true, "Pen mode"))
        assertEquals(1, DrawingMacro.penSettingsToggleCount(counts))
        assertNull(DrawingMacro.penSettingsToggleGuardMessage(counts, true, "Close pen settings"))
        assertEquals(2, DrawingMacro.penSettingsToggleCount(counts))
        // دورة 2
        assertNull(DrawingMacro.penSettingsToggleGuardMessage(counts, true, "Pen mode"))
        assertNull(DrawingMacro.penSettingsToggleGuardMessage(counts, true, "Close pen settings"))
        assertEquals(4, DrawingMacro.penSettingsToggleCount(counts))
        assertTrue(DrawingMacro.isPenSettingsToggleBlocked(counts))
        // النقرة الخامسة → منع برسالة توجيه للرسم فوراً
        val blocked = DrawingMacro.penSettingsToggleGuardMessage(counts, true, "Pen mode")
        assertNotNull(blocked)
        assertTrue(blocked!!.contains("draw_path"))
        assertEquals(4, DrawingMacro.penSettingsToggleCount(counts))

        // عناصر القلم الأخرى ليست عدّاد تدوير
        assertFalse(DrawingMacro.isPenSettingsControl("Favourite pen mode"))
        assertFalse(DrawingMacro.isPenSettingsControl("Add favourite pen"))
        assertFalse(DrawingMacro.isPenSettingsControl("Fountain pen"))
        assertTrue(DrawingMacro.isPenSettingsControl("Pen mode"))
        assertTrue(DrawingMacro.isPenSettingsControl("Close pen settings"))
        assertTrue(DrawingMacro.isPenSettingsControl("وضع القلم"))
        assertTrue(DrawingMacro.isPenSettingsControl("إغلاق إعدادات القلم"))

        // خارج سياق الرسم لا حارس ولا عدّ
        val other = mutableMapOf<String, Int>()
        assertNull(DrawingMacro.penSettingsToggleGuardMessage(other, false, "Pen mode"))
        assertEquals(0, DrawingMacro.penSettingsToggleCount(other))

        // بعد إيماءة رسم حقيقية يُصفَّر العدّاد فيُسمح بدورتين جديدتين
        DrawingMacro.clearPenSettingsToggles(counts)
        assertEquals(0, DrawingMacro.penSettingsToggleCount(counts))
        assertNull(DrawingMacro.penSettingsToggleGuardMessage(counts, true, "Pen mode"))
    }

    @Test
    fun drawingMacro_destructiveGuard_blocksUndoResetClearUnlessAskedErase() {
        val goal = "ارسم حوت لونو ازرق مع نجوم فوقو بتطبيق notes"
        assertTrue(DrawingMacro.isDrawingGoal(goal))
        assertFalse(DrawingMacro.userExplicitlyAskedErase(goal))
        assertTrue(DrawingMacro.isDrawingAppPackage(DrawingMacro.SAMSUNG_NOTES_PACKAGE))
        assertTrue(DrawingMacro.isDrawingAppPackage(DrawingMacro.PENUP_PACKAGE))
        assertFalse(DrawingMacro.isDrawingAppPackage("com.whatsapp"))

        // Undo / Reset canvas / Clear / تراجع / viewId كلها ممنوعة أثناء الرسم
        listOf("Undo", "Reset canvas", "Clear", "Clear all", "تراجع", "مسح الكل", "إعادة ضبط اللوحة").forEach { lbl ->
            val msg = DrawingMacro.drawingDestructiveGuardMessage(goal, DrawingMacro.SAMSUNG_NOTES_PACKAGE, lbl)
            assertNotNull("label=$lbl", msg)
            assertTrue(msg!!.contains("draw_path"))
        }
        assertNotNull(DrawingMacro.drawingDestructiveGuardMessage(goal, DrawingMacro.PENUP_PACKAGE, "", "btn_undo"))
        assertNotNull(DrawingMacro.drawingDestructiveGuardMessage(goal, DrawingMacro.PENUP_PACKAGE, "", "reset_canvas"))
        assertNotNull(DrawingMacro.drawingDestructiveGuardMessage(goal, DrawingMacro.PENUP_PACKAGE, "Reset", ""))

        // عناصر ليست مدمّرة → لا منع
        listOf("Pen mode", "Close pen settings", "Fountain pen", "Save", "New canvas", "More options", "Blue 41").forEach { lbl ->
            assertNull("label=$lbl", DrawingMacro.drawingDestructiveGuardMessage(goal, DrawingMacro.SAMSUNG_NOTES_PACKAGE, lbl))
        }

        // إذا طلب المستخدم المسح صراحةً → مسموح
        assertNull(DrawingMacro.drawingDestructiveGuardMessage("امسح الرسم من الملاحظة", DrawingMacro.SAMSUNG_NOTES_PACKAGE, "Reset canvas"))
        assertNull(DrawingMacro.drawingDestructiveGuardMessage("undo the last stroke", DrawingMacro.PENUP_PACKAGE, "Undo"))

        // خارج سياق الرسم أو خارج تطبيقات الرسم → لا حارس
        assertNull(DrawingMacro.drawingDestructiveGuardMessage("اقرأ الملاحظة", DrawingMacro.SAMSUNG_NOTES_PACKAGE, "Undo"))
        assertNull(DrawingMacro.drawingDestructiveGuardMessage(goal, "com.whatsapp", "Clear"))

        // سياق الرسم في PENUP بكلمات إنجليزية
        assertTrue(DrawingMacro.isDrawingGoal("draw a blue whale with stars"))
        assertFalse(DrawingMacro.isDrawingGoal("افتح سناب شات"))
        assertFalse(DrawingMacro.isDrawingGoal(""))
    }

    @Test
    fun drawingMacro_knowledgeBlock_mentionsNotesPenupPixelAndGuards() {
        val kb = DrawingMacro.knowledgeBlock()
        assertTrue(kb.contains("Samsung Notes"))
        assertTrue(kb.contains("com.sec.penup"))
        assertTrue(kb.contains("Pen mode"))
        assertTrue(kb.contains("Close pen settings"))
        assertTrue(kb.contains("draw_path"))
        assertTrue(kb.contains("draw_shape"))
        assertTrue(kb.contains("draw_ink"))
        assertTrue(kb.contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
        assertTrue(kb.contains("Pixel change"))
        assertTrue(kb.contains("Undo"))
        assertTrue(kb.contains("Reset canvas"))
        assertTrue(kb.contains("Decrease"))
        assertTrue(kb.contains("scale"))
        assertTrue(kb.contains("New canvas"))
        // v2.1.3 — معرفة draw_ink الافتراضية: مثال حوت أزرق + نجوم وإلزام الصيغة والإحداثيات 0..100
        val ink = DrawingMacro.drawInkKnowledgeBlock()
        assertTrue(ink.contains(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE))
        assertTrue(ink.contains("[color,width,x,y,x,y,...]"))
        assertTrue(ink.contains("0..100"))
        assertTrue(ink.contains("3..6"))
        assertTrue(ink.contains("2 (ذهبي)") && ink.contains("4 (أزرق)"))
        val route = DrawingMacro.drawInkRouteBlock()
        assertTrue(route.contains("draw_ink"))
        assertTrue(route.contains("DRAWING ROUTE"))
        assertTrue(route.contains("ممنوع open_app"))
        assertTrue(route.contains("draw_shape"))
        val forced = DrawingMacro.drawInkRouteBlock(inkOnly = true)
        assertTrue(forced.contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
        assertTrue(forced.contains("مرة واحدة"))
        assertTrue(forced.contains("draw_ink"))
    }

    // ===== (4) TurnVerifier — دليل البكسل =====

    @Test
    fun turnVerifier_pixelEvidenceVerifiesDrawingStroke() {
        val snapshot = ScreenSnapshot(
            packageName = DrawingMacro.SAMSUNG_NOTES_PACKAGE,
            screenWidth = 1440, screenHeight = 3120,
            elements = listOf(
                UiElement(0, "Pen mode", "", "TextView", "pen_mode", Rect(40, 100, 300, 200), true, false, false)
            )
        )
        val before = viewOf(snapshot)
        val after = viewOf(snapshot)
        val diff = ScreenVerifier.computeChangeScore(before, after)
        assertFalse(diff.changed)
        assertEquals(0.0, diff.score, 0.0001)

        // 7.5% تغيّر بكسل → VERIFIED بدليل البكسل وسطر لوج 🖌️
        val judged = TurnVerifier.judge(
            "draw_path", "draw_path(3pts, 700ms)", "fp|draw_3pts", diff,
            producedChange = true, pixelChangeRatio = 0.075
        )
        assertEquals(TurnVerifier.Verdict.VERIFIED, judged.verdict)
        assertEquals("Pixel change 7.5% — drawing stroke applied", judged.evidence)
        assertTrue(judged.logLine.startsWith("🖌️ TurnVerifier: draw_path[fp|draw_3pts] → verified (pixel 7.5%)"))

        // نقرة داخل تطبيق رسم (سواچ لون): نفس الدليل لكن نص «تحديث اللون/الواجهة»
        val tapPixel = TurnVerifier.judge(
            "tap", "tap [9] \"Blue 41\"", "fp|xy", diff,
            producedChange = true, pixelChangeRatio = 0.03
        )
        assertEquals(TurnVerifier.Verdict.VERIFIED, tapPixel.verdict)
        assertEquals("Pixel change 3.0% — colour/drawing UI updated", tapPixel.evidence)
        assertTrue(tapPixel.logLine.contains("pixel 3.0%"))

        // أقل من العتبة مع producedChange=false → NO_EFFECT بالسطر القديم (🛡️)
        val low = TurnVerifier.judge(
            "draw_path", "draw_path(3pts, 700ms)", "fp|draw_3pts", diff,
            producedChange = false, pixelChangeRatio = 0.01
        )
        assertEquals(TurnVerifier.Verdict.NO_EFFECT, low.verdict)
        assertTrue(low.logLine.startsWith("🛡️ TurnVerifier:"))

        // التوافق القديم: بلا pixelChangeRatio النتيجة/Sطر اللوج كما هما
        val legacy = TurnVerifier.judge("tap", "tap [12] \"بحث\"", "12", diff, producedChange = false)
        assertEquals(TurnVerifier.Verdict.NO_EFFECT, legacy.verdict)
        assertEquals("🛡️ TurnVerifier: tap[12] → no-effect (ΔS=0.00)", legacy.logLine)
        assertFalse(legacy.evidence.contains("Pixel change"))

        // producedChange=true بلا أي تغيّر شجري وبلا بكسل → VERIFIED (سلوك قديم محفوظ)
        val producedNoDiff = TurnVerifier.judge("draw_path", "x", "k", diff, producedChange = true)
        assertEquals(TurnVerifier.Verdict.VERIFIED, producedNoDiff.verdict)
        assertFalse(producedNoDiff.evidence.contains("Pixel change"))
    }

    // ===== (5) v2.1.2 — تصنيف داخل/خارج bbox (الإشارة الكاذبة 12%) + تشخيص محفوظ + تحضير الإيماءة + فحص ما قبل الرسم =====

    @Test
    fun pixelVerifier_paletteChangeOutsideBbox_isIgnoredNotDrawingEvidence() {
        val size = 128
        val starPaths = toScreenPaths(DrawingPresets.star(350f, 270f, 0.16f))
        val region = PixelVerifier.drawRegionForPaths(starPaths, screenW, screenH, size, size)!!
        val before = solidThumb(size, size, white)

        // «لوحة ألوان PENUP» تغيّرت خارج bbox النجمات: مستطيل 20×20 = 400 بكسل (2.6% من الشاشة كاملةً)
        val px = IntArray(size * size) { white }
        for (y in 100..119) for (x in 0..19) px[y * size + x] = 0xFF1E88E5.toInt()
        val after = PixelVerifier.thumbFromArgb(px, size, size)

        // العيب القديم (توثيق): مقارنة الشاشة كاملةً ترى 2.6% ≥ 2% → «تغيير» رغم أن الـbbox لم يتغيّر
        val full = PixelVerifier.compare(before, after, region = null)!!
        assertTrue(full.changed)
        assertTrue(full.changedRatio >= PixelVerifier.DRAWING_PIXEL_CHANGE_THRESHOLD)
        assertFalse(full.inRegion())

        // الإصلاح: داخل bbox صفر تغيير → ليس رسمًا؛ والتغيير خارج bbox يُحصى للتشخيص فقط
        val scoped = PixelVerifier.compare(before, after, region = region.thumb)!!
        assertEquals(0, scoped.changedPixels)
        assertFalse(scoped.changed)
        assertTrue(scoped.inRegion())
        assertFalse(PixelVerifier.drawingConfirmed(scoped))
        assertEquals(400, scoped.outsideChangedPixels)
        assertTrue(scoped.outsideComparedPixels > 0)
        assertTrue(scoped.outsideChanged())
        assertTrue(scoped.outsideChangedRatio >= PixelVerifier.DRAWING_PIXEL_CHANGE_THRESHOLD)
        assertTrue(scoped.insideOutsideText().contains("داخل 0/"))
        assertTrue(scoped.insideOutsideText().contains("خارج 400/"))

        // مقارنة بلا region لا تُقبل دليل رسم أبدًا (drawingConfirmed يشترط inRegion)
        assertFalse(PixelVerifier.drawingConfirmed(full))
        assertFalse(PixelVerifier.drawingConfirmed(null))
    }

    @Test
    fun pixelVerifier_changeInsideAndOutside_countsBothSeparately() {
        val size = 128
        val starPaths = toScreenPaths(DrawingPresets.star(350f, 270f, 0.16f))
        val region = PixelVerifier.drawRegionForPaths(starPaths, screenW, screenH, size, size)!!
        val before = solidThumb(size, size, white)
        // رسم النجمة داخل bbox + 100 بكسل «لوحة ألوان» خارج bbox
        val px = paintPathsOnThumb(starPaths, size).argb.copyOf()
        for (y in 100..109) for (x in 0..9) px[y * size + x] = 0xFF1E88E5.toInt()
        val scoped = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(px, size, size), region = region.thumb)!!
        assertTrue(scoped.changed)
        assertTrue(PixelVerifier.drawingConfirmed(scoped))
        assertTrue(scoped.changedPixels > 0)
        assertEquals(100, scoped.outsideChangedPixels)
        assertEquals(region.thumb.pixelCount, scoped.comparedPixels)
        val expectedOutsideTotal = (size - scoped.skippedTopRows) * size - region.thumb.pixelCount
        assertEquals(expectedOutsideTotal, scoped.outsideComparedPixels)
    }

    @Test
    fun drawingPresets_densifySmoothAndAdaptiveDuration() {
        // تكثيف خط مستقيم 100px بخطوة 10px → 11 نقطة والمسافة بين متتاليين ≤ 10px
        val dense = DrawingPresets.densifyPolyline(listOf(0f to 0f, 100f to 0f), 10f)
        assertEquals(11, dense.size)
        assertEquals(0f, dense.first().first, 0.001f)
        assertEquals(100f, dense.last().first, 0.001f)
        for (i in 0 until dense.size - 1) assertTrue(dense[i + 1].first - dense[i].first <= 10.01f)

        // خط قطري 3-4-5 (طول 50) بخطوة 8px
        val diag = DrawingPresets.densifyPolyline(listOf(0f to 0f, 30f to 40f), 8f)
        for (i in 0 until diag.size - 1) {
            val dist = kotlin.math.hypot(
                (diag[i + 1].first - diag[i].first).toDouble(),
                (diag[i + 1].second - diag[i].second).toDouble()
            )
            assertTrue("dist=$dist", dist <= 8.01)
        }
        assertEquals(50f, DrawingPresets.polylineLengthPx(listOf(0f to 0f, 30f to 40f)), 0.01f)

        // بسط Chaikin: المستقيم يبقى مستقيمًا بنقاط أكثر، الطرفان محفوظان، والمغلق يبقى مغلقًا
        val smoothedLine = DrawingPresets.smoothPolyline(listOf(0f to 0f, 100f to 0f, 200f to 0f))
        assertTrue(smoothedLine.size > 3)
        assertEquals(0f to 0f, smoothedLine.first())
        assertEquals(200f, smoothedLine.last().first, 0.001f)
        smoothedLine.forEach { assertTrue(kotlin.math.abs(it.second) < 0.001f) }
        val square = listOf(0f to 0f, 100f to 0f, 100f to 100f, 0f to 100f, 0f to 0f)
        val smoothSquare = DrawingPresets.smoothPolyline(square)
        assertEquals(smoothSquare.first(), smoothSquare.last())

        // المسار البديل لبطن الحوت: بسط ثم تكثيف بلا تجاوز الحد الأقصى
        val body = toScreenPaths(DrawingPresets.whale(500f, 580f, 0.42f)).first()
        val fallback = DrawingPresets.prepareFallbackStroke(body)
        assertTrue(fallback.size in 2..DrawingPresets.DRAWING_DENSE_MAX_POINTS)
        assertTrue(fallback.size > body.size)

        // المدة: 500ms مطلوبة + ضربة قصيرة → 1200ms (أساسية) و2200ms (بديلة)
        assertEquals(1200L, DrawingPresets.strokeDurationMs(500L, listOf(0f to 0f, 10f to 0f)))
        assertEquals(2200L, DrawingPresets.strokeDurationMs(500L, listOf(0f to 0f, 10f to 0f), fallback = true))
        // مسار طويل: المدة تتناسب مع الطول (2400px ÷ 1.25 = 1920ms) ثم السقف 2400/2900
        assertEquals(1920L, DrawingPresets.strokeDurationMs(600L, listOf(0f to 0f, 2400f to 0f)))
        assertEquals(2400L, DrawingPresets.strokeDurationMs(600L, listOf(0f to 0f, 5000f to 0f)))
        assertEquals(2900L, DrawingPresets.strokeDurationMs(600L, listOf(0f to 0f, 5000f to 0f), fallback = true))
    }

    @Test
    fun pixelVerifier_tinyTraceInsideBbox_isBelowThresholdButNotZeroInk() {
        val size = 128
        val region = PixelVerifier.ThumbRegion(40, 40, 99, 99) // 60×60 = 3600px
        val before = solidThumb(size, size, white)
        fun withPixels(count: Int): PixelVerifier.Thumb {
            val px = IntArray(size * size) { white }
            for (k in 0 until count) px[(45 + k / 10) * size + (45 + k % 10)] = black
            return PixelVerifier.thumbFromArgb(px, size, size)
        }
        // بكسل واحد متغيّر داخل bbox = ضجيج (< حدّ 2px) ⇒ «صفر أثر»
        val one = PixelVerifier.compare(before, withPixels(1), region = region)!!
        assertEquals(1, one.changedPixels)
        assertFalse(one.changed)
        assertTrue(one.changedPixels < PixelVerifier.REGION_MIN_CHANGED_PIXELS)
        // 3 بكسل داخل bbox (0.08% < 2%) = أثر ضئيل (ليس صفر أثر) لكنه ليس نجاحًا مؤكَّدًا
        val three = PixelVerifier.compare(before, withPixels(3), region = region)!!
        assertEquals(3, three.changedPixels)
        assertFalse(three.changed)
        assertTrue(three.changedPixels >= PixelVerifier.REGION_MIN_CHANGED_PIXELS)
        assertFalse(PixelVerifier.drawingConfirmed(three))
    }

    @Test
    fun drawDebugRecorder_keepsLastThreeGestures_writesStatsAndJpegs() {
        val dir = java.nio.file.Files.createTempDirectory("drawdbg").toFile()
        try {
            val before = DrawDebugRecorder.Frame(2, 2, IntArray(4) { white }, byteArrayOf(1, 2, 3))
            val after = DrawDebugRecorder.Frame(2, 2, intArrayOf(0, 0, 0, 0), byteArrayOf(4, 5, 6))
            var lastSaved: DrawDebugRecorder.Saved? = null
            for (i in 1..5) {
                val stamp = 1_700_000_000_000L + i * 1000L
                val stats = DrawDebugRecorder.GestureStats(
                    stampMs = stamp,
                    packageName = DrawingMacro.PENUP_PACKAGE,
                    actionKind = "draw_shape",
                    strokesExecuted = 6,
                    attempts = if (i == 5) 2 else 1,
                    region = null,
                    comparison = null,
                    frameWidth = 2,
                    frameHeight = 2
                )
                lastSaved = DrawDebugRecorder.save(dir, stats, before, after)
                assertNotNull(lastSaved)
            }
            val saved = lastSaved
            assertNotNull(saved)
            val st = saved!!
            val stamps = DrawDebugRecorder.gestureStamps(dir)
            assertEquals(DrawDebugRecorder.MAX_KEPT_GESTURES, stamps.size)
            assertEquals(3, stamps.size)
            assertTrue(stamps.contains(st.stampMs))
            val files = dir.listFiles()!!.map { it.name }.sorted()
            assertEquals(9, files.size) // 3 إيماءات × (before + after + stats)
            assertTrue(files.all { DrawDebugRecorder.stampOf(it) != null })
            assertFalse(files.any { it.contains("_1700000001000_") })
            assertTrue(files.contains(DrawDebugRecorder.beforeName(st.stampMs)))
            assertTrue(files.contains(DrawDebugRecorder.afterName(st.stampMs)))
            assertTrue(files.contains(DrawDebugRecorder.statsName(st.stampMs)))
            // ملف الإحصاء يحوي الأرقام المطلوبة + المسارات المطلوبة
            assertTrue(st.beforeFile.endsWith("draw_1700000005000_before.jpg"))
            assertTrue(st.afterFile.endsWith("draw_1700000005000_after.jpg"))
            assertTrue(st.statsFile.endsWith("draw_1700000005000_stats.txt"))
            val statsText = java.io.File(st.statsFile).readText()
            assertTrue(statsText.contains("strokes_executed=6"))
            assertTrue(statsText.contains("attempts=2"))
            assertTrue(statsText.contains("package=com.sec.penup"))
            assertTrue(statsText.contains("confirmed=false"))
            // الصور المحفوظة هي بايتات JPEG للإطار
            assertEquals(3, java.io.File(st.beforeFile).readBytes().size)
            assertEquals(3, java.io.File(st.afterFile).readBytes().size)
            // pruneOldGestures: إبقاء الأحدث فقط يحذف الباقي
            val deleted = DrawDebugRecorder.pruneOldGestures(dir, keepLatest = 1)
            assertEquals(6, deleted.size)
            assertEquals(1, DrawDebugRecorder.gestureStamps(dir).size)
            assertEquals(st.stampMs, DrawDebugRecorder.gestureStamps(dir).first())
        } finally {
            dir.deleteRecursively()
        }
        assertNull(DrawDebugRecorder.stampOf("other.txt"))
        assertNull(DrawDebugRecorder.stampOf("draw_abc_before.jpg"))
        assertEquals(123L, DrawDebugRecorder.stampOf("draw_123_before.jpg"))
    }

    @Test
    fun drawingMacro_preDrawGuards_panelCoveringCanvasAndNonPenTool() {
        val sw = 1440
        val sh = 3120
        val bbox = DrawingMacro.Box(290, 1207, 1150, 2084) // حوت 0.42 تقريبًا
        // لوحة «Hide tools» مفتوحة تغطي منطقة الرسم → رفض الرسم
        val panel = DrawingMacro.PreDrawElement(
            label = "Hide tools",
            viewId = "hide_tools",
            box = DrawingMacro.Box(0, 1500, 1440, 1900),
            clickable = true
        )
        val panelIssue = DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(panel), bbox, sw, sh)
        assertNotNull(panelIssue)
        assertEquals("panel_over_canvas", panelIssue!!.kind)
        assertTrue(panelIssue.message.contains("Hide tools"))
        assertTrue(panelIssue.message.contains("لم تُرسل أي خطوط"))

        // نفس اللوحة في الشريط العلوي (لا تقاطع bbox) → لا رفض
        val topBar = DrawingMacro.PreDrawElement("Hide tools", "", DrawingMacro.Box(0, 0, 1440, 160), clickable = true)
        assertNull(DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(topBar), bbox, sw, sh))
        // حاوية عملاقة (> نصف الشاشة) بتسمية مجمّعة تحوي «Hide tools» تُتجاهل
        val giant = DrawingMacro.PreDrawElement("Hide tools Show colour sets", "", DrawingMacro.Box(0, 0, 1440, 2500))
        assertNull(DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(giant), bbox, sw, sh))
        // لوحة بعيدة خارج bbox → لا رفض
        val corner = DrawingMacro.PreDrawElement("Hide brush options", "", DrawingMacro.Box(0, 2500, 1440, 3120), clickable = true)
        assertNull(DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(corner), bbox, sw, sh))

        // أداة Eraser محدَّدة → non_pen_tool
        val eraser = DrawingMacro.PreDrawElement("Eraser", "eraser", DrawingMacro.Box(1100, 2800, 1200, 2900), selected = true, clickable = true)
        val toolIssue = DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(eraser), bbox, sw, sh)
        assertNotNull(toolIssue)
        assertEquals("non_pen_tool", toolIssue!!.kind)
        assertTrue(toolIssue.message.contains("Eraser"))
        // القلم محدَّد و«Text mode» غير محدَّدة → لا رفض
        val pen = DrawingMacro.PreDrawElement("Pen mode", "pen_mode", DrawingMacro.Box(200, 2800, 300, 2900), selected = true, clickable = true)
        val textMode = DrawingMacro.PreDrawElement("Text mode", "text_mode", DrawingMacro.Box(400, 2800, 500, 2900), selected = false, clickable = true)
        assertNull(DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(pen, textMode), bbox, sw, sh))
        // قلم + أداة نص محدَّدان معًا → القلم يحسم فلا إنذار كاذب
        val textSelected = DrawingMacro.PreDrawElement("Text mode", "text_mode", DrawingMacro.Box(400, 2800, 500, 2900), selected = true, clickable = true)
        assertNull(DrawingMacro.preDrawIssue(DrawingMacro.PENUP_PACKAGE, listOf(pen, textSelected), bbox, sw, sh))
        // خارج تطبيقات الرسم → لا فحص
        assertNull(DrawingMacro.preDrawIssue("com.whatsapp", listOf(panel, eraser), bbox, sw, sh))

        // bbox من مسارات الرسم
        val whale = DrawingPresets.whale(500f, 580f, 0.42f)
        val box = DrawingMacro.bboxOfPaths(whale)
        assertNotNull(box)
        assertTrue(box!!.left >= 0 && box.right <= 1000 && box.top >= 0 && box.bottom <= 1000)
        assertEquals(DrawingMacro.Box(0, 0, 100, 50), DrawingMacro.bboxOfPaths(listOf(listOf(0f to 0f, 100f to 50f))))
        assertNull(DrawingMacro.bboxOfPaths(emptyList()))
    }

    @Test
    fun drawingMacro_penupAutoDrawBlockedMessage_andPackageHelpers() {
        assertTrue(DrawingMacro.isPenupPackage(DrawingMacro.PENUP_PACKAGE))
        assertFalse(DrawingMacro.isPenupPackage(DrawingMacro.SAMSUNG_NOTES_PACKAGE))
        assertTrue(DrawingMacro.isDrawingAppPackage(DrawingMacro.PENUP_PACKAGE))
        val msg = DrawingMacro.PENUP_AUTO_DRAW_BLOCKED_MESSAGE
        assertTrue(msg.contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
        assertTrue(msg.contains("draw_ink"))
        assertTrue(msg.contains("draw_shape"))
        assertTrue(msg.contains("Pictures/LocalSkydive"))
        assertEquals(DrawingMacro.CANVAS_AUTO_DRAW_BLOCKED_MESSAGE, msg)
        assertTrue(DrawingMacro.knowledgeBlock().contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
    }

    // ===== (6) v2.1.3 — draw_ink المسار الافتراضي لأي أمر رسم (بلا ذكر Notes/PENUP) =====

    @Test
    fun drawingMacro_defaultRoute_drawInkUnlessAppExplicitlyNamed() {
        val plain = "ارسم حوت وفوقه نجوم زرقا"
        assertTrue(DrawingMacro.isDrawingGoal(plain))
        assertNull(DrawingMacro.explicitDrawingApp(plain))
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.drawingRoute(plain))
        assertTrue(DrawingMacro.isInkDefaultDrawingGoal(plain))

        // ذكر التطبيق صراحةً → كانفس (كما هو الآن)
        assertEquals(DrawingRoute.CANVAS_NOTES, DrawingMacro.explicitDrawingApp("ارسم حوت لونو ازرق مع نجوم فوقو بتطبيق notes"))
        assertEquals(DrawingRoute.CANVAS_NOTES, DrawingMacro.drawingRoute("ارسم حوت في الملاحظات"))
        assertEquals(DrawingRoute.CANVAS_NOTES, DrawingMacro.drawingRoute("draw a whale in Samsung Notes"))
        assertEquals(DrawingRoute.CANVAS_PENUP, DrawingMacro.drawingRoute("ارسم حوت في PENUP"))
        assertEquals(DrawingRoute.CANVAS_PENUP, DrawingMacro.drawingRoute("draw a whale in pen up"))
        assertFalse(DrawingMacro.isInkDefaultDrawingGoal("ارسم حوت في PENUP"))

        // بعد فشل الكانفس: تحويل قسري لصفحة LocalSkydive (draw_ink)
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.drawingRoute("ارسم حوت في Notes", inkOnly = true))
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.drawingRoute("ارسم حوت في PENUP", inkOnly = true))

        // غير أمر رسم → لا كانفس حتى لو ذُكر التطبيق
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.drawingRoute("افتح PENUP"))
        assertEquals(DrawingRoute.INK_OVERLAY, DrawingMacro.drawingRoute("وش اسم التطبيق notes؟"))
        assertFalse(DrawingMacro.isInkDefaultDrawingGoal("افتح PENUP"))
        // v2.1.3 — سياقات واجهة تحوي «لون/قلب/رسم» ليست أوامر رسم (لا تُوجَّه لـdraw_ink)
        listOf(
            "غيّر لون الخلفية للوضع الداكن",
            "غير لون الإشعارات",
            "اضغط زر القلب في انستقرام",
            "افتح الحساب الرسمي",
            "كم الرسوم الدراسية"
        ).forEach { cmd ->
            assertFalse(cmd, DrawingMacro.isInkDefaultDrawingGoal(cmd))
            assertEquals(cmd, DrawingRoute.INK_OVERLAY, DrawingMacro.drawingRoute(cmd))
        }
        assertTrue(DrawingMacro.isInkDefaultDrawingGoal("لوّن لي حوت أزرق"))
        assertTrue(DrawingMacro.isInkDefaultDrawingGoal("حوت أزرق مع نجوم"))

        // أهداف open_app التي تُمنع في مسار draw_ink الافتراضي
        listOf("PENUP", "penup", "com.sec.penup", "Samsung Notes", "notes", "الملاحظات", "com.samsung.android.app.notes").forEach {
            assertTrue(it, DrawingMacro.isDrawingAppTarget(it))
        }
        listOf("whatsapp", "com.whatsapp", "YouTube", "").forEach {
            assertFalse(it, DrawingMacro.isDrawingAppTarget(it))
        }
    }

    @Test
    fun drawingMacro_drawInk_whaleStarsExample_isValidStreamableAndColoured() {
        val client = LocalVlmClient()
        val parsed = client.parseActionJson(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE, 1080, 2400)
        assertTrue(parsed is VlmAction.DrawInk)
        val ink = parsed as VlmAction.DrawInk
        assertFalse(ink.canvas)
        val drawing = ink.drawing
        assertTrue(drawing.strokeCount in 1..InkDrawing.MAX_STROKES)
        assertTrue(drawing.pointCount in 1..InkDrawing.MAX_POINTS)
        // البدء بخط مميز 3..6 نقاط (المثال 5 نقاط)
        val first = drawing.strokes.first()
        assertTrue("first points=${first.points.size}", first.points.size in 3..6)
        // ألوان 4 (أزرق) للحوت و2 (ذهبي) للنجوم
        assertTrue(drawing.strokes.any { it.colorIndex == 4 && it.width == 3 })
        assertTrue(drawing.strokes.count { it.colorIndex == 2 } >= 2)
        // النجمة/الذيل مغلق بتكرار النقطة الأولى
        assertTrue(drawing.strokes.any { it.closed })
        drawing.strokes.forEach { s ->
            assertTrue(s.width in InkDrawing.MIN_WIDTH..InkDrawing.MAX_WIDTH)
            s.points.forEach { p ->
                assertTrue(p.x in 0..100)
                assertTrue(p.y in 0..100)
            }
        }
        // صيغة قابلة للبث الحيّ: action ثم strokes ثم [[ ثم صفوف مغلقة
        assertTrue(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE.startsWith("""{"action":"draw_ink","strokes":[["""))
        val parser = InkStreamParser(null)
        parser.feed(DrawingMacro.DRAW_INK_WHALE_STARS_EXAMPLE)
        assertEquals(drawing.strokeCount, parser.previewStrokes.size)
        assertTrue(parser.previewStrokes.any { it.closed })
    }

    @Test
    fun drawingMacro_canvasFailureMessages_andSwitchPolicy() {
        assertEquals("إيماءات stylus عبر Shizuku ما رسمت داخل Notes/PENUP — ارسم بصفحة LocalSkydive؟", DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE)
        val blocked = DrawingMacro.CANVAS_AUTO_DRAW_BLOCKED_MESSAGE
        assertTrue(blocked.contains(DrawingMacro.CANVAS_TOUCH_FAILED_MESSAGE))
        assertTrue(blocked.contains("draw_ink"))
        assertTrue(blocked.contains("Pictures/LocalSkydive"))
        assertTrue(blocked.contains("لا تكرر"))
        val reject = DrawingMacro.INK_DEFAULT_REJECT_MESSAGE
        assertTrue(reject.contains("draw_ink"))
        assertTrue(reject.contains("draw_shape"))
        assertTrue(reject.contains("PENUP"))
        // سياسة التحويل: Notes/PENUP + طلب كانفس صريح + بلا أثر مؤكَّد → تحويل؛ وإلا لا
        assertTrue(DrawingMacro.shouldSwitchToInkAfterCanvasFailure(DrawingMacro.PENUP_PACKAGE, drawingConfirmed = false, canvasRouteRequested = true))
        assertTrue(DrawingMacro.shouldSwitchToInkAfterCanvasFailure(DrawingMacro.SAMSUNG_NOTES_PACKAGE, drawingConfirmed = false, canvasRouteRequested = true))
        assertFalse(DrawingMacro.shouldSwitchToInkAfterCanvasFailure(DrawingMacro.PENUP_PACKAGE, drawingConfirmed = true, canvasRouteRequested = true))
        assertFalse(DrawingMacro.shouldSwitchToInkAfterCanvasFailure(DrawingMacro.PENUP_PACKAGE, drawingConfirmed = false, canvasRouteRequested = false))
        assertFalse(DrawingMacro.shouldSwitchToInkAfterCanvasFailure("com.whatsapp", drawingConfirmed = false, canvasRouteRequested = true))
        // أثر ضئيل داخل bbox (تحت العتبة 2%) ليس رسمًا مؤكَّدًا → يُعتبر «بلا فائدة» ويحوّل لـdraw_ink
        val region = PixelVerifier.ThumbRegion(40, 40, 99, 99)
        val before = solidThumb(128, 128, white)
        val px = IntArray(128 * 128) { white }
        px[45 * 128 + 45] = black; px[45 * 128 + 46] = black; px[46 * 128 + 45] = black
        val tiny = PixelVerifier.compare(before, PixelVerifier.thumbFromArgb(px, 128, 128), region = region)!!
        assertTrue(tiny.changedPixels >= PixelVerifier.REGION_MIN_CHANGED_PIXELS)
        assertFalse(PixelVerifier.drawingConfirmed(tiny))
        assertTrue(DrawingMacro.shouldSwitchToInkAfterCanvasFailure(DrawingMacro.SAMSUNG_NOTES_PACKAGE, drawingConfirmed = PixelVerifier.drawingConfirmed(tiny), canvasRouteRequested = true))
    }

    private fun viewOf(snapshot: ScreenSnapshot): ScreenVerifier.SnapshotView =
        ScreenVerifier.SnapshotView(
            packageName = snapshot.packageName,
            screenWidth = snapshot.screenWidth,
            screenHeight = snapshot.screenHeight,
            elements = snapshot.elements.map { el ->
                ScreenVerifier.ElementView(
                    index = el.index,
                    label = el.displayLabel,
                    text = el.text,
                    contentDescription = el.contentDescription,
                    viewId = el.viewId,
                    className = el.className,
                    bounds = ScreenVerifier.BoundsBox(
                        el.effectiveBounds.left, el.effectiveBounds.top,
                        el.effectiveBounds.right, el.effectiveBounds.bottom
                    ),
                    clickable = el.clickable,
                    editable = el.editable,
                    scrollable = el.scrollable,
                    isPassword = el.isPassword
                )
            }
        )
}
