package com.localskydive.agent.ocr

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.localskydive.agent.accessibility.OnDeviceOcrRegistry
import com.localskydive.agent.tools.ToolExecutionResult
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

data class DownloadFileEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val contentUri: Uri? = null
)

/**
 * Pure Kotlin (JVM-testable) helpers for document classification, DOCX XML text extraction,
 * PDF OCR-fallback detection, and latest-file resolution.
 */
object DocumentTextHelper {
    private val TEXT_EXTS = setOf("txt", "md", "csv", "json", "xml", "yaml", "yml", "log", "html", "htm")
    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")

    fun extOf(filename: String): String = filename.substringAfterLast('.', "").lowercase(Locale.US)
    fun isPdf(filename: String): Boolean = extOf(filename) == "pdf"
    fun isDocx(filename: String): Boolean = extOf(filename) == "docx"
    fun isPlainText(filename: String): Boolean = extOf(filename) in TEXT_EXTS
    fun isImage(filename: String): Boolean = extOf(filename) in IMAGE_EXTS

    /**
     * Heuristic: returns true when digital PDF text extraction yielded empty, sparse (< 25 non-space chars/page),
     * or mostly garbled replacement glyphs (`\uFFFD`), meaning the PDF is scanned/image-based and needs OCR!
     */
    fun needsOcrFallback(extractedText: String, pageCount: Int): Boolean {
        val compact = extractedText.replace(Regex("""\s+"""), "")
        val minNeeded = (pageCount.coerceAtLeast(1) * 20).coerceAtMost(80)
        if (compact.length < minNeeded) return true
        val badGlyphs = compact.count { it == '\uFFFD' || it == '\u0000' }
        return badGlyphs * 5 > compact.length
    }

    /**
     * Pure Kotlin `.docx` extractor: reads `word/document.xml` from the ZIP stream and extracts
     * paragraph & table cell text cleanly with zero external library bloat.
     */
    fun extractDocxText(input: InputStream): String {
        val xmlBytes = ZipInputStream(input).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.equals("word/document.xml", ignoreCase = true)) {
                    return@use zis.readBytes()
                }
                entry = zis.nextEntry
            }
            null
        } ?: return ""
        val xml = String(xmlBytes, Charsets.UTF_8)
        // Preserve paragraph breaks (</w:p>), tabs (<w:tab/>), and table rows/cells (</w:tc>, </w:tr>)
        val structured = xml
            .replace(Regex("""<w:tab[^>]*/?>"""), "\t")
            .replace(Regex("""<w:br[^>]*/?>"""), "\n")
            .replace(Regex("""</w:p>\s*</w:tc>"""), " | ")
            .replace("</w:tc>", " | ")
            .replace(Regex("""\s*\|\s*</w:tr>"""), "\n")
            .replace("</w:tr>", "\n")
            .replace("</w:p>", "\n")
        val textOnly = structured.replace(Regex("""<[^>]+>"""), "")
        return decodeXmlEntities(textOnly)
            .lines()
            .map { it.trim().trimEnd('|').trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun decodeXmlEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")

    /**
     * Matches a file query ("latest", "latest pdf", "latest cv pdf", "اخر pdf", filename substring, etc.)
     * against a newest-first list of entries.
     */
    fun resolveEntry(entriesNewestFirst: List<DownloadFileEntry>, rawQuery: String): DownloadFileEntry? {
        if (entriesNewestFirst.isEmpty()) return null
        val q = rawQuery.trim().lowercase(Locale.US)
        if (q.isBlank() || q == "latest" || q == "newest" || q == "آخر" || q == "اخر") {
            return entriesNewestFirst.first()
        }
        val wantsLatest = q.startsWith("latest") || q.startsWith("newest") ||
            q.contains("آخر") || q.contains("اخر") || q.contains("أحدث") || q.contains("احدث")
        if (wantsLatest) {
            val wantedExt = when {
                Regex("""\bpdf\b""").containsMatchIn(q) -> "pdf"
                Regex("""\b(docx|word)\b""").containsMatchIn(q) || q.contains("وورد") -> "docx"
                Regex("""\b(xlsx|excel)\b""").containsMatchIn(q) || q.contains("اكسل") -> "xlsx"
                Regex("""\b(png|jpg|jpeg|image|photo)\b""").containsMatchIn(q) || q.contains("صور") -> "image"
                else -> ""
            }
            val extPool = when {
                wantedExt == "image" -> entriesNewestFirst.filter { isImage(it.name) }
                wantedExt.isNotEmpty() -> entriesNewestFirst.filter { extOf(it.name) == wantedExt }
                else -> entriesNewestFirst
            }
            val stopTokens = setOf(
                "latest", "newest", "last", "recent", "the", "my", "file", "document", "doc",
                "pdf", "docx", "word", "xlsx", "excel", "png", "jpg", "jpeg", "image", "photo",
                "آخر", "اخر", "أحدث", "احدث", "ملف", "مستند", "صورة", "صور", "وورد", "اكسل"
            )
            val keywordTokens = q.split(Regex("""[\s,._\-/]+"""))
                .map { it.trim() }
                .filter { it.length >= 2 && it !in stopTokens }
            if (keywordTokens.isNotEmpty()) {
                val allMatch = extPool.firstOrNull { entry ->
                    val nameLower = entry.name.lowercase(Locale.US)
                    keywordTokens.all { tok -> nameLower.contains(tok) }
                }
                if (allMatch != null) return allMatch
                return extPool.firstOrNull { entry ->
                    val nameLower = entry.name.lowercase(Locale.US)
                    keywordTokens.any { tok -> nameLower.contains(tok) }
                }
            }
            return extPool.firstOrNull()
        }
        return entriesNewestFirst.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?: entriesNewestFirst.firstOrNull { it.name.lowercase(Locale.US).contains(q) }
            ?: entriesNewestFirst.firstOrNull { it.path.equals(rawQuery.trim(), ignoreCase = true) }
    }

    /**
     * Derives a safe `.txt` / `.md` output filename in Downloads for `read_document(..., save_to=...)`.
     */
    fun deriveTextOutputFilename(sourceName: String, requestedSaveTo: String): String {
        val raw = requestedSaveTo.trim()
        val autoMarkers = setOf("auto", "true", "yes", "downloads", "download", "التحميلات", "تحميلات")
        val candidate = if (raw.isBlank() || raw.lowercase(Locale.US) in autoMarkers) {
            val base = sourceName.substringAfterLast('/').substringAfterLast('\\')
                .substringBeforeLast('.', sourceName)
                .ifBlank { "extracted_document" }
            "${base}_text.txt"
        } else {
            val leaf = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            if (leaf.contains('.')) leaf else "$leaf.txt"
        }
        val safe = candidate.replace(Regex("""[^\w.\-\u0600-\u06FF ]"""), "_").trim().trimStart('.')
        return safe.ifBlank { "extracted_document_text.txt" }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

/**
 * Unified Downloads + PDF/DOCX/Image + Multi-Engine OCR tool for LocalSkydive:
 *  - `listDownloads`: instant newest-first listing from `/sdcard/Download` (direct or MediaStore fallback)
 *  - `readDocument`: smart 3-tier extraction (DeepSeek Files API on api.deepseek.com · instant PDFBox/DOCX/Text · Nuqta-0.8B / PP-OCRv5 ONNX OCR)
 *  - `ocrBitmap`: unified OCR for `ocr_screen` tool and `OcrStudioActivity`
 */
class DeviceDocumentTool(private val context: Context) {
    private val deepSeekFilesClient = DeepSeekFilesClient()
    @Volatile
    private var pdfBoxInitialized = false

    private fun ensurePdfBoxInit() {
        if (!pdfBoxInitialized) {
            runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
            pdfBoxInitialized = true
        }
    }

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

    fun scanDownloads(query: String = "", extFilter: String = "", limit: Int = 15): List<DownloadFileEntry> {
        val ext = extFilter.trim().trimStart('.').lowercase(Locale.US)
        val q = query.trim().lowercase(Locale.US)
        val byKey = LinkedHashMap<String, DownloadFileEntry>()

        // 1) Direct filesystem scan when All-Files access is granted (sees ALL user downloads!)
        if (hasAllFilesAccess()) {
            val dirs = listOfNotNull(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LocalSkydive")
            )
            for (dir in dirs) {
                if (!dir.exists() || !dir.isDirectory) continue
                val files = dir.listFiles() ?: continue
                for (f in files) {
                    if (!f.isFile || f.name.startsWith(".")) continue
                    byKey[f.absolutePath] = DownloadFileEntry(
                        name = f.name,
                        path = f.absolutePath,
                        sizeBytes = f.length(),
                        modifiedMs = f.lastModified()
                    )
                }
            }
        }

        // 2) MediaStore.Downloads fallback (works even without MANAGE_EXTERNAL_STORAGE for app/media entries)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.DATE_MODIFIED
                )
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val modCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                    var seen = 0
                    while (cursor.moveToNext() && seen < 500) {
                        seen++
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        val size = cursor.getLong(sizeCol)
                        val modMs = cursor.getLong(modCol) * 1000L
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        if (byKey.values.none { it.name.equals(name, ignoreCase = true) && it.sizeBytes == size }) {
                            byKey["uri:$id"] = DownloadFileEntry(
                                name = name,
                                path = uri.toString(),
                                sizeBytes = size,
                                modifiedMs = modMs,
                                contentUri = uri
                            )
                        }
                    }
                }
            }
        }

        return byKey.values
            .filter { entry ->
                val extOk = ext.isBlank() ||
                    (ext == "image" && DocumentTextHelper.isImage(entry.name)) ||
                    DocumentTextHelper.extOf(entry.name) == ext
                val qOk = q.isBlank() || entry.name.lowercase(Locale.US).contains(q)
                extOk && qOk
            }
            .sortedByDescending { it.modifiedMs }
            .take(limit.coerceIn(1, 500))
    }

    fun listDownloadsFormatted(query: String = "", extFilter: String = "", limit: Int = 15): ToolExecutionResult {
        val entries = scanDownloads(query, extFilter, limit)
        if (entries.isEmpty()) {
            val permHint = if (!hasAllFilesAccess()) {
                " Note: All-Files access (MANAGE_EXTERNAL_STORAGE) is not granted yet — user can enable it in Tools -> مركز القراءة والـ OCR to see all Downloads files directly."
            } else ""
            return ToolExecutionResult(false, "No matching files found in Downloads (query='$query', ext='$extFilter').$permHint")
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val lines = entries.mapIndexed { idx, e ->
            "${idx + 1}. ${e.name} | ${DocumentTextHelper.formatSize(e.sizeBytes)} | ${fmt.format(Date(e.modifiedMs))}"
        }.joinToString("\n")
        return ToolExecutionResult(true, "Downloads files (newest first, ${entries.size}):\n$lines")
    }

    suspend fun ocrBitmap(
        bitmap: Bitmap,
        enginePref: String = "auto",
        mode: String = "document"
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        val pref = enginePref.trim().lowercase(Locale.US)
        val nuqtaReady = NuqtaOcrServer.isAvailable(context)
        val onnxBackend = OnDeviceOcrRegistry.activeBackend(context)
            ?: PpOcrV5OnnxBackend(context.applicationContext).takeIf { it.isAvailable(context) }

        val includeCoords = mode.equals("screen", ignoreCase = true) || mode.equals("ui", ignoreCase = true)

        when (pref) {
            "nuqta" -> {
                if (!nuqtaReady) {
                    return@withContext ToolExecutionResult(
                        false,
                        "محرك Nuqta-Arabic-OCR-0.8B غير محمّل بعد — افتح تبويب الأدوات ← مركز القراءة والـ OCR لتحميله (~730MB)."
                    )
                }
                val r = NuqtaOcrServer.recognizeBitmap(context, bitmap, mode)
                if (r.ok) ToolExecutionResult(true, "[Nuqta-OCR-0.8B · ${r.elapsedMs}ms]\n${r.text}")
                else ToolExecutionResult(false, r.error)
            }
            "onnx", "ppocr" -> {
                if (onnxBackend == null) {
                    return@withContext ToolExecutionResult(
                        false,
                        "محرك PP-OCRv5 Arabic ONNX غير محمّل بعد — افتح تبويب الأدوات ← مركز القراءة والـ OCR لتحميله (~12MB)."
                    )
                }
                val t0 = System.currentTimeMillis()
                val boxes = onnxBackend.recognize(bitmap)
                val ms = System.currentTimeMillis() - t0
                if (boxes.isEmpty()) ToolExecutionResult(false, "لم يعثر PP-OCRv5 ONNX على نص واضح في الصورة (${ms}ms).")
                else ToolExecutionResult(
                    true,
                    "[PP-OCRv5-Arabic-ONNX · ${boxes.size} blocks · ${ms}ms]\n" +
                        PpOcrV5Codec.formatBoxesAsText(boxes, includeCoords = includeCoords)
                )
            }
            else -> {
                // Auto: for UI/screen coordinate mode prefer fast ONNX first; for documents/PDF prefer Nuqta-0.8B first!
                if (includeCoords && onnxBackend != null) {
                    val t0 = System.currentTimeMillis()
                    val boxes = onnxBackend.recognize(bitmap)
                    val ms = System.currentTimeMillis() - t0
                    if (boxes.isNotEmpty()) {
                        return@withContext ToolExecutionResult(
                            true,
                            "[PP-OCRv5-Arabic-ONNX · ${boxes.size} blocks · ${ms}ms]\n" +
                                PpOcrV5Codec.formatBoxesAsText(boxes, includeCoords = true)
                        )
                    }
                }
                if (nuqtaReady) {
                    val r = NuqtaOcrServer.recognizeBitmap(context, bitmap, mode)
                    if (r.ok) return@withContext ToolExecutionResult(true, "[Nuqta-OCR-0.8B · ${r.elapsedMs}ms]\n${r.text}")
                }
                if (onnxBackend != null) {
                    val t0 = System.currentTimeMillis()
                    val boxes = onnxBackend.recognize(bitmap)
                    val ms = System.currentTimeMillis() - t0
                    if (boxes.isNotEmpty()) {
                        return@withContext ToolExecutionResult(
                            true,
                            "[PP-OCRv5-Arabic-ONNX · ${boxes.size} blocks · ${ms}ms]\n" +
                                PpOcrV5Codec.formatBoxesAsText(boxes, includeCoords = includeCoords)
                        )
                    }
                }
                ToolExecutionResult(
                    false,
                    "لا يوجد محرك OCR محلي محمّل (Nuqta-0.8B أو PP-OCRv5 ONNX) — يمكنك تحميله من الأدوات ← مركز القراءة والـ OCR، أو قراءة النص مباشرة من لقطة الشاشة."
                )
            }
        }
    }

    suspend fun readDocument(
        fileQuery: String,
        question: String = "",
        maxPages: Int = 5,
        richLayout: Boolean = false,
        enginePref: String = "auto",
        baseUrl: String = "",
        apiKey: String = "",
        modelName: String = "",
        saveTo: String = ""
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        val cleanQuery = fileQuery.trim()
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val directFile = listOfNotNull(
            File(cleanQuery).takeIf { cleanQuery.isNotBlank() && it.isFile },
            if (hasAllFilesAccess() && cleanQuery.isNotBlank() && !cleanQuery.contains('/')) {
                File(downloadsDir, cleanQuery).takeIf { it.isFile }
                    ?: File(File(downloadsDir, "LocalSkydive"), cleanQuery).takeIf { it.isFile }
            } else null
        ).firstOrNull()
        val resolvedEntry: DownloadFileEntry? = if (directFile != null) {
            DownloadFileEntry(directFile.name, directFile.absolutePath, directFile.length(), directFile.lastModified())
        } else {
            val all = scanDownloads(limit = 500)
            DocumentTextHelper.resolveEntry(all, cleanQuery)
        }
        if (resolvedEntry == null) {
            val permHint = if (!hasAllFilesAccess()) {
                " (إذن الوصول لجميع الملفات غير مفعّل — فعّله من الأدوات ← مركز القراءة والـ OCR، أو تصفّح My Files يدوياً)"
            } else ""
            return@withContext ToolExecutionResult(false, "لم يُعثر على ملف مطابق لـ '$fileQuery' في التنزيلات.$permHint")
        }

        // Copy contentUri to a temp cache file if needed so PDFBox / DeepSeekFilesClient / PdfRenderer can read it
        val tempCopy: File?
        val targetFile: File? = if (resolvedEntry.contentUri != null) {
            val safeName = resolvedEntry.name.replace(Regex("""[^\w.\-\u0600-\u06FF]"""), "_")
            val tmp = File(context.cacheDir, "doc_tmp_$safeName")
            tempCopy = tmp
            runCatching {
                context.contentResolver.openInputStream(resolvedEntry.contentUri)?.use { inp ->
                    tmp.outputStream().use { out -> inp.copyTo(out) }
                }
                tmp
            }.getOrNull()
        } else {
            tempCopy = null
            File(resolvedEntry.path).takeIf { it.isFile }
        }

        if (targetFile == null || !targetFile.isFile) {
            return@withContext ToolExecutionResult(false, "تعذر فتح الملف '${resolvedEntry.name}' للقراءة.")
        }

        try {
            val res = readLocalFile(
                file = targetFile,
                displayName = resolvedEntry.name,
                question = question,
                maxPages = maxPages.coerceIn(1, 20),
                richLayout = richLayout,
                enginePref = enginePref,
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelName = modelName,
                maxOutputChars = if (saveTo.isNotBlank()) 120_000 else 14_000
            )
            if (res.ok && saveTo.isNotBlank()) {
                val outName = DocumentTextHelper.deriveTextOutputFilename(resolvedEntry.name, saveTo)
                // Strip the 1-line "File: ... [method]" metadata prefix so the saved file holds clean extracted text
                val body = res.output.substringAfter('\n', res.output).trim()
                val savedPath = saveTextToDownloads(outName, body)
                return@withContext if (savedPath != null) {
                    ToolExecutionResult(
                        true,
                        "✅ Saved full extracted text (${body.length} chars) from '${resolvedEntry.name}' to: $savedPath\n" +
                            "Task ready — you can reply to the user with the saved file path and brief summary (no need to re-read or call write_file again).\n\n" +
                            "Preview:\n${body.take(3000)}"
                    )
                } else {
                    ToolExecutionResult(
                        false,
                        "تم استخراج النص (${body.length} حرفاً) لكن تعذر حفظه في التحميلات باسم '$outName'."
                    )
                }
            }
            return@withContext res
        } finally {
            tempCopy?.delete()
        }
    }

    private fun saveTextToDownloads(fileName: String, content: String): String? {
        if (hasAllFilesAccess()) {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val ok = runCatching {
                dir.mkdirs()
                val outFile = File(dir, fileName)
                outFile.writeText(content, Charsets.UTF_8)
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("text/plain"), null)
                outFile.absolutePath
            }.getOrNull()
            if (ok != null) return ok
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching {
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/LocalSkydive/"
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(collection, values) ?: return@runCatching null
                context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                context.contentResolver.update(uri, done, null, null)
                "Downloads/LocalSkydive/$fileName"
            }.getOrNull()
        }
        return null
    }

    suspend fun readUriDocument(
        uri: Uri,
        displayName: String,
        question: String = "",
        maxPages: Int = 5,
        richLayout: Boolean = false,
        enginePref: String = "auto",
        baseUrl: String = "",
        apiKey: String = "",
        modelName: String = ""
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        val safeName = displayName.replace(Regex("""[^\w.\-\u0600-\u06FF]"""), "_").ifBlank { "document.pdf" }
        val tmp = File(context.cacheDir, "picked_$safeName")
        try {
            val copied = context.contentResolver.openInputStream(uri)?.use { inp ->
                tmp.outputStream().use { out -> inp.copyTo(out) }
                true
            } ?: false
            if (!copied || !tmp.isFile) {
                return@withContext ToolExecutionResult(false, "تعذر قراءة الملف المختار.")
            }
            readLocalFile(tmp, displayName, question, maxPages.coerceIn(1, 20), richLayout, enginePref, baseUrl, apiKey, modelName)
        } finally {
            tmp.delete()
        }
    }

    private suspend fun readLocalFile(
        file: File,
        displayName: String,
        question: String,
        maxPages: Int,
        richLayout: Boolean,
        enginePref: String,
        baseUrl: String,
        apiKey: String,
        modelName: String,
        maxOutputChars: Int = 14_000
    ): ToolExecutionResult {
        val pref = enginePref.trim().lowercase(Locale.US)
        val sizeLabel = DocumentTextHelper.formatSize(file.length())

        // Tier 1: Explicit DeepSeek Files API OR automatic when direct api.deepseek.com + complex/richLayout or office formats (ppt/xlsx/doc)
        val isDirectDeepSeek = DeepSeekFilesClient.isDirectDeepSeekBase(baseUrl) && apiKey.isNotBlank()
        val ext = DocumentTextHelper.extOf(displayName)
        val forceDeepSeek = pref == "deepseek" ||
            (isDirectDeepSeek && (richLayout || ext in setOf("doc", "ppt", "pptx", "xlsx", "xls", "epub")))
        if (forceDeepSeek) {
            if (!isDirectDeepSeek) {
                return ToolExecutionResult(false, "DeepSeek Files API يتطلب مزوّد DeepSeek المباشر (api.deepseek.com) مع مفتاح API.")
            }
            val res = deepSeekFilesClient.uploadAndQuery(baseUrl, apiKey, modelName, file, question, richLayout)
            return if (res.ok) {
                ToolExecutionResult(true, "File: $displayName ($sizeLabel) [DeepSeek Files API · ${res.purpose} · ${res.elapsedMs}ms]\n${res.answer.take(8000)}")
            } else {
                ToolExecutionResult(false, res.error)
            }
        }

        // Tier 2: Plain text / code / CSV / JSON
        if (DocumentTextHelper.isPlainText(displayName)) {
            val text = file.readText(Charsets.UTF_8).take(maxOutputChars)
            return ToolExecutionResult(true, "File: $displayName ($sizeLabel) [Plain text]\n$text")
        }

        // Tier 3: DOCX (pure Kotlin ZIP XML extractor)
        if (DocumentTextHelper.isDocx(displayName)) {
            val text = file.inputStream().use { DocumentTextHelper.extractDocxText(it) }
            return if (text.isNotBlank()) {
                ToolExecutionResult(true, "File: $displayName ($sizeLabel) [DOCX]\n${text.take(maxOutputChars)}")
            } else {
                ToolExecutionResult(false, "تعذر استخراج نص من ملف DOCX '$displayName'.")
            }
        }

        // Tier 4: Images -> Nuqta-0.8B / PP-OCRv5 ONNX (or DeepSeek Files API if direct)
        if (DocumentTextHelper.isImage(displayName)) {
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
                ?: return ToolExecutionResult(false, "تعذر فك تشفير الصورة '$displayName'.")
            try {
                val ocrRes = ocrBitmap(bmp, enginePref = pref, mode = "document")
                if (ocrRes.ok) {
                    return ToolExecutionResult(true, "File: $displayName ($sizeLabel)\n${ocrRes.output}")
                }
                if (isDirectDeepSeek) {
                    val ds = deepSeekFilesClient.uploadAndQuery(baseUrl, apiKey, modelName, file, question, richLayout)
                    if (ds.ok) {
                        return ToolExecutionResult(true, "File: $displayName ($sizeLabel) [DeepSeek Files API]\n${ds.answer.take(8000)}")
                    }
                }
                return ocrRes
            } finally {
                bmp.recycle()
            }
        }

        // Tier 5: PDF -> Digital PDFBox extraction first (instant!), auto-fallback to PdfRenderer + Nuqta/ONNX OCR if scanned!
        if (DocumentTextHelper.isPdf(displayName)) {
            val wantOcrOnly = pref == "nuqta" || pref == "onnx" || pref == "ppocr"
            var totalPages = 0
            var digitalText = ""
            if (!wantOcrOnly) {
                ensurePdfBoxInit()
                runCatching {
                    PDDocument.load(file).use { doc ->
                        totalPages = doc.numberOfPages
                        val endPage = minOf(totalPages, maxPages)
                        val stripper = PDFTextStripper().apply {
                            sortByPosition = true
                            startPage = 1
                            this.endPage = endPage
                        }
                        digitalText = stripper.getText(doc).trim()
                    }
                }
            }
            if (!wantOcrOnly && digitalText.isNotBlank() && !DocumentTextHelper.needsOcrFallback(digitalText, minOf(totalPages.coerceAtLeast(1), maxPages))) {
                val pageNote = if (totalPages > maxPages) " (pages 1-$maxPages of $totalPages)" else " ($totalPages pages)"
                return ToolExecutionResult(
                    true,
                    "File: $displayName ($sizeLabel$pageNote) [PDF digital text]\n${digitalText.take(maxOutputChars)}"
                )
            }

            // Scanned PDF (or explicit OCR engine requested) -> render pages with Android PdfRenderer and run local OCR!
            val ocrText = renderPdfAndOcr(file, maxPages, pref)
            if (ocrText.ok) {
                return ToolExecutionResult(true, "File: $displayName ($sizeLabel)\n${ocrText.output.take(maxOutputChars)}")
            }

            // Fallback to DeepSeek Files API if user is on direct api.deepseek.com
            if (isDirectDeepSeek) {
                val ds = deepSeekFilesClient.uploadAndQuery(baseUrl, apiKey, modelName, file, question, richLayout)
                if (ds.ok) {
                    return ToolExecutionResult(true, "File: $displayName ($sizeLabel) [DeepSeek Files API · ${ds.purpose}]\n${ds.answer.take(maxOutputChars)}")
                }
            }

            if (digitalText.isNotBlank()) {
                return ToolExecutionResult(true, "File: $displayName ($sizeLabel) [PDF partial text]\n${digitalText.take(maxOutputChars)}")
            }
            return ToolExecutionResult(false, "ملف PDF '$displayName' مصوّر (Scanned): ${ocrText.output}")
        }

        // Other DeepSeek-supported file types when on direct DeepSeek
        if (isDirectDeepSeek && DeepSeekFilesClient.isSupportedExtension(displayName)) {
            val ds = deepSeekFilesClient.uploadAndQuery(baseUrl, apiKey, modelName, file, question, richLayout)
            if (ds.ok) {
                return ToolExecutionResult(true, "File: $displayName ($sizeLabel) [DeepSeek Files API]\n${ds.answer.take(8000)}")
            }
        }

        return ToolExecutionResult(false, "صيغة الملف '$displayName' غير مدعومة للقراءة المباشرة حالياً.")
    }

    private suspend fun renderPdfAndOcr(file: File, maxPages: Int, enginePref: String): ToolExecutionResult {
        val pfd = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: Exception) {
            return ToolExecutionResult(false, "تعذر فتح PDF للعرض: ${e.message}")
        }
        return try {
            PdfRenderer(pfd).use { renderer ->
                val count = renderer.pageCount
                if (count <= 0) return ToolExecutionResult(false, "ملف PDF فارغ (0 صفحات).")
                val pagesToRead = minOf(count, maxPages)
                val sb = StringBuilder()
                var okPages = 0
                var lastErr = ""
                var stopEarly = false
                for (i in 0 until pagesToRead) {
                    if (stopEarly) break
                    renderer.openPage(i).use { page ->
                        val scale = 2.0f
                        val w = (page.width * scale).toInt().coerceIn(400, 1600)
                        val h = (page.height * scale).toInt().coerceIn(400, 2200)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        try {
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pageRes = ocrBitmap(bmp, enginePref = enginePref, mode = "document")
                            if (pageRes.ok) {
                                okPages++
                                sb.appendLine("--- Page ${i + 1}/$count ---")
                                sb.appendLine(pageRes.output)
                            } else {
                                lastErr = pageRes.output
                                // If no OCR engine is installed, stop immediately on page 1
                                if (i == 0 && !NuqtaOcrServer.isAvailable(context) &&
                                    !OcrModelDownloadManager.isPackDownloaded(context, OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX)
                                ) {
                                    stopEarly = true
                                }
                            }
                            Unit
                        } finally {
                            bmp.recycle()
                        }
                        Unit
                    }
                }
                if (okPages > 0) ToolExecutionResult(true, sb.toString().trim())
                else ToolExecutionResult(false, lastErr.ifBlank { "تعذر استخراج النص من صفحات PDF." })
            }
        } catch (e: Exception) {
            ToolExecutionResult(false, "فشل تحليل صفحات PDF: ${e.message}")
        } finally {
            runCatching { pfd.close() }
        }
    }
}
