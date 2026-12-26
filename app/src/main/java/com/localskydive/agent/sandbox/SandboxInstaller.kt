package com.localskydive.agent.sandbox

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SandboxInstallState(
    val isBusy: Boolean = false,
    val packId: String = "",
    val stageText: String = "جاهز",
    val progressPercent: Int = 0,
    val downloadedMb: Double = 0.0,
    val totalMb: Double = 0.0,
    val detailText: String = "",
    val errorText: String = ""
)

/**
 * Thinking Brain v3 — Level 3 (5.2): منزّل/منصّب حِزم الساندبوكس عند الطلب (بلا أي rootfs داخل الـAPK).
 *
 *  - تنزيل HTTPS من مضيف موثوق فقط ([SandboxCatalog.isTrustedUrl]) بملف `.part` قابل للاستكمال
 *    (Range) + تحقق SHA-256 إلزامي قبل الفك (نفس نمط OcrModelDownloadManager).
 *  - فكّ Alpine minirootfs داخل `filesDir/sandbox/rootfs/` عبر [SandboxTarExtractor] (مقاوم tar-slip).
 *  - تشغيل وصفة الـpack داخل PRoot (`apk add` ثم `pip install`) + أمر تحقق، ثم كتابة علامة
 *    `.installed_<packId>.json` — لا تثبيت صامت بلا تحقق.
 */
object SandboxInstaller {

    private const val TAG = "🐧 [Sandbox]"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow(SandboxInstallState())
    val state: StateFlow<SandboxInstallState> = _state.asStateFlow()

    // ==================== مسارات وعلامات ====================

    fun sandboxDir(context: Context): File = File(context.filesDir, "sandbox").also { if (!it.exists()) it.mkdirs() }
    fun rootfsDir(context: Context): File = File(sandboxDir(context), SandboxCatalog.ROOTFS_SUBDIR)
    fun markerFile(context: Context, packId: String): File =
        File(sandboxDir(context), ".installed_${packId.replace(Regex("[^a-z0-9_-]"), "_")}.json")

    fun isPackInstalled(context: Context, packId: String): Boolean = markerFile(context, packId).isFile

    fun installedPackIds(context: Context): List<String> =
        SandboxCatalog.packs().filter { isPackInstalled(context, it.id) }.map { it.id }

    fun isRootfsInstalled(context: Context): Boolean {
        val root = rootfsDir(context)
        return File(root, "bin/busybox").isFile || File(root, "bin/sh").isFile || File(root, "usr/bin/env").isFile
    }

    // ==================== تثبيت ====================

    fun startInstall(context: Context, packId: String, onFinished: (() -> Unit)? = null) {
        val pack = SandboxCatalog.packById(packId) ?: run {
            _state.value = SandboxInstallState(errorText = "باك غير معروف: $packId")
            return
        }
        if (_state.value.isBusy) return
        val appCtx = context.applicationContext
        activeJob = scope.launch {
            _state.value = SandboxInstallState(
                isBusy = true, packId = pack.id, stageText = "بدء تثبيت ${pack.displayNameAr}…", progressPercent = 0
            )
            try {
                val runner = ProotSandboxRunner(appCtx)
                if (!runner.prootBinariesPresent()) {
                    throw IllegalStateException(
                        "PRoot native غير مبني (libproot_bin.so غير موجود) — ثبّت NDK/CMake وابنِ الطبقة الأصلية " +
                            "(app/src/main/cpp/README_SANDBOX_NATIVE.md) ثم أعد المحاولة."
                    )
                }

                // 1) rootfs
                if (!isRootfsInstalled(appCtx)) {
                    installRootfs(appCtx)
                } else {
                    updateStage("rootfs جاهز", 15)
                }

                // 2) وصفة الـpack
                val steps = pack.recipeSteps
                for ((idx, step) in steps.withIndex()) {
                    updateStage("(${idx + 1}/${steps.size}) ${step.take(60)}…", 20 + (60 * idx) / steps.size.coerceAtLeast(1))
                    val res = runner.runTrustedRecipeStep(step, label = "recipe:${pack.id}:$idx")
                    if (!res.ok) {
                        val err = (res.stderr.ifBlank { res.error }).take(400)
                        throw IllegalStateException("فشل تثبيت ${pack.id} في الخطوة ${idx + 1}: $err")
                    }
                }

                // 3) تحقق
                if (pack.verifyCommand.isNotBlank()) {
                    updateStage("تحقق من ${pack.id}…", 90)
                    val verify = runner.runTrustedRecipeStep(pack.verifyCommand, label = "verify:${pack.id}")
                    if (!verify.ok) {
                        throw IllegalStateException("فشل التحقق من ${pack.id}: ${(verify.stderr.ifBlank { verify.error }).take(300)}")
                    }
                }

                // 4) علامة التثبيت
                val marker = markerFile(appCtx, pack.id)
                marker.writeText(
                    "{\"packId\":\"${pack.id}\",\"installedAtMs\":${System.currentTimeMillis()},\"alpine\":\"${SandboxCatalog.ALPINE_VERSION}\"}",
                    Charsets.UTF_8
                )
                updateStage("اكتمل تثبيت ${pack.displayNameAr} ✅", 100)
                _state.value = _state.value.copy(
                    isBusy = false, progressPercent = 100, stageText = "اكتمل تثبيت ${pack.displayNameAr} ✅",
                    detailText = "المسار: ${sandboxDir(appCtx).absolutePath}"
                )
                safeLog("$TAG تم تثبيت الحزمة ${pack.id}")
                onFinished?.invoke()
            } catch (_: CancellationException) {
                _state.value = _state.value.copy(isBusy = false, stageText = "أُلغي التثبيت (يمكن استئناف التنزيل من نفس النقطة).")
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isBusy = false, errorText = "فشل تثبيت ${pack.displayNameAr}: ${e.message ?: e.javaClass.simpleName}"
                )
                safeLog("$TAG فشل تثبيت ${pack.id}: ${e.message}")
            }
        }
    }

    private fun updateStage(stage: String, percent: Int) {
        _state.value = _state.value.copy(isBusy = true, stageText = stage, progressPercent = percent.coerceIn(0, 100))
    }

    private suspend fun installRootfs(appCtx: Context) {
        val artifact = SandboxCatalog.ROOTFS_TARBALL
        SandboxCatalog.validateArtifact(artifact)?.let { throw IllegalStateException(it) }
        val dir = sandboxDir(appCtx)
        val dest = File(dir, artifact.fileName)
        val part = File(dir, artifact.fileName + ".part")

        if (dest.isFile && SandboxCatalog.verifySha256(dest, artifact.sha256)) {
            updateStage("rootfs منزّل ومتحقق — جاري الفك…", 8)
        } else {
            downloadResumable(artifact, part, dest)
        }

        updateStage("فكّ rootfs (Alpine ${SandboxCatalog.ALPINE_VERSION})…", 10)
        val root = rootfsDir(appCtx)
        if (root.exists()) root.deleteRecursively()
        if (!root.exists()) root.mkdirs()
        val report = SandboxTarExtractor.extractTarGz(dest, root)
        configureRootfsNetworkAndRepos(root)
        safeLog("$TAG فُكّ rootfs: ملفات=${report.files} مجلدات=${report.dirs} روابط=${report.symlinks} متجاوَز=${report.skipped}")
        // حذف التارفول بعد الفك الناجح (توفير مساحة)
        runCatching { dest.delete() }
        updateStage("rootfs جاهز (${report.files} ملف)", 18)
    }

    /**
     * يهيّئ DNS ومستودعات Alpine داخل الـrootfs:
     * على أندرويد لا يوجد /etc/resolv.conf على المضيف وتأتي Alpine minirootfs بملف فارغ،
     * لذلك نكتب nameservers عامة صالحة لـ apk/pip + نضمن تفعيل main و community.
     */
    private fun configureRootfsNetworkAndRepos(root: File) {
        val etcDir = File(root, "etc").apply { mkdirs() }
        runCatching {
            File(etcDir, "resolv.conf").writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", Charsets.UTF_8)
        }
        runCatching {
            val hosts = File(etcDir, "hosts")
            if (!hosts.isFile || hosts.length() == 0L) {
                hosts.writeText("127.0.0.1 localhost\n::1 localhost\n", Charsets.UTF_8)
            }
        }
        runCatching {
            val apkDir = File(etcDir, "apk").apply { mkdirs() }
            val repos = File(apkDir, "repositories")
            repos.writeText(
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/main\n" +
                    "https://dl-cdn.alpinelinux.org/alpine/v3.20/community\n",
                Charsets.UTF_8
            )
        }
    }

    private fun downloadResumable(artifact: SandboxArtifact, partFile: File, destFile: File) {
        if (!SandboxCatalog.isTrustedUrl(artifact.url)) {
            throw IllegalStateException("رابط تنزيل غير موثوق: ${artifact.url}")
        }
        var existing = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder().url(artifact.url)
        if (existing > 0L) reqBuilder.header("Range", "bytes=$existing-")

        val totalMb = if (artifact.sizeBytes > 0) artifact.sizeBytes / (1024.0 * 1024.0) else 0.0
        _state.value = _state.value.copy(
            isBusy = true, stageText = "تنزيل ${artifact.fileName}…",
            downloadedMb = existing / (1024.0 * 1024.0), totalMb = totalMb,
            detailText = "جاري الاتصال بـ ${artifact.url.substringAfter("://").substringBefore('/')}"
        )

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                // الـ.part كامل أصلاً
            } else {
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} من ${artifact.url.substringAfter("://").substringBefore('/')}")
                val resume = resp.code == 206
                if (!resume && existing > 0L) existing = 0L
                val body = resp.body ?: throw IllegalStateException("استجابة فارغة من السيرفر")
                val contentLen = body.contentLength()
                val totalBytes = if (contentLen > 0) existing + contentLen else artifact.sizeBytes

                var downloaded = existing
                val buffer = ByteArray(128 * 1024)
                var lastUpdate = 0L
                val startTime = System.currentTimeMillis()
                val startBytes = downloaded
                body.byteStream().use { input ->
                    FileOutputStream(partFile, resume).use { output ->
                        while (true) {
                            if (!scope.isActive || activeJob?.isCancelled == true) {
                                throw CancellationException("cancelled")
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 220L) {
                                lastUpdate = now
                                val pct = if (totalBytes > 0) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                                val elapsed = ((now - startTime).coerceAtLeast(1L)) / 1000.0
                                val speed = ((downloaded - startBytes) / (1024.0 * 1024.0)) / elapsed
                                val dlMb = downloaded / (1024.0 * 1024.0)
                                val totMb = if (totalBytes > 0) totalBytes / (1024.0 * 1024.0) else 0.0
                                _state.value = _state.value.copy(
                                    downloadedMb = dlMb, totalMb = totMb, progressPercent = pct,
                                    detailText = String.format(Locale.US, "%.1f / %.1f MB · %.1f MB/s (%d%%)", dlMb, totMb, speed, pct)
                                )
                            }
                        }
                        output.flush()
                    }
                }
            }
        }

        if (!SandboxCatalog.verifySha256(partFile, artifact.sha256)) {
            runCatching { partFile.delete() }
            throw IllegalStateException("فشل تحقق SHA-256 للملف ${artifact.fileName} — أُعيد التنزيل من الصفر")
        }
        if (destFile.exists()) destFile.delete()
        if (!partFile.renameTo(destFile)) {
            throw IllegalStateException("تعذّر حفظ الملف ${destFile.name}")
        }
        _state.value = _state.value.copy(detailText = "تحقق SHA-256 ✅ ${artifact.fileName}")
    }

    // ==================== إلغاء / حذف / إصلاح ====================

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _state.value = _state.value.copy(isBusy = false, stageText = "أُلغي (التنزيل يُستكمل من نفس النقطة عند العودة).")
    }

    fun deletePack(context: Context, packId: String) {
        val appCtx = context.applicationContext
        if (_state.value.isBusy && _state.value.packId == packId) cancel()
        runCatching { markerFile(appCtx, packId).delete() }
        if (packId == SandboxCatalog.PACK_PYTHON_DATA) {
            // Python pack = rootfs + python: حذفها يعني حذف الـrootfs كاملاً
            runCatching { rootfsDir(appCtx).deleteRecursively() }
            runCatching { File(sandboxDir(appCtx), SandboxCatalog.ROOTFS_TARBALL.fileName).delete() }
            runCatching { File(sandboxDir(appCtx), SandboxCatalog.ROOTFS_TARBALL.fileName + ".part").delete() }
            // حزمة المطور تعتمد على نفس الـrootfs → علامتها تصبح لاغية
            runCatching { markerFile(appCtx, SandboxCatalog.PACK_DEV_HARNESS).delete() }
        }
        _state.value = SandboxInstallState(
            isBusy = false,
            packId = packId,
            stageText = "تم حذف الحزمة $packId."
        )
        safeLog("$TAG حُذفت الحزمة $packId")
    }

    fun repair(context: Context, packId: String) {
        val appCtx = context.applicationContext
        val pack = SandboxCatalog.packById(packId) ?: return
        if (_state.value.isBusy) return
        // إصلاح = إعادة تشغيل الوصفة بعد التحقق؛ إن كان rootfs ناقصاً يُعاد تثبيته.
        runCatching { markerFile(appCtx, packId).delete() }
        startInstall(appCtx, pack.id)
    }

    fun clearWorkspace(context: Context) {
        val ws = File(sandboxDir(context), "workspace")
        if (!ws.isDirectory) return
        ws.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        safeLog("$TAG مُسح /workspace")
    }

    fun cancelAll() {
        cancel()
    }

    private fun safeLog(line: String) {
        try {
            com.localskydive.agent.engine.AgentOrchestrator.logEvent(line)
        } catch (_: Throwable) {
        }
    }
}
