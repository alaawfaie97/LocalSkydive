package com.localskydive.agent

import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.VlmAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * بطاقة t_53d0333c (جولة 08:25): zoom_inspect رجّع «منطقة غير صالحة» حين يرسل النموذج
 * المنطقة بصيغة لم تكن مدعومة (region:[x1,y1,x2,y2] …) فتُحرق إعادة محاولة كاملة.
 * كل الاختبارات تمرّ عبر نفس مسار parsing المستخدم: LocalVlmClient.parseActionJson.
 */
class ZoomInspectRegionParseTest {

    private val client = LocalVlmClient()

    private fun parse(json: String): VlmAction = client.parseActionJson(json, 1440, 3120)

    private fun assertBox(json: String, l: Float, t: Float, r: Float, b: Float) {
        val parsed = parse(json)
        assertTrue("expected ZoomInspect for $json but was $parsed", parsed is VlmAction.ZoomInspect)
        parsed as VlmAction.ZoomInspect
        assertEquals("left for $json", l, parsed.leftNorm, 0.0005f)
        assertEquals("top for $json", t, parsed.topNorm, 0.0005f)
        assertEquals("right for $json", r, parsed.rightNorm, 0.0005f)
        assertEquals("bottom for $json", b, parsed.bottomNorm, 0.0005f)
    }

    // ===== الصيغ القديمة: نفس السلوك بلا تغيير =====

    @Test
    fun existingFormats_unchanged() {
        assertBox("""{"action":"zoom_inspect","region":"top"}""", 0f, 0f, 1f, 0.30f)
        assertBox("""{"action":"zoom_inspect","region":"bottom_right"}""", 0.40f, 0.55f, 1f, 1f)
        assertBox("""{"action":"zoom_inspect","region":"center"}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","left":50,"top":250,"right":950,"bottom":750}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","left":0.05,"top":0.25,"right":0.95,"bottom":0.75}""", 0.05f, 0.25f, 0.95f, 0.75f)
        // clamp: قيم فوق 1000 تُقصّ إلى 1.0
        assertBox("""{"action":"zoom_inspect","left":500,"top":500,"right":1500,"bottom":1500}""", 0.5f, 0.5f, 1f, 1f)
        // اسم بديل لنفس الأمر
        assertBox("""{"action":"zoom","region":"top"}""", 0f, 0f, 1f, 0.30f)
    }

    @Test
    fun oldInvalid_returnsErrorWithAcceptedFormatsAndExample() {
        val err = parse("""{"action":"zoom_inspect","reason":"اقرأ الزر"}""")
        assertTrue(err is VlmAction.Error)
        val msg = (err as VlmAction.Error).message
        assertTrue(msg.contains("zoom_inspect"))
        assertTrue(msg.contains("region"))
        assertTrue(msg.contains("left/top/right/bottom"))
        assertTrue(msg.contains("x/y/w/h"))
        assertTrue(msg.contains("[50,250,950,750]"))
    }

    // ===== الصيغ الجديدة =====

    @Test
    fun regionArray_0to1000_and_0to1() {
        // نفس حالة الجولة 08:26:27: النموذج أرسل region كمصفوفة
        assertBox("""{"action":"zoom_inspect","region":[50,250,950,750],"reason":"zoom on button"}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","region":[0.05,0.25,0.95,0.75]}""", 0.05f, 0.25f, 0.95f, 0.75f)
        // أرقام كنصوص داخل المصفوفة
        assertBox("""{"action":"zoom_inspect","region":["50","250","950","750"]}""", 0.05f, 0.25f, 0.95f, 0.75f)
        // قصّ القيم الخارجة عن النطاق
        assertBox("""{"action":"zoom_inspect","region":[50,250,1200,1500]}""", 0.05f, 0.25f, 1f, 1f)
        // 0..1000 كاملة
        assertBox("""{"action":"zoom_inspect","region":[0,0,1000,1000]}""", 0f, 0f, 1f, 1f)
    }

    @Test
    fun regionString_commaAndRangeForms() {
        assertBox("""{"action":"zoom_inspect","region":"50,250,950,750"}""", 0.05f, 0.25f, 0.95f, 0.75f)
        // الشكل الذي يظهر به في سجل الوكيل: zoom_inspect(50,250..950,750)
        assertBox("""{"action":"zoom_inspect","region":"50,250..950,750"}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","region":"(50, 250, 950, 750)"}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","region":"0.05, 0.25, 0.95, 0.75"}""", 0.05f, 0.25f, 0.95f, 0.75f)
    }

    @Test
    fun regionObject_quadOrXYWH() {
        assertBox("""{"action":"zoom_inspect","region":{"left":50,"top":250,"right":950,"bottom":750}}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","region":{"x":50,"y":250,"width":900,"height":500}}""", 0.05f, 0.25f, 0.95f, 0.75f)
    }

    @Test
    fun boxRectBounds_quads() {
        assertBox("""{"action":"zoom_inspect","box":[100,200,900,800]}""", 0.1f, 0.2f, 0.9f, 0.8f)
        assertBox("""{"action":"zoom_inspect","rect":[0.1,0.2,0.9,0.8]}""", 0.1f, 0.2f, 0.9f, 0.8f)
        assertBox("""{"action":"zoom_inspect","bounds":[50,250,950,750]}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","box":"50,250,950,750"}""", 0.05f, 0.25f, 0.95f, 0.75f)
    }

    @Test
    fun xyWidthHeight_and_xywh() {
        assertBox("""{"action":"zoom_inspect","x":50,"y":250,"width":900,"height":500}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","x":50,"y":250,"w":900,"h":500}""", 0.05f, 0.25f, 0.95f, 0.75f)
        assertBox("""{"action":"zoom_inspect","x":0.1,"y":0.2,"w":0.5,"h":0.6}""", 0.1f, 0.2f, 0.6f, 0.8f)
        assertBox("""{"action":"zoom_inspect","x":"50","y":"250","w":"900","h":"500"}""", 0.05f, 0.25f, 0.95f, 0.75f)
    }

    @Test
    fun newFormsEqualOldFormExactly() {
        val old = parse("""{"action":"zoom_inspect","left":50,"top":250,"right":950,"bottom":750}""")
        val arr = parse("""{"action":"zoom_inspect","region":[50,250,950,750]}""")
        val str = parse("""{"action":"zoom_inspect","region":"50,250..950,750"}""")
        val xywh = parse("""{"action":"zoom_inspect","x":50,"y":250,"w":900,"h":500}""")
        assertEquals(old, arr)
        assertEquals(old, str)
        assertEquals(old, xywh)
    }

    @Test
    fun priority_originalFieldsStillWinWhenSeveralPresent() {
        // region صالح يتقدّم على left/top/right/bottom
        assertBox(
            """{"action":"zoom_inspect","region":[50,250,950,750],"left":0,"top":0,"right":100,"bottom":100}""",
            0.05f, 0.25f, 0.95f, 0.75f
        )
        // left/top/right/bottom يتقدّم على x/y/w/h
        assertBox(
            """{"action":"zoom_inspect","left":100,"top":100,"right":300,"bottom":400,"x":50,"y":250,"w":900,"h":500}""",
            0.1f, 0.1f, 0.3f, 0.4f
        )
    }

    @Test
    fun annotate_usesSameExtendedParser() {
        val parsed = parse("""{"action":"annotate","region":[100,200,300,400],"label":"زر"}""")
        assertTrue(parsed is VlmAction.Annotate)
        parsed as VlmAction.Annotate
        assertEquals(0.1f, parsed.leftNorm, 0.0005f)
        assertEquals(0.2f, parsed.topNorm, 0.0005f)
        assertEquals(0.3f, parsed.rightNorm, 0.0005f)
        assertEquals(0.4f, parsed.bottomNorm, 0.0005f)
        assertEquals("زر", parsed.label)
    }

    @Test
    fun invalidValues_stillReturnError() {
        assertTrue(parse("""{"action":"zoom_inspect","region":[50,250,900]}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","region":["a",250,950,750]}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","region":[-10,20,300,400]}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","region":"top half"}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","region":"unknown"}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","box":[1,2,3]}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","x":50,"y":250}""") is VlmAction.Error)
        assertTrue(parse("""{"action":"zoom_inspect","x":50,"y":250,"w":0,"h":500}""") is VlmAction.Error)
    }
}
