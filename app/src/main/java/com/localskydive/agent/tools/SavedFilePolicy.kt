package com.localskydive.agent.tools

import java.net.URLDecoder

/**
 * قرارات نقية (بلا Android) لملفات `Downloads/LocalSkydive/`: نوع الملف، MIME، وطريقة الكتابة.
 *
 * القوائم (txt/csv/md…) تُكتب سطراً سطراً بلا تكرار، أما المستندات/الكود (html/css/js…) فتُكتب حرفياً:
 * حذف المسافات أو الأسطر المكررة مثل `}` و`</div>` يكسرها.
 */
object SavedFilePolicy {

    const val MIME_HTML = "text/html"

    /** MediaStore لا يضيف لاحقة لهذا النوع، بعكس text/plain الذي يحوّل a.html إلى a.html.txt. */
    const val MIME_UNKNOWN = "application/octet-stream"

    private const val PUBLIC_FOLDER = "LocalSkydive"

    private val documentExtensions = setOf(
        "html", "htm", "xhtml", "css", "js", "mjs", "ts", "jsx", "tsx", "svg", "xml", "json",
        "yaml", "yml", "py", "kt", "java", "c", "cpp", "h", "sh", "ps1", "sql", "php", "rb", "go", "rs"
    )

    private val fullHtmlStart = Regex("""^\s*(?:<!--.*?-->\s*)*<(?:!doctype|html)\b""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun extensionOf(filename: String): String = filename.substringAfterLast('.', "").trim().lowercase()

    fun isHtml(filename: String): Boolean = extensionOf(filename) in setOf("html", "htm")

    fun isDocument(filename: String): Boolean = extensionOf(filename) in documentExtensions

    /** [systemLookup] = MimeTypeMap على الجهاز، حتى يطابق النوع اللاحقة التي يتوقعها MediaStore. */
    fun mimeFor(filename: String, systemLookup: (String) -> String? = { null }): String =
        when (val ext = extensionOf(filename)) {
            "html", "htm" -> MIME_HTML
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "csv" -> "text/csv"
            "json" -> "application/json"
            "md" -> "text/markdown"
            "txt" -> "text/plain"
            else -> systemLookup(ext) ?: MIME_UNKNOWN
        }

    /** إلحاق فقط لو طلبه النموذج، والملف بدأ في هذه التشغيلة، والمحتوى ليس صفحة HTML كاملة جديدة. */
    fun shouldAppendDocument(requestedAppend: Boolean, startedThisRun: Boolean, content: String): Boolean =
        requestedAppend && startedThisRun && !fullHtmlStart.containsMatchIn(content)

    /**
     * اسم الملف إذا كان [uri] يشير إلى ملف داخل مجلدنا (`file:///…/LocalSkydive/a.html` أو
     * `Downloads/LocalSkydive/a.html` أو `a.html` فقط)، وإلا null.
     */
    fun savedFileNameFromUri(uri: String): String? {
        val clean = uri.trim()
        val isFileUri = clean.startsWith("file:", ignoreCase = true)
        if (!isFileUri && clean.contains(':')) return null
        val rawPath = if (isFileUri) clean.substring(5).substringBefore('?').substringBefore('#') else clean
        val path = if (isFileUri) {
            try {
                URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
            } catch (_: IllegalArgumentException) {
                rawPath
            }
        } else rawPath
        val parts = path.split('/').filter { it.isNotBlank() }
        val name = parts.lastOrNull() ?: return null
        if (name == ".." || extensionOf(name).isBlank()) return null
        if (parts.size == 1) return if (isDocument(name) || extensionOf(name) in setOf("txt", "csv", "md", "png", "jpg", "jpeg", "webp", "gif", "pdf", "xlsx", "docx")) name else null
        return if (parts[parts.size - 2].equals(PUBLIC_FOLDER, ignoreCase = true)) name else null
    }
}
