package com.localskydive.agent.sandbox

import android.content.Context
import android.os.Environment
import com.localskydive.agent.config.AgentPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Thinking Brain v3 — Level 3 (5.3): مشغّل الساندبوكس (PRoot ARM64) — يبني الوسائط ويشغّل
 * python3/‏/bin/sh داخل الـrootfs داخل مجموعة عملية قابلة للقتل بمهلة.
 *
 * كل بناء الوسائط/البيئة/الربط في [ProotRunnerCore] النقي (يُختبر في SandboxEngineLevel3Test):
 *  - `proot --link2symlink -0 -r <rootfs> -b <ws>:/workspace -b <tmp>:/tmp [-b <dl>:/downloads]
 *     -b /dev -b /dev/urandom:/dev/random -b /proc -w /workspace /usr/bin/env -i K=V … <cmd>`
 *  - لا يُمرَّر أي مفتاح API (DEEPSEEK_API_KEY/OPENAI_API_KEY/…) — البيئة تُبنى من الصفر.
 *  - `PROOT_NO_SECCOMP=1` إلزامي على Snapdragon 8 Elite / Android 16-17.
 */
data class SandboxRunResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
    val durationMs: Long,
    val commandLabel: String = "",
    val createdFiles: List<String> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
    val error: String = ""
) {
    val ok: Boolean get() = error.isEmpty() && exitCode == 0 && !timedOut

    /** سطر ملخص + المخرجات بصيغة موجّهة للنموذج (تُقتطع لـ ≤14,000 حرف). */
    fun formatForModel(maxChars: Int = SandboxCommandPolicy.MAX_MODEL_CHARS): String {
        if (error.isNotEmpty()) return "Sandbox error: $error"
        val sb = StringBuilder()
        sb.append("Sandbox run: ").append(commandLabel.ifBlank { "command" }).append('\n')
        sb.append("exit_code=").append(exitCode)
            .append(" · time_ms=").append(durationMs)
            .append(" · timed_out=").append(if (timedOut) "yes" else "no")
            .append(" · output_truncated=").append(if (truncated) "yes" else "no")
            .append('\n')
        if (createdFiles.isNotEmpty()) sb.append("files_created: ").append(createdFiles.joinToString(", ")).append('\n')
        if (modifiedFiles.isNotEmpty()) sb.append("files_modified: ").append(modifiedFiles.joinToString(", ")).append('\n')
        sb.append("--- stdout ---\n").append(stdout.take(SandboxCommandPolicy.MAX_STREAM_CHARS)).append('\n')
        sb.append("--- stderr ---\n").append(stderr.take(SandboxCommandPolicy.MAX_STREAM_CHARS))
        return SandboxCommandPolicy.truncateForModel(sb.toString(), maxChars)
    }
}

/** بيانات التشخيص لعرض الشارات في SandboxStudioActivity. */
data class SandboxHealth(
    val prootBinaryPresent: Boolean = false,
    val prootLoaderPresent: Boolean = false,
    val pocketSpawnNative: Boolean = false,
    val rootfsInstalled: Boolean = false,
    val pythonDataPackInstalled: Boolean = false,
    val devHarnessPackInstalled: Boolean = false,
    val pythonVersion: String = "",
    val diskUsageBytes: Long = 0L,
    val detailAr: String = ""
)

/** بنّاء وسائط PRoot النقي (JVM-testable — بلا أي تبعية أندرويد). */
object ProotRunnerCore {
    const val GUEST_WORKDIR = "/workspace"

    /**
     * يبني argv كامل لتنفيذ أمر داخل PRoot.
     * ترتيب: proot [--link2symlink] [-0] -r rootfs -b host:guest… -w workdir /usr/bin/env -i K=V… cmd…
     */
    fun buildArgv(
        prootBin: String,
        rootfsDir: String,
        binds: List<SandboxBindSpec>,
        workDir: String,
        env: Map<String, String>,
        command: List<String>,
        fakeRoot: Boolean = true,
        link2Symlink: Boolean = true
    ): List<String> {
        require(prootBin.isNotBlank()) { "prootBin مطلوب" }
        require(rootfsDir.isNotBlank()) { "rootfsDir مطلوب" }
        require(command.isNotEmpty()) { "command مطلوب" }
        val args = ArrayList<String>(32)
        args.add(prootBin)
        if (link2Symlink) args.add("--link2symlink")
        if (fakeRoot) args.add("-0")
        args.add("-r")
        args.add(rootfsDir)
        for (b in binds) {
            args.add("-b")
            args.add("${b.hostPath}:${b.guestPath}")
        }
        args.add("-w")
        args.add(workDir)
        args.add("/usr/bin/env")
        args.add("-i")
        for ((k, v) in env.toSortedMap()) args.add("$k=$v")
        args.addAll(command)
        return args
    }

    fun buildShellArgv(
        prootBin: String,
        rootfsDir: String,
        binds: List<SandboxBindSpec>,
        env: Map<String, String>,
        shellCommand: String
    ): List<String> = buildArgv(
        prootBin = prootBin,
        rootfsDir = rootfsDir,
        binds = binds,
        workDir = GUEST_WORKDIR,
        env = env,
        command = listOf("/bin/sh", "-c", shellCommand)
    )

    fun buildPythonArgv(
        prootBin: String,
        rootfsDir: String,
        binds: List<SandboxBindSpec>,
        env: Map<String, String>,
        pythonArgs: List<String>
    ): List<String> = buildArgv(
        prootBin = prootBin,
        rootfsDir = rootfsDir,
        binds = binds,
        workDir = GUEST_WORKDIR,
        env = env,
        command = listOf("python3") + pythonArgs
    )

    /** بيئة عملية proot نفسها على المضيف (لا تحتوي أي سر ولا تُورَث من التطبيق). */
    fun hostEnv(tmpDir: String, prootLoaderPath: String?, nativeLibDir: String? = null): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["PATH"] = "/system/bin:/system/xbin:/vendor/bin"
        env["HOME"] = tmpDir
        env["TMPDIR"] = tmpDir
        env["PROOT_NO_SECCOMP"] = "1"
        env["PROOT_TMP_DIR"] = tmpDir
        if (!prootLoaderPath.isNullOrBlank()) env["PROOT_LOADER"] = prootLoaderPath
        if (!nativeLibDir.isNullOrBlank()) env["LD_LIBRARY_PATH"] = nativeLibDir
        return env
    }
}

/** لقطة طوابع ملفات /workspace لمعرفة الجديد/المعدّل بعد أي خطوة. */
class WorkspaceSnapshot private constructor(
    private val stamps: Map<String, Stamp>
) {
    data class Stamp(val lastModified: Long, val length: Long)

    data class Diff(val created: List<String>, val modified: List<String>)

    companion object {
        const val MAX_FILES = 4_000
        private const val STEP_PREFIX = "_agent_step_"

        fun capture(root: File): WorkspaceSnapshot {
            val map = LinkedHashMap<String, Stamp>()
            if (!root.isDirectory) return WorkspaceSnapshot(map)
            val stack = ArrayDeque<File>()
            stack.add(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < MAX_FILES) {
                val dir = stack.removeFirst()
                val children = dir.listFiles() ?: continue
                for (f in children) {
                    visited++
                    if (f.isDirectory) {
                        stack.add(f)
                        continue
                    }
                    val rel = f.relativeTo(root).path.replace('\\', '/')
                    map[rel] = Stamp(f.lastModified(), f.length())
                }
            }
            return WorkspaceSnapshot(map)
        }

        fun diff(before: WorkspaceSnapshot, root: File): Diff {
            val after = capture(root).stamps
            val created = ArrayList<String>()
            val modified = ArrayList<String>()
            for ((rel, stamp) in after) {
                if (rel.startsWith(STEP_PREFIX) || rel.substringAfterLast('/').startsWith(STEP_PREFIX)) continue
                val old = before.stamps[rel]
                if (old == null) created.add(rel)
                else if (old != stamp) modified.add(rel)
            }
            created.sort()
            modified.sort()
            return Diff(created, modified)
        }
    }
}

class ProotSandboxRunner(context: Context) {

    private val appCtx: Context = context.applicationContext
    private val prefs: AgentPreferences = AgentPreferences(appCtx)

    // ==================== المسارات ====================

    fun sandboxRoot(): File = File(appCtx.filesDir, "sandbox").also { if (!it.exists()) it.mkdirs() }
    fun rootfsDir(): File = File(sandboxRoot(), SandboxCatalog.ROOTFS_SUBDIR)
    fun workspaceDir(): File = File(sandboxRoot(), "workspace").also { if (!it.exists()) it.mkdirs() }
    fun packsDir(): File = File(sandboxRoot(), "packs").also { if (!it.exists()) it.mkdirs() }
    fun downloadsHostDir(): File = File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_DOWNLOADS)
    fun tmpDir(): File = File(appCtx.cacheDir, "sandbox_tmp").also { if (!it.exists()) it.mkdirs() }

    fun nativeLibDir(): String = appCtx.applicationInfo.nativeLibraryDir
    fun prootBin(): File = File(nativeLibDir(), "libproot_bin.so")
    fun prootLoader(): File = File(nativeLibDir(), "libproot_loader.so")

    fun appDataDir(): String = appCtx.applicationInfo.dataDir

    /** المجلدات التي لا يجوز ربطها أو أن يكون أي bind أباً لها. */
    fun sensitiveDirs(): List<String> {
        val dataDir = appCtx.applicationInfo.dataDir
        return listOf(
            File(dataDir, "shared_prefs").absolutePath,
            File(dataDir, "databases").absolutePath,
            File(dataDir, "app_keystore").absolutePath,
            File(dataDir, "no_backup").absolutePath,
            "/data/misc/keystore",
            "/data/misc/user"
        )
    }

    fun hasAllFilesAccess(): Boolean = try {
        Environment.isExternalStorageManager()
    } catch (_: Throwable) {
        false
    }

    fun prootBinariesPresent(): Boolean = prootBin().isFile && prootBin().length() > 0L

    fun isRootfsInstalled(): Boolean {
        val root = rootfsDir()
        return File(root, "bin/busybox").isFile || File(root, "bin/sh").isFile || File(root, "usr/bin/env").isFile
    }

    fun isBaseInstalled(): Boolean = prootBinariesPresent() && isRootfsInstalled()

    fun isSandboxReady(): Boolean = isBaseInstalled() && isPythonPackInstalled()

    fun isPythonPackInstalled(): Boolean = SandboxInstaller.isPackInstalled(appCtx, SandboxCatalog.PACK_PYTHON_DATA)

    fun isDevPackInstalled(): Boolean = SandboxInstaller.isPackInstalled(appCtx, SandboxCatalog.PACK_DEV_HARNESS)

    // ==================== ربط المجلدات (whitelist) ====================

    fun currentBinds(): List<SandboxBindSpec> {
        val binds = ArrayList<SandboxBindSpec>()
        binds.addAll(
            SandboxCommandPolicy.buildBindMounts(
                workspaceHost = workspaceDir().absolutePath,
                tmpHost = tmpDir().absolutePath,
                downloadsHost = downloadsHostDir().absolutePath,
                mountDownloads = prefs.sandboxMountDownloads,
                hasAllFilesAccess = hasAllFilesAccess()
            )
        )
        binds.addAll(SandboxCommandPolicy.systemBindMounts())
        SandboxCommandPolicy.validateBinds(binds, appDataDir(), sensitiveDirs())
        return binds
    }

    // ==================== التنفيذ ====================

    private fun baseError(): String? = when {
        !prootBinariesPresent() ->
            "PRoot native binaries (libproot_bin.so) غير موجودة في nativeLibraryDir — " +
                "البناء الحالي بلا NDK (انظر app/src/main/cpp/README_SANDBOX_NATIVE.md)"
        !isRootfsInstalled() ->
            "rootfs غير منصّب — نزّل «حزمة Python للبيانات» من الأدوات ← مختبر Linux و Python"
        else -> null
    }

    /** ينفّذ عملية proot خام مع بيئة الضيف المعطاة (تُستخدم أيضاً من [SandboxInstaller]). */
    private fun runProot(
        command: List<String>,
        timeoutSec: Int,
        networkEnabled: Boolean,
        extraEnv: Map<String, String> = emptyMap(),
        label: String = ""
    ): SandboxRunResult {
        baseError()?.let { return errorResult(it, label) }
        val timeout = SandboxCommandPolicy.effectiveTimeoutSec(timeoutSec)
        val guestEnv = SandboxCommandPolicy.buildSandboxEnv(networkEnabled, extraEnv)
        val hostEnv = ProotRunnerCore.hostEnv(
            tmpDir = tmpDir().absolutePath,
            prootLoaderPath = if (prootLoader().isFile) prootLoader().absolutePath else null,
            nativeLibDir = nativeLibDir()
        )
        val binds = try {
            currentBinds()
        } catch (t: Throwable) {
            return errorResult("bind policy رفضت الإعداد: ${t.message}", label)
        }
        val argv = ProotRunnerCore.buildArgv(
            prootBin = prootBin().absolutePath,
            rootfsDir = rootfsDir().absolutePath,
            binds = binds,
            workDir = ProotRunnerCore.GUEST_WORKDIR,
            env = guestEnv,
            command = command
        )
        val out = PocketSpawn.run(
            argv = argv,
            env = hostEnv,
            hostCwd = tmpDir(),
            timeoutMs = timeout * 1000L,
            maxCaptureBytes = SandboxCommandPolicy.captureCapBytes()
        )
        return SandboxRunResult(
            exitCode = out.exitCode,
            stdout = out.stdout,
            stderr = out.stderr,
            timedOut = out.timedOut,
            truncated = out.truncated,
            durationMs = out.durationMs,
            commandLabel = label,
            error = out.error
        )
    }

    private fun errorResult(message: String, label: String): SandboxRunResult =
        SandboxRunResult(exitCode = 127, stdout = "", stderr = "", timedOut = false, truncated = false,
            durationMs = 0L, commandLabel = label, error = message)

    /**
     * 5.4 — run_python: يحفظ الكود في /workspace/_agent_step_<N>.py، يأخذ لقطة طوابع، يشغّل
     * `python3` داخل PRoot، ويعيد exit code + stdout/stderr + قائمة الملفات الجديدة/المعدّلة.
     */
    suspend fun runPython(
        code: String,
        stepIndex: Int,
        timeoutSec: Int = SandboxCommandPolicy.DEFAULT_TIMEOUT_SEC,
        networkEnabled: Boolean = prefs.sandboxNetworkEnabled
    ): SandboxRunResult = withContext(Dispatchers.IO) {
        val verdict = SandboxCommandPolicy.checkPythonCode(code)
        if (!verdict.allowed) {
            return@withContext errorResult("سياسة الساندبوكس منعت الكود: ${verdict.reason}", "run_python")
        }
        val ws = workspaceDir()
        val stepName = "_agent_step_${stepIndex.coerceAtLeast(1)}.py"
        val stepFile = File(ws, stepName)
        try {
            stepFile.writeText(code, Charsets.UTF_8)
        } catch (t: Throwable) {
            return@withContext errorResult("تعذّر حفظ السكربت /workspace/$stepName: ${t.message}", "run_python")
        }
        val before = WorkspaceSnapshot.capture(ws)
        val res = runProot(
            command = listOf("python3", "/workspace/$stepName"),
            timeoutSec = timeoutSec,
            networkEnabled = networkEnabled,
            label = "run_python step#$stepIndex"
        )
        val diff = WorkspaceSnapshot.diff(before, ws)
        res.copy(createdFiles = diff.created, modifiedFiles = diff.modified)
    }

    /**
     * 5.4 — run_linux: /bin/sh -c <command> داخل PRoot وcwd=/workspace.
     * الفحص السياسي يتم في المستدعي (SandboxCommandPolicy.checkShellCommand) قبل الوصول هنا.
     */
    suspend fun runShell(
        command: String,
        timeoutSec: Int = SandboxCommandPolicy.DEFAULT_TIMEOUT_SEC,
        networkEnabled: Boolean = prefs.sandboxNetworkEnabled
    ): SandboxRunResult = withContext(Dispatchers.IO) {
        val verdict = SandboxCommandPolicy.checkShellCommand(command, networkEnabled)
        if (!verdict.allowed) {
            return@withContext errorResult("سياسة الساندبوكس منعت الأمر: ${verdict.reason}", "run_linux")
        }
        val ws = workspaceDir()
        val before = WorkspaceSnapshot.capture(ws)
        val res = runProot(
            command = listOf("/bin/sh", "-c", command),
            timeoutSec = timeoutSec,
            networkEnabled = networkEnabled,
            label = "run_linux '${command.take(80)}'"
        )
        val diff = WorkspaceSnapshot.diff(before, ws)
        res.copy(createdFiles = diff.created, modifiedFiles = diff.modified)
    }

    /**
     * خطوات التثبيت الداخلية الموثوقة (SandboxInstaller): تتجاوز denylist لأنها أوامر apk/pip
     * مكتوبة في SandboxCatalog وتحتاج إنترنت. تُنفَّذ بسقف مهلة 120s.
     */
    suspend fun runTrustedRecipeStep(
        shellCommand: String,
        timeoutSec: Int = SandboxCommandPolicy.MAX_TIMEOUT_SEC,
        label: String = "recipe"
    ): SandboxRunResult = withContext(Dispatchers.IO) {
        runProot(
            command = listOf("/bin/sh", "-c", shellCommand),
            timeoutSec = timeoutSec,
            networkEnabled = true,
            label = label
        )
    }

    // ==================== sandbox_export jail ====================

    fun resolveWorkspacePath(srcPath: String): SandboxExportPolicy.ResolveResult =
        SandboxExportPolicy.resolveSource(workspaceDir(), srcPath)

    // ==================== صحة وتشخيص ====================

    suspend fun healthCheck(runProbe: Boolean = true): SandboxHealth = withContext(Dispatchers.IO) {
        val health = SandboxHealth(
            prootBinaryPresent = prootBinariesPresent(),
            prootLoaderPresent = prootLoader().isFile,
            pocketSpawnNative = PocketSpawn.isNativeAvailable(),
            rootfsInstalled = isRootfsInstalled(),
            pythonDataPackInstalled = isPythonPackInstalled(),
            devHarnessPackInstalled = isDevPackInstalled(),
            diskUsageBytes = diskUsageBytes()
        )
        if (runProbe && health.prootBinaryPresent && health.rootfsInstalled && health.pythonDataPackInstalled) {
            val res = runProot(
                command = listOf("python3", "--version"),
                timeoutSec = 15,
                networkEnabled = false,
                label = "health python3 --version"
            )
            val version = (res.stdout + "\n" + res.stderr).trim().lines().firstOrNull { it.contains("Python") }.orEmpty()
            return@withContext health.copy(
                pythonVersion = version,
                detailAr = if (res.ok) "✅ الساندبوكس جاهز" else "⚠️ ${(res.error.ifEmpty { res.stderr }).take(140)}"
            )
        }
        val detail = when {
            !health.prootBinaryPresent -> "⚠️ PRoot native غير مبني (لا NDK/CMake على جهاز البناء)"
            !health.rootfsInstalled -> "⚪ rootfs غير منصّب بعد"
            !health.pythonDataPackInstalled -> "⚪ حزمة Python غير منصّبة بعد"
            else -> "⚪"
        }
        health.copy(detailAr = detail)
    }

    fun diskUsageBytes(): Long = try {
        var total = 0L
        sandboxRoot().walkTopDown().maxDepth(24).forEach { f -> if (f.isFile) total += f.length() }
        total
    } catch (_: Throwable) {
        0L
    }
}

/**
 * Thinking Brain v3 — Level 3 (5.2): فحص صحة الساندبوكس — يشغّل `python3 --version` داخل PRoot
 * (تحقق من loader + bind mounts + الصلاحيات على S25 Ultra) ويعيد [SandboxHealth] للشارات.
 */
object SandboxHealthCheck {
    suspend fun run(runner: ProotSandboxRunner, runProbe: Boolean = true): SandboxHealth =
        runner.healthCheck(runProbe = runProbe)
}
