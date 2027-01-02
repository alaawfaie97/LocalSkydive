package com.localskydive.agent.widget

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class AgentWidgetLiveTest {
    private val riyadh = ZoneId.of("Asia/Riyadh")
    private fun at(h: Int, m: Int) = ZonedDateTime.of(2027, 1, 1, h, m, 0, 0, riyadh)

    private val prayerBody = """{"data":{"timings":{"Fajr":"05:40","Dhuhr":"12:27","Asr":"15:31","Maghrib":"17:52","Isha":"19:22"}}}"""
    private val prayer = """{"v":1,"title":"Prayer times",
        "data":[{"id":"p","url":"https://api.aladhan.com/v1/timingsByCity/{today_dmy}?city=Jeddah&country=SA"}],
        "next_event":{"tz":"Asia/Riyadh","items":[{"label":"Fajr","at":"{p:data.timings.Fajr}"},{"label":"Asr","at":"{p:data.timings.Asr}"}]},
        "lines":["Fajr {p:data.timings.Fajr|time} — Asr {p:data.timings.Asr|time}"],
        "style":{"accent":"#FFD166","background":"#12324A","text_size":"large"}}"""

    private fun ok(json: String): AgentWidgetSpec {
        val r = AgentWidgetSchema.parse(json)
        assertTrue("$r", r is WidgetSpecResult.Ok)
        return (r as WidgetSpecResult.Ok).spec
    }

    private fun bad(json: String, needle: String) {
        val r = AgentWidgetSchema.parse(json)
        assertTrue("$r", r is WidgetSpecResult.Invalid && r.errors.any { it.contains(needle) })
    }

    private fun snap(now: ZonedDateTime, vararg web: Pair<String, String>) = WidgetDataSnapshot(
        batteryPercent = 41, today = now.toLocalDate(), now = now,
        web = web.associate { it.first to WidgetJsonPath.parse(it.second)!! },
        webAtMs = now.toInstant().toEpochMilli()
    )

    @Test
    fun schedule_linesAndNextEventFromLiveData() {
        val spec = ok(prayer)
        val r = AgentWidgetResolver.resolve(spec, snap(at(6, 39), "p" to prayerBody))
        assertEquals("Fajr 5:40 AM — Asr 3:31 PM", r.lines[0])
        assertEquals(listOf("Asr", at(15, 31).toInstant().toEpochMilli(), "3:31 PM"), r.event?.let { listOf(it.label, it.atMs, it.timeText) })
        assertEquals(9, r.event?.percentAt(at(6, 39).toInstant().toEpochMilli()))
        assertEquals("🔄 6:39 AM", r.updatedLabel)
        val night = AgentWidgetResolver.resolveEvent(spec, snap(at(23, 0), "p" to prayerBody))
        assertEquals("Fajr" to at(5, 40).plusDays(1).toInstant().toEpochMilli(), night?.let { it.label to it.atMs })
    }

    @Test
    fun weather_bigNumberProgressAndArrayIndex() {
        val spec = ok(
            """{"v":1,"title":"Weather","data":[{"id":"w","url":"https://api.open-meteo.com/v1/forecast?latitude=1","refresh_minutes":15}],
            "big_number":{"source":"template","text":"{w:current.t|round}","suffix":"°"},
            "progress":{"source":"template","text":"{w:current.h}"},"lines":["High {w:daily.max[1]}° · {day} · {battery}%"]}"""
        )
        val r = AgentWidgetResolver.resolve(spec, snap(at(9, 0), "w" to """{"current":{"t":19.6,"h":52},"daily":{"max":[28.70,31.9]}}"""))
        assertEquals("20°", r.bigNumber)
        assertEquals(52, r.progressPercent)
        assertEquals("High 31.9° · Friday · 41%", r.lines[0])
    }

    @Test
    fun price_roundGroupsThousands_andMissingDataShowsDash() {
        val spec = ok(
            """{"v":1,"title":"BTC","data":[{"id":"b","url":"https://api.coingecko.com/api/v3/simple/price"}],
            "big_number":{"source":"template","text":"{b:bitcoin.usd|round}","suffix":"$"},"lines":["Price {b:bitcoin.usd}"]}"""
        )
        assertEquals("49,237$", AgentWidgetResolver.resolve(spec, snap(at(9, 0), "b" to """{"bitcoin":{"usd":49237.2}}""")).bigNumber)
        val offline = AgentWidgetResolver.resolve(spec, WidgetDataSnapshot(webStale = true))
        assertEquals("—", offline.bigNumber)
        assertEquals("Price —", offline.lines[0])
        assertTrue(offline.updatedLabel.startsWith("⚠️"))
    }

    @Test
    fun userOwnTimes_needNoData() {
        val spec = ok("""{"v":1,"title":"Work","next_event":{"items":[{"label":"Work","at":"08:00"}]}}""")
        assertEquals(at(8, 0).toInstant().toEpochMilli(), AgentWidgetResolver.resolveEvent(spec, snap(at(6, 0)))?.atMs)
        assertTrue(WidgetInventedFacts.find(spec, "countdown to work at 8").isEmpty())
        assertTrue(WidgetInventedFacts.find(spec, "countdown to work at ٨").isEmpty())
        assertTrue(WidgetInventedFacts.find(spec, "countdown to work at Eight").isEmpty())
        assertFalse(WidgetInventedFacts.find(spec, "countdown to work").isEmpty())
    }

    @Test
    fun roundTrip_keepsLiveFields() {
        val spec = ok(prayer)
        assertEquals(spec, ok(AgentWidgetSchema.toJsonString(spec)))
        assertEquals(WidgetStored.Spec(spec), WidgetStoreCodec.decode(WidgetStoreCodec.encodeSpec(spec)))
        assertEquals("large", spec.style?.textSize)
    }

    @Test
    fun schema_rejectsBrokenLiveFields() {
        bad("""{"v":1,"title":"x","lines":["{w:a.b}"]}""", "not defined in data")
        bad("""{"v":1,"title":"x","lines":["{price}"]}""", "unknown variable")
        bad("""{"v":1,"title":"x","lines":["{battery"]}""", "unbalanced")
        bad("""{"v":1,"title":"x","lines":["{battery|upper}"]}""", "unknown filter")
        bad("""{"v":1,"title":"x","data":[{"id":"w","url":"http://a.com/x"}]}""", "https")
        bad("""{"v":1,"title":"x","data":[{"id":"w","url":"https://a.com/x","refresh_minutes":1}]}""", "refresh_minutes")
        bad("""{"v":1,"title":"x","next_event":{"items":[{"label":"A","at":"soon"}]}}""", "HH:mm")
        bad("""{"v":1,"title":"x","style":{"accent":"red"}}""", "#RRGGBB")
    }

    @Test
    fun urlPolicy_onlyPublicHttps() {
        for (u in listOf(
            "http://api.site.com/a", "https://localhost/a", "https://192.168.1.1/a", "https://[::1]/a", "https://2130706433/a",
            "https://user:pw@site.com/a", "https://site.com:8443/a", "https://router.local/a", "https://site.com/{secret}", "ftp://site.com"
        )) assertNotNull(u, WidgetUrlPolicy.error(u))
        assertNull(WidgetUrlPolicy.error("https://api.site.com/v1/{today}?d={today_dmy}"))
        assertEquals("https://s.com/2027-01-02/02-01-2027", WidgetUrlPolicy.resolve("https://s.com/{today}/{today_dmy}", LocalDate.of(2027, 1, 2)))
        assertFalse(WidgetUrlPolicy.isAllowed("https://10.0.0.1/".toHttpUrl()))
        for (ip in listOf("127.0.0.1", "10.1.1.1", "172.16.0.1", "192.168.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1")) {
            assertFalse(ip, WidgetUrlPolicy.isPublicAddress(InetAddress.getByName(ip)))
        }
        assertTrue(WidgetUrlPolicy.isPublicAddress(InetAddress.getByName("8.8.8.8")))
    }

    @Test
    fun inventedFacts_originalBugIsCaught() {
        val spec = ok(
            """{"v":1,"title":"Prayer times - Jeddah","lines":["Fajr ٥:٢٠ — Dhuhr ١٢:٢٠","Asr ٣:٢٠ — Maghrib ٥:٤٥","Price 97000 dollars"]}"""
        )
        assertEquals(5, WidgetInventedFacts.find(spec, "prayer times widget for Jeddah").size)
        assertTrue(WidgetInventedFacts.find(ok(prayer), "Prayer times").isEmpty())
    }

    @Test
    fun designerProblems_reportFetchErrorsAndWrongPaths() {
        val spec = ok(prayer)
        val good = WidgetWebResult(mapOf("p" to WidgetJsonPath.parse(prayerBody)!!))
        assertEquals(emptyList<String>(), AgentWidgetDesigner.problems(spec, "Prayer times", good))
        val wrong = WidgetWebResult(mapOf("p" to WidgetJsonPath.parse("""{"timings":{"Fajr":"05:40"}}""")!!))
        assertTrue(AgentWidgetDesigner.problems(spec, "times", wrong).any { it.contains("data.timings.Asr") })
        val down = AgentWidgetDesigner.problems(spec, "times", WidgetWebResult(errors = mapOf("p" to "HTTP 404")))
        assertEquals(listOf("the source “p” does not work: HTTP 404"), down)
        val repair = AgentWidgetPrompt.repairPrompt("the request", "{}", down, wrong.values)
        assertTrue(repair.contains("timings.Fajr = 05:40") && repair.contains("HTTP 404"))
    }

    @Test
    fun times_formats() {
        assertEquals("5:45 PM", WidgetTimes.display("5:45 PM", riyadh))
        assertEquals("12:05 AM", WidgetTimes.display("00:05 (+03)", riyadh))
        assertEquals("6:30 AM", WidgetTimes.display("2027-01-01T06:30", riyadh))
        assertEquals("3:02 AM", WidgetTimes.display("1798761751", riyadh))
        assertNull(WidgetTimes.display("99:99", riyadh))
        val e = WidgetTimes.next(listOf("past" to "2026-12-01T10:00:00Z", "next" to "2027-01-05T10:00:00Z", "missing" to null), "", at(1, 0))
        assertEquals("next", e?.label)
    }

    @Test
    fun nextRefresh_picksNearest() {
        val spec = ok(prayer)
        fun minutes(now: ZonedDateTime, e: ResolvedEvent?, stale: Boolean = false) =
            (WidgetTimes.nextRefreshAt(spec, e, stale, now) - now.toInstant().toEpochMilli()) / 60_000
        assertEquals(60, minutes(at(10, 0), null))
        assertEquals(15, minutes(at(10, 0), null, stale = true))
        assertEquals(20, minutes(at(10, 0), ResolvedEvent("x", at(10, 20).toInstant().toEpochMilli())))
        assertEquals(5, minutes(at(23, 55), null))
    }

    @Test
    fun palette_textAlwaysReadable() {
        for (bg in listOf("#FFFFFF", "#000000", "#FFD166", "#12324A", "#808080")) {
            val p = WidgetPalette.of(WidgetStyle(accent = bg, background = bg))
            assertTrue(bg, WidgetPalette.contrast(p.primary, p.background) >= 4.0)
            assertTrue(bg, WidgetPalette.contrast(p.accent, p.background) >= 3.0)
        }
    }

    @Test
    fun prompt_isGeneric_unsupportedIsExplicit_andFitsNano() {
        val p = AgentWidgetPrompt.systemPrompt()
        for (n in listOf("data", "next_event", "style", "unsupported", "{today}", "|time")) assertTrue(n, p.contains(n))
        assertTrue("${p.length}", p.length < 6_500)
        ok(AgentWidgetPrompt.schemaExample())
        assertEquals("no source", AgentWidgetSchema.unsupportedReason("""```json
            {"unsupported":"no source"}
            ```"""))
        assertNull(AgentWidgetSchema.unsupportedReason(prayer))
    }

    @Test
    fun nextEvent_withArabicTimeFilter_picksIshaNotAsr() {
        val spec = ok(
            """{"v":1,"title":"Prayer times",
            "data":[{"id":"p","url":"https://api.aladhan.com/v1/timingsByCity/{today_dmy}?city=Jeddah&country=SA"}],
            "next_event":{"tz":"Asia/Riyadh","items":[
              {"label":"Fajr","at":"{p:data.timings.Fajr|time}"},
              {"label":"Dhuhr","at":"{p:data.timings.Dhuhr|time}"},
              {"label":"Asr","at":"{p:data.timings.Asr|time}"},
              {"label":"Maghrib","at":"{p:data.timings.Maghrib|time}"},
              {"label":"Isha","at":"{p:data.timings.Isha|time}"}
            ]}}"""
        )
        val at183457 = ZonedDateTime.of(2027, 1, 1, 18, 34, 57, 0, riyadh)
        val eEvening = AgentWidgetResolver.resolveEvent(spec, snap(at183457, "p" to prayerBody))
        assertEquals("Isha", eEvening?.label)
        assertEquals(at(19, 22).toInstant().toEpochMilli(), eEvening?.atMs)
        assertEquals("7:22 PM", eEvening?.timeText)
        assertEquals(at(17, 52).toInstant().toEpochMilli(), eEvening?.fromMs)

        val eAfternoon = AgentWidgetResolver.resolveEvent(spec, snap(at(16, 0), "p" to prayerBody))
        assertEquals("Maghrib", eAfternoon?.label)
        assertEquals(at(17, 52).toInstant().toEpochMilli(), eAfternoon?.atMs)

        val eNight = AgentWidgetResolver.resolveEvent(spec, snap(at(20, 0), "p" to prayerBody))
        assertEquals("Fajr", eNight?.label)
        assertEquals(at(5, 40).plusDays(1).toInstant().toEpochMilli(), eNight?.atMs)

        val eMidnight = AgentWidgetResolver.resolveEvent(spec, snap(at(0, 10), "p" to prayerBody))
        assertEquals("Fajr", eMidnight?.label)
        assertEquals(at(5, 40).toInstant().toEpochMilli(), eMidnight?.atMs)
    }

    @Test
    fun times_arabicAndDottedEnglishAmPm_andFalsePositiveGuards() {
        for (raw in listOf("3:31 م", "3:31م", "3:31 م.", "3:31\u00A0م", "3:31 مساءً", "3:31 مساء", "٣:٣١ م")) {
            assertEquals(raw, java.time.LocalTime.of(15, 31), WidgetTimes.clock(raw))
        }
        assertEquals(java.time.LocalTime.of(12, 27), WidgetTimes.clock("12:27 م"))
        for (raw in listOf("5:40 ص", "5:40 صباحاً")) {
            assertEquals(raw, java.time.LocalTime.of(5, 40), WidgetTimes.clock(raw))
        }
        for (raw in listOf("12:05 ص", "12:05 صباحاً")) {
            assertEquals(raw, java.time.LocalTime.of(0, 5), WidgetTimes.clock(raw))
        }
        assertEquals(java.time.LocalTime.of(0, 0), WidgetTimes.clock("12:00 صباحاً"))
        assertEquals(java.time.LocalTime.of(17, 45), WidgetTimes.clock("5:45 p.m."))
        assertEquals(java.time.LocalTime.of(0, 5), WidgetTimes.clock("12:05 a.m."))

        // False-positive guards
        assertEquals(java.time.LocalTime.of(8, 0), WidgetTimes.clock("08:00 مع أحمد"))
        assertEquals(java.time.LocalTime.of(12, 0), WidgetTimes.clock("12:00 صباحي"))
        assertEquals(java.time.LocalTime.of(12, 0), WidgetTimes.clock("12:00 America/New_York"))

        // Idempotent display
        assertEquals("3:31 PM", WidgetTimes.display("3:31 م", riyadh))
        assertEquals("12:05 AM", WidgetTimes.display("12:05 ص", riyadh))
    }
}
