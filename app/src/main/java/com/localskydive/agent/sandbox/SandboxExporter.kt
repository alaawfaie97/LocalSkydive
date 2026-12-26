package com.localskydive.agent.sandbox

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Thinking Brain v3 — Level 3 (5.4): تنفيذ `sandbox_export` — ينسخ ملفاً من `/workspace` إلى
 * مجلد عام يراه المستخدم والتطبيقات الأخرى:
 *  - عند `MANAGE_EXTERNAL_STORAGE` (hasAllFilesAccess): `/storage/emulated/0/Download/LocalSkydive/<name>`
 *    + `MediaScannerConnection.scanFile`.
 *  - وإلا: `MediaStore.Downloads` بمسار نسبي `Download/LocalSkydive/` (يعمل بلا أي إذن على API 29+).
 * يعيد المسار العام الدقيق + الـuri.
 */
class SandboxExporter(context: Context) {

    private val appCtx: Context = context.applicationContext

    data class ExportOutcome(
        val ok: Boolean,
        val publicPath: String = "",
        val uri: String = "",
        val message: String = ""
    )

    companion object {
        const val PUBLIC_SUBDIR = "LocalSkydive"

        /** هل التصدير المباشر (بلا MediaStore) متاح؟ للعرض في الواجهة. */
        @Suppress("UNUSED_PARAMETER")
        fun directExportAvailable(context: Context): Boolean = try {
            Environment.isExternalStorageManager()
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasAllFilesAccess(): Boolean = try {
        Environment.isExternalStorageManager()
    } catch (_: Throwable) {
        false
    }

    /** يصدّر [src] (بعد التحقق من السجن في [SandboxExportPolicy]) باسم [destFilenameRaw]. */
    suspend fun export(src: File, destFilenameRaw: String): ExportOutcome = withContext(Dispatchers.IO) {
        if (!src.isFile) return@withContext ExportOutcome(false, message = "الملف المصدر غير موجود: ${src.name}")
        if (src.length() > SandboxExportPolicy.MAX_EXPORT_BYTES) {
            return@withContext ExportOutcome(false, message = "الملف أكبر من الحد المسموح للتصدير")
        }
        val fallbackExt = src.name.substringAfterLast('.', "txt")
        val name = SandboxExportPolicy.sanitizeDestFilename(destFilenameRaw.ifBlank { src.name }, fallbackExt)
        val mime = SandboxExportPolicy.mimeTypeFor(name)

        if (hasAllFilesAccess()) {
            val outcome = exportToDownloadsDir(src, name, mime)
            if (outcome.ok) {
                mirrorToOutputsDir(src, name)
                return@withContext outcome
            }
            // فشل المسار المباشر → نجرّب MediaStore كخطة بديلة
        }
        val msOutcome = exportViaMediaStore(src, name, mime)
        if (msOutcome.ok) mirrorToOutputsDir(src, name)
        msOutcome
    }

    /**
     * ينسخ نسخة مطابقة إلى مجلد `externalFilesDir/outputs/` الذي يستخدمه `AndroidToolBox.openUri`
     * و`FileProvider` بحيث ينجح `open_uri("file:///LocalSkydive/<name>")` فوراً بلا أخطاء.
     */
    private fun mirrorToOutputsDir(src: File, name: String) {
        runCatching {
            val extRoot = appCtx.getExternalFilesDir(null) ?: return
            val outDir = File(extRoot, "outputs").apply { if (!exists()) mkdirs() }
            val dst = File(outDir, name)
            src.inputStream().use { inp -> dst.outputStream().use { out -> inp.copyTo(out) } }
        }
    }

    private fun exportToDownloadsDir(src: File, name: String, mime: String): ExportOutcome {
        return try {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dir = File(downloads, PUBLIC_SUBDIR)
            if (!dir.exists()) dir.mkdirs()
            val out = File(dir, name)
            src.inputStream().use { input -> out.outputStream().use { output -> input.copyTo(output) } }
            MediaScannerConnection.scanFile(appCtx, arrayOf(out.absolutePath), arrayOf(mime), null)
            ExportOutcome(
                ok = true,
                publicPath = out.absolutePath,
                uri = Uri.fromFile(out).toString(),
                message = "تم التصدير إلى ${out.absolutePath} — جاهز للفتح عبر open_uri(\"file:///LocalSkydive/$name\")"
            )
        } catch (t: Throwable) {
            ExportOutcome(false, message = "فشل التصدير المباشر: ${t.message}")
        }
    }

    private fun exportViaMediaStore(src: File, name: String, mime: String): ExportOutcome {
        return try {
            val resolver = appCtx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: return ExportOutcome(false, message = "تعذّر إنشاء سجل MediaStore")
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { input -> input.copyTo(out) }
            } ?: return ExportOutcome(false, message = "تعذّر فتح مجرى الكتابة في MediaStore")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            val publicPath = "/storage/emulated/0/Download/$PUBLIC_SUBDIR/$name"
            ExportOutcome(
                ok = true,
                publicPath = publicPath,
                uri = uri.toString(),
                message = "تم التصدير إلى $publicPath — جاهز للفتح عبر open_uri(\"file:///LocalSkydive/$name\")"
            )
        } catch (t: Throwable) {
            ExportOutcome(false, message = "فشل التصدير عبر MediaStore: ${t.message}")
        }
    }
}
