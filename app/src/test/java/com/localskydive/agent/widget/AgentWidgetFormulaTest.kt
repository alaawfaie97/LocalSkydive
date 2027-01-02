package com.localskydive.agent.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Tests for manual fields (`fields`), safe formulas (`calc`), ranked items (`items`), and `edit` buttons. */
class AgentWidgetFormulaTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val today = LocalDate.of(2027, 1, 1)
    private val now = ZonedDateTime.of(2027, 1, 1, 18, 41, 0, 0, ZoneId.of("Asia/Riyadh"))

    private val maximaJson = """
    {
      "v": 1,
      "title": "Nissan Maxima 2016",
      "style": {"accent": "#7A1428", "background": "#1B1B1D"},
      "fields": [
        {"id": "odo", "label": "Odometer", "type": "number", "initial": "151000", "unit": "km", "history": true},
        {"id": "oil_odo", "label": "Last oil odometer", "type": "number", "initial": "146500", "unit": "km"},
        {"id": "oil_date", "label": "Last oil date", "type": "date", "initial": "2026-07-20"},
        {"id": "tire_odo", "label": "Tire odometer", "type": "number", "initial": "135000", "unit": "km"},
        {"id": "tire_date", "label": "Tire date", "type": "date", "initial": "2025-01-01"},
        {"id": "fahs_date", "label": "Inspection expiry", "type": "date", "initial": "2027-01-06"},
        {"id": "ins_date", "label": "Insurance expiry", "type": "date", "initial": "2027-01-25"},
        {"id": "bat_date", "label": "Battery date", "type": "date", "initial": "2025-06-01"}
      ],
      "calc": [
        {"id": "rate", "expr": "max(0, {field:odo.rate})"},
        {"id": "oil_km", "expr": "5000 - ({field:odo} - {field:oil_odo})"},
        {"id": "oil_days", "expr": "days_to(add_months({field:oil_date}, 6))"},
        {"id": "tire_km", "expr": "40000 - ({field:odo} - {field:tire_odo})"},
        {"id": "tire_days", "expr": "days_to(add_years({field:tire_date}, 3))"},
        {"id": "fahs_days", "expr": "days_to({field:fahs_date})"},
        {"id": "ins_days", "expr": "days_to({field:ins_date})"},
        {"id": "bat_days", "expr": "days_to(add_years({field:bat_date}, 3))"}
      ],
      "items": [
        {
          "id": "oil", "label": "Oil change",
          "score": "min({calc:oil_days}, if({calc:rate}>0, {calc:oil_km}/{calc:rate}, 9999))",
          "subtitle": "{calc:oil_days}d / {calc:oil_km}km left",
          "progress": "clamp((1 - min({calc:oil_days}/180, {calc:oil_km}/5000)) * 100, 0, 100)",
          "status": "if({calc:oil_days}<=7 or {calc:oil_km}<=200, 'red', if({calc:oil_days}<=30 or {calc:oil_km}<=1000, 'yellow', 'green'))"
        },
        {
          "id": "tires", "label": "Tires",
          "score": "min({calc:tire_days}, if({calc:rate}>0, {calc:tire_km}/{calc:rate}, 9999))",
          "subtitle": "{calc:tire_days}d / {calc:tire_km}km left",
          "progress": "clamp((1 - min({calc:tire_days}/1095, {calc:tire_km}/40000)) * 100, 0, 100)",
          "status": "if({calc:tire_days}<=7 or {calc:tire_km}<=200, 'red', if({calc:tire_days}<=30 or {calc:tire_km}<=1000, 'yellow', 'green'))"
        },
        {
          "id": "fahs", "label": "Inspection",
          "score": "{calc:fahs_days}",
          "subtitle": "{calc:fahs_days}d left",
          "progress": "clamp((1 - {calc:fahs_days}/365) * 100, 0, 100)",
          "status": "if({calc:fahs_days}<=7, 'red', if({calc:fahs_days}<=30, 'yellow', 'green'))"
        },
        {
          "id": "ins", "label": "Insurance",
          "score": "{calc:ins_days}",
          "subtitle": "{calc:ins_days}d left",
          "progress": "clamp((1 - {calc:ins_days}/365) * 100, 0, 100)",
          "status": "if({calc:ins_days}<=7, 'red', if({calc:ins_days}<=30, 'yellow', 'green'))"
        },
        {
          "id": "bat", "label": "Battery",
          "score": "{calc:bat_days}",
          "subtitle": "{calc:bat_days}d left",
          "progress": "clamp((1 - {calc:bat_days}/1095) * 100, 0, 100)",
          "status": "if({calc:bat_days}<=7, 'red', if({calc:bat_days}<=30, 'yellow', 'green'))"
        }
      ],
      "buttons": [
        {"label": "+ Odo", "action": "edit", "field": "odo"},
        {"label": "Edit", "action": "edit"}
      ],
      "design": {
        "type": "column", "pad": 12, "gap": 6, "bg": "#1B1B1D",
        "children": [
          {
            "type": "row", "justify": "between", "align": "center",
            "children": [
              {"type": "text", "text": "Maxima 2016 · {calc:rate} km/day", "size": 12, "bold": true, "color": "#FFFFFF", "weight": 1},
              {"type": "button", "text": "+ Odo", "tap": 0, "size": 10, "bg": "#7A1428", "color": "#FFFFFF"},
              {"type": "button", "text": "Edit", "tap": 1, "size": 10, "bg": "#FFFFFF26", "color": "#FFFFFF"}
            ]
          },
          {
            "type": "text", "show_if": "{items:all_green}=1",
            "text": "All items ok · {item:0.label}", "size": 12, "color": "#22C55E"
          },
          {
            "type": "column", "gap": 6, "show_if": "{items:all_green}=0",
            "children": [
              {
                "type": "column", "gap": 2,
                "children": [
                  {"type": "row", "justify": "between", "children": [
                    {"type": "text", "text": "{item:0.label}", "size": 11, "bold": true, "color": "{item:0.color}"},
                    {"type": "text", "text": "{item:0.subtitle}", "size": 10, "color": "#FFFFFFCC"}
                  ]},
                  {"type": "bar", "value": "{item:0.progress}", "thickness": 5, "color": "{item:0.color}"}
                ]
              },
              {
                "type": "column", "gap": 2,
                "children": [
                  {"type": "row", "justify": "between", "children": [
                    {"type": "text", "text": "{item:1.label}", "size": 11, "bold": true, "color": "{item:1.color}"},
                    {"type": "text", "text": "{item:1.subtitle}", "size": 10, "color": "#FFFFFFCC"}
                  ]},
                  {"type": "bar", "value": "{item:1.progress}", "thickness": 5, "color": "{item:1.color}"}
                ]
              },
              {
                "type": "column", "gap": 2,
                "children": [
                  {"type": "row", "justify": "between", "children": [
                    {"type": "text", "text": "{item:2.label}", "size": 11, "bold": true, "color": "{item:2.color}"},
                    {"type": "text", "text": "{item:2.subtitle}", "size": 10, "color": "#FFFFFFCC"}
                  ]},
                  {"type": "bar", "value": "{item:2.progress}", "thickness": 5, "color": "{item:2.color}"}
                ]
              }
            ]
          }
        ]
      },
      "compact": {
        "type": "column", "pad": 10, "justify": "center", "align": "center", "bg": "#1B1B1D",
        "children": [
          {"type": "text", "text": "{item:0.label}", "size": 12, "bold": true, "color": "{item:0.color}"},
          {"type": "text", "text": "{item:0.subtitle}", "size": 10, "color": "#FFFFFFCC"}
        ]
      }
    }
    """.trimIndent()

    private fun ok(json: String): AgentWidgetSpec {
        val r = AgentWidgetSchema.parse(json)
        assertTrue("$r", r is WidgetSpecResult.Ok)
        return (r as WidgetSpecResult.Ok).spec
    }

    private fun bad(json: String, needle: String) {
        val r = AgentWidgetSchema.parse(json)
        assertTrue("$r", r is WidgetSpecResult.Invalid && r.errors.any { it.contains(needle) })
    }

    @Test
    fun maxima_parseRoundTrip_rateSorting_colors_andDesignerProblems() {
        val spec = ok(maximaJson)
        assertEquals(spec, ok(AgentWidgetSchema.toJsonString(spec)))
        assertEquals(8, spec.fields.size)
        assertEquals(8, spec.calc.size)
        assertEquals(5, spec.items.size)
        assertTrue(AgentWidgetPolicy.summaryLine(spec).contains("8 manual fields"))
        assertTrue(AgentWidgetPolicy.summaryLine(spec).contains("5 ranked items"))

        // Odometer: 150000 on 2026-12-22 -> 151000 on 2027-01-01 = 100 km/day.
        val snap = WidgetDataSnapshot(
            today = today,
            now = now,
            fields = mapOf(
                "odo" to WidgetFieldEntry("151000", "2027-01-01", "150000", "2026-12-22")
            ),
            fieldsConfigured = true
        )
        val evaluated = WidgetFormulaEvaluator.evaluate(spec, snap)
        assertEquals("100", evaluated.calcs["rate"])
        assertEquals("500", evaluated.calcs["oil_km"])
        assertEquals("19", evaluated.calcs["oil_days"])
        assertEquals("5", evaluated.calcs["fahs_days"])
        assertEquals("24", evaluated.calcs["ins_days"])

        // Order: oil (score=min(19, 500/100)=5, yellow) & fahs (score=5, red), then ins (24, yellow), tires (240), bat (517).
        val top3 = evaluated.rankedItems.take(3)
        assertEquals(setOf("oil", "fahs"), top3.take(2).map { it.id }.toSet())
        assertEquals("ins", top3[2].id)
        assertEquals("red", evaluated.rankedItems.first { it.id == "fahs" }.status)
        assertEquals("#EF4444", evaluated.rankedItems.first { it.id == "fahs" }.color)
        assertEquals("yellow", evaluated.rankedItems.first { it.id == "oil" }.status)
        assertEquals("#F59E0B", evaluated.rankedItems.first { it.id == "oil" }.color)
        assertEquals("yellow", evaluated.rankedItems.first { it.id == "ins" }.status)
        assertEquals("green", evaluated.rankedItems.first { it.id == "tires" }.status)
        assertEquals("green", evaluated.rankedItems.first { it.id == "bat" }.status)

        // Dynamic color resolved in layout + all_green=0 shows 3 items.
        val resolved = AgentWidgetResolver.resolve(spec, snap)
        val layout = WidgetCanvasLayout.layout(
            WidgetDesigns.pick(spec, resolved, snap, 330f, 170f),
            330f, 170f, WidgetPalette.of(spec.style), AgentWidgetCanvasTest.measurer
        )
        assertTrue(layout.fits)
        val texts = layout.ops.filterIsInstance<DrawOp.Text>().map { it.text }
        assertTrue(texts.any { it.contains("100 km/day") })
        assertTrue(texts.contains("Inspection"))
        assertTrue(texts.contains("Oil change"))
        assertTrue(texts.contains("Insurance"))
        assertFalse(texts.any { it.contains("All items ok") })

        // Dynamic color matches item 0's computed status color.
        val item0Color = WidgetDesignParser.color(evaluated.rankedItems[0].color)
        val item0Text = layout.ops.filterIsInstance<DrawOp.Text>().first { it.text == evaluated.rankedItems[0].label }
        assertEquals(item0Color, item0Text.color)

        // No invented facts, missing paths, or visual problems.
        val problems = AgentWidgetDesigner.problems(
            spec,
            "Nissan Maxima 2016 maintenance widget with manual fields",
            WidgetWebResult(),
            AgentWidgetCanvasTest.measurer
        )
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun maxima_allGreenMode_showsSingleLineSummary() {
        val spec = ok(maximaJson)
        val snap = WidgetDataSnapshot(
            today = today,
            now = now,
            fields = mapOf(
                "odo" to WidgetFieldEntry("151000", "2027-01-01", "150000", "2026-12-22"),
                "oil_odo" to WidgetFieldEntry("150500", "2027-01-01"),
                "oil_date" to WidgetFieldEntry("2026-12-15", "2027-01-01"),
                "tire_odo" to WidgetFieldEntry("150000", "2027-01-01"),
                "tire_date" to WidgetFieldEntry("2026-10-01", "2027-01-01"),
                "fahs_date" to WidgetFieldEntry("2027-10-01", "2027-01-01"),
                "ins_date" to WidgetFieldEntry("2027-11-01", "2027-01-01"),
                "bat_date" to WidgetFieldEntry("2026-08-01", "2027-01-01")
            ),
            fieldsConfigured = true
        )
        val evaluated = WidgetFormulaEvaluator.evaluate(spec, snap)
        assertTrue(evaluated.rankedItems.all { it.status == "green" })
        val resolved = AgentWidgetResolver.resolve(spec, snap)
        val layout = WidgetCanvasLayout.layout(
            WidgetDesigns.pick(spec, resolved, snap, 330f, 170f),
            330f, 170f, WidgetPalette.of(spec.style), AgentWidgetCanvasTest.measurer
        )
        val texts = layout.ops.filterIsInstance<DrawOp.Text>().map { it.text }
        assertTrue(texts.any { it.contains("All items ok") })
        assertFalse(texts.contains("Inspection"))
    }

    @Test
    fun fieldStore_persistsAtomically_andTracksHistory() {
        val fields = listOf(
            WidgetField("odo", "Odometer", WidgetField.TYPE_NUMBER, "150000", "km", history = true),
            WidgetField("fahs", "Inspection", WidgetField.TYPE_DATE, "today")
        )
        val store = WidgetFieldStoreCore(File(temp.root, "widgets/fields.json"))
        val (initial, configured0) = store.load("d1", fields, LocalDate.of(2026, 12, 22))
        assertFalse(configured0)
        assertEquals("150000", initial["odo"]?.value)
        assertEquals("2026-12-22", initial["fahs"]?.value)

        // First save on 2026-12-22.
        assertTrue(store.save("d1", fields, mapOf("odo" to "150000", "fahs" to "2027-05-01"), LocalDate.of(2026, 12, 22)))
        // Update on 2027-01-01 -> auto-shifts prev/prev_date (also accepts Arabic digits).
        assertTrue(store.save("d1", fields, mapOf("odo" to "١٥١٠٠٠"), LocalDate.of(2027, 1, 1)))
        val (loaded, configured1) = store.load("d1", fields, LocalDate.of(2027, 1, 1))
        assertTrue(configured1)
        assertEquals("151000", loaded["odo"]?.value)
        assertEquals("150000", loaded["odo"]?.prevValue)
        assertEquals("2026-12-22", loaded["odo"]?.prevDate)
        assertEquals(1000.0, loaded["odo"]!!.delta(), 0.001)
        assertEquals(100.0, loaded["odo"]!!.ratePerDay(), 0.001)
        assertEquals("2027-05-01", loaded["fahs"]?.value)

        // Explicit prevOverrides lets users seed 2 readings immediately.
        assertTrue(
            store.save(
                "d2", fields, mapOf("odo" to "200500"), LocalDate.of(2027, 1, 1),
                prevOverrides = mapOf("odo" to ("200000" to "2026-12-27"))
            )
        )
        val (seeded, _) = store.load("d2", fields, LocalDate.of(2027, 1, 1))
        assertEquals(100.0, seeded["odo"]!!.ratePerDay(), 0.001)
        assertFalse(File(store.file.parentFile, store.file.name + ".tmp").exists())
    }

    @Test
    fun expr_arithmeticLogicDatesAndSafety() {
        assertNull(WidgetExpr.validate("1 + 2 * (3 - 1)"))
        assertEquals("0", WidgetExpr.evalString("10 / 0", today) { null })
        assertEquals("-5", WidgetExpr.evalString("-(2 + 3)", today) { null })
        assertEquals("2027-07-01", WidgetExpr.evalString("add_months('2027-01-01', 6)", today) { null })
        assertEquals("2030-01-01", WidgetExpr.evalString("add_years('2027-01-01', 3)", today) { null })
        assertEquals("10", WidgetExpr.evalString("days_between('2026-12-22', '2027-01-01')", today) { null })
        assertEquals("1", WidgetExpr.evalString("5 <= 5 and not (3 >= 4) or false", today) { null })
        assertEquals(true, WidgetTemplate.test("{calc:a}<=7 or {calc:b}<=200", WidgetDataSnapshot(today = today, calcs = mapOf("a" to "5", "b" to "999"))))
        assertEquals(false, WidgetTemplate.test("{calc:a}<=7 and {calc:b}<=200", WidgetDataSnapshot(today = today, calcs = mapOf("a" to "5", "b" to "999"))))
        // Missing token in show_if hides safely.
        assertEquals(false, WidgetTemplate.test("{calc:missing}<=7", WidgetDataSnapshot(today = today)))
        assertNotNull(WidgetExpr.validate("eval('1+1')"))
        assertNotNull(WidgetExpr.validate("min()"))
    }

    @Test
    fun schema_rejectsInvalidFieldsCalcsItemsAndEditButtons() {
        bad("""{"v":1,"title":"x","fields":[{"id":"f","label":"Date","type":"date","history":true}]}""", "history")
        bad("""{"v":1,"title":"x","fields":[{"id":"f","label":"Number","type":"number"}],"calc":[{"id":"a","expr":"{calc:b}"},{"id":"b","expr":"1"}]}""", "not defined in calc")
        bad("""{"v":1,"title":"x","calc":[{"id":"a","expr":"{field:missing}+1"}]}""", "not defined in fields")
        bad("""{"v":1,"title":"x","calc":[{"id":"a","expr":"system('ls')"}]}""", "unknown function")
        bad("""{"v":1,"title":"x","items":[{"id":"i","label":"Item","score":"1"}],"design":{"type":"column","children":[{"type":"text","text":"{item:2.label}"}]}}""", "not found in items")
        bad("""{"v":1,"title":"x","buttons":[{"label":"Edit","action":"edit"}]}""", "action=edit requires fields")
        bad("""{"v":1,"title":"x","fields":[{"id":"f","label":"Num"}],"buttons":[{"label":"Edit","action":"edit","field":"nope"}]}""", "not defined in fields")
        assertTrue(AgentWidgetPrompt.systemPrompt().length < 5_400)
        assertEquals("a".repeat(399) + "…", AgentWidgetSchema.unsupportedReason("""{"unsupported":"${"a".repeat(500)}"}"""))
    }
}
