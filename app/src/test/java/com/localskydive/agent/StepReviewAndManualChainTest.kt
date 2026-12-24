package com.localskydive.agent

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.engine.AgentPauseController
import com.localskydive.agent.engine.ManualChainStop
import com.localskydive.agent.engine.ManualCommandParser
import com.localskydive.agent.engine.ManualSafetyGate
import com.localskydive.agent.engine.ManualStep
import com.localskydive.agent.engine.ManualStepKind
import com.localskydive.agent.engine.ScreenVerifier
import com.localskydive.agent.engine.StepReviewFreshness
import com.localskydive.agent.engine.StepReviewInvalidation
import com.localskydive.agent.engine.StepReviewMode
import com.localskydive.agent.engine.StepReviewPolicy
import com.localskydive.agent.engine.VlmAction
import com.localskydive.agent.engine.versionDiagnosticLine
import com.localskydive.agent.overlay.StepReviewOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Freedive Phase 3 — اختبارات:
 *  1) متحكّم الإيقاف المؤقت (Pause/Resume): انتقالات الحالة + الحقبة (epoch) + التصفير.
 *  2) سياسة مراجعة الخطوة: OFF (بدون مراجعة · الافتراضي — صفر مراجعة) · QUICK («سريع»: تعديلات/كتابة/سحب/ضغط مطوّل فقط) · STRICT (كل خطوة تفاعلية) · المعلوماتية بلا مراجعة.
 *  3) إبطال «سماح مرة واحدة» تلقائياً: انتهاء 25 ثانية · تغيّر النافذة/التطبيق · اختفاء العنصر ·
 *     بقاؤه بلا تحرّك (<=8px) لا يُبطل.
 *  3ب) انتظار القرار: تحرّك العنصر نفسه (نفس التسمية/النافذة) يُعيد المعايرة بلا إبطال (معايرة مستمرة) ·
 *     الاختفاء/تغيّر النافذة يُبطل · عند الموافقة بعد حركة يُنفَّذ مرة واحدة على الموضع الجديد ·
 *     الغموض (أكثر من عنصر بنفس التسمية) → RETRY بلا توقف صامت · سطر النسخة/وقت البناء/الوضع التشخيصي.
 *  4) الأوصاف العربية + تنظيف النص (محارف تحكم/اتجاه + الطول).
 *  5) محوّل الأوامر اليدوية: عربي/إنجليزي (اضغط/اكتب/مرر للأسفل حتى/أشر إلى) + سلاسل حتى 6 خطوات بـ«ثم/->/→»
 *     + عدم التقسيم داخل التنصيص + رفض المدخلات غير الصالحة + توقّف السلسلة عند تغيّر التطبيق/النافذة.
 */
class StepReviewAndManualChainTest {

    // نفس حيلة اختبارات Joyride/Phase 2: Rect(l,t,r,b) مُفرغ في android.jar تحت isReturnDefaultValues=true.
    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private fun el(
        index: Int,
        label: String,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        editable: Boolean = false,
        focused: Boolean = false,
        password: Boolean = false
    ): UiElement = UiElement(
        index = index,
        text = label,
        contentDescription = "",
        className = "android.widget.TextView",
        viewId = "",
        bounds = rect(l, t, r, b),
        clickable = true,
        editable = editable,
        scrollable = false,
        isPassword = password,
        isFocused = focused
    )

    // ===== (1) Pause / Resume =====

    @Test
    fun pauseController_pauseResumeEpochAndReset() {
        val controller = AgentPauseController()
        assertFalse(controller.isPaused)
        val e0 = controller.epoch
        assertFalse(controller.changedSince(e0))

        assertTrue(controller.requestPause())
        assertTrue(controller.isPaused)
        assertFalse(controller.requestPause()) // لا انتقال مكرر
        val e1 = controller.epoch
        assertTrue(controller.changedSince(e0))
        assertFalse(controller.changedSince(e1))

        assertTrue(controller.requestResume())
        assertFalse(controller.isPaused)
        assertFalse(controller.requestResume())
        val e2 = controller.epoch
        assertTrue(e2 > e1)
        assertTrue(controller.changedSince(e1))

        // reset أثناء الإيقاف يلغي الإيقاف ويرفع الحقبة
        assertTrue(controller.requestPause())
        val e3 = controller.epoch
        controller.reset()
        assertFalse(controller.isPaused)
        assertTrue(controller.changedSince(e3))
        // reset بلا إيقاف = لا تغيير في الحقبة
        val e4 = controller.epoch
        controller.reset()
        assertEquals(e4, controller.epoch)
    }

    // ===== (2) StepReviewPolicy — الأوضاع والتصنيف =====

    @Test
    fun stepReviewMode_normalization() {
        // الافتراضي الجديد: بدون مراجعة (OFF) — أي قيمة فارغة/غير معروفة تعود OFF
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.normalizeMode(null))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.normalizeMode(""))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.normalizeMode("garbage"))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.normalizeMode("off"))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.normalizeMode(" OFF "))
        // «سريع» قيمة صريحة تُحفظ وتُقرأ كما هي (بعد الترحيل)
        assertEquals(StepReviewMode.QUICK, StepReviewPolicy.normalizeMode("quick"))
        assertEquals(StepReviewMode.QUICK, StepReviewPolicy.normalizeMode(" Quick "))
        assertEquals(StepReviewMode.STRICT, StepReviewPolicy.normalizeMode("STRICT"))
        assertEquals(StepReviewMode.STRICT, StepReviewPolicy.normalizeMode(" strict "))
        assertTrue(StepReviewPolicy.isStrict("strict"))
        assertFalse(StepReviewPolicy.isStrict("quick"))
        assertFalse(StepReviewPolicy.isStrict("off"))
        assertFalse(StepReviewPolicy.isStrict(""))
        assertFalse(StepReviewPolicy.isStrict(null))
        // معرّفات الوضع الثابتة
        assertEquals("off", StepReviewMode.OFF.id)
        assertEquals("quick", StepReviewMode.QUICK.id)
        assertEquals("strict", StepReviewMode.STRICT.id)
    }

    @Test
    fun stepReview_legacyMigrationMapsOldOffToNoReviewAndKeepsStrict() {
        // الإصدار السابق: "strict" = المفتاح مفعّل · "quick" = المفتاح مطفأ (القيمة الافتراضية)
        assertEquals(StepReviewMode.STRICT, StepReviewPolicy.migrateLegacyMode("strict"))
        assertEquals(StepReviewMode.STRICT, StepReviewPolicy.migrateLegacyMode(" STRICT "))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.migrateLegacyMode("quick"))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.migrateLegacyMode(null))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.migrateLegacyMode(""))
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.migrateLegacyMode("garbage"))
        // بعد الترحيل: OFF هي الافتراضي ولا تُراجع شيئاً، وSTRICT يبقى كما هو
        assertEquals(StepReviewMode.OFF, StepReviewPolicy.normalizeMode(StepReviewPolicy.migrateLegacyMode("quick").id))
        assertEquals(StepReviewMode.STRICT, StepReviewPolicy.normalizeMode(StepReviewPolicy.migrateLegacyMode("strict").id))
    }

    @Test
    fun stepReview_offModeNeverReviewsAnyStep() {
        val off = StepReviewMode.OFF
        for (kind in listOf(
            "tap_element", "tap", "long_press", "drag", "draw_path", "draw_paths", "draw_shape",
            "type", "press_key", "scroll", "scroll_to_text", "back", "home",
            "find_element", "zoom_inspect", "annotate", "announce", "point_to_element", ""
        )) {
            assertFalse("OFF must NOT review $kind", StepReviewPolicy.requiresReview(off, kind))
        }
        // مفاتيح التعديل في press_key (backspace/delete/clear) أيضاً بلا مراجعة في OFF
        for (key in listOf("Backspace", "delete", "del", "clear", "enter")) {
            assertFalse("OFF must NOT review press_key($key)", StepReviewPolicy.requiresReview(off, "press_key", key))
        }
        // مسار إزالة صديق سناب: كتابة في خانة البحث + ضغط مطوّل على صف النتيجة → بلا مراجعة
        assertFalse(StepReviewPolicy.requiresReview(off, StepReviewPolicy.kindOf(VlmAction.Type("اسم الصديق", "بحث الأصدقاء"))))
        assertFalse(StepReviewPolicy.requiresReview(off, StepReviewPolicy.kindOf(VlmAction.LongPress(index = 5, label = "صديق"))))
        assertFalse(StepReviewPolicy.requiresReview(off, StepReviewPolicy.kindOf(VlmAction.Drag(1f, 2f, 3f, 4f))))
        assertFalse(StepReviewPolicy.requiresReview(off, StepReviewPolicy.kindOf(VlmAction.PressKey("backspace"))))
        assertFalse(StepReviewPolicy.requiresReview(off, StepReviewPolicy.kindOf(VlmAction.Tap(10f, 20f, "10,20", "r", "زر"))))
        assertFalse(StepReviewPolicy.requiresReview(off, StepReviewPolicy.kindOf(VlmAction.TapElement(1, "r", "بحث"))))
    }

    @Test
    fun stepReview_quickModeReviewsOnlyEditsTypingDragLongPress() {
        val quick = StepReviewMode.QUICK
        // تُراجَع
        assertTrue(StepReviewPolicy.requiresReview(quick, "type"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "drag"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "long_press"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "draw_path"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "draw_paths"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "draw_shape"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "press_key", "Backspace"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "press_key", "delete"))
        assertTrue(StepReviewPolicy.requiresReview(quick, "press_key", "clear"))
        // لا تُراجَع في الوضع السريع
        assertFalse(StepReviewPolicy.requiresReview(quick, "press_key", "enter"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "tap_element"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "tap"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "scroll"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "scroll_to_text"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "back"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "home"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "annotate"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "announce"))
        assertFalse(StepReviewPolicy.requiresReview(quick, "point_to_element"))
        assertFalse(StepReviewPolicy.requiresReview(quick, ""))
    }

    @Test
    fun stepReview_strictModeReviewsEveryInteractiveStepButNeverInformational() {
        val strict = StepReviewMode.STRICT
        for (kind in listOf(
            "tap_element", "tap", "long_press", "drag", "draw_path", "draw_paths", "draw_shape",
            "type", "press_key", "scroll", "scroll_to_text", "back", "home"
        )) {
            assertTrue("STRICT must review $kind", StepReviewPolicy.requiresReview(strict, kind))
        }
        assertTrue(StepReviewPolicy.requiresReview(strict, "press_key", "delete"))

        for (kind in listOf("find_element", "zoom_inspect", "annotate", "announce", "point_to_element", "")) {
            assertFalse("informational $kind must never be reviewed", StepReviewPolicy.requiresReview(strict, kind))
        }
    }

    @Test
    fun stepReview_policyKindsFromVlmActions() {
        assertEquals("tap_element", StepReviewPolicy.kindOf(VlmAction.TapElement(3, "r", "بحث")))
        assertEquals("بحث", StepReviewPolicy.detailOf(VlmAction.TapElement(3, "r", "بحث")))
        assertEquals(7, StepReviewPolicy.targetIndexOf(VlmAction.TapElement(7, "r")))
        assertEquals("tap", StepReviewPolicy.kindOf(VlmAction.Tap(10f, 20f, "10,20", "r", "زر")))
        assertEquals("زر", StepReviewPolicy.detailOf(VlmAction.Tap(10f, 20f, "10,20", "r", "زر")))
        assertEquals("long_press", StepReviewPolicy.kindOf(VlmAction.LongPress(index = 5)))
        assertEquals(5, StepReviewPolicy.targetIndexOf(VlmAction.LongPress(index = 5)))
        assertEquals("drag", StepReviewPolicy.kindOf(VlmAction.Drag(1f, 2f, 3f, 4f)))
        assertEquals("draw_path", StepReviewPolicy.kindOf(VlmAction.DrawPath(listOf(1f to 1f, 2f to 2f))))
        assertEquals("draw_paths", StepReviewPolicy.kindOf(VlmAction.DrawPaths(listOf(listOf(1f to 1f, 2f to 2f)))))
        assertEquals("draw_shape", StepReviewPolicy.kindOf(VlmAction.DrawShape("star", listOf(listOf(1f to 1f, 2f to 2f)))))
        assertEquals("type", StepReviewPolicy.kindOf(VlmAction.Type("hello", "r")))
        assertEquals("hello", StepReviewPolicy.detailOf(VlmAction.Type("hello", "r")))
        assertEquals(-1, StepReviewPolicy.targetIndexOf(VlmAction.Type("hello", "r")))
        assertEquals("press_key", StepReviewPolicy.kindOf(VlmAction.PressKey("delete")))
        assertEquals("delete", StepReviewPolicy.detailOf(VlmAction.PressKey("delete")))
        assertEquals("scroll", StepReviewPolicy.kindOf(VlmAction.Scroll("down", "r")))
        assertEquals("down", StepReviewPolicy.detailOf(VlmAction.Scroll("down", "r")))
        assertEquals("scroll_to_text", StepReviewPolicy.kindOf(VlmAction.ScrollToText("التنزيلات")))
        assertEquals("back", StepReviewPolicy.kindOf(VlmAction.Back("r")))
        assertEquals("home", StepReviewPolicy.kindOf(VlmAction.Home("r")))
        // إجراءات ليست خطوة واجهة بمفهوم المراجعة
        assertEquals("", StepReviewPolicy.kindOf(VlmAction.Answer("نص")))
        assertEquals("", StepReviewPolicy.kindOf(VlmAction.PointToElement(1)))
        assertEquals("", StepReviewPolicy.kindOf(VlmAction.WriteFile("a.txt", "x", false, reason = "r")))

        assertTrue(StepReviewPolicy.requiresReview(StepReviewMode.QUICK, StepReviewPolicy.kindOf(VlmAction.Type("x", "r"))))
        assertFalse(StepReviewPolicy.requiresReview(StepReviewMode.QUICK, StepReviewPolicy.kindOf(VlmAction.TapElement(1, "r"))))
        assertTrue(StepReviewPolicy.requiresReview(StepReviewMode.STRICT, StepReviewPolicy.kindOf(VlmAction.TapElement(1, "r"))))
    }

    // ===== (3) الأوصاف والتنظيف =====

    @Test
    fun stepReview_arabicDescriptionsAndSanitize() {
        assertEquals("النقر على «بحث»", StepReviewPolicy.describeAction("tap_element", "بحث"))
        assertEquals("ضغط مطوّل على «حذف»", StepReviewPolicy.describeAction("long_press", "حذف"))
        assertEquals("كتابة «مرحبا» في «العنوان»", StepReviewPolicy.describeAction("type", "العنوان", "مرحبا"))
        assertEquals("كتابة «مرحبا»", StepReviewPolicy.describeAction("type", "", "مرحبا"))
        assertEquals("تمرير للأسفل", StepReviewPolicy.describeAction("scroll", "", "down"))
        assertEquals("تمرير للأعلى", StepReviewPolicy.describeAction("scroll", "", "UP"))
        assertEquals("تمرير حتى ظهور «التنزيلات»", StepReviewPolicy.describeAction("scroll_to_text", "", "التنزيلات"))
        assertEquals("ضغط المفتاح «delete»", StepReviewPolicy.describeAction("press_key", "", "delete"))
        assertEquals("الرجوع للخلف (Back)", StepReviewPolicy.describeAction("back"))
        assertEquals("العودة للشاشة الرئيسية", StepReviewPolicy.describeAction("home"))
        assertEquals("سحب بالإصبع", StepReviewPolicy.describeAction("drag"))
        assertEquals("الرسم على الشاشة", StepReviewPolicy.describeAction("draw_path"))

        val dirty = "بح\u200Fث\u0007 " + "ط".repeat(80)
        val clean = StepReviewPolicy.sanitizeText(dirty, StepReviewPolicy.MAX_LABEL_CHARS)
        assertFalse(clean.contains('\u200F'))
        assertFalse(clean.any { it.isISOControl() })
        assertTrue(clean.endsWith("…"))
        assertTrue(clean.length <= StepReviewPolicy.MAX_LABEL_CHARS)
        assertEquals("", StepReviewPolicy.sanitizeText(null, 10))
        assertEquals("", StepReviewPolicy.sanitizeText("   ", 10))
    }

    // ===== (4) الهدف المرجعي + الإبطال التلقائي لـ«سماح مرة واحدة» =====

    @Test
    fun stepReview_targetInvalidationWindowElementMovementAndExpiry() {
        val label = "بحث"
        val element = el(4, label, 100, 200, 400, 260)
        val snap = ScreenSnapshot(
            packageName = "com.example",
            screenWidth = 1080,
            screenHeight = 2400,
            elements = listOf(element),
            windowGeneration = 7L
        )
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, element, label)
        assertTrue(target.hasBounds)
        assertEquals(100, target.left)
        assertEquals(200, target.top)
        assertEquals(400, target.right)
        assertEquals(260, target.bottom)
        assertEquals(label, target.label)

        val deadline = StepReviewPolicy.REVIEW_TIMEOUT_MS
        // شاشة مطابقة → لا إبطال
        val current = StepReviewPolicy.findCurrentTarget(target, snap, 4)
        assertEquals(StepReviewInvalidation.NONE, StepReviewPolicy.invalidate(target, 1_000L, deadline, current))
        // اهتزاز 3-4px (<= 8px) → لا إبطال
        val nudged = snap.copy(elements = listOf(el(4, label, 103, 204, 403, 264)))
        assertEquals(
            StepReviewInvalidation.NONE,
            StepReviewPolicy.targetChanged(target, StepReviewPolicy.findCurrentTarget(target, nudged, 4))
        )
        // تحرّك 40px → ELEMENT_MOVED (حتى بلا فهرس)
        val moved = snap.copy(elements = listOf(el(4, label, 140, 200, 440, 260)))
        assertEquals(
            StepReviewInvalidation.ELEMENT_MOVED,
            StepReviewPolicy.targetChanged(target, StepReviewPolicy.findCurrentTarget(target, moved, -1))
        )
        // اختفاء العنصر → ELEMENT_GONE
        val gone = snap.copy(elements = listOf(el(9, "إلغاء", 10, 10, 80, 60)))
        assertNull(StepReviewPolicy.findCurrentTarget(target, gone, -1))
        assertEquals(StepReviewInvalidation.ELEMENT_GONE, StepReviewPolicy.invalidate(target, 1_000L, deadline, null))
        // تغيّر جيل النافذة → WINDOW_CHANGED حتى لو العنصر كما هو
        val winChanged = snap.copy(windowGeneration = 8L)
        assertEquals(
            StepReviewInvalidation.WINDOW_CHANGED,
            StepReviewPolicy.targetChanged(target, StepReviewPolicy.findCurrentTarget(target, winChanged, 4))
        )
        // تغيّر التطبيق → WINDOW_CHANGED
        val pkgChanged = snap.copy(packageName = "com.other")
        assertEquals(
            StepReviewInvalidation.WINDOW_CHANGED,
            StepReviewPolicy.targetChanged(target, StepReviewPolicy.findCurrentTarget(target, pkgChanged, 4))
        )
        // انتهاء 25 ثانية → EXPIRED حتى لو الهدف سليم
        assertEquals(StepReviewInvalidation.EXPIRED, StepReviewPolicy.invalidate(target, 25_000L, deadline, current))
        assertEquals(StepReviewInvalidation.NONE, StepReviewPolicy.invalidate(target, 24_999L, deadline, current))

        // هدف بلا حدود (الرسم على الكانفس): المهلة/تغيّر النافذة فقط
        val boxless = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, null, "")
        assertFalse(boxless.hasBounds)
        assertEquals(StepReviewInvalidation.NONE, StepReviewPolicy.invalidate(boxless, 1_000L, deadline, boxless))
        assertEquals(
            StepReviewInvalidation.WINDOW_CHANGED,
            StepReviewPolicy.targetChanged(boxless, boxless.copy(windowGeneration = 9L))
        )
        assertEquals(StepReviewInvalidation.EXPIRED, StepReviewPolicy.invalidate(boxless, 25_000L, deadline, boxless))

        // رسائل عربية غير فارغة لكل أسباب الإبطال الحقيقية
        for (reason in listOf(
            StepReviewInvalidation.EXPIRED,
            StepReviewInvalidation.WINDOW_CHANGED,
            StepReviewInvalidation.ELEMENT_GONE,
            StepReviewInvalidation.ELEMENT_MOVED
        )) {
            assertTrue(StepReviewPolicy.invalidationMessage(reason).isNotBlank())
        }
        assertEquals("", StepReviewPolicy.invalidationMessage(StepReviewInvalidation.NONE))
    }

    @Test
    fun stepReview_passwordElementsNeverMatchTarget() {
        val secret = el(2, "••••", 0, 0, 200, 80, editable = true, password = true)
        val snap = ScreenSnapshot("com.example", 1080, 2400, listOf(secret), windowGeneration = 1L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, secret, "••••")
        // العنصر كلمة مرور → لا يُطابَق في اللقطة الطازجة (يُعامل كاختفاء)
        assertNull(StepReviewPolicy.findCurrentTarget(target, snap, 2))
        assertNull(StepReviewPolicy.findCurrentTarget(target, snap, -1))
    }

    @Test
    fun stepReview_requestAndOutcomeDefaults() {
        val request = StepReviewOverlay.Request(
            actionKind = "type",
            description = "كتابة «x»",
            targetLabel = "بحث",
            packageName = "com.example",
            windowGeneration = 3L
        )
        assertEquals(StepReviewPolicy.REVIEW_TIMEOUT_MS, request.timeoutMs)
        assertEquals(-1, request.targetIndex)
        assertNull(request.targetBounds)
        val outcome = StepReviewOverlay.Outcome(StepReviewOverlay.Decision.APPROVED)
        assertEquals(StepReviewInvalidation.NONE, outcome.invalidation)
    }

    // ===== (5) ManualCommandParser — عربي =====

    @Test
    fun manualParser_arabicSingleCommands() {
        val tap = ManualCommandParser.parse("اضغط \"بحث\"")!!
        assertEquals(1, tap.size)
        assertEquals(ManualStepKind.TAP, tap[0].kind)
        assertEquals("بحث", tap[0].label)

        assertEquals("الإعدادات", ManualCommandParser.parse("انقر على «الإعدادات»")!![0].label)
        assertEquals("بحث", ManualCommandParser.parse("اضغط بحث")!![0].label)
        assertEquals("المؤقت", ManualCommandParser.parse("دوس على \"المؤقت\"")!![0].label)

        val type1 = ManualCommandParser.parse("اكتب \"واتساب\" في \"بحث Google\"")!!
        assertEquals(ManualStepKind.TYPE, type1[0].kind)
        assertEquals("واتساب", type1[0].text)
        assertEquals("بحث Google", type1[0].label)

        val type2 = ManualCommandParser.parse("اكتب مرحبا في العنوان")!!
        assertEquals("مرحبا", type2[0].text)
        assertEquals("العنوان", type2[0].label)

        val type3 = ManualCommandParser.parse("اكتب \"٥ كم\" داخل \"التحويل\"")!!
        assertEquals("٥ كم", type3[0].text)
        assertEquals("التحويل", type3[0].label)

        val scroll = ManualCommandParser.parse("مرر للأسفل حتى \"التنزيلات\"")!!
        assertEquals(ManualStepKind.SCROLL_UNTIL, scroll[0].kind)
        assertEquals("down", scroll[0].direction)
        assertEquals("التنزيلات", scroll[0].label)

        val point = ManualCommandParser.parse("أشر إلى \"المؤقت\"")!!
        assertEquals(ManualStepKind.POINT, point[0].kind)
        assertEquals("المؤقت", point[0].label)
    }

    @Test
    fun manualParser_englishSingleCommands() {
        assertEquals("Search", ManualCommandParser.parse("Tap \"Search\"")!![0].label)
        assertEquals("Settings", ManualCommandParser.parse("Click on \"Settings\"")!![0].label)
        assertEquals("Search", ManualCommandParser.parse("Tap Search")!![0].label)

        val type = ManualCommandParser.parse("Type \"hello\" into \"Title\"")!!
        assertEquals(ManualStepKind.TYPE, type[0].kind)
        assertEquals("hello", type[0].text)
        assertEquals("Title", type[0].label)

        val type2 = ManualCommandParser.parse("Write hello in Title")!!
        assertEquals("hello", type2[0].text)
        assertEquals("Title", type2[0].label)

        val scroll = ManualCommandParser.parse("Scroll down until \"Downloads\"")!!
        assertEquals(ManualStepKind.SCROLL_UNTIL, scroll[0].kind)
        assertEquals("down", scroll[0].direction)
        assertEquals("Downloads", scroll[0].label)

        assertEquals("up", ManualCommandParser.parse("scroll up until \"Top\"")!![0].direction)

        val point = ManualCommandParser.parse("Point to \"Timer\"")!!
        assertEquals(ManualStepKind.POINT, point[0].kind)
        assertEquals("Timer", point[0].label)
        assertEquals("Timer", ManualCommandParser.parse("point at Timer")!![0].label)
    }

    // ===== (6) السلاسل والفواصل =====

    @Test
    fun manualParser_chainsUpToSixStepsWithSeparators() {
        val chain = ManualCommandParser.parse(
            "اضغط \"A\" ثم اكتب \"x\" في \"B\" ثم مرر للأسفل حتى \"C\" ثم أشر إلى \"D\""
        )!!
        assertEquals(4, chain.size)
        assertEquals(ManualStepKind.TAP, chain[0].kind)
        assertEquals(ManualStepKind.TYPE, chain[1].kind)
        assertEquals("x", chain[1].text)
        assertEquals(ManualStepKind.SCROLL_UNTIL, chain[2].kind)
        assertEquals(ManualStepKind.POINT, chain[3].kind)

        val arrows = ManualCommandParser.parse("اضغط \"A\" -> اضغط \"B\" → اكتب \"x\" في \"Y\"")!!
        assertEquals(3, arrows.size)
        assertEquals("A", arrows[0].label)
        assertEquals("B", arrows[1].label)
        assertEquals("Y", arrows[2].label)
        assertEquals(ManualStepKind.TYPE, arrows[2].kind)

        val six = ManualCommandParser.parse(
            "Tap \"a\" -> Tap \"b\" -> Tap \"c\" -> Tap \"d\" -> Tap \"e\" -> Tap \"f\""
        )!!
        assertEquals(6, six.size)
        assertNull(
            ManualCommandParser.parse(
                "Tap \"a\" -> Tap \"b\" -> Tap \"c\" -> Tap \"d\" -> Tap \"e\" -> Tap \"f\" -> Tap \"g\""
            )
        )
    }

    @Test
    fun manualParser_doesNotSplitInsideQuotes() {
        val one = ManualCommandParser.parse("اضغط \"ثم\"")!!
        assertEquals(1, one.size)
        assertEquals("ثم", one[0].label)

        val two = ManualCommandParser.parse("اضغط \"a ثم b\" ثم اضغط \"c\"")!!
        assertEquals(2, two.size)
        assertEquals("a ثم b", two[0].label)
        assertEquals("c", two[1].label)

        val arrowInside = ManualCommandParser.parse("أشر إلى \"A -> B\"")!!
        assertEquals(1, arrowInside.size)
        assertEquals("A -> B", arrowInside[0].label)

        // علامة تنصيص غير مغلقة → رفض
        assertNull(ManualCommandParser.parse("اضغط \"بحث"))
    }

    // ===== (7) الرفض + الاتجاهات + الوصف + توقّف السلسلة =====

    @Test
    fun manualParser_rejectsInvalidOrUnsafeCommands() {
        assertNull(ManualCommandParser.parse(null))
        assertNull(ManualCommandParser.parse(""))
        assertNull(ManualCommandParser.parse("   "))
        assertNull(ManualCommandParser.parse("hello world"))
        assertNull(ManualCommandParser.parse("2+2"))
        assertNull(ManualCommandParser.parse("اضغط"))
        assertNull(ManualCommandParser.parse("اضغط \"\""))
        assertNull(ManualCommandParser.parse("اضغط \"\" ثم اضغط \"x\""))
        assertNull(ManualCommandParser.parse("اضغط \"" + "ط".repeat(80) + "\"")) // label > 64
        assertNull(ManualCommandParser.parse("اضغط \"بح\u0007ث\"")) // محرف تحكم في الأمر
        assertNull(ManualCommandParser.parse("اكتب \"" + "x".repeat(201) + "\" في \"حقل\"")) // نص > 200
        assertNull(ManualCommandParser.parse("Tap \"Say \"hi\"\"")) // تنصيص متداخل ملتبس
        assertNull(ManualCommandParser.parse("اضغط \"x\" -> اكتب فقط")) // خطوة تالفة تُبطل السلسلة كلها
    }

    @Test
    fun manualParser_directionsAndDescriptions() {
        assertEquals("up", ManualCommandParser.parse("مرر للأعلى حتى \"أعلى\"")!![0].direction)
        assertEquals("down", ManualCommandParser.parse("مرر إلى الأسفل حتى \"أسفل\"")!![0].direction)
        assertEquals("up", ManualCommandParser.parse("مرّر لأعلى حتى \"X\"")!![0].direction)
        assertEquals("down", ManualCommandParser.parse("اسحب للأسفل حتى \"X\"")!![0].direction)

        assertEquals(
            "مرّر للأسفل حتى «التنزيلات»",
            ManualStep(ManualStepKind.SCROLL_UNTIL, label = "التنزيلات", direction = "down").describe()
        )
        assertEquals(
            "مرّر للأعلى حتى «X»",
            ManualStep(ManualStepKind.SCROLL_UNTIL, label = "X", direction = "up").describe()
        )
        assertEquals("اضغط «بحث»", ManualStep(ManualStepKind.TAP, label = "بحث").describe())
        assertEquals(
            "اكتب «مرحبا» في «العنوان»",
            ManualStep(ManualStepKind.TYPE, label = "العنوان", text = "مرحبا").describe()
        )
        assertEquals("أشر إلى «المؤقت»", ManualStep(ManualStepKind.POINT, label = "المؤقت").describe())
    }

    @Test
    fun manualChain_stopsOnAppOrWindowChange() {
        assertEquals(ManualChainStop.NONE, ManualCommandParser.chainStopReason("com.a", 3L, "com.a", 3L))
        assertEquals(ManualChainStop.APP_CHANGED, ManualCommandParser.chainStopReason("com.a", 3L, "com.b", 3L))
        assertEquals(ManualChainStop.APP_CHANGED, ManualCommandParser.chainStopReason("com.a", 3L, "", 3L))
        assertEquals(ManualChainStop.WINDOW_CHANGED, ManualCommandParser.chainStopReason("com.a", 3L, "com.a", 4L))
    }

    // ===== (8) حراس SafetyGuard في الوضع اليدوي المتسلسل (مراجعة نهائية) =====

    @Test
    fun manualSafety_blocksBankingAndPaymentApps() {
        val step = ManualStep(ManualStepKind.TAP, label = "تحويل")
        val bank = ScreenSnapshot("com.alrajhi.android", 1080, 2400, emptyList(), windowGeneration = 1L)
        val bankReason = ManualSafetyGate.blockedReason(bank, step, safetyEnabled = true)
        assertNotNull(bankReason)
        assertTrue(bankReason!!.contains("محظور"))

        // تطبيق محفظة/دفع (spay) محظور كذلك
        val wallet = ScreenSnapshot("com.samsung.android.spay", 1080, 2400, emptyList(), windowGeneration = 1L)
        assertNotNull(ManualSafetyGate.blockedReason(wallet, step, safetyEnabled = true))

        // عند إطفاء SafetyGuard لا حجب (سلوك الإعداد كما هو)
        assertNull(ManualSafetyGate.blockedReason(bank, step, safetyEnabled = false))
    }

    @Test
    fun manualSafety_blocksOtpAndPasswordScreens() {
        val step = ManualStep(ManualStepKind.TYPE, label = "الحقل", text = "123456")
        val otpSnapshot = ScreenSnapshot(
            packageName = "com.example.chat",
            screenWidth = 1080,
            screenHeight = 2400,
            elements = listOf(
                el(0, "رمز التحقق", 0, 0, 400, 80),
                el(1, "", 0, 100, 800, 180, editable = true, focused = true)
            ),
            windowGeneration = 2L
        )
        val otpReason = ManualSafetyGate.blockedReason(otpSnapshot, step, safetyEnabled = true)
        assertNotNull(otpReason)
        assertTrue(otpReason!!.contains("إدخالاً يدوياً"))

        val passwordSnapshot = ScreenSnapshot(
            packageName = "com.example.chat",
            screenWidth = 1080,
            screenHeight = 2400,
            elements = listOf(el(0, "••••", 0, 0, 400, 80, editable = true, password = true)),
            windowGeneration = 2L
        )
        val pwReason = ManualSafetyGate.blockedReason(passwordSnapshot, step, safetyEnabled = true)
        assertNotNull(pwReason)
        assertTrue(pwReason!!.contains("كلمة مرور"))
    }

    @Test
    fun manualSafety_blocksSystemPermissionAndInstallerDialogs() {
        val step = ManualStep(ManualStepKind.TAP, label = "متابعة")
        val permission = ScreenSnapshot(
            "com.android.permissioncontroller", 1080, 2400, emptyList(), windowGeneration = 1L
        )
        val permissionReason = ManualSafetyGate.blockedReason(permission, step, safetyEnabled = true)
        assertNotNull(permissionReason)
        assertTrue(permissionReason!!.contains("نافذة نظام حساسة"))

        val installer = ScreenSnapshot(
            "com.google.android.packageinstaller", 1080, 2400, emptyList(), windowGeneration = 1L
        )
        assertNotNull(ManualSafetyGate.blockedReason(installer, step, safetyEnabled = true))
    }

    @Test
    fun manualSafety_blocksDangerousStepLabelAndTargetLabel_butAllowsBenign() {
        val clean = ScreenSnapshot("com.example.notes", 1080, 2400, emptyList(), windowGeneration = 1L)
        val benign = ManualStep(ManualStepKind.TAP, label = "بحث")
        assertNull(ManualSafetyGate.blockedReason(clean, benign, safetyEnabled = true))
        assertNull(ManualSafetyGate.blockedReason(clean, benign, safetyEnabled = true, targetLabel = "Search"))

        // تسمية الخطوة نفسها خطيرة (عربية)
        val payStep = ManualStep(ManualStepKind.TAP, label = "ادفع الآن")
        val stepReason = ManualSafetyGate.blockedReason(clean, payStep, safetyEnabled = true)
        assertNotNull(stepReason)
        assertTrue(stepReason!!.contains("ادفع الآن"))

        // تسمية العنصر الهدف خطيرة (إنجليزية) رغم سلامة تسمية الخطوة
        val targetReason = ManualSafetyGate.blockedReason(
            clean, benign, safetyEnabled = true, targetLabel = "Confirm Payment"
        )
        assertNotNull(targetReason)
        assertTrue(targetReason!!.contains("Confirm Payment"))

        // الكتابة والتمرير يمرّان عبر نفس البوابة (هدف دفع / تسمية خطيرة)
        val typeStep = ManualStep(ManualStepKind.TYPE, label = "ملاحظة", text = "مرحبا")
        assertNotNull(ManualSafetyGate.blockedReason(clean, typeStep, safetyEnabled = true, targetLabel = "ادفع الآن"))
        val scrollStep = ManualStep(ManualStepKind.SCROLL_UNTIL, label = "تحويل مالي", direction = "down")
        assertNotNull(ManualSafetyGate.blockedReason(clean, scrollStep, safetyEnabled = true))
    }

    // ===== (9) انتظار قرار المستخدم: إعادة المعايرة عند تحرّك العنصر + الطزاجة عند الموافقة =====

    @Test
    fun stepReviewPollWait_elementMoves_rebaselinesWithoutInvalidation() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        var target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // بعد إخفاء الكيبورد تتزحزح القائمة: العنصر نفسه (نفس التسمية/النافذة) في موضع جديد → لا إبطال + حدود جديدة
        val movedSnap = snap.copy(elements = listOf(el(9, label, 100, 420, 900, 540)))
        val first = StepReviewPolicy.pollDuringWait(target, movedSnap, 5)
        assertEquals(StepReviewInvalidation.NONE, first.invalidation)
        assertTrue(first.moved)
        assertNotNull(first.rebasedTarget)
        target = first.rebasedTarget!!
        assertEquals(420, target.top)
        assertEquals(540, target.bottom)

        // دورة تالية على نفس الموضع الجديد → ثابتة (لا إبطال ولا حركة)
        val second = StepReviewPolicy.pollDuringWait(target, movedSnap, 5)
        assertEquals(StepReviewInvalidation.NONE, second.invalidation)
        assertFalse(second.moved)
        assertEquals(420, second.rebasedTarget!!.top)

        // حركة أخرى → إعادة معايرة مستمرة بلا إبطال (المعايرة ليست إلغاء)
        val movedAgain = snap.copy(elements = listOf(el(2, label, 100, 900, 900, 1020)))
        val third = StepReviewPolicy.pollDuringWait(target, movedAgain, 5)
        assertEquals(StepReviewInvalidation.NONE, third.invalidation)
        assertTrue(third.moved)
        assertEquals(900, third.rebasedTarget!!.top)

        // الفهرس القديم لم يعد يشير للعنصر (تغيّر ترتيب الصفوف) → يُحلّ بالتسمية نفسها بلا إبطال
        val shifted = snap.copy(
            elements = listOf(
                el(5, "شخص آخر", 100, 100, 900, 220),
                el(2, label, 100, 900, 900, 1020)
            )
        )
        val fourth = StepReviewPolicy.pollDuringWait(target, shifted, 5)
        assertEquals(StepReviewInvalidation.NONE, fourth.invalidation)
        assertEquals(900, fourth.rebasedTarget!!.top)
    }

    @Test
    fun stepReviewPollWait_goneOrWindowChanged_invalidates() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // اختفاء العنصر → ELEMENT_GONE (الإبطال التلقائي يبقى للاختفاء)
        val gone = snap.copy(elements = listOf(el(1, "ريري جعافره", 100, 700, 900, 820)))
        val goneUpdate = StepReviewPolicy.pollDuringWait(target, gone, 5)
        assertEquals(StepReviewInvalidation.ELEMENT_GONE, goneUpdate.invalidation)
        assertNull(goneUpdate.rebasedTarget)

        // تغيّر جيل النافذة → WINDOW_CHANGED
        val winChanged = snap.copy(windowGeneration = 13L)
        assertEquals(
            StepReviewInvalidation.WINDOW_CHANGED,
            StepReviewPolicy.pollDuringWait(target, winChanged, 5).invalidation
        )

        // تغيّر التطبيق → WINDOW_CHANGED
        val pkgChanged = snap.copy(packageName = "com.other.app")
        assertEquals(
            StepReviewInvalidation.WINDOW_CHANGED,
            StepReviewPolicy.pollDuringWait(target, pkgChanged, 5).invalidation
        )
    }

    @Test
    fun stepReviewApproval_afterMove_executesOnceOnNewPosition() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // المستخدم وافق بعد أن تحرّك العنصر: فحص الطزاجة = MOVED (ليس إلغاء) → تنفيذ واحد على الموضع الجديد
        val fresh = snap.copy(elements = listOf(el(9, label, 100, 420, 900, 540)))
        val check = StepReviewPolicy.checkFreshness(target, fresh, 5)
        assertEquals(StepReviewFreshness.MOVED, check.verdict)
        assertTrue(check.allowsExecution)
        val movedCurrent = check.current!!
        assertEquals(420, movedCurrent.top)
        assertEquals(540, movedCurrent.bottom)
        // مسار التنفيذ نفسه يعيد حلّ العنصر من اللقطة الطازجة → الموضع الجديد
        val resolved = StepReviewPolicy.findCurrentTarget(target, fresh, 5)!!
        assertEquals(420, resolved.top)
        assertEquals(540, resolved.bottom)
        // بعد إعادة المعايرة: فحص على الهدف المضبوط = FRESH (تنفيذ واحد بلا حلقة إبطال)
        val after = StepReviewPolicy.checkFreshness(movedCurrent, fresh, 5)
        assertEquals(StepReviewFreshness.FRESH, after.verdict)
        assertTrue(after.allowsExecution)
        assertTrue(StepReviewPolicy.freshnessMessage(StepReviewFreshness.MOVED).isNotBlank())
    }

    @Test
    fun stepReviewApproval_goneWindowChangedOrAmbiguous_retriesInsteadOfSilentStop() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // اختفاء → ELEMENT_GONE → لا تنفيذ (RETRY)
        val gone = snap.copy(elements = listOf(el(1, "ريري جعافره", 100, 700, 900, 820)))
        val goneCheck = StepReviewPolicy.checkFreshness(target, gone, 5)
        assertEquals(StepReviewFreshness.ELEMENT_GONE, goneCheck.verdict)
        assertFalse(goneCheck.allowsExecution)
        assertNull(goneCheck.current)

        // تغيّر النافذة/التطبيق → WINDOW_CHANGED → لا تنفيذ (RETRY)
        val winCheck = StepReviewPolicy.checkFreshness(target, snap.copy(windowGeneration = 13L), 5)
        assertEquals(StepReviewFreshness.WINDOW_CHANGED, winCheck.verdict)
        assertFalse(winCheck.allowsExecution)
        val pkgCheck = StepReviewPolicy.checkFreshness(target, snap.copy(packageName = "com.other.app"), 5)
        assertEquals(StepReviewFreshness.WINDOW_CHANGED, pkgCheck.verdict)
        assertFalse(pkgCheck.allowsExecution)

        // أكثر من عنصر بنفس التسمية في موضعين مختلفين بلا فهرس صالح → AMBIGUOUS → لا تنفيذ (RETRY بلا توقف صامت)
        val ambiguous = snap.copy(
            elements = listOf(
                el(2, label, 100, 420, 900, 540),
                el(7, label, 100, 900, 900, 1020)
            )
        )
        val ambCheck = StepReviewPolicy.checkFreshness(target, ambiguous, 5)
        assertEquals(StepReviewFreshness.AMBIGUOUS, ambCheck.verdict)
        assertFalse(ambCheck.allowsExecution)
        assertTrue(StepReviewPolicy.freshnessMessage(StepReviewFreshness.AMBIGUOUS).isNotBlank())

        // فهرس صالح يشير لواحد منهم → حسم (ليس غموضاً)
        val indexResolved = StepReviewPolicy.checkFreshness(target, ambiguous, 7)
        assertTrue(indexResolved.allowsExecution)
        assertEquals(900, indexResolved.current!!.top)

        // صف + نصّه بنفس الحدود (نفس المركز) = عنصر واحد وليس غموضاً
        val rowAndText = snap.copy(
            elements = listOf(
                el(2, label, 100, 420, 900, 540),
                el(3, label, 100, 420, 900, 540)
            )
        )
        val dupCheck = StepReviewPolicy.checkFreshness(target, rowAndText, -1)
        assertEquals(StepReviewFreshness.MOVED, dupCheck.verdict)
        assertTrue(dupCheck.allowsExecution)
    }

    @Test
    fun stepReviewApproval_freshElementAndUnlabeledFieldStayExecutable() {
        // عنصر ثابت → FRESH → تنفيذ
        val original = el(5, "بحث", 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example", 1080, 2400, listOf(original), windowGeneration = 3L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, "بحث")
        val freshCheck = StepReviewPolicy.checkFreshness(target, snap, 5)
        assertEquals(StepReviewFreshness.FRESH, freshCheck.verdict)
        assertTrue(freshCheck.allowsExecution)

        // حقل قابل للتحرير بلا تسمية/وصف (حدود بلا label): لا إبطال زائف ولا غموض
        val bareField = el(0, "", 0, 300, 900, 420, editable = true, focused = true)
        val bareSnap = ScreenSnapshot("com.example", 1080, 2400, listOf(bareField), windowGeneration = 3L)
        val bareTarget = StepReviewPolicy.buildTarget(bareSnap.packageName, bareSnap.windowGeneration, bareField, "")
        assertTrue(bareTarget.hasBounds)
        assertEquals(StepReviewInvalidation.NONE, StepReviewPolicy.pollDuringWait(bareTarget, bareSnap, -1).invalidation)
        assertEquals(StepReviewFreshness.FRESH, StepReviewPolicy.checkFreshness(bareTarget, bareSnap, -1).verdict)
    }

    @Test
    fun versionDiagnosticLine_includesVersionBuildTimeAndReviewMode() {
        val line = versionDiagnosticLine("2.1.0", 8, "2026-12-20 14:30", StepReviewMode.OFF)
        assertTrue(line.contains("v2.1.0"))
        assertTrue(line.contains("build 8"))
        assertTrue(line.contains("2026-12-20 14:30"))
        assertTrue(line.contains("OFF"))
        assertTrue(versionDiagnosticLine("2.1.0", 8, "2026-12-20 14:30", StepReviewMode.QUICK).contains("QUICK"))
        assertTrue(versionDiagnosticLine("2.1.0", 8, "2026-12-20 14:30", StepReviewMode.STRICT).contains("STRICT"))
    }

    // ===== (10) إعادة توجيه الإجراء إلى العنصر/الإحداثيات الجديدة بعد StepReviewFreshness.MOVED =====

    /** يحوّل لقطة الشاشة إلى SnapshotView لاختبار حلّ الهدف الفعلي في ScreenVerifier (نقي بلا أندرويد). */
    private fun verifierViewOf(s: ScreenSnapshot): ScreenVerifier.SnapshotView =
        ScreenVerifier.SnapshotView(
            packageName = s.packageName,
            screenWidth = s.screenWidth,
            screenHeight = s.screenHeight,
            elements = s.elements.map { e ->
                val b = e.effectiveBounds
                ScreenVerifier.ElementView(
                    index = e.index,
                    label = e.displayLabel,
                    bounds = ScreenVerifier.BoundsBox(b.left, b.top, b.right, b.bottom),
                    clickable = e.clickable,
                    editable = e.editable,
                    isPassword = e.isPassword
                )
            },
            generation = s.windowGeneration
        )

    @Test
    fun stepReviewRetarget_movedIndex_updatesLongPressAndTapElement() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // الحالة (1): العنصر نفسه انتقل إلى الفهرس 9 فقط (index=5, label="" في الإجراء)
        val movedOnly = snap.copy(elements = listOf(el(9, label, 100, 420, 900, 540)))
        val checkA = StepReviewPolicy.checkFreshness(target, movedOnly, 5)
        assertEquals(StepReviewFreshness.MOVED, checkA.verdict)
        assertEquals(9, checkA.resolvedIndex)

        val lpA = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.LongPress(index = 5, label = "", durationMs = 700L, reason = "افتح خيارات الصديق"), checkA
        ) as VlmAction.LongPress
        assertEquals(9, lpA.index)
        assertEquals(label, lpA.label)
        assertEquals("افتح خيارات الصديق", lpA.reason)
        assertEquals(700L, lpA.durationMs)
        val movedView = verifierViewOf(movedOnly)
        val lpHit = ScreenVerifier.resolveTarget(movedView, index = lpA.index, label = lpA.label.ifBlank { null })!!
        assertEquals(label, lpHit.element.effectiveLabel)

        val tapElA = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.TapElement(index = 5, label = "", reason = "اضغط الصديق"), checkA
        ) as VlmAction.TapElement
        assertEquals(9, tapElA.index)
        assertEquals(label, tapElA.label)
        assertEquals("اضغط الصديق", tapElA.reason)

        // الحالة (2): الفهرس 5 صار «شخص آخر» والفهرس 9 صار «ريم علي» في موضع جديد
        val shifted = snap.copy(
            elements = listOf(
                el(5, "شخص آخر", 100, 700, 900, 820),
                el(9, label, 100, 420, 900, 540)
            )
        )
        val checkB = StepReviewPolicy.checkFreshness(target, shifted, 5)
        assertEquals(StepReviewFreshness.MOVED, checkB.verdict)
        assertEquals(9, checkB.resolvedIndex)
        assertEquals(420, checkB.current!!.top)
        assertEquals(540, checkB.current!!.bottom)

        // بدون إعادة التوجيه: resolveTarget(index=5, label=null) يطابق الصف الخطأ («شخص آخر») — سبب العيب #1
        val shiftedView = verifierViewOf(shifted)
        val stale = ScreenVerifier.resolveTarget(shiftedView, index = 5, label = null)!!
        assertEquals("شخص آخر", stale.element.effectiveLabel)
        assertEquals(5, stale.element.index)

        val lpB = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.LongPress(index = 5, label = "", reason = "افتح خيارات الصديق"), checkB
        ) as VlmAction.LongPress
        assertEquals(9, lpB.index)
        assertEquals(label, lpB.label)
        val lpHitB = ScreenVerifier.resolveTarget(shiftedView, index = lpB.index, label = lpB.label.ifBlank { null })!!
        assertEquals(label, lpHitB.element.effectiveLabel)
        assertEquals(9, lpHitB.element.index)

        val tapElB = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.TapElement(index = 5, label = "", reason = "افتح ملف الصديق"), checkB
        ) as VlmAction.TapElement
        assertEquals(9, tapElB.index)
        assertEquals(label, tapElB.label)
        val tapHitB = ScreenVerifier.resolveTarget(shiftedView, index = tapElB.index, label = tapElB.label.ifBlank { null })!!
        assertEquals(label, tapHitB.element.effectiveLabel)

        // تسمية موجودة أصلاً لا تُستبدل
        val labeled = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.TapElement(index = 5, label = "ريم علي", reason = "r"), checkB
        ) as VlmAction.TapElement
        assertEquals(9, labeled.index)
        assertEquals("ريم علي", labeled.label)
    }

    @Test
    fun stepReviewRetarget_rawCoordinates_followMovedBounds() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820) // المركز (500, 760)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // العنصر انتقل إلى حدود (100,420)-(900,540) → المركز الجديد (500, 480)
        val fresh = snap.copy(elements = listOf(el(9, label, 100, 420, 900, 540)))
        val check = StepReviewPolicy.checkFreshness(target, fresh, -1)
        assertEquals(StepReviewFreshness.MOVED, check.verdict)
        assertEquals(9, check.resolvedIndex)
        assertTrue(check.current!!.hasBounds)

        val tap = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.Tap(x = 480f, y = 750f, rawCoord = "480,750", reason = "افتح المحادثة"), check
        ) as VlmAction.Tap
        assertEquals(500f, tap.x)
        assertEquals(480f, tap.y)
        assertEquals("480,750", tap.rawCoord)
        assertEquals("افتح المحادثة", tap.reason)

        val lp = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.LongPress(x = 480f, y = 750f, rawCoord = "480,750", durationMs = 800L, reason = "خيارات"), check
        ) as VlmAction.LongPress
        assertEquals(500f, lp.x)
        assertEquals(480f, lp.y)
        assertEquals(800L, lp.durationMs)
        assertEquals("خيارات", lp.reason)

        // LongPress موجّه بفهرس (index=9 نفسه) → يثبت على الفهرس الجديد ويملأ التسمية الفارغة
        val lpIndex = StepReviewPolicy.retargetActionAfterReview(
            VlmAction.LongPress(index = 9, label = "", reason = "خيارات"), check
        ) as VlmAction.LongPress
        assertEquals(9, lpIndex.index)
        assertEquals(label, lpIndex.label)
    }

    @Test
    fun stepReviewRetarget_nonMovedOrUnusable_leavesActionUntouched() {
        val label = "ريم علي"
        val original = el(5, label, 100, 700, 900, 820)
        val snap = ScreenSnapshot("com.example.notes", 1080, 2400, listOf(original), windowGeneration = 12L)
        val target = StepReviewPolicy.buildTarget(snap.packageName, snap.windowGeneration, original, label)

        // بلا حركة (FRESH): لا إعادة توجيه — حتى الإحداثيات الخام تبقى كما أعطاها النموذج (480,750 لا المركز 500,760)
        val freshCheck = StepReviewPolicy.checkFreshness(target, snap, 5)
        assertEquals(StepReviewFreshness.FRESH, freshCheck.verdict)
        assertEquals(5, freshCheck.resolvedIndex)
        val tap = VlmAction.Tap(x = 480f, y = 750f, rawCoord = "480,750", reason = "r")
        val lp = VlmAction.LongPress(index = 5, label = "", reason = "r")
        val tapEl = VlmAction.TapElement(index = 5, label = "", reason = "r")
        assertEquals(tap, StepReviewPolicy.retargetActionAfterReview(tap, freshCheck))
        assertEquals(lp, StepReviewPolicy.retargetActionAfterReview(lp, freshCheck))
        assertEquals(tapEl, StepReviewPolicy.retargetActionAfterReview(tapEl, freshCheck))

        // اختفاء العنصر (ELEMENT_GONE) → لا إعادة توجيه
        val gone = snap.copy(elements = listOf(el(1, "ريري جعافره", 100, 700, 900, 820)))
        val goneCheck = StepReviewPolicy.checkFreshness(target, gone, 5)
        assertEquals(StepReviewFreshness.ELEMENT_GONE, goneCheck.verdict)
        assertEquals(-1, goneCheck.resolvedIndex)
        assertEquals(lp, StepReviewPolicy.retargetActionAfterReview(lp, goneCheck))
        assertEquals(tap, StepReviewPolicy.retargetActionAfterReview(tap, goneCheck))

        // غموض (AMBIGUOUS) → لا إعادة توجيه
        val ambiguous = snap.copy(
            elements = listOf(
                el(2, label, 100, 420, 900, 540),
                el(7, label, 100, 900, 900, 1020)
            )
        )
        val ambCheck = StepReviewPolicy.checkFreshness(target, ambiguous, 5)
        assertEquals(StepReviewFreshness.AMBIGUOUS, ambCheck.verdict)
        assertEquals(-1, ambCheck.resolvedIndex)
        assertEquals(lp, StepReviewPolicy.retargetActionAfterReview(lp, ambCheck))

        // عند MOVED: الإجراءات غير الموجّهة (كتابة/تمرير) لا تتغيّر
        val moved = snap.copy(elements = listOf(el(9, label, 100, 420, 900, 540)))
        val movedCheck = StepReviewPolicy.checkFreshness(target, moved, 5)
        assertEquals(StepReviewFreshness.MOVED, movedCheck.verdict)
        val type = VlmAction.Type(text = "مرحبا", reason = "r")
        assertEquals(type, StepReviewPolicy.retargetActionAfterReview(type, movedCheck))
    }
}
