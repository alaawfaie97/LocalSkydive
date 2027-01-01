package com.localskydive.agent.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AgentWidgetCanvasTest {

    companion object {
        val measurer = WidgetTextMeasurer { text, size, _, maxWidth, maxLines ->
            val natural = text.codePointCount(0, text.length) * size * 0.52f
            val lines = kotlin.math.ceil(natural / maxWidth).toInt().coerceAtLeast(1)
            TextBox(minOf(natural, maxWidth), minOf(lines, maxLines) * size * 1.25f, lines > maxLines)
        }
        val now: ZonedDateTime = ZonedDateTime.of(2027, 1, 1, 10, 0, 0, 0, ZoneId.of("Asia/Riyadh"))

        const val WATER = """{"v":1,"title":"Water","vars":[{"id":"cups","max":8,"daily":true},{"id":"page","max":1,"wrap":true}],
          "buttons":[{"label":"Cup","action":"add","var":"cups"},{"label":"Undo","action":"add","var":"cups","value":-1},{"label":"Page","action":"add","var":"page"}],
          "design":{"type":"column","pad":16,"bg":["#0EA5E9","#0C4A6E"],"children":[
            {"type":"row","justify":"between","tap":2,"children":[{"type":"text","text":"Drink water","size":16,"bold":true},{"type":"text","text":"{day}","size":12}]},
            {"type":"row","show_if":"{var:page}=0","gap":14,"children":[{"type":"ring","value":"{var:cups|pct}","size":84,"color":"#FFFFFF","children":[{"type":"text","text":"{var:cups}/8","size":20,"bold":true}]},
              {"type":"column","weight":1,"gap":8,"children":[{"type":"button","text":"+ cup","tap":0,"size":15,"bg":"#FFFFFF","color":"#0C4A6E"},{"type":"button","text":"Undo","tap":1,"size":12,"bg":"#FFFFFF33","color":"#FFFFFF"}]}]},
            {"type":"text","show_if":"{var:page}=1","text":"One cup every two hours","size":16,"max_lines":2}]},
          "compact":{"type":"stack","bg":"#0C4A6E","tap":0,"children":[{"type":"ring","value":"{var:cups|pct}","size":60,"color":"#7DD3FC","children":[{"type":"text","text":"{var:cups}","size":22,"bold":true}]}]}}"""
    }

    private fun ok(json: String): AgentWidgetSpec {
        val r = AgentWidgetSchema.parse(json)
        assertTrue("$r", r is WidgetSpecResult.Ok)
        return (r as WidgetSpecResult.Ok).spec
    }

    private fun bad(json: String, needle: String) {
        val r = AgentWidgetSchema.parse(json)
        assertTrue("$r", r is WidgetSpecResult.Invalid && r.errors.any { it.contains(needle) })
    }

    private fun snap(spec: AgentWidgetSpec, vars: Map<String, Int> = spec.vars.associate { it.id to it.initial }) =
        WidgetDataSnapshot(batteryPercent = 50, today = now.toLocalDate(), now = now, varDefs = spec.vars, vars = vars)

    private fun layout(spec: AgentWidgetSpec, s: WidgetDataSnapshot, w: Float, h: Float): WidgetLayoutResult {
        val tree = WidgetDesigns.pick(spec, AgentWidgetResolver.resolve(spec, s), s, w, h)
        return WidgetCanvasLayout.layout(tree, w, h, WidgetPalette.of(spec.style), measurer)
    }

    private fun texts(r: WidgetLayoutResult) = r.ops.filterIsInstance<DrawOp.Text>().map { it.text }

    @Test
    fun design_roundTripsAndRendersVarsAndPages() {
        val spec = ok(WATER)
        assertEquals(spec, ok(AgentWidgetSchema.toJsonString(spec)))
        val first = layout(spec, snap(spec, mapOf("cups" to 2, "page" to 0)), 330f, 170f)
        assertTrue(texts(first).containsAll(listOf("Drink water", "Friday", "2/8", "+ cup")))
        assertEquals(25f, first.ops.filterIsInstance<DrawOp.Ring>().single().percent)
        assertEquals(setOf(0, 1, 2), first.ops.filterIsInstance<DrawOp.Button>().map { it.index }.toSet())
        val second = layout(spec, snap(spec, mapOf("cups" to 2, "page" to 1)), 330f, 170f)
        assertTrue(texts(second).contains("One cup every two hours"))
        assertFalse(texts(second).contains("2/8"))
    }

    @Test
    fun everythingStaysInsideAtEverySize() {
        for (spec in listOf(ok(WATER), ok("""{"v":1,"title":"No design","lines":["first line","second line","third"],"big_number":{"source":"battery"}}"""))) {
            for ((w, h) in listOf(330f to 170f, 330f to 330f, 250f to 110f, 160f to 160f, 160f to 75f, 75f to 75f, 400f to 500f)) {
                val r = layout(spec, snap(spec), w, h)
                assertTrue("$w×$h ${r.clipped}", r.fits)
                for (t in r.ops.filterIsInstance<DrawOp.Text>()) {
                    assertTrue("$w×$h $t", t.x >= -0.5f && t.y >= -0.5f && t.x + t.w <= w + 0.5f && t.y + t.h <= h + 0.5f)
                }
            }
        }
    }

    @Test
    fun rowsFlowLeftToRight_andWeightTakesTheRest() {
        val spec = ok("""{"v":1,"title":"x","design":{"type":"row","pad":10,"children":[{"type":"text","text":"first"},{"type":"spacer"},{"type":"text","text":"last"}]}}""")
        val t = layout(spec, snap(spec), 330f, 170f).ops.filterIsInstance<DrawOp.Text>()
        assertTrue(t[0].x < 40f && t[1].x > 165f)
    }

    @Test
    fun countdownAndHighlightFollowNextEvent() {
        val spec = ok(
            """{"v":1,"title":"x","next_event":{"tz":"Asia/Riyadh","items":[{"label":"A","at":"09:00"},{"label":"B","at":"11:00"}]},
            "design":{"type":"column","children":[{"type":"countdown","size":24},{"type":"text","text":"{next_label} {next_time}"},{"type":"bar","value":"{next_progress}"},
            {"type":"text","text":"A","when_next":"A","active_color":"#FF0000"},{"type":"text","text":"B","when_next":"B","active_color":"#FF0000"}]}}"""
        )
        val r = layout(spec, snap(spec), 330f, 170f)
        assertEquals(1, r.ops.filterIsInstance<DrawOp.Countdown>().size)
        val t = r.ops.filterIsInstance<DrawOp.Text>().associate { it.text to it.color }
        assertTrue(t.containsKey("B 11:00 AM"))
        assertEquals(0xFFFF0000.toInt(), t["B"])
        assertFalse(t["A"] == 0xFFFF0000.toInt())
        assertEquals(50, AgentWidgetResolver.resolveEvent(spec, snap(spec))?.percentAt(now.toInstant().toEpochMilli()))
    }

    @Test
    fun vars_clampWrapToggle() {
        val cups = WidgetVar("c", max = 8)
        val add = WidgetButton("+", action = WidgetButton.ADD, target = "c")
        assertEquals(8, cups.after(8, add))
        assertEquals(0, cups.after(0, add.copy(value = -1)))
        assertEquals(0, WidgetVar("p", max = 2, wrap = true).after(2, add))
        assertEquals(2, WidgetVar("p", max = 2, wrap = true).after(0, add.copy(value = -1)))
        assertEquals(1, WidgetVar("t", max = 1).after(0, add.copy(action = WidgetButton.TOGGLE)))
        assertEquals(5, cups.after(1, add.copy(action = WidgetButton.SET, value = 5)))
    }

    @Test
    fun schema_rejectsBrokenDesigns() {
        fun d(node: String, extra: String = "") = """{"v":1,"title":"x"$extra,"design":{"type":"column","children":[$node]}}"""
        bad(d("""{"type":"webview"}"""), "unknown type")
        bad(d("""{"type":"text","text":"x","onclick":"a"}"""), "unknown field")
        bad(d("""{"type":"text","text":"x","color":"red"}"""), "#RRGGBB")
        bad(d("""{"type":"path","d":"<svg>"}"""), "SVG path")
        bad(d("""{"type":"countdown"}"""), "next_event")
        bad(d("""{"type":"text","text":"{var:n}"}"""), "not defined in vars")
        bad(d("""{"type":"button","text":"x","tap":0}"""), "there is no button")
        bad(d("""{"type":"text","text":"x"}""", ""","buttons":[{"label":"a","action":"refresh"}]"""), "not placed")
        bad("""{"v":1,"title":"x","buttons":[{"label":"a","action":"add","var":"n"}]}""", "not defined in vars")
        bad("""{"v":1,"title":"x","buttons":[{"label":"a","action":"open_url","url":"javascript:alert(1)"}]}""", "url")
        bad("""{"v":1,"title":"x","buttons":[{"label":"a","action":"shell"}]}""", "action")
    }

    @Test
    fun visualProblems_catchOverflowAndLowContrast() {
        val s = ok("""{"v":1,"title":"x","design":{"type":"column","bg":"#FFFFFF","children":[{"type":"text","text":"pale","color":"#F0F0F0"}]}}""")
        assertTrue(WidgetDesigns.visualProblems(s, AgentWidgetResolver.resolve(s, snap(s)), snap(s), measurer).any { it.contains("contrast") })
        val many = (1..24).joinToString(",") { """{"type":"text","text":"line $it","size":20}""" }
        val o = ok("""{"v":1,"title":"x","design":{"type":"column","children":[$many]}}""")
        assertTrue(WidgetDesigns.visualProblems(o, AgentWidgetResolver.resolve(o, snap(o)), snap(o), measurer).any { it.contains("does not fit") })
        val w = ok(WATER)
        assertEquals(emptyList<String>(), WidgetDesigns.visualProblems(w, AgentWidgetResolver.resolve(w, snap(w)), snap(w), measurer))
    }

    @Test
    fun daysTo_countsYearlyAndFixedDates() {
        val d = now.toLocalDate()
        assertEquals(157L, WidgetTimes.daysTo("06-07", d))
        assertEquals(0L, WidgetTimes.daysTo("01-01", d))
        assertEquals(364L, WidgetTimes.daysTo("12-31", d))
        assertEquals(-1L, WidgetTimes.daysTo("2026-12-31", d))
        assertEquals(null, WidgetTimes.daysTo("7/6", d))
        val spec = ok(
            """{"v":1,"title":"Mia's birthday","design":{"type":"column","children":[{"type":"text","text":"07/06"},
            {"type":"text","text":"{days_to:06-07} days"},{"type":"bar","value":"{days_to:06-07|pct}"},{"type":"text","text":"🎉","show_if":"{days_to:06-07}=0"}]}}"""
        )
        assertEquals(listOf("07/06", "157 days"), texts(layout(spec, snap(spec), 330f, 170f)))
        assertEquals(emptyList<String>(), WidgetInventedFacts.find(spec, "Mia's birthday june 7"))
        val fixed = ok("""{"v":1,"title":"x","design":{"type":"column","children":[{"type":"text","text":"157 days left"},{"type":"text","text":"157"}]}}""")
        assertEquals(2, WidgetInventedFacts.find(fixed, "Mia's birthday june 7").size)
        bad("""{"v":1,"title":"x","lines":["{days_to:7/6}"]}""", "MM-DD")
    }

    @Test
    fun calendar_findsEventLocallyAndCountsDays() {
        val zone = ZoneId.of("Asia/Riyadh")
        val utcDay = java.time.LocalDate.of(2027, 6, 7).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val events = listOf(
            WidgetCalendarEvent.of("Mia's birthday 🎂", utcDay, true, ZoneId.of("America/New_York")),
            WidgetCalendarEvent("Meeting", now.toLocalDateTime().plusHours(2), false),
            WidgetCalendarEvent("Old meeting", now.toLocalDateTime().minusHours(2), false)
        )
        val local = now.withZoneSameInstant(zone).toLocalDateTime()
        val hit = WidgetCalendar.toJson(events, "mia|ميا", local)
        assertEquals(1, hit.getInt("count"))
        val spec = ok(
            """{"v":1,"title":"x","data":[{"id":"cal","calendar":"mia|ميا"}],"design":{"type":"column","children":[
            {"type":"text","text":"{cal:events[0].title}"},{"type":"text","text":"{cal:events[0].day_month}"},
            {"type":"text","text":"{cal:events[0].days} days"},{"type":"text","text":"{cal:events[1].title}","show_if":"{cal:count}>1"}]}}"""
        )
        assertEquals(spec, ok(AgentWidgetSchema.toJsonString(spec)))
        assertEquals(
            listOf("Mia's birthday 🎂", "Jun 7", "157 days"),
            texts(layout(spec, snap(spec).copy(web = mapOf("cal" to hit)), 330f, 170f))
        )
        assertEquals(listOf("Meeting"), WidgetCalendar.toJson(events, "MEETING", local).getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("title") } })
        assertEquals(2, WidgetCalendar.toJson(events, "", local).getInt("count"))
        assertTrue(WidgetCalendar.matches("موعد الأسنان", "اسنان"))
        assertEquals(WidgetCalendar.MAX_EVENTS, WidgetCalendar.sample(local).getInt("count"))
        bad("""{"v":1,"title":"x","data":[{"id":"cal","calendar":5}]}""", "calendar")
    }

    @Test
    fun calendar_prefersBestMatchOverNearestDate() {
        val local = now.toLocalDateTime()
        fun on(title: String, month: Int, day: Int) = WidgetCalendarEvent(title, java.time.LocalDateTime.of(2027, month, day, 8, 0), false)
        val events = listOf(on("Liam's birthday", 2, 18), on("Mia's birthday", 6, 7), on("Doctor", 3, 1), on("Dentist visit", 4, 1))
        fun titles(q: String) = WidgetCalendar.toJson(events, q, local).getJSONArray("events")
            .let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("title") } }
        assertEquals(listOf("Mia's birthday"), titles("birthday party|birthday|Mia"))
        assertEquals(listOf("Doctor", "Dentist visit"), titles("dentist|doctor"))
        assertEquals(4, titles("").size)
    }

    @Test
    fun guessedDates_flagsDayTheUserNeverWrote() {
        val s = ok("""{"v":1,"title":"x","design":{"type":"column","children":[{"type":"text","text":"{days_to:06-01} days"}]}}""")
        assertEquals(listOf("Jun 1"), WidgetInventedFacts.guessedDates(s, "Mia's birthday, it is in June"))
        assertEquals(emptyList<String>(), WidgetInventedFacts.guessedDates(s, "Mia's birthday ١ June"))
    }

    @Test
    fun visualProblems_catchCircleOverText() {
        fun problems(circle: String): List<String> {
            val s = ok("""{"v":1,"title":"x","design":{"type":"stack","bg":"#1B2A6B","children":[{"type":"circle","x":0.5,"y":0.5,"size":0.2,"color":"$circle"},
            {"type":"column","align":"center","justify":"center","children":[{"type":"text","text":"07/06","size":40,"color":"#FFD166"}]}]}}""")
            return WidgetDesigns.visualProblems(s, AgentWidgetResolver.resolve(s, snap(s)), snap(s), measurer)
        }
        assertTrue(problems("#FFD166").any { it.contains("overlaps") })
        assertFalse(problems("#FFD16620").any { it.contains("overlaps") })
    }

    @Test
    fun commandButton_describesItsText() {
        val spec = ok("""{"v":1,"title":"x","buttons":[{"label":"Message","action":"command","command":"open WhatsApp"}]}""")
        assertTrue(spec.buttons[0].describe().contains("open WhatsApp"))
        ok(AgentWidgetPrompt.designExample())
    }
}
