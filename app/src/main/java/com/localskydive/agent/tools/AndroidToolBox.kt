package com.localskydive.agent.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import com.localskydive.agent.safety.SafetyGuard
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ToolExecutionResult(
    val ok: Boolean,
    val output: String,
    val openedExternalScreen: Boolean = false
)

data class FileLinesResult(
    val ok: Boolean,
    val resolvedFilename: String,
    val lines: List<String>,
    val error: String = ""
)

/**
 * Universal Android OS ToolBox — gives the AI general superpowers so it can handle
 * thousands of requests autonomously without hardcoded per-phrase rules!
 */
class AndroidToolBox(private val context: Context) {

    companion object {
        // Keep the exact MediaStore Uri per filename so we overwrite IN-PLACE ("wt")
        // instead of Android creating duplicate numbered files like export (1).txt, (2).txt.
        private val downloadUriCache = mutableMapOf<String, Uri>()

        /**
         * Formats the write_file tool result string. Callers such as collect_list pass
         * [includeScrollHint] = false so manual write_file scroll/done coaching never leaks into
         * non-manual-scroll tools.
         */
        fun formatWriteSummary(
            addedCount: Int,
            skippedDupes: Int,
            totalLines: Int,
            locationNote: String,
            append: Boolean,
            includeScrollHint: Boolean = true
        ): String {
            val nextHint = when {
                !includeScrollHint -> ""
                append && addedCount == 0 && skippedDupes > 0 ->
                    " All $skippedDupes visible lines were already saved (0 new). If you already scrolled down and still see no new items, return {\"action\":\"done\",\"text\":\"...\"} now; otherwise scroll down once to check for more items."
                else ->
                    " Saved cleanly. If more items exist below, include \"scroll_after\":\"down\" inside your next write_file (or call scroll down); otherwise return {\"action\":\"done\",\"text\":\"...\"}."
            }
            return "Saved (+$addedCount new, $skippedDupes dupes skipped, total $totalLines unique lines) to $locationNote.$nextHint"
        }
    }

    fun listInstalledApps(query: String = ""): ToolExecutionResult {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val q = query.trim().lowercase()
        val matched = apps.map { ri ->
            val label = ri.loadLabel(pm).toString()
            val pkg = ri.activityInfo.packageName
            Pair(label, pkg)
        }.distinctBy { it.second }
            .filter { (label, pkg) ->
                q.isBlank() || label.lowercase().contains(q) || pkg.lowercase().contains(q)
            }
            .sortedBy { it.first.lowercase() }
            .take(30)

        if (matched.isEmpty()) {
            return ToolExecutionResult(false, "No installed apps matched '$query'.")
        }
        val lines = matched.joinToString("\n") { (label, pkg) -> "- $label ($pkg)" }
        return ToolExecutionResult(true, "Installed apps (${matched.size}):\n$lines")
    }

    fun openApp(appOrPackage: String): ToolExecutionResult {
        val q = appOrPackage.trim()
        val pm = context.packageManager

        // 1. Direct package name match
        pm.getLaunchIntentForPackage(q)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(q, 0)).toString()
            } catch (_: Exception) { q }
            return ToolExecutionResult(true, "Opened $label ($q)", openedExternalScreen = true)
        }

        // 2. Fuzzy match across all installed launcher apps (label or package substring)
        val lower = q.lowercase()
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val best = apps.firstOrNull { ri ->
            val lbl = ri.loadLabel(pm).toString().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            lbl == lower || pkg == lower || lbl.contains(lower) || pkg.contains(lower)
        }
        if (best != null) {
            val pkg = best.activityInfo.packageName
            val intent = pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                val label = best.loadLabel(pm).toString()
                return ToolExecutionResult(true, "Opened $label ($pkg)", openedExternalScreen = true)
            }
        }
        return ToolExecutionResult(false, "App '$appOrPackage' not found. Try list_apps first.")
    }

    fun getAppInfo(appOrPackage: String): ToolExecutionResult {
        val q = appOrPackage.trim().lowercase()
        val pm = context.packageManager

        fun formatPkg(pkg: String): ToolExecutionResult? {
            return try {
                val pi = pm.getPackageInfo(pkg, 0)
                val ai = pm.getApplicationInfo(pkg, 0)
                val label = pm.getApplicationLabel(ai).toString()
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pi.longVersionCode
                } else {
                    @Suppress("DEPRECATION") pi.versionCode.toLong()
                }
                ToolExecutionResult(
                    true,
                    "App: $label | Package: $pkg | Version: ${pi.versionName} (Build $code)"
                )
            } catch (_: Exception) {
                null
            }
        }

        formatPkg(appOrPackage.trim())?.let { return it }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val best = apps.firstOrNull { ri ->
            val lbl = ri.loadLabel(pm).toString().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            lbl == q || lbl.contains(q) || pkg.contains(q)
        }
        if (best != null) {
            formatPkg(best.activityInfo.packageName)?.let { return it }
        }
        return ToolExecutionResult(false, "Could not find installed app info for '$appOrPackage'.")
    }

    fun getDeviceInfo(): ToolExecutionResult {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryPct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val isCharging = bm.isCharging

        val stat = StatFs(Environment.getDataDirectory().path)
        val freeGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)
        val totalGb = (stat.blockCountLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)

        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val hasRam = if (activityManager != null) {
            activityManager.getMemoryInfo(memInfo)
            memInfo.totalMem > 0L
        } else false
        val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val freeRamGb = memInfo.availMem / (1024.0 * 1024.0 * 1024.0)
        val usedRamGb = (totalRamGb - freeRamGb).coerceAtLeast(0.0)
        val usedRamPct = if (totalRamGb > 0.0) ((usedRamGb / totalRamGb) * 100.0).toInt().coerceIn(0, 100) else 0

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mediaVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())

        val info = buildString {
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            if (hasRam) {
                appendLine(
                    String.format(
                        Locale.US,
                        "RAM: %.1f GB used / %.1f GB total (%.1f GB free, %d%% used, lowMemory=%s)",
                        usedRamGb, totalRamGb, freeRamGb, usedRamPct, memInfo.lowMemory
                    )
                )
            }
            appendLine("Battery: $batteryPct% (charging=$isCharging)")
            appendLine(String.format(Locale.US, "Storage: %.1f GB free / %.1f GB total", freeGb, totalGb))
            appendLine("Media Volume: $mediaVol / $maxVol")
            appendLine("Local Time: $timeStr")
            append("Shizuku Available: ${ShizukuBridge.hasPermission()}")
        }
        return ToolExecutionResult(true, info)
    }

    fun openUri(uriString: String, safetyEnabled: Boolean): ToolExecutionResult {
        val clean = uriString.trim()
        if (clean.isBlank()) return ToolExecutionResult(false, "Empty URI.")
        if (SafetyGuard.isDangerousTarget(clean, safetyEnabled)) {
            return ToolExecutionResult(false, "Blocked by SafetyGuard: payment/sensitive URI.")
        }
        val savedName = SavedFilePolicy.savedFileNameFromUri(clean)
        if (savedName != null) return openSavedFile(savedName)
        if (clean.startsWith("file:", ignoreCase = true)) {
            return ToolExecutionResult(
                false,
                "Failed to open URI '$clean': only files saved in Downloads/LocalSkydive/ can be opened with file://."
            )
        }
        return try {
            val parsed = Uri.parse(clean)
            val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ToolExecutionResult(true, "Opened URI: $clean", openedExternalScreen = true)
        } catch (e: Exception) {
            ToolExecutionResult(false, "Failed to open URI '$clean': ${e.message}")
        }
    }

    private fun openSavedFile(rawFilename: String): ToolExecutionResult {
        val safeName = sanitizeFilename(rawFilename)
        val outDir = outputsDir().apply { if (!exists()) mkdirs() }
        val file = File(outDir, safeName)
        if (!file.isFile) {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val foundPublic = listOf(
                File(File(downloads, "LocalSkydive"), safeName),
                File(downloads, safeName)
            ).firstOrNull { it.isFile && it.canRead() }
            if (foundPublic != null) {
                runCatching {
                    foundPublic.inputStream().use { inp -> file.outputStream().use { out -> inp.copyTo(out) } }
                }
            }
        }
        if (!file.isFile) {
            val available = listSavedFiles().joinToString(", ").ifBlank { "none" }
            return ToolExecutionResult(false, "Failed to open URI: file '${file.name}' not found. Available files: $available")
        }
        return try {
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, SavedFilePolicy.mimeFor(file.name))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                if (!SavedFilePolicy.isHtml(file.name)) throw android.content.ActivityNotFoundException()
                context.startActivity(Intent(intent).setPackage("com.android.chrome"))
            } catch (_: android.content.ActivityNotFoundException) {
                context.startActivity(intent)
            }
            ToolExecutionResult(true, "Opened saved file: ${file.name}", openedExternalScreen = true)
        } catch (e: Exception) {
            ToolExecutionResult(false, "Failed to open saved file '${file.name}': ${e.message}")
        }
    }

    fun openSettings(section: String): ToolExecutionResult {
        val action = when (section.lowercase().trim()) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "audio", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "power" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "memory", "ram", "device_care" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "date", "time" -> Settings.ACTION_DATE_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            ToolExecutionResult(true, "Opened Settings ($section)", openedExternalScreen = true)
        } catch (e: Exception) {
            ToolExecutionResult(false, "Failed to open settings '$section': ${e.message}")
        }
    }

    fun mediaControl(command: String): ToolExecutionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return when (command.lowercase().trim()) {
            "volume_up", "up" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                ToolExecutionResult(true, "Raised media volume.")
            }
            "volume_down", "down" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                ToolExecutionResult(true, "Lowered media volume.")
            }
            "mute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                ToolExecutionResult(true, "Muted media audio.")
            }
            "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                ToolExecutionResult(true, "Unmuted media audio.")
            }
            "play_pause", "play", "pause" -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                ToolExecutionResult(true, "Toggled media play/pause.")
            }
            "next" -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
                ToolExecutionResult(true, "Skipped to next track.")
            }
            "previous", "prev" -> {
                dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                ToolExecutionResult(true, "Went to previous track.")
            }
            else -> ToolExecutionResult(false, "Unknown media command '$command'.")
        }
    }

    private fun dispatchMediaKey(am: AudioManager, keyCode: Int) {
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    fun clipboard(op: String, text: String): ToolExecutionResult {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return when (op.lowercase().trim()) {
            "write", "set", "copy" -> {
                cm.setPrimaryClip(ClipData.newPlainText("LocalSkydive", text))
                ToolExecutionResult(true, "Copied text to clipboard.")
            }
            else -> {
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                ToolExecutionResult(true, "Clipboard: ${clip.take(400)}")
            }
        }
    }

    private fun sanitizeFilename(rawFilename: String): String {
        return rawFilename
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("""[^\w\.\-\u0600-\u06FF]"""), "_")
            .ifBlank { "output_${System.currentTimeMillis()}.txt" }
            .let { if (it.contains('.')) it else "$it.txt" }
    }

    private fun outputsDir(): File {
        return File(context.getExternalFilesDir(null), "outputs")
    }

    fun listSavedFiles(): List<String> {
        val dir = outputsDir()
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
    }

    /**
     * Deletes a saved output file (exact sanitized name only — no fuzzy match) from the app
     * outputs dir. Returns true when the file existed and was removed. Used by the
     * «🧹 حذف أصدقاء سناب» button to discard yesterday's list before collecting a fresh one.
     */
    fun deleteSavedFile(rawFilename: String): Boolean {
        return try {
            val exact = File(outputsDir(), sanitizeFilename(rawFilename))
            exact.exists() && exact.isFile && exact.delete()
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveSavedFile(rawFilename: String): Pair<String, File?> {
        val safeName = sanitizeFilename(rawFilename)
        val dir = outputsDir()
        val exact = File(dir, safeName)
        if (exact.exists() && exact.isFile) {
            return safeName to exact
        }
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        val needle = safeName.substringBeforeLast('.').lowercase()
        val fuzzy = files.firstOrNull { it.name.equals(safeName, ignoreCase = true) }
            ?: files.firstOrNull {
                val base = it.nameWithoutExtension.lowercase()
                needle.isNotBlank() && (base.contains(needle) || needle.contains(base))
            }
        return safeName to fuzzy
    }

    /**
     * Writes or appends UTF-8 text to a local file AND exports it directly to
     * Android's public Downloads/LocalSkydive/ folder via MediaStore (zero extra permissions!).
     */
    fun writeFile(
        rawFilename: String,
        content: String,
        append: Boolean,
        includeScrollHint: Boolean = true
    ): ToolExecutionResult {
        val safeName = sanitizeFilename(rawFilename)

        return try {
            val outDir = outputsDir()
            if (!outDir.exists()) outDir.mkdirs()
            val localFile = File(outDir, safeName)

            val incomingLines = content.lines().map { it.trim() }.filter { it.isNotBlank() }
            if (incomingLines.isEmpty()) {
                val existingCount = if (localFile.exists()) {
                    localFile.readText().lines().count { it.isNotBlank() }
                } else {
                    0
                }
                return ToolExecutionResult(
                    false,
                    "Empty write_file (0 lines provided; total $existingCount unique lines saved so far). Read the visible items on screen and call write_file with non-empty lines, or return {\"action\":\"done\",\"text\":\"...\"} ONLY if you truly reached the bottom of the list."
                )
            }

            var addedCount = 0
            var skippedDupes = 0

            if (append && localFile.exists()) {
                val existingLines = localFile.readText().lines().map { it.trim() }.filter { it.isNotBlank() }
                val seen = existingLines.toMutableSet()
                val toAppend = mutableListOf<String>()
                for (line in incomingLines) {
                    if (seen.add(line)) {
                        toAppend.add(line)
                        addedCount++
                    } else {
                        skippedDupes++
                    }
                }
                if (toAppend.isNotEmpty()) {
                    val existingRaw = localFile.readText()
                    val sep = if (existingRaw.endsWith("\n") || existingRaw.isEmpty()) "" else "\n"
                    localFile.appendText(sep + toAppend.joinToString("\n") + "\n")
                }
            } else {
                val unique = incomingLines.distinct()
                addedCount = unique.size
                skippedDupes = incomingLines.size - unique.size
                localFile.writeText(unique.joinToString("\n") + if (unique.isNotEmpty()) "\n" else "")
            }

            val fullText = localFile.readText()
            val exportedPublic = exportToPublicDownloads(safeName, fullText)
            val totalLines = fullText.lines().count { it.isNotBlank() }

            val locationNote = if (exportedPublic) {
                "Downloads/LocalSkydive/$safeName"
            } else {
                localFile.absolutePath
            }
            ToolExecutionResult(
                true,
                formatWriteSummary(
                    addedCount = addedCount,
                    skippedDupes = skippedDupes,
                    totalLines = totalLines,
                    locationNote = locationNote,
                    append = append,
                    includeScrollHint = includeScrollHint
                )
            )
        } catch (e: Exception) {
            ToolExecutionResult(false, "write_file error: ${e.message}")
        }
    }

    fun readFileLines(rawFilename: String): FileLinesResult {
        val (safeName, localFile) = resolveSavedFile(rawFilename)
        if (localFile == null || !localFile.exists()) {
            val available = listSavedFiles().joinToString(", ").ifBlank { "none" }
            return FileLinesResult(
                ok = false,
                resolvedFilename = safeName,
                lines = emptyList(),
                error = "File '$safeName' not found. Available files: $available"
            )
        }
        val lines = localFile.readText().lines().map { it.trim() }.filter { it.isNotBlank() }
        return FileLinesResult(
            ok = true,
            resolvedFilename = localFile.name,
            lines = lines
        )
    }

    fun readFile(rawFilename: String): ToolExecutionResult {
        val (safeName, localFile) = resolveSavedFile(rawFilename)
        if (localFile == null || !localFile.exists()) {
            val available = listSavedFiles().joinToString(", ").ifBlank { "none" }
            return ToolExecutionResult(false, "File '$safeName' does not exist yet. Available files: $available")
        }
        val text = localFile.readText()
        val lineCount = text.lines().count { it.isNotBlank() }
        val preview = text.take(1500)
        val truncNote = if (text.length > 1500) {
            "\n...[truncated: showing 1500 of ${text.length} chars ($lineCount total lines). To let the user view/select from ALL $lineCount items, call {\"action\":\"pick_items\",\"title\":\"...\",\"source_file\":\"${localFile.name}\",\"multi_select\":true} — NEVER write an HTML file!]"
        } else {
            ""
        }
        return ToolExecutionResult(
            true,
            "File ${localFile.name} ($lineCount lines, ${text.length} chars):\n$preview$truncNote"
        )
    }

    /**
     * Writes raw text (e.g. Markdown SKILL.md or benchmark reports) without stripping blank lines or
     * deduplicating lines, and exports to Downloads/LocalSkydive/.
     */
    fun writeRawDocument(rawFilename: String, fullContent: String): ToolExecutionResult {
        val safeName = sanitizeFilename(rawFilename)
        return try {
            val outDir = outputsDir()
            if (!outDir.exists()) outDir.mkdirs()
            val localFile = File(outDir, safeName)
            localFile.writeText(fullContent)
            val exported = exportToPublicDownloads(safeName, fullContent)
            val loc = if (exported) "Downloads/LocalSkydive/$safeName" else localFile.absolutePath
            ToolExecutionResult(true, "Saved document to $loc")
        } catch (e: Exception) {
            ToolExecutionResult(false, "writeRawDocument error: ${e.message}")
        }
    }

    fun setAlarm(hour: Int, minute: Int, message: String = ""): ToolExecutionResult {
        val safeHour = hour.coerceIn(0, 23)
        val safeMin = minute.coerceIn(0, 59)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, safeHour)
                putExtra(AlarmClock.EXTRA_MINUTES, safeMin)
                if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(80))
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ToolExecutionResult(
                true,
                String.format(Locale.US, "Opened Alarm setup for %02d:%02d", safeHour, safeMin),
                openedExternalScreen = true
            )
        } catch (e: Exception) {
            ToolExecutionResult(false, "set_alarm failed: ${e.message}")
        }
    }

    fun setTimer(seconds: Int, message: String = ""): ToolExecutionResult {
        val safeSec = seconds.coerceIn(1, 86_400)
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, safeSec)
                if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(80))
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ToolExecutionResult(
                true,
                "Opened Timer setup for ${safeSec}s",
                openedExternalScreen = true
            )
        } catch (e: Exception) {
            ToolExecutionResult(false, "set_timer failed: ${e.message}")
        }
    }

    fun createCalendarEvent(
        title: String,
        description: String = "",
        location: String = "",
        startMillis: Long = 0L
    ): ToolExecutionResult {
        if (title.isBlank()) return ToolExecutionResult(false, "Event title is required.")
        return try {
            val start = if (startMillis > 0L) startMillis else System.currentTimeMillis() + 3_600_000L
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title.take(120))
                if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description.take(400))
                if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location.take(120))
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, start + 3_600_000L)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ToolExecutionResult(true, "Opened Calendar event composer for '$title'", openedExternalScreen = true)
        } catch (e: Exception) {
            ToolExecutionResult(false, "create_calendar_event failed: ${e.message}")
        }
    }

    fun getNotifications(limit: Int = 12, filterPkg: String = ""): ToolExecutionResult {
        val enabled = SkydiveNotificationListener.isConnected() ||
            SkydiveNotificationListener.isEnabledInSettings(context)
        if (!enabled) {
            return ToolExecutionResult(
                false,
                "صلاحية قراءة الإشعارات (Notification Access) غير مفعلة — فعّلها من قسم «الميزات الخارقة» في الإعدادات."
            )
        }
        return ToolExecutionResult(
            true,
            SkydiveNotificationListener.formatForAgent(limit, filterPkg)
        )
    }

    private fun exportToPublicDownloads(fileName: String, fullText: String): Boolean {
        return try {
            val resolver = context.contentResolver
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/LocalSkydive/"
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

            // 1. Try overwriting our cached MediaStore Uri in-place ("wt")
            val cachedUri = downloadUriCache[fileName]
            if (cachedUri != null) {
                try {
                    resolver.openOutputStream(cachedUri, "wt")?.use { os ->
                        os.write(fullText.toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                    return true
                } catch (_: Exception) {
                    downloadUriCache.remove(fileName)
                }
            }

            // 2. Query if our app already owns a file with this exact name in Downloads/LocalSkydive/
            var existingUri: Uri? = null
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
                arrayOf(fileName, relPath),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    existingUri = Uri.withAppendedPath(collection, id.toString())
                }
            }

            if (existingUri != null) {
                try {
                    resolver.openOutputStream(existingUri!!, "wt")?.use { os ->
                        os.write(fullText.toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                    downloadUriCache[fileName] = existingUri!!
                    return true
                } catch (_: Exception) {
                    // Owned by a prior install — insert fresh with clean name or timestamp if needed
                }
            }

            val mime = when {
                fileName.endsWith(".csv", true) -> "text/csv"
                fileName.endsWith(".json", true) -> "application/json"
                fileName.endsWith(".md", true) -> "text/markdown"
                else -> "text/plain"
            }

            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val uri = resolver.insert(collection, values) ?: return false
            resolver.openOutputStream(uri, "wt")?.use { os ->
                os.write(fullText.toByteArray(Charsets.UTF_8))
                os.flush()
            }
            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            downloadUriCache[fileName] = uri
            true
        } catch (_: Exception) {
            false
        }
    }
}
