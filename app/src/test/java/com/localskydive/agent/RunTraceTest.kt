package com.localskydive.agent

import android.graphics.Rect
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.engine.RunErrorEntry
import com.localskydive.agent.engine.RunFactEntry
import com.localskydive.agent.engine.RunReport
import com.localskydive.agent.engine.RunReportSnapshot
import com.localskydive.agent.engine.RunSummaryMeta
import com.localskydive.agent.engine.RunTraceFiles
import com.localskydive.agent.engine.RunTraceFormat
import com.localskydive.agent.engine.RunTraceMeta
import com.localskydive.agent.engine.TapMarkerGeometry
import com.localskydive.agent.engine.TraceAction
import com.localskydive.agent.engine.TraceDiff
import com.localskydive.agent.engine.TraceStepRecord
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * بطاقة t_c367c780 — اختبارات وحدة نقية (JVM · بلا أندرويد/جوال) لأثر التشغيلة:
 * بناء مسار التشغيلة/runId، تسمية الفريمات، بناء سطر timeline.jsonl و run_meta.json وشجرة UI،
 * كتابة/إلحاق الملفات، تقليم التشغيلات القديمة (prune)، حارس المساحة، بناء ZIP، وهندسة علامة النقر.
 */
class RunTraceTest {

    private fun box(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l; top = t; right = r; bottom = b
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { it.deleteOnExit() }

    private fun snap(vararg els: UiElement): ScreenSnapshot = ScreenSnapshot(
        packageName = "com.example.notes",
        screenWidth = 1440,
        screenHeight = 3120,
        elements = els.toList(),
        windowsSummary = "app: com.example.notes",
        focusedWindowId = 12,
        imeVisible = false
    )

    private fun el(
        index: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        bounds: Rect = box(0, 0, 100, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        checked: Boolean = false,
        selected: Boolean = false,
        focused: Boolean = false
    ): UiElement = UiElement(
        index = index,
        text = text,
        contentDescription = desc,
        className = "android.widget.TextView",
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        scrollable = false,
        isPassword = password,
        isFocused = focused,
        isChecked = checked,
        isSelected = selected
    )

    // ==================== 1) runId ومسار التشغيلة ====================

    @Test
    fun newRunId_formatsTimestamp_andAvoidsCollisions() {
        val root = tempDir("runtrace-id")
        val now = 1797875712000L // لحظة ثابتة
        val expected = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val first = RunTraceFormat.newRunId(root, now)
        assertEquals(expected, first)
        assertTrue(RunTraceFormat.isRunId(first))

        File(root, first).mkdirs()
        val second = RunTraceFormat.newRunId(root, now)
        assertEquals("$expected-2", second)

        File(root, second).mkdirs()
        val third = RunTraceFormat.newRunId(root, now)
        assertEquals("$expected-3", third)
        assertTrue(RunTraceFormat.isRunId(third))
    }

    @Test
    fun runIdValidation_rejectsForeignFolderNames() {
        assertTrue(RunTraceFormat.isRunId("20261221-205512"))
        assertTrue(RunTraceFormat.isRunId("20261221-205512-10"))
        assertFalse(RunTraceFormat.isRunId("notes"))
        assertFalse(RunTraceFormat.isRunId("2026-12-21"))
        assertFalse(RunTraceFormat.isRunId("20261221-20551"))
        assertFalse(RunTraceFormat.isRunId("../20261221-205512"))
        assertFalse(RunTraceFormat.isRunId("20261221-205512.zip"))
    }

    @Test
    fun runDirAndFrameNames_buildExpectedLayout() {
        val root = File("/tmp/runs-root")
        val id = "20261221-205512"
        val dir = RunTraceFormat.runDir(root, id)
        assertEquals(File(root, id).path, dir.path)
        assertEquals(File(File(root, id), "frames").path, File(dir, RunTraceFormat.FRAMES_DIR).path)

        assertEquals("step_0001.jpg", RunTraceFormat.stepFileName(1))
        assertEquals("step_0012.jpg", RunTraceFormat.stepFileName(12))
        assertEquals("step_12345.jpg", RunTraceFormat.stepFileName(12345))
        assertEquals("step_0001_sent.jpg", RunTraceFormat.stepFileName(1, RunTraceFormat.FRAME_SENT_SUFFIX))
        assertEquals("step_0007.json", RunTraceFormat.uiFileName(7))
        assertEquals("frames/step_0003.jpg", RunTraceFormat.frameRelPath(3))
        assertEquals("frames/step_0003_sent.jpg", RunTraceFormat.sentFrameRelPath(3))
        assertEquals("taps/step_0003.jpg", RunTraceFormat.tapImageRelPath(3))
        assertEquals("ui/step_0003.json", RunTraceFormat.uiRelPath(3))
        assertEquals("runs", RunTraceFormat.RUNS_DIR)
        assertEquals("timeline.jsonl", RunTraceFormat.TIMELINE_FILE)
        assertEquals("run_meta.json", RunTraceFormat.META_FILE)
        assertEquals("screen.mp4", RunTraceFormat.VIDEO_FILE)
    }

    @Test
    fun isoTime_isIso8601WithOffset() {
        val iso = RunTraceFormat.isoTime(1797875712000L)
        assertTrue(
            "unexpected iso: $iso",
            Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}(Z|[+-]\\d{2}:\\d{2})$").matches(iso)
        )
    }

    // ==================== 2) نصوص الشاشة وشجرة UI ====================

    @Test
    fun visibleTexts_dedupes_skipsPasswordsAndBlanks_andRespectsCaps() {
        val s = snap(
            el(0, text = "Add"),
            el(1, text = "Add"),
            el(2, text = "  "),
            el(3, desc = "More options"),
            el(4, text = "secret", password = true),
            el(5, text = "إزالة الصديق"),
            el(6, text = "Done")
        )
        assertEquals(listOf("Add", "More options", "إزالة الصديق", "Done"), RunTraceFormat.visibleTexts(s))
        // حد العناصر
        assertEquals(listOf("Add", "More options"), RunTraceFormat.visibleTexts(s, maxItems = 2))
        // حد الأحرف: بعد "Add" (3) + "More options" (12) = 15؛ التالي 14 حرفاً يتجاوز 16 → يتوقف
        assertEquals(listOf("Add", "More options"), RunTraceFormat.visibleTexts(s, maxChars = 16))
    }

    @Test
    fun uiTreeJson_containsElementFieldsBoundsClickableCheckedAndSkipsPasswordText() {
        val s = ScreenSnapshot(
            packageName = "com.example.notes",
            screenWidth = 1440,
            screenHeight = 3120,
            elements = listOf(
                el(0, text = "Add", viewId = "more_item_add", bounds = box(160, 1700, 1100, 1800), clickable = true, checked = true),
                el(1, text = "secret", desc = "pass", password = true, editable = true, focused = true)
            ),
            windowsSummary = "app: snap",
            activeWindowCount = 2
        )
        val json = JSONObject(RunTraceFormat.uiTreeJson(s))
        assertEquals("com.example.notes", json.getString("package"))
        assertEquals(1440, json.getInt("screen_width"))
        assertEquals(3120, json.getInt("screen_height"))
        assertTrue(json.getString("window").contains("snap"))
        assertEquals(2, json.getInt("element_count"))
        val arr = json.getJSONArray("elements")
        assertEquals(2, arr.length())
        val first = arr.getJSONObject(0)
        assertEquals(0, first.getInt("index"))
        assertEquals("Add", first.getString("label"))
        assertEquals("more_item_add", first.getString("view_id"))
        assertEquals("[160,1700,1100,1800]", first.getJSONArray("bounds").toString())
        assertTrue(first.getBoolean("clickable"))
        assertTrue(first.getBoolean("checked"))
        assertFalse(first.getBoolean("password"))
        val second = arr.getJSONObject(1)
        assertEquals("••••", second.getString("label"))
        assertEquals("", second.getString("text"))
        assertEquals("", second.getString("desc"))
        assertTrue(second.getBoolean("password"))
        assertTrue(second.getBoolean("editable"))
        assertTrue(second.getBoolean("focused"))
        // حد العناصر
        assertEquals(1, JSONObject(RunTraceFormat.uiTreeJson(s, maxElements = 1)).getJSONArray("elements").length())
    }

    // ==================== 3) timeline.jsonl ====================

    @Test
    fun timelineLine_containsAllRequiredFieldsAndActionsDiff() {
        val rec = TraceStepRecord(
            step = 3,
            tsMs = 1797875712345L,
            packageName = "com.example.notes",
            window = "app: snap · focusedWindowId=12",
            screenWidth = 1440,
            screenHeight = 3120,
            screenHash = "abc123def456",
            actions = listOf(
                TraceAction(
                    kind = "tap_element",
                    x = 812, y = 2201, elementIndex = 98,
                    label = "Add", viewId = "more_item_add",
                    reason = "اضغط Add لإطفاء السويتش \"المضاف\""
                )
            ),
            diff = TraceDiff(
                score = 0.4237,
                changed = true,
                addedLabels = listOf("Done", "تم"),
                removedLabels = listOf("Add"),
                summary = "ΔS 0.42 (+2/-1)"
            ),
            visibleText = listOf("Add", "More options", "خط \"مقتبس\"\nسطر ثانٍ"),
            hasFrame = true,
            hasSent = true,
            hasTap = true,
            hasUi = true,
            note = "adaptive: 900px/q80"
        )
        val line = RunTraceFormat.timelineLine(rec)
        assertFalse("timeline line must be single line", line.contains('\n'))
        val o = JSONObject(line)
        assertEquals(3, o.getInt("step"))
        assertEquals(RunTraceFormat.isoTime(rec.tsMs), o.getString("ts"))
        assertEquals(1797875712345L, o.getLong("ts_ms"))
        assertEquals("com.example.notes", o.getString("package"))
        assertEquals("app: snap · focusedWindowId=12", o.getString("window"))
        assertEquals(1440, o.getJSONObject("screen").getInt("width"))
        assertEquals(3120, o.getJSONObject("screen").getInt("height"))
        assertEquals("frames/step_0003.jpg", o.getString("frame"))
        assertEquals("frames/step_0003_sent.jpg", o.getString("frame_sent"))
        assertEquals("taps/step_0003.jpg", o.getString("tap_image"))
        assertEquals("ui/step_0003.json", o.getString("ui"))
        assertEquals("abc123def456", o.getString("screen_hash"))
        val action = o.getJSONObject("action")
        assertEquals("tap_element", action.getString("kind"))
        assertEquals(812, action.getJSONObject("coords").getInt("x"))
        assertEquals(2201, action.getJSONObject("coords").getInt("y"))
        assertEquals(98, action.getInt("element_index"))
        assertEquals("Add", action.getString("label"))
        assertEquals("more_item_add", action.getString("view_id"))
        assertEquals("اضغط Add لإطفاء السويتش \"المضاف\"", action.getString("reason"))
        assertTrue(action.getBoolean("ok"))
        assertEquals(1, o.getJSONArray("actions").length())
        assertEquals(0.42, o.getDouble("delta_s"), 1e-9)
        assertTrue(o.getBoolean("changed"))
        assertEquals("verified", o.getString("turn_verdict"))
        assertEquals("[\"Done\",\"تم\"]", o.getJSONArray("appeared_labels").toString())
        assertEquals("[\"Add\"]", o.getJSONArray("removed_labels").toString())
        assertEquals("ΔS 0.42 (+2/-1)", o.getString("diff_summary"))
        assertEquals("خط \"مقتبس\"\nسطر ثانٍ", o.getJSONArray("visible_text").getString(2))
        assertEquals("adaptive: 900px/q80", o.getString("note"))
    }

    @Test
    fun timelineLine_noDiff_noEffect_roundsDeltaAndOmitsMediaFlags() {
        val rec = TraceStepRecord(
            step = 1,
            tsMs = 1797875712345L,
            packageName = "com.example.notes",
            window = "",
            screenWidth = 1440,
            screenHeight = 3120,
            screenHash = "h",
            actions = listOf(TraceAction(kind = "scroll", text = "down", source = "decision2", reason = "")),
            diff = TraceDiff(0.0123, changed = false, addedLabels = emptyList(), removedLabels = emptyList(), summary = ""),
            visibleText = listOf("Notes")
        )
        val o = JSONObject(RunTraceFormat.timelineLine(rec))
        assertEquals(0.01, o.getDouble("delta_s"), 1e-9)
        assertFalse(o.getBoolean("changed"))
        assertEquals("no_effect", o.getString("turn_verdict"))
        assertFalse(o.has("frame"))
        assertFalse(o.has("frame_sent"))
        assertFalse(o.has("tap_image"))
        assertFalse(o.has("ui"))
        assertEquals("scroll", o.getJSONObject("action").getString("kind"))
        assertEquals("down", o.getJSONObject("action").getString("text"))
        assertEquals("decision2", o.getJSONObject("action").getString("source"))
        assertFalse(o.getJSONObject("action").has("coords"))
        assertFalse(o.getJSONObject("action").has("element_index"))
        assertFalse(o.getJSONObject("action").has("reason"))
    }

    @Test
    fun timelineLine_withoutDiffOmitsDeltaFields() {
        val rec = TraceStepRecord(
            step = 2, tsMs = 1L, packageName = "p", window = "w",
            screenWidth = 10, screenHeight = 20, screenHash = "h"
        )
        val o = JSONObject(RunTraceFormat.timelineLine(rec))
        assertFalse(o.has("delta_s"))
        assertFalse(o.has("turn_verdict"))
        assertFalse(o.has("appeared_labels"))
        assertEquals(0, o.getJSONArray("actions").length())
        assertFalse(o.has("action"))
    }

    // ==================== 4) run_meta.json ====================

    @Test
    fun metaJson_containsBuildModeTargetsVideoAndStorage() {
        val meta = RunTraceMeta(
            runId = "20261221-205512",
            command = "إزالة باليوزرنيم — بحث عام",
            status = "finished",
            startedAtMs = 1797875712000L,
            finishedAtMs = 1797875752000L,
            versionName = "2.1.0",
            versionCode = 8L,
            buildTime = "2026-12-21 21:00",
            model = "🧠 gemini-4-neon",
            mode = "إزالة باليوزرنيم (بحث عام)",
            targets = 5, done = 2, remaining = 3, skipped = 1,
            steps = 14, durationSec = 40.0, errors = 2,
            videoRequested = true, videoStatus = "recording", videoFile = "screen.mp4",
            storageOk = true, framesWritten = 14, timelineSteps = 14
        )
        val o = JSONObject(RunTraceFormat.metaJson(meta))
        assertEquals("20261221-205512", o.getString("run_id"))
        assertEquals("إزالة باليوزرنيم — بحث عام", o.getString("command"))
        assertEquals("finished", o.getString("status"))
        assertEquals("2.1.0", o.getJSONObject("build").getString("version_name"))
        assertEquals(8L, o.getJSONObject("build").getLong("version_code"))
        assertEquals("2026-12-21 21:00", o.getJSONObject("build").getString("build_time"))
        assertEquals("🧠 gemini-4-neon", o.getString("model"))
        assertEquals("إزالة باليوزرنيم (بحث عام)", o.getString("mode"))
        assertEquals(5, o.getInt("targets"))
        assertEquals(2, o.getInt("done"))
        assertEquals(3, o.getInt("remaining"))
        assertEquals(1, o.getInt("skipped"))
        assertEquals(14, o.getInt("steps"))
        assertEquals(40.0, o.getDouble("duration_sec"), 1e-9)
        assertEquals(2, o.getInt("errors"))
        assertTrue(o.getJSONObject("video").getBoolean("requested"))
        assertEquals("recording", o.getJSONObject("video").getString("status"))
        assertEquals("screen.mp4", o.getJSONObject("video").getString("file"))
        assertTrue(o.getBoolean("storage_ok"))
        assertEquals(14, o.getInt("frames_written"))
        assertEquals(14, o.getInt("timeline_steps"))
        assertTrue(o.has("started_at"))
        assertTrue(o.has("finished_at"))
    }

    // ==================== 5) كتابة الملفات + التقليم + المساحة ====================

    @Test
    fun appendLine_writesJsonlAndCountLinesIgnoresBlanks() {
        val dir = tempDir("runtrace-jsonl")
        val f = File(dir, "timeline.jsonl")
        assertTrue(RunTraceFiles.appendLine(f, "{\"step\":1}"))
        assertTrue(RunTraceFiles.appendLine(f, "{\"step\":2}"))
        assertTrue(RunTraceFiles.appendLine(f, ""))
        assertTrue(RunTraceFiles.appendLine(f, "{\"step\":3}"))
        assertEquals(4, f.readLines().size)
        assertEquals(3, RunTraceFiles.countLines(f))
        assertEquals("{\"step\":1}", f.readLines()[0])
        assertEquals("{\"step\":3}", f.readLines()[3])
    }

    @Test
    fun writeTextAtomic_overwritesWithoutLeavingTmp() {
        val dir = tempDir("runtrace-meta")
        val f = File(dir, "run_meta.json")
        assertTrue(RunTraceFiles.writeTextAtomic(f, "{\"status\":\"running\"}"))
        assertEquals("{\"status\":\"running\"}", f.readText())
        assertTrue(RunTraceFiles.writeTextAtomic(f, "{\"status\":\"finished\"}"))
        assertEquals("{\"status\":\"finished\"}", f.readText())
        assertFalse(File(dir, "run_meta.json.tmp").exists())
    }

    @Test
    fun pruneOldRuns_keepsNewestN_neverTouchesForeignDirs_andHonoursProtection() {
        val root = tempDir("runtrace-prune")
        val ids = listOf(
            "20261220-100001", "20261220-100002", "20261220-100003",
            "20261220-100004", "20261220-100005"
        )
        ids.forEach { id ->
            File(root, id).mkdirs()
            File(root, "$id/frames").mkdirs()
            File(root, "$id/frames/step_0001.jpg").writeText("x")
        }
        File(root, "notes").mkdirs()
        File(root, "notes/keep.txt").writeText("keep me")
        File(root, "random.txt").writeText("keep file")

        val deleted = RunTraceFiles.pruneOldRuns(root, keep = 3)
        assertEquals(setOf("20261220-100001", "20261220-100002"), deleted.toSet())
        assertEquals(2, deleted.size)
        val remaining = RunTraceFiles.runDirsNewestFirst(root).map { it.name }
        assertEquals(listOf("20261220-100005", "20261220-100004", "20261220-100003"), remaining)
        assertTrue(File(root, "notes/keep.txt").exists())
        assertTrue(File(root, "random.txt").exists())
        assertFalse(File(root, "20261220-100001").exists())

        // حماية runId جديد (أقدم اسماً) يبقى مهما كان + التقليم يحافظ على الحد
        File(root, "20261220-090000").mkdirs()
        val deleted2 = RunTraceFiles.pruneOldRuns(root, keep = 3, protectedRunIds = setOf("20261220-090000"))
        val remaining2 = RunTraceFiles.runDirsNewestFirst(root).map { it.name }
        assertEquals(listOf("20261220-100003"), deleted2)
        assertTrue(remaining2.contains("20261220-090000"))
        assertEquals(3, remaining2.size)
        assertTrue(remaining2.contains("20261220-100005"))
        assertTrue(remaining2.contains("20261220-100004"))
        assertFalse(File(root, "20261220-100003").exists())
    }

    @Test
    fun latestRunDir_returnsNewestValidRunAndSkipsExcludedOrForeign() {
        val root = tempDir("runtrace-latest")
        File(root, "notes").mkdirs()
        File(root, "20261220-100001").mkdirs()
        File(root, "20261220-100003").mkdirs()
        File(root, "20261220-100002").mkdirs()
        assertEquals("20261220-100003", RunTraceFiles.latestRunDir(root)?.name)
        assertEquals("20261220-100002", RunTraceFiles.latestRunDir(root, setOf("20261220-100003"))?.name)
        // مجلد غير runId لا يُعد ضمن التشغيلات
        val emptyRoot = tempDir("runtrace-latest-empty")
        File(emptyRoot, "notes").mkdirs()
        assertNull(RunTraceFiles.latestRunDir(emptyRoot))
    }

    @Test
    fun freeSpaceGuard_usesOneGigabyteThreshold() {
        val dir = tempDir("runtrace-space")
        assertEquals(1024L * 1024L * 1024L, RunTraceFiles.MIN_FREE_BYTES)
        assertTrue(RunTraceFiles.freeBytes(dir) > 0L)
        assertTrue(RunTraceFiles.canStore(dir, 0L))
        assertTrue(RunTraceFiles.canStore(dir, 1L))
        assertFalse(RunTraceFiles.canStore(dir, Long.MAX_VALUE))
        // مجلد غير موجود بعد: يصعد لأول أصل موجود
        assertTrue(RunTraceFiles.freeBytes(File(dir, "missing/child")) > 0L)
    }

    // ==================== 6) ZIP ====================

    @Test
    fun zipDir_packsWholeRunWithRelativeSlashesAndExactBytes() {
        val root = tempDir("runtrace-zip")
        val runDir = File(root, "20261221-205512").apply { mkdirs() }
        File(runDir, "frames").mkdirs()
        File(runDir, "taps").mkdirs()
        File(runDir, "ui").mkdirs()
        val files = mapOf(
            "run_meta.json" to "{\"run_id\":\"20261221-205512\"}",
            "timeline.jsonl" to "{\"step\":1}\n{\"step\":2}\n",
            "frames/step_0001.jpg" to "JPEG1",
            "frames/step_0002.jpg" to "JPEG2",
            "frames/step_0002_sent.jpg" to "SENT2",
            "taps/step_0001.jpg" to "TAP1",
            "ui/step_0001.json" to "{\"elements\":[]}",
            "screen.mp4" to "MP4DATA"
        )
        files.forEach { (rel, content) -> File(runDir, rel).writeText(content) }

        val zip = File(root, "out/LocalSkydive_trace_20261221-205512.zip")
        assertTrue(RunTraceFiles.zipDir(runDir, zip))
        assertTrue(zip.exists() && zip.length() > 0)
        assertFalse(File(root, "out/LocalSkydive_trace_20261221-205512.zip.tmp").exists())

        val entries = LinkedHashMap<String, String>()
        ZipInputStream(zip.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                assertFalse("backslash in entry: ${e.name}", e.name.contains('\\'))
                assertFalse("absolute entry: ${e.name}", e.name.startsWith("/"))
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertEquals(files.keys, entries.keys)
        files.forEach { (rel, content) -> assertEquals(content, entries[rel]) }
    }

    @Test
    fun zipDir_failsCleanlyOnMissingDir_andOverwritesOldZip() {
        val root = tempDir("runtrace-zip2")
        assertFalse(RunTraceFiles.zipDir(File(root, "missing"), File(root, "x.zip")))
        assertFalse(File(root, "x.zip").exists())

        val runDir = File(root, "20261221-205512").apply { mkdirs() }
        File(runDir, "timeline.jsonl").writeText("{\"step\":1}\n")
        val zip = File(root, "x.zip")
        zip.writeText("stale older zip content")
        assertTrue(RunTraceFiles.zipDir(runDir, zip))
        val names = ArrayList<String>()
        ZipInputStream(zip.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                names.add(e.name)
                zis.readBytes()
            }
        }
        assertEquals(listOf("timeline.jsonl"), names)
    }

    // ==================== 7) هندسة علامة النقر ====================

    @Test
    fun tapMarkerGeometry_radiusClamps_andLabelAnchorStaysInsideImage() {
        val r = TapMarkerGeometry.radiusFor(1440, 3120)
        assertTrue(r in 22f..120f)
        assertEquals(1440f * 0.045f, r, 0.001f)
        assertEquals(22f, TapMarkerGeometry.radiusFor(100, 100), 0.001f)
        assertEquals(120f, TapMarkerGeometry.radiusFor(10000, 10000), 0.001f)

        val w = 1440f
        val h = 3120f
        val radius = 64.8f
        val chipW = 420f
        val chipH = 40f
        // منتصف الشاشة → الشريحة يمين/أعلى النقطة
        val mid = TapMarkerGeometry.labelAnchor(700f, 1500f, radius, chipW, chipH, w, h)
        assertTrue(mid.first >= 4f && mid.first + chipW <= w - 4f)
        assertTrue(mid.second >= 4f && mid.second + chipH <= h - 4f)
        assertTrue(mid.first > 700f)
        // قرب الحافة اليمنى → تنقلب يسار النقطة وتبقى داخل الصورة
        val right = TapMarkerGeometry.labelAnchor(w - 30f, 1500f, radius, chipW, chipH, w, h)
        assertTrue(right.first >= 4f && right.first + chipW <= w - 4f)
        // قرب الحافة العليا → تهبط تحت النقطة
        val top = TapMarkerGeometry.labelAnchor(700f, 10f, radius, chipW, chipH, w, h)
        assertTrue(top.second >= 4f && top.second + chipH <= h - 4f)
        // قرب الحافة السفلى → تبقى داخل الصورة
        val bottom = TapMarkerGeometry.labelAnchor(700f, h - 5f, radius, chipW, chipH, w, h)
        assertTrue(bottom.second >= 4f && bottom.second + chipH <= h - 4f)
        // صورة أصغر من شريحة التسمية → المُرسى يُثبَّت عند 0 بلا قيم سالبة
        val tiny = TapMarkerGeometry.labelAnchor(10f, 10f, 22f, chipW, chipH, 300f, 300f)
        assertEquals(0f, tiny.first, 0.001f)
        assertTrue(tiny.second >= 0f)
    }

    @Test
    fun dirSizeBytes_sumsNestedFiles() {
        val root = tempDir("runtrace-size")
        File(root, "frames").mkdirs()
        File(root, "frames/a.bin").writeBytes(ByteArray(100))
        File(root, "timeline.jsonl").writeBytes(ByteArray(50))
        assertEquals(150L, RunTraceFiles.dirSizeBytes(root))
        assertEquals(0L, RunTraceFiles.dirSizeBytes(File(root, "missing")))
    }

    // ==================== 8) t_af110425: المحاولات الممنوعة في timeline + log.txt داخل ZIP ====================

    @Test
    fun actionJson_blockedAttempt_marksOkFalseBlockedTrueAndReason() {
        val a = TraceAction(
            kind = "tap_element",
            x = 1338, y = 213, elementIndex = 88,
            label = "More options", viewId = "more_options",
            reason = "More options ⋮ top right لإدارة الصداقة وإزالة i.manaro",
            source = "guard-anti-loop", ok = false, note = "blocked: repeat tap (1/3)",
            blocked = true, blockReason = "anti_loop: repeat tap on unchanged screen ([88] \"More options\") — blocked 1/3"
        )
        val o = RunTraceFormat.actionJson(a)
        assertEquals("tap_element", o.getString("kind"))
        assertEquals(88, o.getInt("element_index"))
        assertEquals("More options", o.getString("label"))
        assertEquals("more_options", o.getString("view_id"))
        assertTrue(o.getString("reason").contains("More options"))
        assertFalse(o.getBoolean("ok"))
        assertTrue(o.getBoolean("blocked"))
        assertTrue(o.getString("block_reason").startsWith("anti_loop:"))
        assertEquals(1338, o.getJSONObject("coords").getInt("x"))

        // إجراء عادي ناجح: بلا blocked/bock_reason في الـJSON (حتى لا تتضخم السطور)
        val normal = RunTraceFormat.actionJson(TraceAction(kind = "tap_element", elementIndex = 98, label = "Add"))
        assertTrue(normal.getBoolean("ok"))
        assertFalse(normal.has("blocked"))
        assertFalse(normal.has("block_reason"))
    }

    @Test
    fun timelineLine_listsBlockedActionsInActionsArray() {
        val rec = TraceStepRecord(
            step = 19, tsMs = 1797875712345L,
            packageName = "com.example.notes", window = "app", screenWidth = 1440, screenHeight = 3120,
            screenHash = "n44|h91b79b82",
            actions = listOf(
                TraceAction(
                    kind = "tap_element", elementIndex = 88, label = "More options",
                    reason = "More options ⋮ top right", source = "guard-anti-loop",
                    ok = false, blocked = true, blockReason = "anti_loop: blocked 2/3"
                )
            ),
            visibleText = listOf("Add", "More options")
        )
        val line = RunTraceFormat.timelineLine(rec)
        val o = JSONObject(line)
        val arr = o.getJSONArray("actions")
        assertEquals(1, arr.length())
        val act = arr.getJSONObject(0)
        assertEquals("tap_element", act.getString("kind"))
        assertEquals(88, act.getInt("element_index"))
        assertEquals("More options", act.getString("label"))
        assertFalse(act.getBoolean("ok"))
        assertTrue(act.getBoolean("blocked"))
        assertTrue(act.getString("block_reason").contains("anti_loop"))
        // نفس الإجراء الممنوع يظهر أيضاً في حقل action المفرد
        assertTrue(o.getJSONObject("action").getBoolean("blocked"))
    }

    @Test
    fun writeRunLog_writesFullReportInsideRunDir_andZipCarriesLogTxt() {
        val root = tempDir("runtrace-log")
        val runDir = File(root, "20261222-104625").apply { mkdirs() }
        val snap = RunReportSnapshot(
            meta = RunSummaryMeta(
                versionName = "2.1.0", versionCode = 8, buildTime = "2026-12-22 10:20",
                startedAt = "2026-12-22 10:46:25", durationSec = 93.0, model = "🌐 muse-ember-1.1",
                mode = RunReport.MODE_GENERAL, targets = 10, done = 2, remaining = 8, skipped = 0,
                activeTarget = "@i.manaro", steps = 24, errors = 1
            ),
            facts = listOf(
                RunFactEntry("10:47:02", "@hyhslh", "FRIEND", "tap_element([28] \"Remove\")", "Add OFF", RunReport.RESULT_REMOVED, "Add", RunReport.VERIFY_CONFIRMED)
            ),
            errors = listOf(RunErrorEntry("10:47:41", "🔄 [Anti-Loop] منع تكرار النقر")),
            logLines = listOf("[10:46:25] [وكيل] 🎙️ أمر: \"إزالة باليوزرنيم\"", "[10:47:58] [وكيل] ℹ️ توقف منظّم")
        )
        assertTrue(RunTraceFiles.writeRunLog(runDir, snap))
        val logFile = File(runDir, RunTraceFormat.LOG_FILE)
        assertEquals("log.txt", RunTraceFormat.LOG_FILE)
        assertTrue(logFile.exists() && logFile.length() > 0L)
        val text = logFile.readText()
        assertTrue(text.contains("=== RUN SUMMARY ==="))
        assertTrue(text.contains("=== FACTS ==="))
        assertTrue(text.contains("=== ERRORS (1) ==="))
        assertTrue(text.contains(RunReport.FULL_LOG_HEADER_PREFIX))
        assertTrue(text.contains("[10:47:58] [وكيل] ℹ️ توقف منظّم"))
        // لا ملف tmp متبقٍ
        assertFalse(File(runDir, "log.txt.tmp").exists())

        // snapshot == null لا يكتب شيئاً
        val emptyDir = File(root, "20261222-104626").apply { mkdirs() }
        assertFalse(RunTraceFiles.writeRunLog(emptyDir, null))
        assertFalse(File(emptyDir, RunTraceFormat.LOG_FILE).exists())

        // الـZIP يضم log.txt مع بقية ملفات التشغيلة
        val zip = File(root, "out/LocalSkydive_trace_20261222-104625.zip")
        assertTrue(RunTraceFiles.zipDir(runDir, zip))
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(zip.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue("log.txt must be inside the trace zip", entries.containsKey("log.txt"))
        assertEquals(text, entries["log.txt"])
    }

    // ==================== 9) تقليم التشغيلات المنتهية + ملفات ZIP المصدّرة ====================

    @Test
    fun pruneExpiredRuns_deletesOnlyExpiredUnprotectedRunDirs() {
        val root = tempDir("runtrace-expired")
        val now = 1_800_000_000_000L
        val eightDaysMs = 8L * 24L * 60L * 60L * 1000L
        val twoDaysMs = 2L * 24L * 60L * 60L * 1000L

        val oldDir = File(root, "20261201-100001").apply { mkdirs(); setLastModified(now - eightDaysMs) }
        val oldProtected = File(root, "20261201-100002").apply { mkdirs(); setLastModified(now - eightDaysMs) }
        val recentDir = File(root, "20261215-100003").apply { mkdirs(); setLastModified(now - twoDaysMs) }
        val foreignDir = File(root, "custom_notes").apply { mkdirs(); setLastModified(now - eightDaysMs) }
        File(oldDir, "timeline.jsonl").writeText("{}\n")
        oldDir.setLastModified(now - eightDaysMs)

        val deleted = RunTraceFiles.pruneExpiredRuns(
            runsRoot = root,
            maxAgeMs = RunTraceFiles.MAX_RUN_AGE_MS,
            nowMs = now,
            protectedRunIds = setOf("20261201-100002")
        )

        assertEquals(listOf("20261201-100001"), deleted)
        assertFalse(oldDir.exists())
        assertTrue(oldProtected.exists())
        assertTrue(recentDir.exists())
        assertTrue(foreignDir.exists())
        assertEquals(7, RunTraceFiles.MAX_RUN_AGE_DAYS)
        assertEquals(7L * 24L * 60L * 60L * 1000L, RunTraceFiles.MAX_RUN_AGE_MS)
    }

    @Test
    fun pruneOldExports_keepsNewestZips_deletesExpired_andIgnoresNonZipFiles() {
        val exports = tempDir("runtrace-exports")
        val now = 1_800_000_000_000L
        val dayMs = 24L * 60L * 60L * 1000L

        val expired = File(exports, "LocalSkydive_trace_old.zip").apply {
            writeText("old"); setLastModified(now - 9L * dayMs)
        }
        val z1 = File(exports, "LocalSkydive_trace_1.zip").apply {
            writeText("1"); setLastModified(now - 4L * dayMs)
        }
        val z2 = File(exports, "LocalSkydive_trace_2.zip").apply {
            writeText("2"); setLastModified(now - 3L * dayMs)
        }
        val z3 = File(exports, "LocalSkydive_trace_3.zip").apply {
            writeText("3"); setLastModified(now - 2L * dayMs)
        }
        val z4 = File(exports, "LocalSkydive_trace_4.zip").apply {
            writeText("4"); setLastModified(now - 1L * dayMs)
        }
        val nonZip = File(exports, "readme.txt").apply {
            writeText("keep"); setLastModified(now - 30L * dayMs)
        }

        val deleted = RunTraceFiles.pruneOldExports(
            exportsDir = exports,
            keep = 2,
            maxAgeMs = RunTraceFiles.MAX_RUN_AGE_MS,
            nowMs = now
        )

        assertEquals(setOf(expired.name, z1.name, z2.name), deleted.toSet())
        assertFalse(expired.exists())
        assertFalse(z1.exists())
        assertFalse(z2.exists())
        assertTrue(z3.exists())
        assertTrue(z4.exists())
        assertTrue(nonZip.exists())
        assertEquals(5, RunTraceFiles.MAX_KEPT_EXPORTS)
    }
}
