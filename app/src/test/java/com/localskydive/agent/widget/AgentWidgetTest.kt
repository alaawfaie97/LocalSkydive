package com.localskydive.agent.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

class AgentWidgetTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val today = LocalDate.of(2026, 12, 25)

    private fun snap(
        battery: Int = 85,
        notif: Int = 3,
        today: LocalDate = this.today
    ) = WidgetDataSnapshot(batteryPercent = battery, notificationCount = notif, today = today)

    private fun fullJson(v: Int = 1): String = """
        {
          "v": $v,
          "title": "Phone battery",
          "lines": [
            "Static text",
            {"source": "battery"},
            {"source": "text", "value": "  more   text "},
            {"source": "notification_count"},
            {"source": "date"},
            {"source": "countdown", "date": "2026-12-31"}
          ],
          "big_number": {"source": "battery"},
          "progress": {"source": "countdown", "start": "2026-12-20", "date": "2026-12-31"},
          "buttons": [
            {"label": "Report", "action": "command", "command": "read the battery"},
            {"label": "Update", "action": "refresh"}
          ]
        }
    """.trimIndent()

    @Test
    fun formatLimits_matchPlan() {
        assertEquals(1, AgentWidgetFormat.SCHEMA_VERSION)
        assertEquals(6, AgentWidgetFormat.MAX_LINES)
        assertEquals(8, AgentWidgetFormat.MAX_BUTTONS)
        assertEquals(40, AgentWidgetFormat.MAX_TITLE_CHARS)
        assertEquals(80, AgentWidgetFormat.MAX_LINE_CHARS)
        assertEquals(22, AgentWidgetFormat.MAX_BUTTON_LABEL_CHARS)
        assertEquals(6, AgentWidgetFormat.MAX_SUFFIX_CHARS)
        assertEquals(100, AgentWidgetFormat.PROGRESS_MAX)
        assertEquals(1200, AgentWidgetPrompt.MAX_DESCRIPTION_CHARS)
    }

    @Test
    fun format_parseDate_latinAndArabicDigits() {
        assertEquals(LocalDate.of(2026, 12, 25), AgentWidgetFormat.parseDate("2026-12-25"))
        assertEquals(LocalDate.of(2026, 12, 25), AgentWidgetFormat.parseDate(" ٢٠٢٦-١٢-٢٥ "))
        assertNull(AgentWidgetFormat.parseDate("2026-02-30"))
        assertNull(AgentWidgetFormat.parseDate("2026/12/25"))
        assertNull(AgentWidgetFormat.parseDate("25-12-2026"))
        assertNull(AgentWidgetFormat.parseDate(""))
        assertNull(AgentWidgetFormat.parseDate(null))
    }

    @Test
    fun format_latinDigits_convertsBothArabicSets() {
        assertEquals("0123456789", AgentWidgetFormat.latinDigits("٠١٢٣٤٥٦٧٨٩"))
        assertEquals("0123456789", AgentWidgetFormat.latinDigits("۰۱۲۳۴۵۶۷۸۹"))
        assertEquals("abc 12", AgentWidgetFormat.latinDigits("abc 12"))
    }

    @Test
    fun format_collapseAndClip() {
        assertEquals("one line", AgentWidgetFormat.collapse("  one\n\nline \t "))
        assertEquals("", AgentWidgetFormat.collapse(null))
        assertEquals("short", AgentWidgetFormat.clip("short", 10))
        val clipped = AgentWidgetFormat.clip("١٢٣٤٥٦٧٨٩٠", 5)
        assertTrue(clipped.endsWith("…"))
        assertEquals(5, clipped.length)
        assertEquals("one text", AgentWidgetFormat.clip("one\ntext", 20))
    }

    @Test
    fun parse_fullSpec_allSourcesAndFields() {
        val res = AgentWidgetSchema.parse(fullJson())
        assertTrue(res is WidgetSpecResult.Ok)
        val spec = (res as WidgetSpecResult.Ok).spec
        assertEquals(1, spec.version)
        assertEquals(WidgetSource.TEXT, spec.title.source)
        assertEquals("Phone battery", spec.title.value)
        assertEquals(6, spec.lines.size)
        assertEquals(WidgetSource.TEXT, spec.lines[0].source)
        assertEquals("Static text", spec.lines[0].value)
        assertEquals(WidgetSource.BATTERY, spec.lines[1].source)
        assertEquals("more text", spec.lines[2].value)
        assertEquals(WidgetSource.NOTIFICATION_COUNT, spec.lines[3].source)
        assertEquals(WidgetSource.DATE, spec.lines[4].source)
        assertEquals(WidgetSource.COUNTDOWN, spec.lines[5].source)
        assertEquals("2026-12-31", spec.lines[5].date)
        assertEquals(WidgetNumberSource.BATTERY, spec.bigNumber?.source)
        assertEquals(WidgetProgressSource.COUNTDOWN, spec.progress?.source)
        assertEquals("2026-12-20", spec.progress?.start)
        assertEquals("2026-12-31", spec.progress?.date)
        assertEquals(2, spec.buttons.size)
        assertEquals(WidgetButton("Report", WidgetButton.COMMAND, "read the battery"), spec.buttons[0])
        assertEquals(WidgetButton("Update", WidgetButton.REFRESH), spec.buttons[1])
    }

    @Test
    fun parse_plainStringsBecomeStaticText() {
        val res = AgentWidgetSchema.parse("""{"v":1,"title":"  Heading  ","lines":["first line","second\nline"]}""")
        val spec = (res as WidgetSpecResult.Ok).spec
        assertEquals(WidgetText.static("Heading"), spec.title)
        assertEquals(listOf(WidgetText.static("first line"), WidgetText.static("second line")), spec.lines)
        assertNull(spec.bigNumber)
        assertNull(spec.progress)
        assertTrue(spec.buttons.isEmpty())
    }

    @Test
    fun parse_textSourceObject_normalizesValue() {
        val res = AgentWidgetSchema.parse("""{"v":1,"title":{"source":"text","value":"  hello   there "},"lines":[]}""")
        val spec = (res as WidgetSpecResult.Ok).spec
        assertEquals(WidgetText.static("hello there"), spec.title)
    }

    @Test
    fun parse_minimalSpec_onlyTitle() {
        val res = AgentWidgetSchema.parse("""{"v":1,"title":"Mini"}""")
        val spec = (res as WidgetSpecResult.Ok).spec
        assertEquals("Mini", spec.title.value)
        assertEquals(0, spec.lines.size)
        assertEquals(0, spec.buttons.size)
    }

    @Test
    fun parse_titleBinding_allowedSources() {
        for (src in listOf("battery", "date", "notification_count")) {
            val res = AgentWidgetSchema.parse("""{"v":1,"title":{"source":"$src"}}""")
            assertTrue("source=$src", res is WidgetSpecResult.Ok)
        }
        invalid("""{"v":1,"title":{"source":"rule_last_result","rule_id":"sch-1"}}""")
    }

    @Test
    fun parse_markdownFenceExtracted() {
        val raw = "```json\n" + fullJson() + "\n```"
        val res = AgentWidgetSchema.parse(raw)
        assertTrue(res is WidgetSpecResult.Ok)
        assertEquals(6, (res as WidgetSpecResult.Ok).spec.lines.size)
    }

    @Test
    fun parse_proseAroundObjectExtracted() {
        val raw = "Here is the schema:\n" + fullJson() + "\nGood luck"
        val res = AgentWidgetSchema.parse(raw)
        assertTrue(res is WidgetSpecResult.Ok)
    }

    @Test
    fun parse_arabicDigitsInCountdownDate_normalizedToLatin() {
        val res = AgentWidgetSchema.parse(
            """{"v":1,"title":"Count","lines":[{"source":"countdown","date":"٢٠٢٦-١٢-٣١"}]}"""
        )
        val spec = (res as WidgetSpecResult.Ok).spec
        assertEquals("2026-12-31", spec.lines[0].date)
    }

    @Test
    fun parse_bigNumberAllFourSources() {
        val battery = AgentWidgetSchema.parse("""{"v":1,"title":"t","big_number":{"source":"battery"}}""")
        assertEquals(WidgetNumberSource.BATTERY, (battery as WidgetSpecResult.Ok).spec.bigNumber?.source)
        val count = AgentWidgetSchema.parse("""{"v":1,"title":"t","big_number":{"source":"notification_count","suffix":"+"}}""")
        assertEquals("+", (count as WidgetSpecResult.Ok).spec.bigNumber?.suffix)
        val countdown = AgentWidgetSchema.parse("""{"v":1,"title":"t","big_number":{"source":"countdown","date":"2026-12-31"}}""")
        assertEquals("2026-12-31", (countdown as WidgetSpecResult.Ok).spec.bigNumber?.date)
        val static = AgentWidgetSchema.parse("""{"v":1,"title":"t","big_number":{"source":"static","value":42,"suffix":"°"}}""")
        assertEquals(42, (static as WidgetSpecResult.Ok).spec.bigNumber?.value)
        assertEquals("°", (static as WidgetSpecResult.Ok).spec.bigNumber?.suffix)
    }

    @Test
    fun parse_progressAllThreeSources_andBoundaries() {
        val battery = AgentWidgetSchema.parse("""{"v":1,"title":"t","progress":{"source":"battery"}}""")
        assertEquals(WidgetProgressSource.BATTERY, (battery as WidgetSpecResult.Ok).spec.progress?.source)
        val zero = AgentWidgetSchema.parse("""{"v":1,"title":"t","progress":{"source":"static","value":0}}""")
        assertEquals(0, (zero as WidgetSpecResult.Ok).spec.progress?.value)
        val hundred = AgentWidgetSchema.parse("""{"v":1,"title":"t","progress":{"source":"static","value":100}}""")
        assertEquals(100, (hundred as WidgetSpecResult.Ok).spec.progress?.value)
    }

    @Test
    fun parse_suffixAbsentIsNull_andEmptyStringPreserved() {
        val absent = AgentWidgetSchema.parse("""{"v":1,"title":"t","big_number":{"source":"static","value":5}}""")
        assertNull((absent as WidgetSpecResult.Ok).spec.bigNumber?.suffix)
        val empty = AgentWidgetSchema.parse("""{"v":1,"title":"t","big_number":{"source":"static","value":5,"suffix":""}}""")
        assertEquals("", (empty as WidgetSpecResult.Ok).spec.bigNumber?.suffix)
    }

    private fun invalid(raw: String?): WidgetSpecResult.Invalid {
        val res = AgentWidgetSchema.parse(raw)
        assertTrue("expected Invalid for: $raw, got $res", res is WidgetSpecResult.Invalid)
        return res as WidgetSpecResult.Invalid
    }

    @Test
    fun parse_emptyOrNull_isInvalid() {
        assertTrue(invalid("").message.contains("empty"))
        assertTrue(invalid("   ").message.contains("empty"))
        assertTrue(invalid(null).message.contains("empty"))
    }

    @Test
    fun parse_codeOrHtml_isInvalidNotExecuted() {
        val res = invalid("<html><script>alert(1)</script></html>")
        assertTrue(res.message.contains("not valid JSON"))
        val proseWithCode = invalid("Sure, here is the code: function f(){}")
        assertTrue(proseWithCode.errors.isNotEmpty())
        assertTrue(proseWithCode.message.contains("v") || proseWithCode.message.contains("title"))
        assertTrue(invalid("{not valid json").message.contains("not valid JSON"))
    }

    @Test
    fun parse_wrongOrMissingVersion() {
        assertTrue(invalid(fullJson(v = 2)).message.contains("unsupported schema version"))
        assertTrue(invalid(fullJson(v = 2)).message.contains("v=2"))
        assertTrue(invalid("""{"title":"x"}""").message.contains("v"))
        assertTrue(invalid("""{"v":"1","title":"x"}""").message.contains("version"))
    }

    @Test
    fun parse_unknownRootKeyRejected() {
        val res = invalid("""{"v":1,"title":"x","javascript":"alert(1)"}""")
        assertTrue(res.message.contains("unknown key"))
        assertTrue(res.message.contains("javascript"))
    }

    @Test
    fun parse_missingOrBlankTitleRejected() {
        assertTrue(invalid("""{"v":1}""").message.contains("title"))
        assertTrue(invalid("""{"v":1,"title":"   "}""").message.contains("empty"))
        assertTrue(invalid("""{"v":1,"title":null}""").message.contains("title"))
    }

    @Test
    fun parse_titleTooLongRejected() {
        val res = invalid("""{"v":1,"title":"${"a".repeat(41)}"}""")
        assertTrue(res.message.contains("longer than 40"))
    }

    @Test
    fun parse_linesTooManyRejected() {
        val lines = (1..7).joinToString(",") { "\"line $it\"" }
        val res = invalid("""{"v":1,"title":"x","lines":[$lines]}""")
        assertTrue(res.message.contains("exceed the limit of 6"))
        assertTrue(res.message.contains("7"))
    }

    @Test
    fun parse_lineTooLongRejected() {
        val res = invalid("""{"v":1,"title":"x","lines":["${"s".repeat(81)}"]}""")
        assertTrue(res.message.contains("lines[0]"))
        assertTrue(res.message.contains("longer than 80"))
    }

    @Test
    fun parse_linesNotArrayRejected() {
        assertTrue(invalid("""{"v":1,"title":"x","lines":"line"}""").message.contains("lines"))
    }

    @Test
    fun parse_unknownSourceRejected() {
        val res = invalid("""{"v":1,"title":"x","lines":[{"source":"sensor"}]}""")
        assertTrue(res.message.contains("unknown data source"))
        assertTrue(res.message.contains("sensor"))
    }

    @Test
    fun parse_textSourceMissingValueRejected() {
        assertTrue(invalid("""{"v":1,"title":"x","lines":[{"source":"text"}]}""").message.contains("value"))
        assertTrue(invalid("""{"v":1,"title":"x","lines":[{"source":"text","value":"  "}]}""").message.contains("value"))
    }

    @Test
    fun parse_countdownBadDateRejected() {
        assertTrue(
            invalid("""{"v":1,"title":"x","lines":[{"source":"countdown","date":"2026-02-30"}]}""")
                .message.contains("invalid date")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","lines":[{"source":"countdown"}]}""").message.contains("invalid date")
        )
    }

    @Test
    fun parse_sourceWithExtraFieldRejected() {
        val res = invalid("""{"v":1,"title":"x","lines":[{"source":"battery","value":"85"}]}""")
        assertTrue(res.message.contains("is not allowed"))
    }

    @Test
    fun parse_bigNumberInvalidCases() {
        assertTrue(invalid("""{"v":1,"title":"x","big_number":{"source":"sensor"}}""").message.contains("unknown source"))
        assertTrue(invalid("""{"v":1,"title":"x","big_number":"battery"}""").message.contains("big_number"))
        assertTrue(invalid("""{"v":1,"title":"x","big_number":{"source":"static"}}""").message.contains("big_number.value"))
        assertTrue(
            invalid("""{"v":1,"title":"x","big_number":{"source":"static","value":1000000}}""")
                .message.contains("big_number.value")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","big_number":{"source":"static","value":1.5}}""")
                .message.contains("big_number.value")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","big_number":{"source":"static","value":"50"}}""")
                .message.contains("big_number.value")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","big_number":{"source":"countdown"}}""")
                .message.contains("invalid date")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","big_number":{"source":"battery","suffix":"far too long"}}""")
                .message.contains("suffix")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","big_number":{"source":"battery","date":"2026-01-01"}}""")
                .message.contains("is not allowed")
        )
    }

    @Test
    fun parse_progressInvalidCases() {
        assertTrue(
            invalid("""{"v":1,"title":"x","progress":{"source":"static","value":101}}""")
                .message.contains("progress.value")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","progress":{"source":"static","value":-1}}""")
                .message.contains("progress.value")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","progress":{"source":"sensor"}}""")
                .message.contains("unknown source")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","progress":{"source":"countdown","start":"2026-12-31","date":"2026-12-31"}}""")
                .message.contains("must be before")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","progress":{"source":"countdown","start":"2027-01-01","date":"2026-12-31"}}""")
                .message.contains("must be before")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","progress":{"source":"countdown","date":"2026-12-31"}}""")
                .message.contains("start")
        )
        assertTrue(invalid("""{"v":1,"title":"x","progress":5}""").message.contains("progress"))
    }

    @Test
    fun parse_buttonsInvalidCases() {
        val many = (1..9).joinToString(",") { """{"label":"B$it","action":"refresh"}""" }
        assertTrue(invalid("""{"v":1,"title":"x","buttons":[$many]}""").message.contains("exceed the limit of 8"))
        assertTrue(invalid("""{"v":1,"title":"x","buttons":"button"}""").message.contains("buttons"))
        assertTrue(
            invalid("""{"v":1,"title":"x","buttons":[{"action":"refresh"}]}""").message.contains("label")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","buttons":[{"label":"${"z".repeat(23)}","action":"refresh"}]}""")
                .message.contains("longer than 22")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","buttons":[{"label":"B","rule_id":"sch-1"}]}""")
                .message.contains("action is unknown")
        )
        assertTrue(
            invalid("""{"v":1,"title":"x","buttons":[{"label":"B","action":"refresh","command":"rm -rf"}]}""")
                .message.contains("unknown field")
        )
    }

    @Test
    fun parse_multipleErrorsReportedAndMessageBounded() {
        val res = invalid("""{"v":2,"javascript":"x","lines":[{"source":"sensor"}],"buttons":[{"label":"","action":"refresh"}]}""")
        assertTrue(res.errors.size >= 4)
        assertTrue(res.message.contains(" · "))
        assertTrue(res.message.length <= AgentWidgetFormat.MAX_ERROR_CHARS)
    }

    private fun richSpec() = AgentWidgetSpec(
        title = WidgetText.static("My widget"),
        lines = listOf(
            WidgetText.static("line"),
            WidgetText.battery(),
            WidgetText.date(),
            WidgetText.notificationCount(),
            WidgetText.countdown("2026-12-31"),
            WidgetText.static("last")
        ),
        bigNumber = WidgetBigNumber.countdown("2026-12-31", " days"),
        progress = WidgetProgress.countdown("2026-12-20", "2026-12-31"),
        buttons = listOf(WidgetButton("Run", WidgetButton.COMMAND, "read the battery"), WidgetButton("Update", WidgetButton.REFRESH))
    )

    @Test
    fun toJson_roundTrip_fullSpecEquals() {
        val spec = richSpec()
        val encoded = AgentWidgetSchema.toJsonString(spec)
        val parsed = AgentWidgetSchema.parse(encoded)
        assertTrue(parsed is WidgetSpecResult.Ok)
        assertEquals(spec, (parsed as WidgetSpecResult.Ok).spec)
    }

    @Test
    fun toJson_roundTrip_bigNumberSuffixVariants() {
        for (suffix in listOf<String?>(null, "", "%", " days")) {
            val spec = AgentWidgetSpec(
                title = WidgetText.static("t"),
                bigNumber = WidgetBigNumber.static(7, suffix)
            )
            val parsed = AgentWidgetSchema.parse(AgentWidgetSchema.toJsonString(spec))
            assertEquals(suffix, (parsed as WidgetSpecResult.Ok).spec.bigNumber?.suffix)
        }
    }

    @Test
    fun toJson_staticAsStringsBindingAsObjects() {
        val json = AgentWidgetSchema.toJson(richSpec())
        assertEquals(1, json.getInt("v"))
        assertTrue(json.get("title") is String)
        val lines = json.getJSONArray("lines")
        assertTrue(lines.get(0) is String)
        val battery = lines.getJSONObject(1)
        assertEquals("battery", battery.getString("source"))
        assertEquals(1, battery.length())
        assertEquals("countdown", lines.getJSONObject(4).getString("source"))
    }

    @Test
    fun toJson_omitsAbsentOptionalFields() {
        val json = AgentWidgetSchema.toJson(AgentWidgetSpec(title = WidgetText.static("Title only")))
        assertFalse(json.has("lines"))
        assertFalse(json.has("big_number"))
        assertFalse(json.has("progress"))
        assertFalse(json.has("buttons"))
    }

    @Test
    fun resolve_staticTitleAndTextLines() {
        val spec = AgentWidgetSpec(
            title = WidgetText.static("My title"),
            lines = listOf(WidgetText.static("line"), WidgetText(WidgetSource.TEXT, value = "last"))
        )
        val r = AgentWidgetResolver.resolve(spec, snap())
        assertEquals("My title", r.title)
        assertEquals(listOf("line", "last"), r.lines)
        assertNull(r.bigNumber)
        assertNull(r.progressPercent)
        assertTrue(r.buttons.isEmpty())
    }

    @Test
    fun resolve_batteryText_knownAndUnknown() {
        val t = WidgetText.battery()
        assertEquals("🔋 85%", AgentWidgetResolver.resolveText(t, snap(battery = 85)))
        assertEquals("🔋 0%", AgentWidgetResolver.resolveText(t, snap(battery = 0)))
        assertEquals("🔋 —", AgentWidgetResolver.resolveText(t, snap(battery = -1)))
        assertEquals("🔋 —", AgentWidgetResolver.resolveText(t, snap(battery = 150)))
    }

    @Test
    fun resolve_dateText_formatsToday() {
        assertEquals("📅 2026-12-25", AgentWidgetResolver.resolveText(WidgetText.date(), snap()))
    }

    @Test
    fun resolve_notificationCountLabels() {
        val t = WidgetText.notificationCount()
        assertEquals("🔔 No notifications", AgentWidgetResolver.resolveText(t, snap(notif = 0)))
        assertEquals("🔔 1 notification", AgentWidgetResolver.resolveText(t, snap(notif = 1)))
        assertEquals("🔔 2 notifications", AgentWidgetResolver.resolveText(t, snap(notif = 2)))
        assertEquals("🔔 3 notifications", AgentWidgetResolver.resolveText(t, snap(notif = 3)))
        assertEquals("🔔 10 notifications", AgentWidgetResolver.resolveText(t, snap(notif = 10)))
        assertEquals("🔔 11 notifications", AgentWidgetResolver.resolveText(t, snap(notif = 11)))
        assertEquals("🔔 100 notifications", AgentWidgetResolver.resolveText(t, snap(notif = 100)))
        assertEquals("🔔 No notifications", AgentWidgetResolver.resolveText(t, snap(notif = -3)))
    }

    @Test
    fun resolve_countdownLabels_futureTodayAndPast() {
        val t = WidgetText.countdown("2026-12-26")
        assertEquals("⏳ 1 day left", AgentWidgetResolver.resolveText(t, snap()))
        assertEquals("⏳ 2 days left", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-27"), snap()))
        assertEquals("⏳ 3 days left", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-28"), snap()))
        assertEquals("⏳ 10 days left", AgentWidgetResolver.resolveText(WidgetText.countdown("2027-01-04"), snap()))
        assertEquals("⏳ 11 days left", AgentWidgetResolver.resolveText(WidgetText.countdown("2027-01-05"), snap()))
        assertEquals("⏳ 100 days left", AgentWidgetResolver.resolveText(WidgetText.countdown("2027-04-04"), snap()))
        assertEquals("⏳ Today", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-25"), snap()))
        assertEquals("⏳ Ended 1 day ago", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-24"), snap()))
        assertEquals("⏳ Ended 2 days ago", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-23"), snap()))
        assertEquals("⏳ Ended 3 days ago", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-22"), snap()))
        assertEquals("⏳ Ended 11 days ago", AgentWidgetResolver.resolveText(WidgetText.countdown("2026-12-14"), snap()))
    }

    @Test
    fun resolve_countdownLabel_badDateFallsBack() {
        assertEquals("⏳ —", AgentWidgetResolver.resolveText(WidgetText.countdown("bad"), snap()))
    }

    @Test
    fun resolve_bigNumber_battery() {
        val bn = WidgetBigNumber.battery()
        assertEquals("85%", AgentWidgetResolver.resolveBigNumber(bn, snap(battery = 85)))
        assertEquals("—", AgentWidgetResolver.resolveBigNumber(bn, snap(battery = -1)))
        assertEquals("85", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.battery(""), snap(battery = 85)))
        assertEquals("85 percent", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.battery(" percent"), snap(battery = 85)))
    }

    @Test
    fun resolve_bigNumber_notificationCountAndStatic() {
        assertEquals("12", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.notificationCount(), snap(notif = 12)))
        assertEquals("12+", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.notificationCount("+"), snap(notif = 12)))
        assertEquals("0", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.notificationCount(), snap(notif = -1)))
        assertEquals("7", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.static(7), snap()))
        assertEquals("7°", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.static(7, "°"), snap()))
    }

    @Test
    fun resolve_bigNumber_countdown() {
        assertEquals("6 days", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.countdown("2026-12-31"), snap()))
        assertEquals("6", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.countdown("2026-12-31", ""), snap()))
        assertEquals("0 days", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.countdown("2026-12-01"), snap()))
        assertEquals("—", AgentWidgetResolver.resolveBigNumber(WidgetBigNumber.countdown("bad"), snap()))
    }

    @Test
    fun resolve_progress_batteryAndStatic() {
        assertEquals(85, AgentWidgetResolver.resolveProgress(WidgetProgress.battery(), snap(battery = 85)))
        assertEquals(0, AgentWidgetResolver.resolveProgress(WidgetProgress.battery(), snap(battery = -1)))
        assertEquals(0, AgentWidgetResolver.resolveProgress(WidgetProgress.battery(), snap(battery = 120)))
        assertEquals(75, AgentWidgetResolver.resolveProgress(WidgetProgress.static(75), snap()))
        assertEquals(0, AgentWidgetResolver.resolveProgress(WidgetProgress.static(0), snap()))
        assertEquals(100, AgentWidgetResolver.resolveProgress(WidgetProgress.static(100), snap()))
    }

    @Test
    fun resolve_progress_countdownElapsedFraction() {
        val p = WidgetProgress.countdown("2026-12-20", "2026-12-30")
        assertEquals(50, AgentWidgetResolver.resolveProgress(p, snap(today = LocalDate.of(2026, 12, 25))))
        assertEquals(0, AgentWidgetResolver.resolveProgress(p, snap(today = LocalDate.of(2026, 12, 19))))
        assertEquals(0, AgentWidgetResolver.resolveProgress(p, snap(today = LocalDate.of(2026, 12, 20))))
        assertEquals(100, AgentWidgetResolver.resolveProgress(p, snap(today = LocalDate.of(2026, 12, 30))))
        assertEquals(100, AgentWidgetResolver.resolveProgress(p, snap(today = LocalDate.of(2027, 1, 5))))
        assertEquals(0, AgentWidgetResolver.resolveProgress(WidgetProgress.countdown("bad", "2026-12-30"), snap()))
    }

    @Test
    fun resolve_fullWidget_allParts() {
        val spec = richSpec().copy(
            title = WidgetText.battery(),
            lines = listOf(
                WidgetText.static("text"),
                WidgetText.static("more"),
                WidgetText.countdown("2026-12-31")
            )
        )
        val r = AgentWidgetResolver.resolve(spec, snap(battery = 64))
        assertEquals("🔋 64%", r.title)
        assertEquals(3, r.lines.size)
        assertEquals("text", r.lines[0])
        assertEquals("more", r.lines[1])
        assertEquals("⏳ 6 days left", r.lines[2])
        assertEquals("6 days", r.bigNumber)
        assertEquals(45, r.progressPercent)
        assertEquals(2, r.buttons.size)
        assertEquals("Run", r.buttons[0].label)
    }

    @Test
    fun resolve_titleAndLinesClipped() {
        val long = WidgetText.static("n".repeat(200))
        val spec = AgentWidgetSpec(
            title = long,
            lines = listOf(long)
        )
        val r = AgentWidgetResolver.resolve(spec, snap())
        assertEquals(60, r.title.length)
        assertTrue(r.title.endsWith("…"))
        assertEquals(80, r.lines[0].length)
        assertTrue(r.lines[0].endsWith("…"))
    }

    private fun core(): WidgetSpecStoreCore = WidgetSpecStoreCore(File(temp.root, "widgets/agent_widget.json"))

    @Test
    fun codec_specRoundTrip() {
        val spec = richSpec()
        val decoded = WidgetStoreCodec.decode(WidgetStoreCodec.encodeSpec(spec))
        assertTrue(decoded is WidgetStored.Spec)
        assertEquals(spec, (decoded as WidgetStored.Spec).spec)
    }

    @Test
    fun codec_errorRoundTripAndCleanup() {
        val decoded = WidgetStoreCodec.decode(WidgetStoreCodec.encodeError("  Invalid design:\nline   two "))
        assertTrue(decoded is WidgetStored.Error)
        assertEquals("Invalid design: line two", (decoded as WidgetStored.Error).message)
        val empty = WidgetStoreCodec.decode(WidgetStoreCodec.encodeError("   "))
        assertEquals(WidgetStoreCodec.MSG_DEFAULT_INVALID, (empty as WidgetStored.Error).message)
        val long = WidgetStoreCodec.decode(WidgetStoreCodec.encodeError("a".repeat(500)))
        val msg = (long as WidgetStored.Error).message
        assertEquals(WidgetStoreCodec.MAX_ERROR_CHARS, msg.length)
        assertTrue(msg.endsWith("…"))
    }

    @Test
    fun codec_invalidEnvelopesGiveClearErrors() {
        assertEquals(WidgetStored.Missing, WidgetStoreCodec.decode(null))
        assertEquals(WidgetStored.Missing, WidgetStoreCodec.decode("   "))
        val corrupt = WidgetStoreCodec.decode("{broken") as WidgetStored.Error
        assertEquals(WidgetStoreCodec.MSG_CORRUPT, corrupt.message)
        val badV = WidgetStoreCodec.decode("""{"v":2,"kind":"spec","spec":{}}""") as WidgetStored.Error
        assertEquals(WidgetStoreCodec.MSG_BAD_VERSION, badV.message)
        val badKind = WidgetStoreCodec.decode("""{"v":1,"kind":"other"}""") as WidgetStored.Error
        assertEquals(WidgetStoreCodec.MSG_BAD_KIND, badKind.message)
        val noSpec = WidgetStoreCodec.decode("""{"v":1,"kind":"spec"}""") as WidgetStored.Error
        assertEquals(WidgetStoreCodec.MSG_MISSING_SPEC, noSpec.message)
        val innerBad = WidgetStoreCodec.decode("""{"v":1,"kind":"spec","spec":{"v":1}}""") as WidgetStored.Error
        assertTrue(innerBad.message.contains("title"))
    }

    @Test
    fun storeCore_missingIsMissing() {
        assertEquals(WidgetStored.Missing, core().load())
    }

    @Test
    fun storeCore_saveSpecAndLoad_roundTrip_noTmpLeft() {
        val c = core()
        val spec = richSpec()
        assertTrue(c.saveSpec(spec))
        val loaded = c.load() as WidgetStored.Spec
        assertEquals(spec, loaded.spec)
        assertFalse(File(c.file.parentFile, c.file.name + ".tmp").exists())
        assertTrue(c.file.exists())
        assertEquals("agent_widget.json", c.file.name)
        assertEquals("widgets", c.file.parentFile?.name)
    }

    @Test
    fun storeCore_saveErrorAndLoad() {
        val c = core()
        assertTrue(c.saveError("Invalid design: lines[0]: text required"))
        val loaded = c.load() as WidgetStored.Error
        assertEquals("Invalid design: lines[0]: text required", loaded.message)
    }

    @Test
    fun storeCore_savingSpecClearsPreviousErrorAndViceVersa() {
        val c = core()
        c.saveError("first error")
        assertTrue(c.load() is WidgetStored.Error)
        assertTrue(c.saveSpec(richSpec()))
        assertTrue(c.load() is WidgetStored.Spec)
        assertTrue(c.saveSpec(AgentWidgetSpec(title = WidgetText.static("second copy"))))
        assertEquals("second copy", (c.load() as WidgetStored.Spec).spec.title.value)
        assertTrue(c.saveError("new error"))
        assertEquals("new error", (c.load() as WidgetStored.Error).message)
        assertFalse(File(c.file.parentFile, c.file.name + ".tmp").exists())
    }

    @Test
    fun storeCore_corruptFileIsErrorNotCrash() {
        val c = core()
        c.file.parentFile?.mkdirs()
        c.file.writeText("not json at all")
        val loaded = c.load()
        assertTrue(loaded is WidgetStored.Error)
        assertEquals(WidgetStoreCodec.MSG_CORRUPT, (loaded as WidgetStored.Error).message)
        assertTrue(c.saveSpec(richSpec()))
        assertTrue(c.load() is WidgetStored.Spec)
    }

    @Test
    fun storeCore_emptyFileIsMissing() {
        val c = core()
        c.file.parentFile?.mkdirs()
        c.file.writeText("")
        assertEquals(WidgetStored.Missing, c.load())
    }

    @Test
    fun systemPrompt_describesFixedSchemaAndForbidsCode() {
        val p = AgentWidgetPrompt.systemPrompt()
        for (needle in listOf(
            "\"v\": 1", "title", "lines", "big_number", "progress", "buttons",
            "countdown", "notification_count", "battery", "text", "date",
            "JSON", "Do not write code", "HTML", "6", "3"
        )) {
            assertTrue("missing: $needle", p.contains(needle))
        }
        assertFalse(p.contains("rule_id"))
        assertTrue(AgentWidgetPrompt.schemaExample().contains("\"v\": 1"))
    }

    @Test
    fun userPrompt_descriptionBounded() {
        val p = AgentWidgetPrompt.userPrompt("w".repeat(600), today)
        assertFalse(p.contains("w".repeat(AgentWidgetPrompt.MAX_DESCRIPTION_CHARS + 1)))
    }

    @Test
    fun policy_summaryAndLogLines() {
        val spec = richSpec()
        val summary = AgentWidgetPolicy.summaryLine(spec)
        assertTrue(summary.contains("My widget"))
        assertTrue(summary.contains("6 lines"))
        assertTrue(summary.contains("big number"))
        assertTrue(summary.contains("progress bar"))
        assertTrue(summary.contains("2 buttons"))
        val bare = AgentWidgetPolicy.summaryLine(AgentWidgetSpec(title = WidgetText.static("only")))
        assertTrue(bare.contains("no buttons"))
        assertTrue(AgentWidgetPolicy.successLogLine(spec).contains("Widget design saved"))
    }

    @Test
    fun designResultDefaults() {
        val r = WidgetDesignResult(error = "Invalid design: title required", invalidSchema = true)
        assertNull(r.spec)
        assertTrue(r.invalidSchema)
        assertTrue(r.error.contains("Invalid design"))
    }
}
