package com.localskydive.agent

import com.localskydive.agent.accessibility.SkydiveEditor
import com.localskydive.agent.localtools.LocalMathEngine
import com.localskydive.agent.localtools.LocalSelectionAnswer
import com.localskydive.agent.localtools.LocalUnitConverter
import com.localskydive.agent.localtools.LocalWorldClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Freedive Phase 1 — اختبارات الأدوات المحلية (0 توكنز / بدون إنترنت):
 *  - المحرك الرياضي: الأقواس/الأولوية/الكسور/النسب · الأرقام والرموز والكلمات العربية · رفض الملتبس.
 *  - محوّل الوحدات: الطول/المساحة/الوزن/الحجم/الحرارة/السرعة/التخزين/المدة · المصطلحات العربية · رفض الملتبس.
 *  - الساعة العالمية: توقيت المدن + تحويل مواعيد الاجتماعات + DST (فجوة/تكرار) + أسماء عربية.
 *  - اختصار تحديد النص (PROCESS_TEXT) وتحقق الطلب الصارم.
 *  - حراس الإرسال عبر InputConnection (IME_ACTION_SEARCH) في SkydiveEditor.
 */
class LocalOfflineToolsTest {

    private val instant: Instant = Instant.parse("2026-01-15T12:00:00Z")

    // ===== (1) المحرك الرياضي =====

    @Test
    fun math_basicPrecedenceParenthesesAndFractions() {
        assertEquals("2 + 2 = 4", LocalMathEngine.calculate("2+2"))
        assertEquals("4 + 4 = 8", LocalMathEngine.calculate("what is 4+4?"))
        assertTrue(LocalMathEngine.calculate("2 + 3 × 4")!!.endsWith("= 14"))
        assertTrue(LocalMathEngine.calculate("(2 + 3) × 4")!!.endsWith("= 20"))
        assertTrue(LocalMathEngine.calculate("1/3 + 1/6")!!.endsWith("= 0.5"))
        assertTrue(LocalMathEngine.calculate("-5 + 12")!!.endsWith("= 7"))
        assertTrue(LocalMathEngine.calculate("what is 10 plus 5 times 2")!!.endsWith("= 20"))
        assertTrue(LocalMathEngine.calculate("احسب (10 + 5) ÷ 3")!!.endsWith("= 5"))
    }

    @Test
    fun math_arabicDigitsSymbolsWordsAndPercent() {
        assertEquals("12 × 4 = 48", LocalMathEngine.calculate("١٢ × ٤"))
        assertTrue(LocalMathEngine.calculate("۵ + ۳")!!.endsWith("= 8"))
        assertTrue(LocalMathEngine.calculate("٥ زائد ٣")!!.endsWith("= 8"))
        assertTrue(LocalMathEngine.calculate("١٠ ناقص ٤")!!.endsWith("= 6"))
        assertTrue(LocalMathEngine.calculate("10 مقسوم على 2")!!.endsWith("= 5"))
        assertTrue(LocalMathEngine.calculate("١٫٥ + ٢٫٥")!!.endsWith("= 4"))
        assertEquals("20% × 50 = 10", LocalMathEngine.calculate("20% of 50"))
        assertTrue(LocalMathEngine.calculate("20% من 50")!!.endsWith("= 10"))
        assertTrue(LocalMathEngine.calculate("٢٥ بالمئة من ٢٠٠")!!.endsWith("= 50"))
        assertTrue(LocalMathEngine.calculate("٥٠ في المئة من ٨٠")!!.endsWith("= 40"))
    }

    @Test
    fun math_rejectsAmbiguousOrNonMathInputs() {
        assertNull(LocalMathEngine.calculate("2026-12-19"))
        assertNull(LocalMathEngine.calculate("05/03/2026"))
        assertNull(LocalMathEngine.calculate("12/25/2026"))
        assertNull(LocalMathEngine.calculate("5/0"))
        assertNull(LocalMathEngine.calculate("2+"))
        assertNull(LocalMathEngine.calculate("2 + + 3"))
        assertNull(LocalMathEngine.calculate("5"))
        assertNull(LocalMathEngine.calculate("hello world"))
        assertNull(LocalMathEngine.calculate("what is android version"))
        assertNull(LocalMathEngine.calculate("12345678901234567 + 1"))
        assertNull(LocalMathEngine.calculate("2+2\u0007"))
        assertNull(LocalMathEngine.calculate(""))
        assertNull(LocalMathEngine.calculate("+966 55 123 4567"))
    }

    // ===== (2) محوّل الوحدات =====

    @Test
    fun units_englishConversionsAcrossAllDimensions() {
        assertEquals("5 km ≈ 3.10686 mi", LocalUnitConverter.convertUnits("5 km to miles"))
        assertEquals("5 mi = 8.04672 km", LocalUnitConverter.convertUnits("5 miles to km"))
        assertEquals("100 °F ≈ 37.7778 °C", LocalUnitConverter.convertUnits("100 f to c"))
        assertEquals("25 °C = 77 °F", LocalUnitConverter.convertUnits("25 c to f"))
        assertEquals("3 GB = 3000 MB", LocalUnitConverter.convertUnits("3 GB to MB"))
        assertEquals("1000 m = 1 km", LocalUnitConverter.convertUnits("1000 m to km"))
        assertEquals("1 h = 60 min", LocalUnitConverter.convertUnits("1 h to min"))
        assertEquals("5 ft 3 in = 160.02 cm", LocalUnitConverter.convertUnits("5 ft 3 in to cm"))
        assertEquals("5 mi = 8.04672 km", LocalUnitConverter.convertUnits("how many km in 5 miles"))
        assertTrue(LocalUnitConverter.convertUnits("10 kg in pounds")!!.startsWith("10 kg ≈ 22.0462 lb"))
        assertTrue(LocalUnitConverter.convertUnits("1 ha to m2")!!.startsWith("1 ha = 10000 m²"))
        assertEquals("1 m² = 10000 cm²", LocalUnitConverter.convertUnits("1 sq m to sq cm"))
        assertEquals("2 L = 2000 mL", LocalUnitConverter.convertUnits("2 l to ml"))
    }

    @Test
    fun units_arabicTermsAndDigits() {
        assertEquals("5 km ≈ 3.10686 mi", LocalUnitConverter.convertUnits("٥ كم إلى ميل"))
        assertEquals("100 °F ≈ 37.7778 °C", LocalUnitConverter.convertUnits("حوّل ١٠٠ فهرنهايت إلى مئوية"))
        assertEquals("25 °C = 77 °F", LocalUnitConverter.convertUnits("٢٥ درجة مئوية إلى فهرنهايت"))
        assertEquals("5 km ≈ 3.10686 mi", LocalUnitConverter.convertUnits("كم ميل في 5 كم"))
        assertEquals("3 GB = 3000 MB", LocalUnitConverter.convertUnits("٣ جيجا إلى ميجا"))
        assertTrue(LocalUnitConverter.convertUnits("١٠ كيلو إلى باوند")!!.startsWith("10 kg ≈ 22.0462 lb"))
        assertEquals("5 ft 3 in = 160.02 cm", LocalUnitConverter.convertUnits("٥ قدم ٣ بوصة إلى سم"))
        assertEquals("5 km ≈ 3.10686 mi", LocalUnitConverter.convertUnits("5 كم كم ميل"))
        // كمية واحدة (تُستخدم أيضاً في اختصار تحديد النص)
        assertEquals("5 km ≈ 3.10686 mi", LocalUnitConverter.convertSelectedUnits("5 km"))
        assertEquals("100 °F ≈ 37.7778 °C", LocalUnitConverter.convertSelectedUnits("١٠٠ فهرنهايت"))
        assertEquals("100 °C = 212 °F", LocalUnitConverter.convertSelectedUnits("100 مئوية"))
    }

    @Test
    fun units_rejectAmbiguousOrIncompleteInputs() {
        assertNull(LocalUnitConverter.convertUnits("5 km to kg"))
        assertNull(LocalUnitConverter.convertUnits("5 to km"))
        assertNull(LocalUnitConverter.convertUnits("hello world"))
        assertNull(LocalUnitConverter.convertUnits("10 gb to mb"))
        assertNull(LocalUnitConverter.convertUnits("5 km"))
        assertNull(LocalUnitConverter.convertSelectedUnits("hello"))
        assertNull(LocalUnitConverter.convertSelectedUnits("5%"))
        assertNull(LocalUnitConverter.convertSelectedUnits("-5 K to C"))
    }

    // ===== (3) الساعة العالمية =====

    @Test
    fun worldClock_cityTimesAndArabicAliases() {
        assertEquals("الرياض · 15:00 UTC+03:00 · 2026-01-15", LocalWorldClock.answer("كم الساعة في الرياض", instant))
        assertEquals("الرياض · 15:00 UTC+03:00 · 2026-01-15", LocalWorldClock.answer("الرياض كم الساعة", instant))
        assertEquals("الرياض · 15:00 UTC+03:00 · 2026-01-15", LocalWorldClock.answer("الرياض الان كم الساعة", instant))
        assertEquals("طوكيو · 21:00 UTC+09:00 · 2026-01-15", LocalWorldClock.answer("what time is it in Tokyo", instant))
        assertEquals("لندن · 12:00 UTC+00:00 · 2026-01-15", LocalWorldClock.answer("what's the time in London now", instant))
        assertEquals("الرياض", LocalWorldClock.findCity("بالرياض")?.arabic)
        assertEquals("Asia/Riyadh", LocalWorldClock.findCity("مدينة جدة")?.zone)
        assertEquals("Asia/Riyadh", LocalWorldClock.findCity("Riyadh")?.zone)
        assertNull(LocalWorldClock.answer("what time is it in Atlantis", instant))
        assertNull(LocalWorldClock.answer("hello there", instant))
    }

    @Test
    fun worldClock_meetingsAndDstConversion() {
        assertEquals(
            "الرياض: 15:00 UTC+03:00 · 2026-01-15\n→ لندن: 12:00 UTC+00:00 · 2026-01-15",
            LocalWorldClock.answer("15:00 الرياض إلى لندن", instant)
        )
        assertEquals(
            "الرياض: 15:00 UTC+03:00 · 2026-01-15\n→ طوكيو: 21:00 UTC+09:00 · 2026-01-15",
            LocalWorldClock.answer("3pm in Riyadh to Tokyo", instant)
        )
        assertEquals(
            "الرياض: 15:00 UTC+03:00 · 2026-01-15\n→ طوكيو: 21:00 UTC+09:00 · 2026-01-15",
            LocalWorldClock.answer("الساعة ٣ مساءً في الرياض كم تكون في طوكيو", instant)
        )
        // لندن صيفاً (BST = UTC+01:00)
        assertEquals(
            "لندن: 12:00 UTC+01:00 · 2026-07-15\n→ الرياض: 14:00 UTC+03:00 · 2026-07-15",
            LocalWorldClock.answer("2026-07-15 12:00 London to Riyadh", instant)
        )

        val london = LocalWorldClock.findCity("London")!!
        val riyadh = LocalWorldClock.findCity("Riyadh")!!

        // فجوة التوقيت الصيفي: 01:30 غير موجودة في لندن يوم 2026-03-29 (DST gap)
        val skipped = LocalWorldClock.convertMeeting(london, riyadh, LocalDate.of(2026, 3, 29), 1, 30)
        assertTrue(skipped is LocalWorldClock.Meeting.Skipped)
        assertTrue(LocalWorldClock.answer("2026-03-29 01:30 London to Riyadh", instant)!!.contains("يتخطّى"))

        // ساعة مكرّرة: 01:30 تتكرر مرتين في لندن يوم 2026-10-25 (DST overlap)
        val ambiguous = LocalWorldClock.convertMeeting(london, riyadh, LocalDate.of(2026, 10, 25), 1, 30)
        assertTrue(ambiguous is LocalWorldClock.Meeting.Ambiguous)
        val offsets = (ambiguous as LocalWorldClock.Meeting.Ambiguous).offsets
        assertEquals(setOf("UTC+01:00", "UTC+00:00"), offsets.toSet())
        val explicit = LocalWorldClock.convertMeeting(
            london, riyadh, LocalDate.of(2026, 10, 25), 1, 30, ZoneOffset.of("+00:00")
        )
        assertTrue(explicit is LocalWorldClock.Meeting.Converted)
        val converted = explicit as LocalWorldClock.Meeting.Converted
        assertEquals("01:30 UTC+00:00 · 2026-10-25", LocalWorldClock.formatZoneTime(converted.from))
        assertEquals("04:30 UTC+03:00 · 2026-10-25", LocalWorldClock.formatZoneTime(converted.to))

        // مواعيد فقط (اختصار تحديد النص)
        assertNotNull(LocalWorldClock.meetingsOnly("15:00 الرياض إلى لندن", instant))
        assertNull(LocalWorldClock.meetingsOnly("كم الساعة في الرياض", instant))

        // رفض الملتبس/الناقص
        assertNull(LocalWorldClock.answer("3 Riyadh to Tokyo", instant))
        assertNull(LocalWorldClock.answer("15:00 Riyadh to Atlantis", instant))
        assertNull(LocalWorldClock.answer("hello", instant))
    }

    // ===== (4) اختصار تحديد النص PROCESS_TEXT =====

    @Test
    fun selectionAnswer_validatesRequestAndAnswersLocally() {
        assertTrue(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/plain", false, false, false, 0
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                "android.intent.action.SEND", "text/plain", false, false, false, 0
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/html", false, false, false, 0
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/plain", true, false, false, 0
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/plain", false, true, false, 0
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/plain", false, false, true, 0
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/plain", false, false, false,
                LocalSelectionAnswer.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            )
        )
        assertFalse(
            LocalSelectionAnswer.isValidProcessTextRequest(
                LocalSelectionAnswer.ACTION_PROCESS_TEXT, "text/plain", false, false, false,
                LocalSelectionAnswer.FLAG_GRANT_READ_URI_PERMISSION
            )
        )

        assertEquals("5 km ≈ 3.10686 mi", LocalSelectionAnswer.answerForSelection("5 km"))
        assertEquals("100 °F ≈ 37.7778 °C", LocalSelectionAnswer.answerForSelection("١٠٠ فهرنهايت"))
        assertTrue(LocalSelectionAnswer.answerForSelection("12 × 4", instant)!!.endsWith("= 48"))
        assertEquals(
            "الرياض: 15:00 UTC+03:00 · 2026-01-15\n→ لندن: 12:00 UTC+00:00 · 2026-01-15",
            LocalSelectionAnswer.answerForSelection("15:00 الرياض إلى لندن", instant)
        )
        assertNull(LocalSelectionAnswer.answerForSelection("hello world", instant))
        assertNull(LocalSelectionAnswer.answerForSelection("", instant))
        assertNull(LocalSelectionAnswer.answerForSelection("x".repeat(121), instant))
        assertNull(LocalSelectionAnswer.answerForSelection("2+2\n", instant))
    }

    // ===== (5) حراس إرسال البحث عبر InputConnection =====

    @Test
    fun editor_searchSubmitGuardsAndDigest() {
        assertTrue(SkydiveEditor.isSearchImeAction(SkydiveEditor.IME_ACTION_SEARCH, 0, null))
        assertTrue(
            SkydiveEditor.isSearchImeAction(
                SkydiveEditor.IME_FLAG_NO_ENTER_ACTION or SkydiveEditor.IME_ACTION_SEARCH, 0, ""
            )
        )
        assertFalse(SkydiveEditor.isSearchImeAction(SkydiveEditor.IME_ACTION_GO, 0, null))
        assertFalse(SkydiveEditor.isSearchImeAction(SkydiveEditor.IME_ACTION_DONE, 0, null))
        assertFalse(SkydiveEditor.isSearchImeAction(SkydiveEditor.IME_ACTION_SEND, 0, null))
        assertFalse(SkydiveEditor.isSearchImeAction(SkydiveEditor.IME_ACTION_SEARCH, 1234, null))
        assertFalse(SkydiveEditor.isSearchImeAction(SkydiveEditor.IME_ACTION_SEARCH, 0, "Go"))
        assertTrue(SkydiveEditor.searchTextMatches("  ahmed ", "ahmed"))
        assertFalse(SkydiveEditor.searchTextMatches("ahmed", "ahmad"))
        val d1 = SkydiveEditor.searchTextDigest("ahmed")
        val d2 = SkydiveEditor.searchTextDigest("  ahmed ")
        val d3 = SkydiveEditor.searchTextDigest("ahmEd")
        assertEquals(64, d1.length)
        assertEquals(d1, d2)
        assertNotEquals(d1, d3)
    }
}
