package com.localskydive.agent

import com.localskydive.agent.engine.RunErrorEntry
import com.localskydive.agent.engine.RunFactEntry
import com.localskydive.agent.engine.RunReport
import com.localskydive.agent.engine.RunReportSnapshot
import com.localskydive.agent.engine.RunSummaryMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for [RunReport] formatting, tagging, bounded buffering, and fact matching.
 */
class RunReportTest {

    @Test
    fun runSummary_containsEveryRequiredField() {
        val meta = RunSummaryMeta(
            versionName = "2.1.0",
            versionCode = 8,
            buildTime = "2026-12-21 20:30",
            startedAt = "2026-12-21 20:41:05",
            durationSec = 42.46,
            model = "gemini-test",
            mode = RunReport.MODE_GENERAL,
            targets = 5,
            done = 2,
            remaining = 3,
            skipped = 1,
            activeTarget = "item-1",
            steps = 14,
            errors = 2
        )
        val out = RunReport.buildRunReportSummary(meta)
        assertTrue(out.startsWith("=== RUN SUMMARY ==="))
        assertTrue(out.contains("v2.1.0 (8)"))
        assertTrue(out.contains("2026-12-21 20:30"))
        assertTrue(out.contains("2026-12-21 20:41:05"))
        assertTrue(out.contains("gemini-test"))
        assertTrue(out.contains(RunReport.MODE_GENERAL))
        assertTrue(out.contains("42.5s"))
        assertTrue(out.contains("14"))
        assertTrue(out.contains("2"))
    }

    @Test
    fun modeLabel_defaultsToGeneralAndAppendsTaskType() {
        assertEquals(RunReport.MODE_GENERAL, RunReport.modeLabelFor("Open Settings", null))
        assertEquals("${RunReport.MODE_GENERAL} (custom_flow)", RunReport.modeLabelFor("Continue", "custom_flow"))
    }

    @Test
    fun errorsSection_shownEvenWhenZero_andListsTimeWithMessage() {
        val zero = RunReport.buildErrorsSection(emptyList())
        assertTrue(zero.startsWith("=== ERRORS (0) ==="))

        val errors = listOf(
            RunErrorEntry("18:05:41", "🔁 [إعادة محاولة 1/3 · 720ms] invalid region in zoom_inspect"),
            RunErrorEntry("18:05:59", "⚠️ [model] HTTP 429: rate limit")
        )
        val out = RunReport.buildErrorsSection(errors)
        assertTrue(out.startsWith("=== ERRORS (2) ==="))
        assertTrue(out.contains("18:05:41"))
        assertTrue(out.contains("18:05:59"))
    }

    @Test
    fun isErrorLogLine_catchesModelErrorsNotNormalFeedback() {
        assertTrue(RunReport.isErrorLogLine("🔁 [إعادة محاولة 1/3 · 720ms] invalid zoom_inspect region"))
        assertTrue(RunReport.isErrorLogLine("❌ [900ms] stopped after 3 retries: HTTP 500"))
        assertTrue(RunReport.isErrorLogLine("⚠️ [model] HTTP 429: too many requests"))
        assertFalse(RunReport.isErrorLogLine("👆 [850ms] tap_element([12] \"Save\" @720,2400)"))
        assertFalse(RunReport.isErrorLogLine("📸 خطوة 7 | UI Tree: 42ms"))
    }

    @Test
    fun reasonSuffix_truncatesTo120_andOmitsBlank() {
        val longReason = "Tap target button: " + "navigate to settings section ".repeat(8)
        val suffix = RunReport.reasonSuffix(longReason)
        assertTrue(suffix.contains("Tap target button: "))
        assertTrue(suffix.endsWith("…»"))
        assertEquals("", RunReport.reasonSuffix(""))
        assertEquals("", RunReport.reasonSuffix("   "))
        assertEquals("", RunReport.reasonSuffix(null))
    }

    @Test
    fun fullLogReport_keepsAllLinesUnderLimit_andTruncatesAboveWithMarker() {
        val small = (1..3500).map { "[12:00:00] line $it" }
        val smallText = RunReport.formatFullLog(small, RunReport.FULL_LOG_MAX_LINES)
        assertFalse(smallText.contains("مقتطع"))
        assertEquals(3500, smallText.split("\n").size)

        val big = (1..4500).map { "[12:00:00] line $it" }
        val bigText = RunReport.formatFullLog(big, RunReport.FULL_LOG_MAX_LINES)
        val lines = bigText.split("\n")
        assertEquals(RunReport.FULL_LOG_MAX_LINES + 1, lines.size)
        assertTrue(lines[0].contains("500"))
        assertEquals("[12:00:00] line 501", lines[1])
        assertEquals("[12:00:00] line 4500", lines.last())
    }

    @Test
    fun fullLogReport_ordersSummaryThenFactsThenErrorsThenFullLog() {
        val snapshot = RunReportSnapshot(
            meta = RunSummaryMeta(
                versionName = "2.1.0", versionCode = 8, buildTime = "BT", startedAt = "ST",
                durationSec = 3.0, model = "m", mode = RunReport.MODE_GENERAL,
                targets = 2, done = 1, remaining = 1, skipped = 0,
                activeTarget = "@item2", steps = 9, errors = 1
            ),
            facts = listOf(
                RunFactEntry("18:06:12", "@item1", "ON", "tap_element([1] \"Toggle\")", "OFF", RunReport.RESULT_REMOVED, "Toggle", RunReport.VERIFY_CONFIRMED)
            ),
            errors = listOf(RunErrorEntry("18:05:41", "🔁 [إعادة محاولة 1/3] invalid region")),
            logLines = listOf("[18:05:00] start", "[18:06:12] done")
        )
        val rep = RunReport.buildFullLogReport(snapshot)
        val iSummary = rep.indexOf("=== RUN SUMMARY ===")
        val iFacts = rep.indexOf("=== FACTS ===")
        val iErrors = rep.indexOf("=== ERRORS (1) ===")
        val iLogs = rep.indexOf(RunReport.FULL_LOG_HEADER_PREFIX)
        assertTrue(iSummary in 0 until iFacts)
        assertTrue(iFacts < iErrors)
        assertTrue(iErrors < iLogs)
        assertTrue(rep.contains("[18:05:00] start"))
        assertTrue(rep.contains("[18:06:12] done"))
    }

    @Test
    fun logTagging_distinguishesAgentFromVerifiedResult_withoutDuplicates() {
        assertTrue(RunReport.tagLogLine("👆 [850ms] tap_element([1] \"Open\")").startsWith("[وكيل] "))
        assertTrue(RunReport.tagLogLine("📸 خطوة 7 | UI Tree: 20ms").startsWith("[وكيل] "))
        assertTrue(RunReport.tagLogLine("📊 ملخص المهمة: 42.0s").startsWith("[تحقق] "))

        val once = RunReport.tagLogLine(RunReport.verified("check passed"))
        assertFalse(once.startsWith("[تحقق] [تحقق]"))
        assertEquals(once, RunReport.tagLogLine(once))
    }

    @Test
    fun stepContext_attachedOnlyToStepLines() {
        val stepLine = RunReport.applyStepContext("[وكيل] 📸 خطوة 7 | UI Tree: 20ms", "🎯 2/5 item")
        assertTrue(stepLine.endsWith(" · 🎯 2/5 item"))
        assertEquals("[وكيل] 👆 tap_element(...)", RunReport.applyStepContext("[وكيل] 👆 tap_element(...)", "🎯 2/5 item"))
        assertEquals(7, RunReport.extractStepNumber("📸 خطوة 7 | UI Tree: 20ms"))
        assertNull(RunReport.extractStepNumber("👆 tap_element"))
    }

    @Test
    fun appendBoundedLine_keepsLastLines_andFullReportNotesDroppedCount() {
        val lines = mutableListOf<String>()
        var dropped = 0
        for (i in 1..10) {
            if (RunReport.appendBoundedLine(lines, "L$i", 6)) dropped++
        }
        assertEquals(4, dropped)
        assertEquals(listOf("L5", "L6", "L7", "L8", "L9", "L10"), lines)
        val meta = RunSummaryMeta(
            versionName = "2.1.0", versionCode = 8, buildTime = "BT", startedAt = "ST",
            durationSec = 1.0, model = "m", mode = RunReport.MODE_GENERAL,
            targets = 1, done = 0, remaining = 1, skipped = 0,
            activeTarget = "a", steps = 2, errors = 0
        )
        val withDrops = RunReportSnapshot(
            meta = meta, facts = emptyList(), errors = emptyList(), logLines = lines, droppedOldLines = 6001
        )
        val rep = RunReport.buildFullLogReport(withDrops)
        assertTrue(rep.contains("6001"))
        assertTrue(rep.contains("L10"))
    }

    @Test
    fun applyFactVerify_matchesExactUsernameOrTokenBoundary_notRawSubstring() {
        val facts = mutableListOf(
            RunFactEntry("18:05:00", "@john_doe", "ON", "tap", "OFF", RunReport.RESULT_REMOVED, "Toggle", ""),
            RunFactEntry("18:05:10", "@john_doe_2", "ON", "tap", "OFF", RunReport.RESULT_REMOVED, "Toggle", "")
        )
        assertTrue(RunReport.applyFactVerify(facts, "john_doe", RunReport.VERIFY_CONFIRMED, extraEvidence = "Done"))
        assertEquals(RunReport.VERIFY_CONFIRMED, facts[0].verify)
        assertTrue(facts[0].evidence.contains("Done"))
        assertEquals("", facts[1].verify)
        assertFalse(RunReport.applyFactVerify(facts, "john", RunReport.VERIFY_CONFIRMED))
        assertTrue(RunReport.applyFactVerify(facts, "@JOHN_DOE_2", RunReport.VERIFY_FAILED))
        assertEquals(RunReport.VERIFY_FAILED, facts[1].verify)
    }
}
