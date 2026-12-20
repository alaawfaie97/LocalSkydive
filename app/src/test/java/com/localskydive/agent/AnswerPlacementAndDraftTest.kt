package com.localskydive.agent

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.VlmAction
import com.localskydive.agent.overlay.AnswerBox
import com.localskydive.agent.overlay.AnswerFollowUpContext
import com.localskydive.agent.overlay.AnswerPlacementEngine
import com.localskydive.agent.overlay.PointerOverlay
import com.localskydive.agent.tools.EmailDraft
import com.localskydive.agent.tools.EmailDraftParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Freedive Phase 2 — اختبارات:
 *  1) خوارزمية مواضع بطاقة الإجابة (تجنّب تغطية عنصر الـanchor [i] + لوحة المفاتيح + العناصر المهمة).
 *  2) سياق «اسأل متابعة…» (تذكّر السؤال/الإجابة فقط + التنظيف عند الإغلاق/تغيّر الموديل).
 *  3) تحليل وتنظيف مسودة الإيميل (subject/body · رفض الحقن والمحارف الخطرة · mailto بمستلم فارغ).
 *  4) موضع كبسولة تسمية المؤشر + تنظيف التسمية (point_to_element).
 *  5) تحليل JSON للأدوات الجديدة: point_to_element · draft_email · answer.anchor.
 */
class AnswerPlacementAndDraftTest {

    // نفس حيلة اختبارات Joyride: وَسْم Rect(l,t,r,b) مُفرغ في android.jar تحت isReturnDefaultValues=true.
    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private val area = AnswerBox(0, 0, 1080, 2400)

    // ===== (1) AnswerPlacementEngine =====

    @Test
    fun placement_avoidAnchorBelowWhenRoomAvailable() {
        val anchor = AnswerBox(300, 1000, 780, 1120)
        val placed = AnswerPlacementEngine.place(area, 900, 300, anchor, emptyList(), gap = 8)
        assertEquals(0, placed.overlap(anchor))
        assertTrue(placed.left >= area.left && placed.right <= area.right)
        assertTrue(placed.top >= area.top && placed.bottom <= area.bottom)
        // هناك مساحة أسفل العنصر مباشرة → يوضع تحته (1120 + 8 = 1128)
        assertEquals(1128, placed.top)
        assertTrue(placed.bottom <= area.bottom)
    }

    @Test
    fun placement_movesAboveAnchorWhenNoRoomBelow() {
        val anchor = AnswerBox(300, 2000, 780, 2300)
        val placed = AnswerPlacementEngine.place(area, 900, 300, anchor, emptyList(), gap = 8)
        assertEquals(0, placed.overlap(anchor))
        assertTrue(placed.bottom <= anchor.top) // فوق العنصر
        assertTrue(placed.top >= area.top)
    }

    @Test
    fun placement_avoidsKeyboardWhileTyping() {
        val keyboard = AnswerBox(0, 1650, 1080, 2400)
        val safe = AnswerPlacementEngine.clearOfKeyboard(area, keyboard, minWidth = 400, minHeight = 300)
        assertNotNull(safe)
        assertEquals(AnswerBox(0, 0, 1080, 1650), safe)

        val anchor = AnswerBox(100, 1300, 980, 1500)
        val placed = AnswerPlacementEngine.place(safe!!, 900, 250, anchor, emptyList(), gap = 8)
        assertEquals(0, placed.overlap(keyboard))
        assertEquals(0, placed.overlap(anchor))
        assertTrue(placed.bottom <= safe.bottom)
        assertTrue(placed.bottom <= anchor.top) // فوق العنصر داخل المنطقة الآمنة
    }

    @Test
    fun clearOfKeyboard_returnsNullWhenNoRoomLeft() {
        val keyboard = AnswerBox(0, 200, 1080, 2400)
        assertNull(AnswerPlacementEngine.clearOfKeyboard(area, keyboard, minWidth = 400, minHeight = 300))
        // بدون تداخل → تعيد المنطقة كما هي
        val farKeyboard = AnswerBox(0, 3000, 1080, 4000)
        assertEquals(area, AnswerPlacementEngine.clearOfKeyboard(area, farKeyboard, 400, 300))
    }

    @Test
    fun placement_clampsInsideAreaAndNeverThrows() {
        val clamped = AnswerPlacementEngine.fit(area, -100, 5000, 500, 300)
        assertEquals(AnswerBox(0, 2100, 500, 2400), clamped)
        val oversized = AnswerPlacementEngine.fit(area, 0, 0, 2000, 3000)
        assertEquals(AnswerBox(0, 0, 1080, 2400), oversized)

        val noAnchor = AnswerPlacementEngine.place(area, 600, 400)
        assertTrue(noAnchor.left >= area.left && noAnchor.right <= area.right)
        assertTrue(noAnchor.top >= area.top && noAnchor.bottom <= area.bottom)
        assertEquals(600, noAnchor.width)
        assertEquals(400, noAnchor.height)
    }

    @Test
    fun maxWidthAndMaxHeight_shrinkAroundTallAnchor() {
        val middleAnchor = AnswerBox(340, 1050, 740, 1250)
        assertEquals(1080, AnswerPlacementEngine.maxWidth(area, middleAnchor, 300, 200, 8))

        val tallAnchor = AnswerBox(340, 100, 740, 2300)
        // لا فراغ رأسي كافٍ (100 بكسل فقط فوق/تحت) → يُسمح بعرض جانبي أضيق
        assertEquals(332, AnswerPlacementEngine.maxWidth(area, tallAnchor, 300, 200, 8))
        // إن كان الحد الأدنى للعرض أكبر من الجانب المتاح → يبقى العرض الكامل
        assertEquals(1080, AnswerPlacementEngine.maxWidth(area, tallAnchor, 400, 200, 8))

        // maxHeight مع عرض 500 (يغطي الجانبين) → أقصى ارتفاع متبقٍ فوق/تحت الطويل = 92
        assertEquals(92, AnswerPlacementEngine.maxHeight(area, tallAnchor, 500, 80, 8))
        // مع عرض 300 يوجد فراغ جانبي → الارتفاع الكامل متاح
        assertEquals(2400, AnswerPlacementEngine.maxHeight(area, tallAnchor, 300, 80, 8))
        // بلا anchor → الارتفاع الكامل
        assertEquals(2400, AnswerPlacementEngine.maxHeight(area, null, 900, 80, 8))
    }

    @Test
    fun placement_prefersCoveringLowWeightRegion() {
        val editorRegion = AnswerPlacementEngine.Region(AnswerBox(0, 200, 1080, 1000), 6)
        val plainRegion = AnswerPlacementEngine.Region(AnswerBox(0, 1400, 1080, 2200), 2)
        val placed = AnswerPlacementEngine.place(
            area = area,
            width = 900,
            height = 600,
            anchor = null,
            regions = listOf(editorRegion, plainRegion),
            gap = 8
        )
        // موضع y=1080 (بين المنطقتين تقريباً): لا يلمس حقل التحرير (وزن 6) ويغطي جزءاً من النص العادي (وزن 2)
        assertEquals(0, placed.overlap(editorRegion.box))
        assertTrue(placed.overlap(plainRegion.box) > 0)
    }

    @Test
    fun placement_avoidsEditorWithNoAnchor() {
        val editor = AnswerPlacementEngine.Region(AnswerBox(200, 900, 880, 1500), 6)
        val placed = AnswerPlacementEngine.place(area, 800, 400, null, listOf(editor), 8)
        assertEquals(0, placed.overlap(editor.box))
        assertTrue(placed.top >= area.top && placed.bottom <= area.bottom)
    }

    @Test
    fun anchorBoxAndRegionsFromSnapshot() {
        val anchorEl = UiElement(4, "Timer", "", "Button", "timer", rect(300, 700, 700, 800), true, false, false)
        val snapshot = ScreenSnapshot(
            "com.example.app", 1080, 2400,
            listOf(
                UiElement(0, "نص", "", "TextView", "", rect(0, 100, 500, 200), false, false, false),
                UiElement(1, "OK", "", "Button", "ok", rect(600, 100, 900, 200), true, false, false),
                UiElement(2, "", "بحث", "EditText", "search", rect(100, 400, 900, 500), true, true, false),
                UiElement(3, "", "", "RecyclerView", "list", rect(0, 600, 1080, 2400), false, false, true),
                anchorEl
            )
        )
        val anchor = AnswerPlacementEngine.anchorBox(snapshot, 4)
        assertEquals(AnswerBox(300, 700, 700, 800), anchor)
        assertNull(AnswerPlacementEngine.anchorBox(snapshot, 99))
        assertNull(AnswerPlacementEngine.anchorBox(snapshot, -1))
        assertNull(AnswerPlacementEngine.anchorBox(null, 4))

        val regions = AnswerPlacementEngine.regionsFor(snapshot, anchor)
        assertEquals(3, regions.size)
        assertEquals(listOf(2, 3, 6), regions.map { it.weight }) // نص=2 · زر=3 · حقل تحرير=6 (scrollable والـanchor مستثنيان)
        assertTrue(regions.none { it.box == anchor })
    }

    // ===== (2) سياق «اسأل متابعة…» =====

    @Test
    fun followUpContext_remembersOnlyPreviousQuestionAndAnswer() {
        AnswerFollowUpContext.clear()
        assertNull(AnswerFollowUpContext.buildPrompt("sigA"))
        assertFalse(AnswerFollowUpContext.isActive())

        AnswerFollowUpContext.remember("كم الساعة في الرياض؟", "الرياض 15:00 UTC+03:00", "sigA")
        assertTrue(AnswerFollowUpContext.isActive())
        val prompt = AnswerFollowUpContext.buildPrompt("sigA")
        assertNotNull(prompt)
        assertTrue(prompt!!.contains("كم الساعة في الرياض؟"))
        assertTrue(prompt.contains("الرياض 15:00 UTC+03:00"))

        AnswerFollowUpContext.clear()
        assertNull(AnswerFollowUpContext.buildPrompt("sigA"))
    }

    @Test
    fun followUpContext_clearsOnModelChange() {
        AnswerFollowUpContext.clear()
        AnswerFollowUpContext.remember("السؤال الأول", "الإجابة الأولى", "local|http://127.0.0.1:8080|sico-gui-4b")
        // نفس البصمة → يعمل
        assertNotNull(AnswerFollowUpContext.buildPrompt("local|http://127.0.0.1:8080|sico-gui-4b"))
        // تغيّر الموديل/المزوّد → يُعاد null ويُنظَّف السياق
        assertNull(AnswerFollowUpContext.buildPrompt("ext|https://opencode.ai/zen/go/v1|deepseek-v4.1-flash"))
        assertFalse(AnswerFollowUpContext.isActive())
        assertNull(AnswerFollowUpContext.buildPrompt("local|http://127.0.0.1:8080|sico-gui-4b"))
    }

    // ===== (3) EmailDraftParser =====

    @Test
    fun draft_cleansSubjectBodyAndFences() {
        val draft = EmailDraftParser.parse(
            "  Subject: طلب إجازة  ",
            "  Body: السلام عليكم،\r\n\r\n\r\n\r\nأطلب إجازة يوم الخميس.  "
        )
        assertNotNull(draft)
        assertEquals("طلب إجازة", draft!!.subject)
        assertEquals("السلام عليكم،\n\nأطلب إجازة يوم الخميس.", draft.body)
        assertEquals("طلب إجازة\n\nالسلام عليكم،\n\nأطلب إجازة يوم الخميس.", draft.clipboardText)

        // أسوار الكود Markdown تُزال إن غلّفت الجسم كاملاً
        val fenced = EmailDraftParser.parse("موضوع", "```\nسطر أول\nسطر ثانٍ\n```")
        assertNotNull(fenced)
        assertEquals("سطر أول\nسطر ثانٍ", fenced!!.body)

        // علامات تنصيص حول الموضوع + مسافات زائدة في نهاية الأسطر
        val quoted = EmailDraftParser.parse("\"Hello\"", "line one   \nline two\t")
        assertNotNull(quoted)
        assertEquals("Hello", quoted!!.subject)
        assertEquals("line one\nline two", quoted.body)

        // المستلم فارغ دائماً — لا إرسال تلقائي
        assertEquals("mailto:", EmailDraftParser.MAILTO_URI)
        assertFalse(EmailDraftParser.MAILTO_URI.contains("@"))
        assertFalse(EmailDraftParser.MAILTO_URI.contains("?"))
        assertEquals("subj\n\nbody", EmailDraft("subj", "body").clipboardText)
    }

    @Test
    fun draft_rejectsEmptyOversizedAndUnsafeValues() {
        assertNull(EmailDraftParser.parse(null, "body"))
        assertNull(EmailDraftParser.parse("subj", null))
        assertNull(EmailDraftParser.parse("   ", "body"))
        assertNull(EmailDraftParser.parse("subj", "   \n  "))
        assertNull(EmailDraftParser.parse("subj", "Body:   "))
        assertNull(EmailDraftParser.parse("x".repeat(EmailDraftParser.SUBJECT_LIMIT + 1), "body"))
        assertNull(EmailDraftParser.parse("subj", "x".repeat(EmailDraftParser.BODY_LIMIT + 1)))

        // محارف تحكم / اتجاه خفية
        assertNull(EmailDraftParser.parse("موضوع\u0007", "body"))
        assertNull(EmailDraftParser.parse("موضوع", "body\u0007text"))
        assertNull(EmailDraftParser.parse("مو\u202Eضوع", "body"))
        assertNull(EmailDraftParser.parse("موضوع", "body \u202E hidden"))

        // حقن ترويسات بريد (مستلم/نسخة/موضوع داخل المسودة)
        assertNull(EmailDraftParser.parse("To: victim@example.com", "body"))
        assertNull(EmailDraftParser.parse("Bcc: victim@example.com", "body"))
        assertNull(EmailDraftParser.parse("موضوع", "Hello\nTo: victim@example.com\nPlease pay."))
        assertNull(EmailDraftParser.parse("موضوع", "Hello\nbcc: victim@example.com"))
        assertNull(EmailDraftParser.parse("موضوع", "Subject: شيء آخر\nنص"))
        assertNull(EmailDraftParser.parse("موضوع", "Content-Type: text/html\nنص"))
        assertNull(EmailDraftParser.parse("موضوع", "抄送: victim@example.com"))

        // سطور فارغة أكثر من الحد المسموح
        assertNull(EmailDraftParser.parse("موضوع", (1..(EmailDraftParser.MAX_BODY_LINE_BREAKS + 2)).joinToString("\n") { "سطر" }))

        // نص عربي سليم يمرّ بلا رفض
        assertNotNull(EmailDraftParser.parse("طلب اجتماع — الخميس", "السلام عليكم،\n\nأرجو تحديد اجتماع يوم الخميس 15:00.\n\nوشكراً."))
    }

    @Test
    fun draft_wantsDraftRequestBilingual() {
        assertTrue(EmailDraftParser.wantsDraftRequest("اكتب ايميل لطلب إجازة"))
        assertTrue(EmailDraftParser.wantsDraftRequest("اكتب لي بريد إلكتروني للمدير"))
        assertTrue(EmailDraftParser.wantsDraftRequest("صغ لي مسودة بريد"))
        assertTrue(EmailDraftParser.wantsDraftRequest("Draft an email to my manager"))
        assertTrue(EmailDraftParser.wantsDraftRequest("can you compose an email about the meeting?"))
        assertFalse(EmailDraftParser.wantsDraftRequest("افتح البريد"))
        assertFalse(EmailDraftParser.wantsDraftRequest("اكتب رسالة واتساب"))
        assertFalse(EmailDraftParser.wantsDraftRequest("write a note"))
        assertFalse(EmailDraftParser.wantsDraftRequest(""))
    }

    // ===== (4) مؤشر الإشارة point_to_element =====

    @Test
    fun pointer_labelBoxPositionsAboveOrBelowAndClamps() {
        val target = AnswerBox(300, 1000, 700, 1200)
        val above = PointerOverlay.labelBox(target, 1080, 2400, chipWidth = 200, chipHeight = 50, margin = 10, gap = 12)
        assertEquals(AnswerBox(400, 938, 600, 988), above)

        val nearTop = AnswerBox(100, 5, 300, 60)
        val below = PointerOverlay.labelBox(nearTop, 1080, 2400, chipWidth = 200, chipHeight = 50, margin = 10, gap = 12)
        assertEquals(AnswerBox(100, 72, 300, 122), below)

        val nearLeft = AnswerBox(0, 1000, 50, 1100)
        val clamped = PointerOverlay.labelBox(nearLeft, 1080, 2400, chipWidth = 300, chipHeight = 50, margin = 10, gap = 12)
        assertEquals(10, clamped.left)
        assertEquals(310, clamped.right)
    }

    @Test
    fun pointer_sanitizeLabelStripsControlsAndCapsLength() {
        assertEquals("", PointerOverlay.sanitizeLabel(null))
        assertEquals("", PointerOverlay.sanitizeLabel("   "))
        assertEquals("زر المؤقت", PointerOverlay.sanitizeLabel("  زر\u202E المؤقت  "))
        assertEquals("سطر واحد", PointerOverlay.sanitizeLabel("سطر\nواحد"))
        val long = PointerOverlay.sanitizeLabel("x".repeat(80))
        assertEquals(PointerOverlay.MAX_LABEL_LENGTH, long.length)
        assertTrue(long.endsWith("…"))
    }

    // ===== (5) تحليل JSON للأدوات الجديدة =====

    @Test
    fun parseActionJson_pointToElement() {
        val client = LocalVlmClient()
        val byIndex = client.parseActionJson(
            """{"action":"point_to_element","index":"[12]","duration_ms":3000,"reason":"زر المؤقت"}""",
            1080, 2400
        )
        assertTrue(byIndex is VlmAction.PointToElement)
        byIndex as VlmAction.PointToElement
        assertEquals(12, byIndex.index)
        assertEquals(3000L, byIndex.durationMs)
        assertEquals("زر المؤقت", byIndex.reason)

        val byQuery = client.parseActionJson(
            """{"action":"point_to_element","query":"المؤقت"}""",
            1080, 2400
        ) as VlmAction.PointToElement
        assertEquals(-1, byQuery.index)
        assertEquals("المؤقت", byQuery.query)
        assertEquals(PointerOverlay.DEFAULT_DURATION_MS, byQuery.durationMs)

        // مدة خارج الحدود تُحصر
        val clamped = client.parseActionJson(
            """{"action":"point_to_element","index":1,"duration_ms":999999}""",
            1080, 2400
        ) as VlmAction.PointToElement
        assertEquals(PointerOverlay.MAX_DURATION_MS, clamped.durationMs)

        val invalid = client.parseActionJson("""{"action":"point_to_element","reason":"بلا هدف"}""", 1080, 2400)
        assertTrue(invalid is VlmAction.Error)
    }

    @Test
    fun parseActionJson_draftEmailAndAnswerAnchor() {
        val client = LocalVlmClient()
        val draft = client.parseActionJson(
            """{"action":"draft_email","subject":"طلب إجازة","body":"السلام عليكم\nأطلب إجازة يوم الخميس.","reason":"مسودة"}""",
            1080, 2400
        )
        assertTrue(draft is VlmAction.DraftEmail)
        draft as VlmAction.DraftEmail
        assertEquals("طلب إجازة", draft.subject)
        assertEquals("السلام عليكم\nأطلب إجازة يوم الخميس.", draft.body)

        val noSubject = client.parseActionJson(
            """{"action":"draft_email","subject":"","body":"نص"}""",
            1080, 2400
        )
        assertTrue(noSubject is VlmAction.Error)

        val withAnchor = client.parseActionJson(
            """{"action":"answer","text":"هذا زر المؤقت","anchor":7}""",
            1080, 2400
        ) as VlmAction.Answer
        assertEquals("هذا زر المؤقت", withAnchor.text)
        assertEquals(7, withAnchor.anchor)

        val stringAnchor = client.parseActionJson(
            """{"action":"answer","text":"نص","anchor":"el_3"}""",
            1080, 2400
        ) as VlmAction.Answer
        assertEquals(3, stringAnchor.anchor)

        val noAnchor = client.parseActionJson(
            """{"action":"answer","text":"نص عادي"}""",
            1080, 2400
        ) as VlmAction.Answer
        assertEquals(-1, noAnchor.anchor)
    }
}
