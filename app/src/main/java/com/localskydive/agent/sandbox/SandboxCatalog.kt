package com.localskydive.agent.sandbox

import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Thinking Brain v3 — Level 3 (5.2): كتالوج حِزم الساندبوكس (نقي · JVM-testable).
 *
 * التصميم:
 *  - **لا rootfs تارفولات داخل الـAPK.** التنزيل عند الطلب HTTPS مع `.part` قابل للاستكمال
 *    وتحقّق SHA-256 إلزامي قبل الفك (نفس نمط OcrModelDownloadManager).
 *  - `rootfs` = Alpine Linux 3.20.10 aarch64 minirootfs (Python 3.12 متاح في مستودعات 3.20)
 *    برابط رسمي + تجزئة SHA-256 مثبّتة من ملف `.sha256` الرسمي.
 *  - Pack 1 (`python-data-pack`) + Pack 2 (`dev-harness-pack`): **وصفة تثبيت داخل PRoot**
 *    (apk ثم pip عبر الإنترنت) بدل تارفولات مستضافة — لا نستضيف بايتات ثالثة ولا ننفخ الـAPK.
 */
enum class SandboxArtifactKind { ROOTFS_TARBALL, PYTHON_PACK_RECIPE, DEV_PACK_RECIPE }

data class SandboxArtifact(
    val id: String,
    val displayNameAr: String,
    val fileName: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    val approxSizeLabel: String,
    val kind: SandboxArtifactKind,
    val extractSubdir: String = ""
)

data class SandboxPack(
    val id: String,
    val displayNameAr: String,
    val descriptionAr: String,
    val approxSizeLabel: String,
    val kind: SandboxArtifactKind,
    /** خطوات التثبيت داخل PRoot (apk/pip) — للـpacks فقط، تُنفَّذ عبر [ProotSandboxRunner]. */
    val recipeSteps: List<String> = emptyList(),
    /** أوامر التحقق بعد التثبيت (تُنفَّذ داخل PRoot وتُتوقع ناتج 0). */
    val verifyCommand: String = "",
    val isDefault: Boolean = false,
    val requiresNetwork: Boolean = true
)

object SandboxCatalog {
    const val ROOTFS_SUBDIR = "rootfs"
    const val ALPINE_VERSION = "3.20.10"
    const val PYTHON_VERSION_LABEL = "Python 3.12"
    const val ROOTFS_ID = "alpine-minirootfs-3.20.10-aarch64"
    const val PACK_PYTHON_DATA = "python-data-pack"
    const val PACK_DEV_HARNESS = "dev-harness-pack"

    /** هوستات HTTPS موثوقة فقط للتنزيل (أي رابط خارجها يُرفض قبل أي اتصال). */
    val TRUSTED_HOSTS: List<String> = listOf(
        "dl-cdn.alpinelinux.org"
    )

    /** بايثون + كل الحِزم المطلوبة في Pack 1 (apk لبايثون/pip ثم pip wheels). */
    val PYTHON_DATA_PACKAGES: List<String> = listOf(
        "openpyxl", "xlsxwriter", "pypdf", "python-docx", "pillow",
        "beautifulsoup4", "markdown", "tabulate", "requests"
    )

    /** Rootfs الرسمي — التجزئة والحجم مقتبسان من ملف `.sha256` الرسمي (تحقّق 2026-12-26). */
    val ROOTFS_TARBALL = SandboxArtifact(
        id = ROOTFS_ID,
        displayNameAr = "Alpine Linux $ALPINE_VERSION (aarch64 · minirootfs)",
        fileName = "alpine-minirootfs-$ALPINE_VERSION-aarch64.tar.gz",
        url = "https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/aarch64/alpine-minirootfs-$ALPINE_VERSION-aarch64.tar.gz",
        sha256 = "61ac877fdbcee6914731bc22a4ed5668ea3470f201f97a7078931c48b71bbeec",
        sizeBytes = 3_952_266L,
        approxSizeLabel = "~3.8 MB",
        kind = SandboxArtifactKind.ROOTFS_TARBALL,
        extractSubdir = ROOTFS_SUBDIR
    )

    val PYTHON_PACK = SandboxPack(
        id = PACK_PYTHON_DATA,
        displayNameAr = "حزمة Python للبيانات ($PYTHON_VERSION_LABEL)",
        descriptionAr = "Alpine $ALPINE_VERSION + Python 3.12 + openpyxl · xlsxwriter · pypdf · python-docx · " +
            "pillow · beautifulsoup4 · markdown · tabulate · requests — تبني ملفات Excel عربية/إنجليزية، " +
            "تدمج وتقسّم PDF، تعالج صوراً، وتحوّل JSON/CSV.",
        approxSizeLabel = "~65–120 MB",
        kind = SandboxArtifactKind.PYTHON_PACK_RECIPE,
        recipeSteps = listOf(
            "apk add --no-cache ca-certificates python3 py3-pip py3-pillow py3-lxml py3-requests py3-beautifulsoup4 py3-openpyxl py3-markdown py3-tabulate",
            "python3 -m pip install --no-cache-dir --break-system-packages xlsxwriter pypdf python-docx"
        ),
        verifyCommand = "python3 --version && python3 -c \"import openpyxl, xlsxwriter, pypdf, docx, PIL, bs4, markdown, tabulate, requests; print('PYTHON_DATA_PACK_OK')\"",
        isDefault = true,
        requiresNetwork = true
    )

    val DEV_HARNESS_PACK = SandboxPack(
        id = PACK_DEV_HARNESS,
        displayNameAr = "حزمة المطوّر والحارنس (Node LTS + npm + Git)",
        descriptionAr = "Node.js LTS + npm + git داخل نفس الـrootfs — لدعم CLI harness (DeepSeek Harness " +
            "`dsh --profile headless` أو أي CLI آخر) عبر delegate_harness. اختيارية.",
        approxSizeLabel = "~150 MB",
        kind = SandboxArtifactKind.DEV_PACK_RECIPE,
        recipeSteps = listOf(
            "apk add --no-cache nodejs npm git"
        ),
        verifyCommand = "node --version && npm --version && git --version",
        isDefault = false,
        requiresNetwork = true
    )

    fun packs(): List<SandboxPack> = listOf(PYTHON_PACK, DEV_HARNESS_PACK)

    fun packById(id: String): SandboxPack? = packs().firstOrNull { it.id == id.trim() }

    fun rootfsArtifacts(): List<SandboxArtifact> = listOf(ROOTFS_TARBALL)

    fun allArtifacts(): List<SandboxArtifact> = listOf(ROOTFS_TARBALL)

    // ==================== الأمان والتحقق ====================

    /** رابط https فقط على مضيف موثوق (قائمة مغلقة). */
    fun isTrustedUrl(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("https://", ignoreCase = true)) return false
        val rest = u.substring("https://".length)
        val host = rest.substringBefore('/').substringBefore('?').substringBefore(':').lowercase(Locale.US)
        if (host.isEmpty() || host.contains('@')) return false
        return TRUSTED_HOSTS.any { trusted -> host == trusted || host.endsWith(".$trusted") }
    }

    /** تحقق من تجزئة: 64 خانة hex صغيرة فقط (يقبل مسافات/سطر جديد حولها). */
    fun normalizeSha256(raw: String): String? {
        val hex = raw.trim().lowercase(Locale.US).split(' ', '\n', '\t').firstOrNull()?.trim().orEmpty()
        if (hex.length != 64) return null
        if (hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return hex
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        val expected = normalizeSha256(expectedHex) ?: return false
        if (!file.isFile) return false
        return try {
            sha256Hex(file) == expected
        } catch (_: Throwable) {
            false
        }
    }

    /** تحقق كامل من عنصر كتالوج: URL موثوق + تجزئة صالحة + حجم موجب. */
    fun validateArtifact(a: SandboxArtifact): String? = when {
        !isTrustedUrl(a.url) -> "رابط غير موثوق: ${a.url}"
        normalizeSha256(a.sha256) == null -> "تجزئة SHA-256 غير صالحة للعنصر ${a.id}"
        a.sizeBytes <= 0L -> "حجم غير صالح للعنصر ${a.id}"
        a.fileName.contains('/') || a.fileName.contains("..") -> "اسم ملف غير آمن للعنصر ${a.id}"
        else -> null
    }
}
