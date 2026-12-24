package com.localskydive.agent.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.config.AgentPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * بطاقة t_c367c780 — «أثر حقيقي (ground truth trace) لكل تشغيلة»:
 * على كل أمر ينفّذه الوكيل يُنشأ مجلد `filesDir/runs/<runId>/` يحوي:
 *  - `frames/step_0001.jpg` … لقطة شاشة كاملة (native resolution) لكل خطوة + `step_0001_sent.jpg`
 *    = نفس صورة JPEG (base64) التي أُرسلت للموديل فعلاً (بوسوم SoM إن وُجدت).
 *  - `taps/step_0001.jpg` نسخة مرسوم عليها دائرة/تقاطع عند نقطة النقر + تسمية العنصر/الإحداثيات.
 *  - `ui/step_0001.json` شجرة العناصر (label, viewId, bounds, clickable, checked …).
 *  - `timeline.jsonl` سطر JSON لكل خطوة (الوقت، الحزمة/النافذة، الإجراء + الإحداثيات/الفهرس/السبب/
 *    النص المكتوب، نصوص الشاشة الظاهرة، بصمة الشاشة، ΔS وحكم TurnVerifier، العناصر التي ظهرت/اختفت).
 *  - `run_meta.json` (البناء/الموديل/الوضع/الأهداف/المنجز/المتبقي/المدة/عدد الخطوات/حالة الفيديو
 *    والتخزين) — يُكتب عند البداية ويتحدّث عند النهاية.
 *  - `screen.mp4` تسجيل الشاشة (اختياري عبر [RunVideoRecorder] — MediaProjection).
 *
 * كل الكتابة الثقيلة (ترميز JPEG/رسم النقر/JSON/ZIP) تجري على خيط خلفي واحد [writer] فلا تبطّئ
 * التشغيلة؛ الحلقة الرئيسية تكتفي بنسخ Bitmap اللقطة (نسخة قابلة للتعديل) وتسليمها للمخزن.
 * حارس الامتلاء: إن قلّت المساحة الحرة عن [RunTraceFiles.MIN_FREE_BYTES] (1GB) يتوقف حفظ الوسائط
 * والفيديو ويُكتفى بـ`timeline.jsonl` + `run_meta.json`. التخزين: آخر [RunTraceFiles.MAX_KEPT_RUNS]
 * تشغيلات فقط (يُمسح الأقدم تلقائياً).
 *
 * الدوال النقية في [RunTraceFormat] / [RunTraceFiles] / [TapMarkerGeometry] قابلة للاختبار بالوحدة
 * على JVM بلا أندرويد (اختبارات `RunTraceTest`). لا تغيير في أي حارس/برومبت/سلوك للوكيل.
 */

// ==================== 1) تنسيقات نقية (قابلة للاختبار) ====================

data class TraceAction(
    val kind: String,
    val x: Int = -1,
    val y: Int = -1,
    val elementIndex: Int = -1,
    val label: String = "",
    val viewId: String = "",
    val text: String = "",
    val reason: String = "",
    val source: String = "model",
    val ok: Boolean = true,
    val note: String = "",
    /** t_af110425: محاولة إجراء ممنوعة/مرفوضة لم تُنفَّذ (حارس أمان، Anti-Loop…) — ok=false + سبب المنع. */
    val blocked: Boolean = false,
    val blockReason: String = ""
)

data class TraceDiff(
    val score: Double,
    val changed: Boolean,
    val addedLabels: List<String>,
    val removedLabels: List<String>,
    val summary: String
)

data class TraceStepRecord(
    val step: Int,
    val tsMs: Long,
    val packageName: String,
    val window: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val screenHash: String,
    val actions: List<TraceAction> = emptyList(),
    val diff: TraceDiff? = null,
    val visibleText: List<String> = emptyList(),
    val hasFrame: Boolean = false,
    val hasSent: Boolean = false,
    val hasTap: Boolean = false,
    val hasUi: Boolean = false,
    val note: String = ""
)

data class RunTraceMeta(
    val runId: String,
    val command: String,
    val status: String,
    val startedAtMs: Long,
    val finishedAtMs: Long = 0L,
    val versionName: String = "",
    val versionCode: Long = 0L,
    val buildTime: String = "",
    val model: String = "",
    val mode: String = "",
    val targets: Int = 0,
    val done: Int = 0,
    val remaining: Int = 0,
    val skipped: Int = 0,
    val steps: Int = 0,
    val durationSec: Double = 0.0,
    val errors: Int = 0,
    val videoRequested: Boolean = false,
    val videoStatus: String = "",
    val videoFile: String = "",
    val videoBytes: Long = 0L,
    val storageOk: Boolean = true,
    val framesWritten: Int = 0,
    val timelineSteps: Int = 0
)

object RunTraceFormat {
    const val RUNS_DIR = "runs"
    const val FRAMES_DIR = "frames"
    const val TAPS_DIR = "taps"
    const val UI_DIR = "ui"
    const val TIMELINE_FILE = "timeline.jsonl"
    const val META_FILE = "run_meta.json"
    /** t_af110425: التقرير الكامل النصي للتشغيلة داخل مجلدها (يدخل في ZIP الأثر تلقائياً). */
    const val LOG_FILE = "log.txt"
    const val VIDEO_FILE = "screen.mp4"
    const val FRAME_PREFIX = "step_"
    const val FRAME_SENT_SUFFIX = "_sent"
    /** جودة JPEG للفريمات (المطلوب q85–90). */
    const val JPEG_QUALITY = 88
    const val MAX_VISIBLE_ITEMS = 300
    const val MAX_VISIBLE_CHARS = 20000
    const val MAX_UI_ELEMENTS = 320

    private val RUN_ID_REGEX = Regex("^\\d{8}-\\d{6}(-\\d+)?$")
    private val WS_REGEX = Regex("\\s+")

    /** runId من الوقت: `yyyyMMdd-HHmmss` (يُضاف `-2`, `-3`… عند التصادم داخل نفس الثانية). */
    fun newRunId(runsRoot: File, nowMs: Long = System.currentTimeMillis()): String {
        val base = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        if (!File(runsRoot, base).exists()) return base
        var n = 2
        while (n < 10000) {
            val cand = "$base-$n"
            if (!File(runsRoot, cand).exists()) return cand
            n++
        }
        return "$base-${nowMs % 1000}"
    }

    /** هل الاسم runId صالح (حتى لا تُمسح مجلدات غريبة أثناء التقليم)؟ */
    fun isRunId(name: String): Boolean = RUN_ID_REGEX.matches(name)

    /** اسم فريم الخطوة: step_0001.jpg / step_0001_sent.jpg. */
    fun stepFileName(step: Int, suffix: String = ""): String =
        String.format(Locale.US, "${FRAME_PREFIX}%04d%s.jpg", step.coerceAtLeast(0), suffix)

    fun uiFileName(step: Int): String =
        String.format(Locale.US, "${FRAME_PREFIX}%04d.json", step.coerceAtLeast(0))

    fun frameRelPath(step: Int): String = "$FRAMES_DIR/${stepFileName(step)}"
    fun sentFrameRelPath(step: Int): String = "$FRAMES_DIR/${stepFileName(step, FRAME_SENT_SUFFIX)}"
    fun tapImageRelPath(step: Int): String = "$TAPS_DIR/${stepFileName(step)}"
    fun uiRelPath(step: Int): String = "$UI_DIR/${uiFileName(step)}"

    /** مسار مجلد التشغيلة: runsRoot/<runId>. */
    fun runDir(runsRoot: File, runId: String): File = File(runsRoot, runId)

    fun isoTime(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date(ms))

    /** ملخّص النافذة/النشاط المتاح في اللقطة. */
    fun windowLabel(snapshot: ScreenSnapshot): String {
        val parts = ArrayList<String>()
        val w = snapshot.windowsSummary.trim()
        if (w.isNotEmpty()) parts.add(w)
        if (snapshot.focusedWindowId >= 0) parts.add("focusedWindowId=${snapshot.focusedWindowId}")
        if (snapshot.imeVisible) parts.add("imeTop=${snapshot.imeTopPx}")
        return parts.joinToString(" · ")
    }

    /** كل نصوص الشاشة الظاهرة (بلا حقول كلمات المرور، بلا تكرار، بترتيب الشجرة). */
    fun visibleTexts(
        snapshot: ScreenSnapshot,
        maxItems: Int = MAX_VISIBLE_ITEMS,
        maxChars: Int = MAX_VISIBLE_CHARS
    ): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        var total = 0
        for (el in snapshot.elements) {
            if (el.isPassword) continue
            val label = el.displayLabel.replace(WS_REGEX, " ").trim()
            if (label.isEmpty()) continue
            if (!seen.add(label)) continue
            if (out.size >= maxItems || total + label.length > maxChars) break
            out.add(label)
            total += label.length
        }
        return out
    }

    /** شجرة العناصر (label, viewId, bounds, clickable, checked …) بصيغة JSON. */
    fun uiTreeJson(snapshot: ScreenSnapshot, maxElements: Int = MAX_UI_ELEMENTS): String {
        val root = JSONObject()
        root.put("package", snapshot.packageName)
        root.put("window", windowLabel(snapshot))
        root.put("screen_width", snapshot.screenWidth)
        root.put("screen_height", snapshot.screenHeight)
        root.put("display_id", snapshot.displayId)
        root.put("focused_window_id", snapshot.focusedWindowId)
        root.put("ime_visible", snapshot.imeVisible)
        root.put("active_window_count", snapshot.activeWindowCount)
        root.put("element_count", snapshot.elements.size)
        root.put("captured_at_ms", snapshot.capturedAtMs)
        val arr = JSONArray()
        val limit = minOf(snapshot.elements.size, maxElements.coerceAtLeast(1))
        for (i in 0 until limit) {
            val el: UiElement = snapshot.elements[i]
            val o = JSONObject()
            o.put("index", el.index)
            o.put("label", if (el.isPassword) "••••" else el.displayLabel)
            o.put("text", if (el.isPassword) "" else el.text)
            o.put("desc", if (el.isPassword) "" else el.contentDescription)
            o.put("view_id", el.viewId)
            o.put("class", el.className)
            o.put(
                "bounds",
                JSONArray().put(el.bounds.left).put(el.bounds.top).put(el.bounds.right).put(el.bounds.bottom)
            )
            o.put("clickable", el.clickable)
            o.put("editable", el.editable)
            o.put("scrollable", el.scrollable)
            o.put("long_clickable", el.longClickable)
            o.put("checked", el.isChecked)
            o.put("selected", el.isSelected)
            o.put("focused", el.isFocused)
            o.put("enabled", el.isEnabled)
            o.put("password", el.isPassword)
            arr.put(o)
        }
        root.put("elements", arr)
        return root.toString()
    }

    fun actionJson(action: TraceAction): JSONObject {
        val o = JSONObject()
        o.put("kind", action.kind)
        if (action.x >= 0 && action.y >= 0) {
            o.put("coords", JSONObject().put("x", action.x).put("y", action.y))
        }
        if (action.elementIndex >= 0) o.put("element_index", action.elementIndex)
        if (action.label.isNotBlank()) o.put("label", action.label.take(200))
        if (action.viewId.isNotBlank()) o.put("view_id", action.viewId.take(200))
        if (action.text.isNotBlank()) o.put("text", action.text.take(500))
        if (action.reason.isNotBlank()) o.put("reason", action.reason.take(400))
        if (action.source.isNotBlank()) o.put("source", action.source)
        o.put("ok", action.ok)
        if (action.blocked) {
            o.put("blocked", true)
            if (action.blockReason.isNotBlank()) o.put("block_reason", action.blockReason.take(400))
        }
        if (action.note.isNotBlank()) o.put("note", action.note.take(300))
        return o
    }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    /** سطر `timeline.jsonl` لخطوة واحدة (JSON على سطر واحد بلا newline). */
    fun timelineLine(rec: TraceStepRecord): String {
        val o = JSONObject()
        o.put("step", rec.step)
        o.put("ts", isoTime(rec.tsMs))
        o.put("ts_ms", rec.tsMs)
        o.put("package", rec.packageName)
        o.put("window", rec.window)
        o.put("screen", JSONObject().put("width", rec.screenWidth).put("height", rec.screenHeight))
        if (rec.hasFrame) o.put("frame", frameRelPath(rec.step))
        if (rec.hasSent) o.put("frame_sent", sentFrameRelPath(rec.step))
        if (rec.hasTap) o.put("tap_image", tapImageRelPath(rec.step))
        if (rec.hasUi) o.put("ui", uiRelPath(rec.step))
        if (rec.screenHash.isNotBlank()) o.put("screen_hash", rec.screenHash)
        val actionsArr = JSONArray()
        rec.actions.forEach { actionsArr.put(actionJson(it)) }
        rec.actions.firstOrNull()?.let { o.put("action", actionJson(it)) }
        o.put("actions", actionsArr)
        rec.diff?.let { d ->
            o.put("delta_s", round2(d.score))
            o.put("changed", d.changed)
            o.put("turn_verdict", if (d.changed) "verified" else "no_effect")
            o.put("appeared_labels", JSONArray(d.addedLabels.take(40)))
            o.put("removed_labels", JSONArray(d.removedLabels.take(40)))
            if (d.summary.isNotBlank()) o.put("diff_summary", d.summary.take(400))
        }
        o.put("visible_text", JSONArray(rec.visibleText))
        if (rec.note.isNotBlank()) o.put("note", rec.note.take(300))
        return o.toString()
    }

    /** `run_meta.json`: البناء/الموديل/الوضع/الأهداف/المنجز/المتبقي/المدة/عدد الخطوات/الفيديو/التخزين. */
    fun metaJson(m: RunTraceMeta): String {
        val o = JSONObject()
        o.put("run_id", m.runId)
        o.put("command", m.command.take(600))
        o.put("status", m.status)
        o.put("started_at", isoTime(m.startedAtMs))
        if (m.finishedAtMs > 0L) o.put("finished_at", isoTime(m.finishedAtMs))
        o.put(
            "build",
            JSONObject()
                .put("version_name", m.versionName)
                .put("version_code", m.versionCode)
                .put("build_time", m.buildTime)
        )
        o.put("model", m.model)
        o.put("mode", m.mode)
        o.put("targets", m.targets)
        o.put("done", m.done)
        o.put("remaining", m.remaining)
        o.put("skipped", m.skipped)
        o.put("steps", m.steps)
        o.put("duration_sec", round2(m.durationSec))
        o.put("errors", m.errors)
        o.put(
            "video",
            JSONObject()
                .put("requested", m.videoRequested)
                .put("status", m.videoStatus)
                .put("file", m.videoFile)
                .put("bytes", m.videoBytes)
        )
        o.put("storage_ok", m.storageOk)
        o.put("frames_written", m.framesWritten)
        o.put("timeline_steps", m.timelineSteps)
        return o.toString()
    }
}

// ==================== 2) ملفات التشغيلة (نقية · java.io) ====================

object RunTraceFiles {
    /** آخر كم تشغيلة تُحفظ (الأقدم يُمسح تلقائياً). */
    const val MAX_KEPT_RUNS = 3
    /** أقصى عمر لمجلدات التشغيلات وملفات ZIP المصدّرة قبل التنظيف التلقائي. */
    const val MAX_RUN_AGE_DAYS = 7
    const val MAX_RUN_AGE_MS = MAX_RUN_AGE_DAYS * 24L * 60L * 60L * 1000L
    /** أقصى عدد لملفات ZIP المصدّرة المحفوظة في cacheDir/exports. */
    const val MAX_KEPT_EXPORTS = 5
    /** حارس الامتلاء: أقل مساحة حرة مسموحة لمتابعة حفظ الفريمات/الفيديو. */
    const val MIN_FREE_BYTES = 1024L * 1024L * 1024L
    private val runIdRegex = Regex("^\\d{8}-\\d{6}(-\\d+)?$")

    fun isRunDirName(name: String): Boolean = runIdRegex.matches(name)

    /** مجلدات التشغيلات فقط (بلا أي مجلد غريب) مرتبة الأحدث أولاً. */
    fun runDirsNewestFirst(runsRoot: File): List<File> {
        val dirs = runsRoot.listFiles()?.filter { it.isDirectory && isRunDirName(it.name) } ?: emptyList()
        return dirs.sortedByDescending { it.name }
    }

    fun latestRunDir(runsRoot: File, excludeNames: Set<String> = emptySet()): File? =
        runDirsNewestFirst(runsRoot).firstOrNull { it.name !in excludeNames }

    /** حذف تشغيلات قديمة بحيث يبقى الأحدث [keep] فقط (+ أي runId محمي مثل التشغيلة الجديدة). */
    fun pruneOldRuns(
        runsRoot: File,
        keep: Int = MAX_KEPT_RUNS,
        protectedRunIds: Set<String> = emptySet()
    ): List<String> {
        val cap = keep.coerceAtLeast(1)
        val dirs = runDirsNewestFirst(runsRoot)
        val keepNames = LinkedHashSet<String>()
        protectedRunIds.forEach { if (isRunDirName(it)) keepNames.add(it) }
        for (d in dirs) {
            if (keepNames.size >= cap) break
            keepNames.add(d.name)
        }
        val deleted = ArrayList<String>()
        for (d in dirs) {
            if (d.name in keepNames) continue
            if (deleteRecursively(d)) deleted.add(d.name)
        }
        return deleted
    }

    /**
     * حذف مجلدات التشغيلات (المطابقة لـ[isRunDirName]) الأقدم من [maxAgeMs] مقارنةً بـ[nowMs]،
     * مع استثناء [protectedRunIds] وتجاهل أي مجلدات غير تابعة للأثر.
     */
    fun pruneExpiredRuns(
        runsRoot: File,
        maxAgeMs: Long = MAX_RUN_AGE_MS,
        nowMs: Long = System.currentTimeMillis(),
        protectedRunIds: Set<String> = emptySet()
    ): List<String> {
        if (maxAgeMs < 0L || !runsRoot.isDirectory) return emptyList()
        val cutoff = nowMs - maxAgeMs
        val deleted = ArrayList<String>()
        for (d in runDirsNewestFirst(runsRoot)) {
            if (d.name in protectedRunIds) continue
            val lm = d.lastModified()
            if (lm > 0L && lm < cutoff) {
                if (deleteRecursively(d)) deleted.add(d.name)
            }
        }
        return deleted
    }

    /**
     * تنظيف ملفات `*.zip` المصدّرة: يحذف ما تجاوز [maxAgeMs] وما زاد على أحدث [keep] ملفات ZIP،
     * ويتجاهل الملفات والمجلدات الأخرى.
     */
    fun pruneOldExports(
        exportsDir: File,
        keep: Int = MAX_KEPT_EXPORTS,
        maxAgeMs: Long = MAX_RUN_AGE_MS,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        if (!exportsDir.isDirectory) return emptyList()
        val cap = keep.coerceAtLeast(0)
        val cutoff = if (maxAgeMs >= 0L) nowMs - maxAgeMs else Long.MIN_VALUE
        val zips = exportsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: emptyList()
        val deleted = ArrayList<String>()
        var kept = 0
        for (z in zips) {
            val lm = z.lastModified()
            val expired = maxAgeMs >= 0L && lm > 0L && lm < cutoff
            if (expired || kept >= cap) {
                if (try { z.delete() } catch (_: Throwable) { false }) {
                    deleted.add(z.name)
                }
            } else {
                kept++
            }
        }
        return deleted
    }

    fun deleteRecursively(f: File): Boolean {
        if (f.isDirectory) {
            f.listFiles()?.forEach { deleteRecursively(it) }
        }
        return try {
            f.delete()
        } catch (_: Throwable) {
            false
        }
    }

    fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        try {
            dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        } catch (_: Throwable) {
        }
        return total
    }

    /** المساحة الحرة بالمجلد (أو أول أصل موجود له). */
    fun freeBytes(dir: File): Long {
        return try {
            var p: File? = dir
            while (p != null && !p.exists()) p = p.parentFile
            (p ?: File(".")).usableSpace
        } catch (_: Throwable) {
            0L
        }
    }

    fun canStore(dir: File, minFreeBytes: Long = MIN_FREE_BYTES): Boolean = freeBytes(dir) >= minFreeBytes

    fun appendLine(file: File, line: String): Boolean = try {
        file.parentFile?.mkdirs()
        file.appendText(line + "\n", Charsets.UTF_8)
        true
    } catch (_: Throwable) {
        false
    }

    fun writeTextAtomic(file: File, text: String): Boolean = try {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
        true
    } catch (_: Throwable) {
        false
    }

    fun writeBytes(file: File, bytes: ByteArray): Boolean = try {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { it.write(bytes) }
        true
    } catch (_: Throwable) {
        false
    }

    fun countLines(file: File): Int = try {
        if (file.exists()) file.readLines(Charsets.UTF_8).count { it.isNotBlank() } else 0
    } catch (_: Throwable) {
        0
    }

    /**
     * t_af110425: يكتب `log.txt` داخل مجلد التشغيلة = نفس التقرير الكامل الذي ينسخه علاء بزر النسخ
     * (RUN SUMMARY + FACTS + ERRORS + AGENT & SPEED LOG FULL) من لقطة [RunJournal] — يدخل في ZIP
     * الأثر تلقائياً لأن [zipDir] يضغط المجلد كله. يرجع false إذا اللقطة null.
     */
    fun writeRunLog(dir: File, snapshot: RunReportSnapshot?): Boolean {
        if (snapshot == null) return false
        return writeTextAtomic(File(dir, RunTraceFormat.LOG_FILE), RunReport.buildFullLogReport(snapshot))
    }

    /**
     * ضغط مجلد التشغيلة كاملاً إلى ZIP (بمسارات نسبية بشرطة `/`) — كتابة ذرّية عبر tmp ثم rename.
     * يرجع true عند النجاح وتكون [zipFile] موجودة.
     */
    fun zipDir(sourceDir: File, zipFile: File): Boolean {
        if (!sourceDir.isDirectory) return false
        val tmp = try {
            zipFile.parentFile?.mkdirs()
            File(zipFile.parentFile, zipFile.name + ".tmp")
        } catch (_: Throwable) {
            return false
        }
        return try {
            if (tmp.exists()) tmp.delete()
            val base = sourceDir.absoluteFile.toPath()
            val files = sourceDir.walkTopDown()
                .filter { it.isFile && it.name != zipFile.name && it.name != tmp.name }
                .toList()
                .sortedBy { relPath(base, it) }
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { zos ->
                for (f in files) {
                    val entryName = relPath(base, f)
                    if (entryName.isBlank() || entryName.startsWith("/") || entryName.contains("..")) continue
                    zos.putNextEntry(ZipEntry(entryName))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            if (zipFile.exists()) zipFile.delete()
            if (!tmp.renameTo(zipFile)) {
                tmp.copyTo(zipFile, overwrite = true)
                tmp.delete()
            }
            zipFile.exists() && zipFile.length() > 0L
        } catch (_: Throwable) {
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
            false
        }
    }

    private fun relPath(base: java.nio.file.Path, f: File): String =
        try {
            base.relativize(f.absoluteFile.toPath()).toString().replace('\\', '/')
        } catch (_: Throwable) {
            f.name
        }
}

// ==================== 3) رسمعلامة النقر (هندسة نقية) ====================

object TapMarkerGeometry {
    /** نصف قطر دائرة النقر حسب أبعاد الصورة (يتقلّص على الشاشات الصغيرة). */
    fun radiusFor(widthPx: Int, heightPx: Int): Float {
        val minDim = minOf(widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1)).toFloat()
        return (minDim * 0.045f).coerceIn(22f, 120f)
    }

    /** موضع شريحة التسمية (خلاصة النقر) داخل الصورة بلا تجاوز أي حد. */
    fun labelAnchor(
        cx: Float,
        cy: Float,
        radius: Float,
        chipW: Float,
        chipH: Float,
        widthPx: Float,
        heightPx: Float
    ): Pair<Float, Float> {
        val margin = 4f
        val gap = radius * 0.35f
        var lx = cx + radius + gap
        if (lx + chipW > widthPx - margin) lx = cx - radius - gap - chipW
        if (lx < margin) lx = margin
        if (lx + chipW > widthPx - margin) lx = (widthPx - chipW - margin).coerceAtLeast(0f)
        var ly = cy - radius - gap - chipH
        if (ly < margin) ly = cy + radius + gap
        if (ly + chipH > heightPx - margin) ly = (heightPx - chipH - margin).coerceAtLeast(0f)
        return lx to ly
    }
}

// ==================== 4) المخزن الحيّ للتشغيلة الحالية ====================

object RunTrace {

    data class LatestInfo(
        val runId: String,
        val dir: File,
        val steps: Int,
        val sizeBytes: Long,
        val hasVideo: Boolean,
        val videoBytes: Long
    )

    data class ExportResult(
        val runId: String,
        val zipFile: File,
        val sizeBytes: Long,
        val steps: Int
    )

    private class PendingStep(
        val step: Int,
        val tsMs: Long,
        val dir: File,
        val runId: String,
        val snapshot: ScreenSnapshot,
        val screenHash: String,
        val sentBase64: String?,
        val native: Bitmap?,
        val writeMedia: Boolean,
        val note: String
    ) {
        val actions = ArrayList<TraceAction>()
        var diff: TraceDiff? = null
    }

    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SkydiveRunTrace").apply { isDaemon = true }
    }

    @Volatile
    private var activeRunId: String? = null
    private var runDirRef: File? = null
    private var startedAtMs = 0L
    private var command = ""
    private var videoRequested = false
    private var storageOk = true
    /** t_39b27dbf: عدّادات لكل runId (كي لا تختلط كتابة تشغيلة سابقة بتشغيلة جديدة بعد begin المزدوج/المتتالي). */
    private val framesByRun = HashMap<String, Int>()
    private val stepsByRun = HashMap<String, Int>()
    private var pending: PendingStep? = null
    private var stagedNative: Bitmap? = null

    fun isActive(): Boolean = activeRunId != null

    fun currentRunId(): String? = activeRunId

    fun isStorageOk(): Boolean = synchronized(lock) { storageOk }

    /**
     * بدء تشغيلة جديدة: ينشئ `runs/<runId>/` (frames/taps/ui)، يمسح الأقدم (يبقي آخر 3)، يكتب
     * `run_meta.json` الأولي، ويبدأ تسجيل الشاشة إن كان [RunVideoRecorder] مسلّحاً.
     * t_39b27dbf: حارس begin المزدوج — لو كانت هناك تشغيلة نشطة تُنهى أولاً (كتابتها الختامية
     * بقيمها المقبوضة وقت الإنهاء) قبل بدء الجديدة.
     */
    fun begin(context: Context, command: String, prefs: AgentPreferences): String? {
        val appCtx = context.applicationContext
        if (isActive()) {
            try {
                finish(appCtx)
            } catch (_: Throwable) {
            }
        }
        return try {
            val root = File(appCtx.filesDir, RunTraceFormat.RUNS_DIR).apply { mkdirs() }
            val now = System.currentTimeMillis()
            val runId = RunTraceFormat.newRunId(root, now)
            val dir = RunTraceFormat.runDir(root, runId).apply { mkdirs() }
            File(dir, RunTraceFormat.FRAMES_DIR).mkdirs()
            File(dir, RunTraceFormat.TAPS_DIR).mkdirs()
            File(dir, RunTraceFormat.UI_DIR).mkdirs()
            val roomOk = RunTraceFiles.canStore(dir)

            var prevPending: PendingStep? = null
            var leftoverNative: Bitmap? = null
            synchronized(lock) {
                prevPending = pending
                pending = null
                leftoverNative = stagedNative
                stagedNative = null
                activeRunId = runId
                runDirRef = dir
                startedAtMs = now
                this.command = command
                storageOk = roomOk
                framesByRun[runId] = 0
                stepsByRun[runId] = 0
            }
            leftoverNative?.let { safeRecycle(it) }
            prevPending?.let { enqueueWrite(it) }

            try {
                val protected = setOf(runId)
                val expired = RunTraceFiles.pruneExpiredRuns(root, RunTraceFiles.MAX_RUN_AGE_MS, now, protected)
                val pruned = RunTraceFiles.pruneOldRuns(root, RunTraceFiles.MAX_KEPT_RUNS, protected)
                val removedNames = expired + pruned
                if (removedNames.isNotEmpty()) {
                    synchronized(lock) {
                        for (name in removedNames) {
                            framesByRun.remove(name)
                            stepsByRun.remove(name)
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            videoRequested = if (roomOk) RunVideoRecorder.onRunStart(appCtx, File(dir, RunTraceFormat.VIDEO_FILE)) else false
            if (!roomOk) RunVideoRecorder.onStorageLow()

            val initialJournal = try {
                RunJournal.snapshot(appCtx)
            } catch (_: Throwable) {
                null
            }
            // t_39b27dbf: قيم الرأس (startedAt/command) تُقبض وقت begin وتُمرَّر صراحةً (لا تُقرأ من الحالة
            // الحيّة وقت الكتابة الختامية حيث تكون تشغيلة أخرى قد بدأت).
            val initialMeta = buildMeta(
                runId = runId,
                dir = dir,
                status = "running",
                finishedAtMs = 0L,
                storageOkNow = roomOk,
                startedAt = now,
                commandText = command,
                videoStatusText = RunVideoRecorder.statusSummary(),
                journalSnap = initialJournal
            )
            writer.execute {
                RunTraceFiles.writeTextAtomic(File(dir, RunTraceFormat.META_FILE), RunTraceFormat.metaJson(initialMeta))
            }
            runId
        } catch (_: Throwable) {
            null
        }
    }

    /** نسخة قابلة للتعديل من لقطة الشاشة الكاملة (native) تُحفظ في الخلفية لفريم الخطوة الجارية. */
    fun offerNativeFrame(bitmap: Bitmap) {
        val copy = try {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
        } catch (_: Throwable) {
            null
        } ?: return
        var kept = false
        val old = synchronized(lock) {
            if (activeRunId != null && storageOk) {
                val o = stagedNative
                stagedNative = copy
                kept = true
                o
            } else {
                null
            }
        }
        if (!kept) safeRecycle(copy)
        old?.let { safeRecycle(it) }
    }

    fun hasStagedNativeFrame(): Boolean = synchronized(lock) { stagedNative != null }

    /**
     * بدء خطوة: يثبّت اللقطة/النصوص/بصمة الشاشة للخطوة الجارية، ويُرسل الخطوة السابقة للكتابة بالخلفية.
     * [sentBase64] = صورة JPEG (base64) التي أُرسلت للموديل فعلاً بهذه الخطوة (أو null).
     */
    fun beginStep(
        step: Int,
        snapshot: ScreenSnapshot,
        screenFp: String,
        sentBase64: String?,
        note: String
    ) {
        val now = System.currentTimeMillis()
        var toWrite: PendingStep? = null
        var dropped: Bitmap? = null
        synchronized(lock) {
            val rid = activeRunId ?: return
            val dir = runDirRef ?: return
            toWrite = pending
            pending = null
            var native = stagedNative
            stagedNative = null
            if (storageOk && !RunTraceFiles.canStore(dir)) {
                storageOk = false
                dropped = native
                native = null
                RunVideoRecorder.onStorageLow()
            }
            val media = storageOk
            pending = PendingStep(
                step = step,
                tsMs = now,
                dir = dir,
                runId = rid,
                snapshot = snapshot,
                screenHash = screenFp,
                sentBase64 = if (media) sentBase64 else null,
                native = if (media) native else null,
                writeMedia = media,
                note = note
            )
            if (!media && native != null) {
                dropped = native
            }
        }
        dropped?.let { safeRecycle(it) }
        toWrite?.let { enqueueWrite(it) }
    }

    /** تسجيل إجراء الخطوة الجارية (نقرة عنصر/خام، ضغط مطول، كتابة، تمرير، open_uri، رجوع…). */
    fun noteAction(
        kind: String,
        x: Int = -1,
        y: Int = -1,
        elementIndex: Int = -1,
        label: String = "",
        viewId: String = "",
        text: String = "",
        reason: String = "",
        source: String = "model",
        ok: Boolean = true,
        note: String = "",
        blocked: Boolean = false,
        blockReason: String = ""
    ) {
        val a = TraceAction(
            kind, x, y, elementIndex, label, viewId, text, reason, source, ok, note, blocked, blockReason
        )
        synchronized(lock) { pending?.actions?.add(a) }
    }

    /**
     * t_af110425: تسجيل محاولة إجراء **ممنوعة/مرفوضة** لم تُنفَّذ (حارس أمان، Anti-Loop، عنصر غير
     * موجود…) في `timeline.jsonl` بسطر فيه kind/العنصر/السبب/ok=false/blocked=true + سبب المنع.
     */
    fun noteBlockedAction(
        kind: String,
        blockReason: String,
        elementIndex: Int = -1,
        label: String = "",
        viewId: String = "",
        text: String = "",
        reason: String = "",
        x: Int = -1,
        y: Int = -1,
        source: String = "guard",
        note: String = ""
    ) {
        noteAction(
            kind = kind, x = x, y = y, elementIndex = elementIndex, label = label, viewId = viewId,
            text = text, reason = reason, source = source, ok = false, note = note,
            blocked = true, blockReason = blockReason
        )
    }

    /** اختصار لنقر «القرار السريع» (Decision2) بلا سبب نصي من الموديل. (t_39b27dbf: حُذف noteDecision2Tap الميت) */
    fun noteDecision2Scroll(direction: String) {
        noteAction(kind = "scroll", text = direction, reason = "قرار سريع Decision2", source = "decision2")
    }

    fun noteDecision2Back() {
        noteAction(kind = "back", reason = "قرار سريع Decision2", source = "decision2")
    }

    /** تسجيل ΔS/تغيّر الشاشة كما حسبه [ScreenVerifier.computeChangeScore] (نفس مدخل TurnVerifier). */
    fun noteDiff(score: Double, changed: Boolean, addedLabels: List<String>, removedLabels: List<String>, summary: String) {
        val d = TraceDiff(
            score = score,
            changed = changed,
            addedLabels = addedLabels.take(40),
            removedLabels = removedLabels.take(40),
            summary = summary.take(400)
        )
        synchronized(lock) { pending?.diff = d }
    }

    /**
     * يسجّل الإجراء من داخل [verifyScreenChangeImpl] إن لم يكن أي handler سجّله قبله (مسار Decision2
     * السريع في حلقة الوكيل لا يستدعي دوال الأعضاء). لا يكرّر إن كان الإجراء مسجّلاً.
     */
    fun noteActionFromVerify(
        actionKind: String,
        actionDesc: String,
        targetElement: UiElement?,
        tapX: Int,
        tapY: Int
    ) {
        synchronized(lock) {
            val p = pending ?: return
            if (p.actions.isNotEmpty()) return
            val kind = when {
                actionKind == "tap" && actionDesc.startsWith("tap(raw=") -> "tap_raw"
                actionKind == "tap" && actionDesc.startsWith("tap_element") -> "tap_element"
                else -> actionKind
            }
            val isTap = kind == "tap_element" || kind == "tap_raw" || kind == "long_press"
            p.actions.add(
                TraceAction(
                    kind = kind,
                    x = if (isTap) tapX else -1,
                    y = if (isTap) tapY else -1,
                    elementIndex = targetElement?.index ?: -1,
                    label = targetElement?.bestLogLabel.orEmpty(),
                    viewId = targetElement?.viewId.orEmpty(),
                    reason = if (actionKind != "draw_path" && actionKind != "draw_paths" && actionKind != "draw_shape")
                        "قرار سريع Decision2 / تحقق تلقائي" else "",
                    source = "decision2-or-auto",
                    ok = true,
                    note = actionDesc.take(200)
                )
            )
        }
    }

    /** إغلاق الخطوة النهائية وكتابة `run_meta.json` الختامي + إيقاف الفيديو. (idempotent) */
    fun finish(context: Context, runId: String? = null) {
        val appCtx = context.applicationContext
        var prev: PendingStep? = null
        var dir: File? = null
        var rid: String? = null
        var started = 0L
        var cmd = ""
        var videoReq = false
        var storageNow = true
        synchronized(lock) {
            val cur = activeRunId
            if (runId != null && cur != runId) return
            if (cur == null) return
            rid = cur
            dir = runDirRef
            // t_39b27dbf: نقبض قيم الرأس/الجرد وقت الإنهاء (لا وقت تنفيذ الكتابة الختامية على الخيط الخلفي).
            started = startedAtMs
            cmd = command
            videoReq = videoRequested
            storageNow = storageOk
            prev = pending
            pending = null
            stagedNative?.let { safeRecycle(it) }
            stagedNative = null
            activeRunId = null
        }
        val journalSnap = try {
            RunJournal.snapshot(appCtx)
        } catch (_: Throwable) {
            null
        }
        prev?.let { enqueueWrite(it) }
        val finalDir = dir ?: return
        val finalRid = rid ?: return
        val finalStarted = started
        val finalCommand = cmd
        val finalStorage = storageNow
        if (videoReq) {
            try {
                RunVideoRecorder.onRunStop()
            } catch (_: Throwable) {
            }
        }
        val finalVideoStatus = try {
            RunVideoRecorder.statusSummary()
        } catch (_: Throwable) {
            ""
        }
        writer.execute {
            try {
                val meta = buildMeta(
                    runId = finalRid,
                    dir = finalDir,
                    status = "finished",
                    finishedAtMs = System.currentTimeMillis(),
                    storageOkNow = finalStorage,
                    startedAt = finalStarted,
                    commandText = finalCommand,
                    videoStatusText = finalVideoStatus,
                    journalSnap = journalSnap
                )
                RunTraceFiles.writeTextAtomic(File(finalDir, RunTraceFormat.META_FILE), RunTraceFormat.metaJson(meta))
            } catch (_: Throwable) {
            }
            // t_af110425: log.txt داخل مجلد التشغيلة = التقرير الكامل (يدخل في ZIP بدون إرسال اللوق لحاله)
            try {
                RunTraceFiles.writeRunLog(finalDir, journalSnap)
            } catch (_: Throwable) {
            }
        }
    }

    private fun enqueueWrite(p: PendingStep) {
        try {
            writer.execute { writeStep(p) }
        } catch (_: Throwable) {
            safeRecycle(p.native)
        }
    }

    private fun writeStep(p: PendingStep) {
        val native = p.native
        var wroteFrame = false
        var wroteTap = false
        var wroteSent = false
        var wroteUi = false
        try {
            val sentBytes: ByteArray? = p.sentBase64?.let { decodeBase64(it) }
            if (p.writeMedia) {
                val framesDir = File(p.dir, RunTraceFormat.FRAMES_DIR).apply { mkdirs() }
                val tapsDir = File(p.dir, RunTraceFormat.TAPS_DIR).apply { mkdirs() }
                val uiDir = File(p.dir, RunTraceFormat.UI_DIR).apply { mkdirs() }
                if (native != null) {
                    val frameFile = File(framesDir, RunTraceFormat.stepFileName(p.step))
                    wroteFrame = writeBitmapJpeg(native, frameFile)
                    val tapAction = p.actions.firstOrNull { it.x >= 0 && it.y >= 0 }
                    if (tapAction != null) {
                        try {
                            drawTapMarker(native, p.snapshot.screenWidth, p.snapshot.screenHeight, tapAction)
                            val tapFile = File(tapsDir, RunTraceFormat.stepFileName(p.step))
                            wroteTap = writeBitmapJpeg(native, tapFile)
                        } catch (_: Throwable) {
                        }
                    }
                } else if (sentBytes != null) {
                    // لا لقطة native متاحة (فشل الالتقاط/الشاشة الافتراضية) — نستخدم صورة الموديل كفريم.
                    val frameFile = File(framesDir, RunTraceFormat.stepFileName(p.step))
                    wroteFrame = RunTraceFiles.writeBytes(frameFile, sentBytes)
                }
                if (sentBytes != null) {
                    val sentFile = File(framesDir, RunTraceFormat.stepFileName(p.step, RunTraceFormat.FRAME_SENT_SUFFIX))
                    wroteSent = RunTraceFiles.writeBytes(sentFile, sentBytes)
                }
                wroteUi = RunTraceFiles.writeTextAtomic(
                    File(uiDir, RunTraceFormat.uiFileName(p.step)),
                    RunTraceFormat.uiTreeJson(p.snapshot)
                )
            }
            val record = TraceStepRecord(
                step = p.step,
                tsMs = p.tsMs,
                packageName = p.snapshot.packageName,
                window = RunTraceFormat.windowLabel(p.snapshot),
                screenWidth = p.snapshot.screenWidth,
                screenHeight = p.snapshot.screenHeight,
                screenHash = p.screenHash,
                actions = p.actions.toList(),
                diff = p.diff,
                visibleText = RunTraceFormat.visibleTexts(p.snapshot),
                hasFrame = wroteFrame,
                hasSent = wroteSent,
                hasTap = wroteTap,
                hasUi = wroteUi,
                note = p.note
            )
            if (RunTraceFiles.appendLine(File(p.dir, RunTraceFormat.TIMELINE_FILE), RunTraceFormat.timelineLine(record))) {
                synchronized(lock) {
                    if (p.step > (stepsByRun[p.runId] ?: 0)) stepsByRun[p.runId] = p.step
                    if (wroteFrame) framesByRun[p.runId] = (framesByRun[p.runId] ?: 0) + 1
                }
            }
        } catch (_: Throwable) {
        } finally {
            safeRecycle(native)
        }
    }

    /**
     * يبني `RunTraceMeta` من قيم **مقبوضة وقت begin/finish** (t_39b27dbf) — لا يقرأ startedAtMs/command
     * من الحالة الحيّة وقت الكتابة على الخيط الخلفي (قد تكون تشغيلة جديدة بدأت وغيّرتها)، وجرد
     * [RunJournal] يُمرَّر كلقطة مقبوضة وقت النداء.
     */
    private fun buildMeta(
        runId: String,
        dir: File,
        status: String,
        finishedAtMs: Long,
        storageOkNow: Boolean,
        startedAt: Long,
        commandText: String,
        videoStatusText: String,
        journalSnap: RunReportSnapshot?
    ): RunTraceMeta {
        val m = journalSnap?.meta
        val now = System.currentTimeMillis()
        val start = startedAt
        val frames = synchronized(lock) { framesByRun[runId] ?: 0 }
        val steps = synchronized(lock) { stepsByRun[runId] ?: 0 }
        val videoBytes = try {
            val vf = File(dir, RunTraceFormat.VIDEO_FILE)
            if (vf.exists()) vf.length() else 0L
        } catch (_: Throwable) {
            0L
        }
        val duration = if (finishedAtMs > 0L && start > 0L) {
            (finishedAtMs - start).coerceAtLeast(0L) / 1000.0
        } else {
            m?.durationSec ?: 0.0
        }
        return RunTraceMeta(
            runId = runId,
            command = commandText,
            status = status,
            startedAtMs = if (start > 0L) start else now,
            finishedAtMs = finishedAtMs,
            versionName = m?.versionName ?: "",
            versionCode = m?.versionCode ?: 0L,
            buildTime = m?.buildTime ?: "",
            model = m?.model ?: "",
            mode = m?.mode ?: "",
            targets = m?.targets ?: 0,
            done = m?.done ?: 0,
            remaining = m?.remaining ?: 0,
            skipped = m?.skipped ?: 0,
            steps = maxOf(m?.steps ?: 0, steps),
            durationSec = duration,
            errors = m?.errors ?: 0,
            videoRequested = synchronized(lock) { videoRequested },
            videoStatus = videoStatusText,
            videoFile = RunTraceFormat.VIDEO_FILE,
            videoBytes = videoBytes,
            storageOk = storageOkNow,
            framesWritten = frames,
            timelineSteps = steps
        )
    }

    // ---------- استعلامات للواجهة (زر التصدير) ----------

    private fun runsRootOf(context: Context): File =
        File(context.applicationContext.filesDir, RunTraceFormat.RUNS_DIR)

    /** آخر تشغيلة (لم تُستبعد إن كانت هناك تشغيلة نشطة الآن) — لعرض الحجم/عدد الخطوات. */
    fun latestRunInfo(context: Context, includeActive: Boolean = false): LatestInfo? {
        return try {
            val root = runsRootOf(context)
            val exclude = if (includeActive) emptySet() else setOfNotNull(activeRunId)
            val dir = RunTraceFiles.latestRunDir(root, exclude) ?: return null
            val video = File(dir, RunTraceFormat.VIDEO_FILE)
            LatestInfo(
                runId = dir.name,
                dir = dir,
                steps = RunTraceFiles.countLines(File(dir, RunTraceFormat.TIMELINE_FILE)),
                sizeBytes = RunTraceFiles.dirSizeBytes(dir),
                hasVideo = video.exists() && video.length() > 2048L,
                videoBytes = if (video.exists()) video.length() else 0L
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** يضغط آخر تشغيلة إلى `cacheDir/exports/LocalSkydive_trace_<runId>.zip` ويعيد النتيجة. */
    fun exportLatestZip(context: Context): ExportResult? {
        return try {
            val appCtx = context.applicationContext
            val root = runsRootOf(appCtx)
            val exclude = setOfNotNull(activeRunId)
            val dir = RunTraceFiles.latestRunDir(root, exclude) ?: return null
            // t_af110425: حدّث log.txt قبل الضغط من لقطة الدفتر الحيّة — عبر خيط الكتابة الواحد
            // (حتى لا يتزاحم مع كتابة finish الختامية على نفس log.txt.tmp) ثم انتظر إتمامها.
            if (activeRunId == null) {
                try {
                    val snap = RunJournal.snapshot(appCtx)
                    if (snap.logLines.isNotEmpty() || snap.facts.isNotEmpty() || snap.errors.isNotEmpty()) {
                        writer.submit(Runnable { RunTraceFiles.writeRunLog(dir, snap) }).get(3, TimeUnit.SECONDS)
                    }
                } catch (_: Throwable) {
                }
            }
            val exportDir = File(appCtx.cacheDir, "exports").apply { mkdirs() }
            val zip = File(exportDir, "LocalSkydive_trace_${dir.name}.zip")
            if (!RunTraceFiles.zipDir(dir, zip)) return null
            try {
                RunTraceFiles.pruneOldExports(exportDir)
            } catch (_: Throwable) {
            }
            ExportResult(
                runId = dir.name,
                zipFile = zip,
                sizeBytes = zip.length(),
                steps = RunTraceFiles.countLines(File(dir, RunTraceFormat.TIMELINE_FILE))
            )
        } catch (_: Throwable) {
            null
        }
    }

    // ---------- مساعدات خاصة ----------

    private fun decodeBase64(b64: String): ByteArray? = try {
        Base64.decode(b64, Base64.DEFAULT)
    } catch (_: Throwable) {
        null
    }

    private fun writeBitmapJpeg(bitmap: Bitmap, file: File): Boolean = try {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, RunTraceFormat.JPEG_QUALITY, out)
        }
        file.exists() && file.length() > 0L
    } catch (_: Throwable) {
        false
    }

    private fun safeRecycle(bitmap: Bitmap?) {
        if (bitmap == null) return
        try {
            if (!bitmap.isRecycled) bitmap.recycle()
        } catch (_: Throwable) {
        }
    }

    /** يرسم دائرة/تقاطعاً أحمر-أبيض عند نقطة النقر + شريحة تسمية (نوع الإجراء · العنصر · الإحداثيات). */
    private fun drawTapMarker(bitmap: Bitmap, screenW: Int, screenH: Int, a: TraceAction) {
        val canvas = Canvas(bitmap)
        val sx = if (screenW > 0) bitmap.width.toFloat() / screenW.toFloat() else 1f
        val sy = if (screenH > 0) bitmap.height.toFloat() / screenH.toFloat() else 1f
        val cx = a.x * sx
        val cy = a.y * sy
        val radius = TapMarkerGeometry.radiusFor(bitmap.width, bitmap.height)

        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(85, 255, 45, 45)
        }
        canvas.drawCircle(cx, cy, radius, halo)
        val whiteRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.20f
            color = Color.WHITE
        }
        canvas.drawCircle(cx, cy, radius, whiteRing)
        val redRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.11f
            color = Color.rgb(225, 32, 32)
        }
        canvas.drawCircle(cx, cy, radius * 0.84f, redRing)
        val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.10f
            color = Color.WHITE
        }
        val arm = radius * 0.46f
        val gap = radius * 0.14f
        canvas.drawLine(cx - arm, cy, cx - gap, cy, cross)
        canvas.drawLine(cx + gap, cy, cx + arm, cy, cross)
        canvas.drawLine(cx, cy - arm, cx, cy - gap, cross)
        canvas.drawLine(cx, cy + gap, cx, cy + arm, cross)
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(225, 32, 32)
        }
        canvas.drawCircle(cx, cy, radius * 0.09f, dot)

        val label = buildString {
            append(a.kind)
            if (a.label.isNotBlank()) {
                append(" · ")
                append(a.label.take(38))
            } else if (a.text.isNotBlank()) {
                append(" · ")
                append(a.text.take(32))
            }
            append(" (")
            append(a.x)
            append(", ")
            append(a.y)
            append(")")
        }
        val ts = maxOf(22f, bitmap.width / 42f)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = ts
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
        }
        val pad = ts * 0.45f
        val chipW = tp.measureText(label) + pad * 2f
        val chipH = ts * 1.65f
        val anchor = TapMarkerGeometry.labelAnchor(cx, cy, radius, chipW, chipH, bitmap.width.toFloat(), bitmap.height.toFloat())
        val lx = anchor.first
        val ly = anchor.second
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(210, 10, 15, 25)
        }
        val corner = ts * 0.35f
        canvas.drawRoundRect(RectF(lx, ly, lx + chipW, ly + chipH), corner, corner, bg)
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ts * 0.09f
            color = Color.argb(235, 255, 255, 255)
        }
        canvas.drawRoundRect(RectF(lx, ly, lx + chipW, ly + chipH), corner, corner, border)
        canvas.drawText(label, lx + pad, ly + chipH - ts * 0.42f, tp)
    }
}
