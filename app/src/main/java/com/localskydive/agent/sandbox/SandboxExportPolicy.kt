package com.localskydive.agent.sandbox

import java.io.File
import java.util.Locale

/**
 * Thinking Brain v3 — Level 3 (5.4): سجن مسارات `sandbox_export` (نقي · JVM-testable).
 *
 * `srcPath` يُحَل **داخل** `filesDir/sandbox/workspace` فقط:
 *  - `/workspace/report.xlsx` أو `report.xlsx` → مسموح.
 *  - `../../shared_prefs/x.xml` أو `/workspace/../shared_prefs/x.xml` → مرفوض (مقطع `..`).
 *  - `/data/data/...` أو أي مسار مطلق خارج `/workspace/fence` → مرفوض.
 *  - أي مسار يخرج عن الـworkspace بعد `canonicalFile` (روابط رمزية) → مرفوض.
 *  - الامتدادات المسموحة فقط (xlsx · pdf · png · csv · txt …) وحجم ≤ 200MB.
 */
object SandboxExportPolicy {

    const val GUEST_WORKSPACE_PREFIX = "/workspace/"
    const val MAX_PATH_CHARS = 400
    const val MAX_EXPORT_BYTES = 200L * 1024 * 1024
    const val MAX_FILENAME_CHARS = 80

    val ALLOWED_EXTENSIONS: Set<String> = setOf(
        "xlsx", "xls", "xlsm", "csv", "tsv", "pdf", "docx", "pptx", "txt", "md", "json", "xml",
        "png", "jpg", "jpeg", "webp", "gif", "svg", "zip", "html", "py", "sql", "log"
    )

    data class ResolveResult(
        val ok: Boolean,
        val file: File? = null,
        val relativePath: String = "",
        val reason: String = ""
    )

    fun resolveSource(workspaceRoot: File, srcPath: String): ResolveResult {
        val raw = srcPath.trim()
        if (raw.isEmpty()) return ResolveResult(false, reason = "مسار المصدر فارغ")
        if (raw.length > MAX_PATH_CHARS) return ResolveResult(false, reason = "مسار المصدر طويل جداً")
        if (raw.contains('\u0000')) return ResolveResult(false, reason = "مسار يحتوي محرفاً غير صالح")

        var rel = raw.replace('\\', '/')
        when {
            rel == "/workspace" || rel == "/workspace/" ->
                return ResolveResult(false, reason = "المسار مجلد /workspace نفسه — استخدم ملفاً داخله")
            rel.startsWith(GUEST_WORKSPACE_PREFIX) -> rel = rel.removePrefix(GUEST_WORKSPACE_PREFIX)
            rel.startsWith("/") ->
                return ResolveResult(false, reason = "مسار مطلق مرفوض: يُسمح فقط بملف داخل /workspace")
        }

        val segments = rel.split('/')
        if (segments.any { it == ".." }) {
            return ResolveResult(false, reason = "المسار يحتوي «..» — محاولة هروب من /workspace مرفوضة")
        }
        rel = segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
        if (rel.isEmpty()) return ResolveResult(false, reason = "مسار فارغ بعد التطبيع")

        val root = try {
            workspaceRoot.canonicalFile
        } catch (t: Throwable) {
            return ResolveResult(false, reason = "تعذّر حل مجلد workspace: ${t.message}")
        }
        val candidate = File(root, rel)
        val canonical = try {
            candidate.canonicalFile
        } catch (t: Throwable) {
            return ResolveResult(false, reason = "تعذّر حل canonical للمسار: ${t.message}")
        }
        val rootPrefix = root.path + File.separator
        if (!canonical.path.startsWith(rootPrefix)) {
            return ResolveResult(false, reason = "المسار يخرج عن /workspace (بعد canonical) — مرفوض")
        }
        if (!canonical.isFile) {
            return ResolveResult(false, reason = "الملف غير موجود داخل /workspace: $rel")
        }
        if (canonical.length() > MAX_EXPORT_BYTES) {
            return ResolveResult(false, reason = "الملف أكبر من ${MAX_EXPORT_BYTES / (1024 * 1024)}MB")
        }
        val ext = canonical.name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty() || ext !in ALLOWED_EXTENSIONS) {
            return ResolveResult(false, reason = "امتداد غير مسموح للتصدير: «$ext» (المسموح: ${ALLOWED_EXTENSIONS.sorted().joinToString(", ")})")
        }
        val relFromRoot = canonical.relativeTo(root).path.replace('\\', '/')
        return ResolveResult(true, canonical, relFromRoot)
    }

    /** اسم ملف تصدير آمن (بلا مسارات · بلا محارف تحكم · بامتداد مسموح فقط). */
    fun sanitizeDestFilename(raw: String, fallbackExt: String = "txt"): String {
        var name = raw.trim().substringAfterLast('/').substringAfterLast('\\')
        name = name.filter { c -> c.isLetterOrDigit() || c in "._- " || (c.code in 0x0600..0x06FF) }
            .replace(Regex("\\s+"), "_")
            .trim('.', '_', ' ')
        if (name.isEmpty() || name == "." || name == "..") {
            name = "sandbox_output"
        }
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty() || ext !in ALLOWED_EXTENSIONS) {
            val safeExt = fallbackExt.lowercase(Locale.US).takeIf { it in ALLOWED_EXTENSIONS } ?: "txt"
            name = if (ext.isEmpty()) "$name.$safeExt" else name.replace(".$ext", ".$safeExt")
        }
        if (name.length > MAX_FILENAME_CHARS) {
            val finalExt = name.substringAfterLast('.', "txt")
            val baseBudget = (MAX_FILENAME_CHARS - finalExt.length - 1).coerceAtLeast(8)
            name = name.substringBeforeLast('.').take(baseBudget).trimEnd('.', '_') + "." + finalExt
        }
        return name
    }

    fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "xls" -> "application/vnd.ms-excel"
        "xlsm" -> "application/vnd.ms-excel.sheet.macroEnabled.12"
        "csv", "tsv" -> "text/csv"
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        "zip" -> "application/zip"
        "html" -> "text/html"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "md", "txt", "log" -> "text/plain"
        else -> "application/octet-stream"
    }
}
