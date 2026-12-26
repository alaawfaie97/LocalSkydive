package com.localskydive.agent.sandbox

import com.localskydive.agent.engine.LocalVlmClient
import com.localskydive.agent.engine.SpeculativePlanner
import com.localskydive.agent.engine.StepReviewPolicy
import com.localskydive.agent.engine.ToolBatchPolicy
import com.localskydive.agent.engine.VlmAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

/**
 * Thinking Brain v3 — Checkpoint C (Level 3) — اختبارات JVM نقية (بلا أندرويد/جوال):
 *  1) SandboxCommandPolicy: fork bombs · /proc/<pid>/environ · rm -rf / · /etc/passwd · مسارات التطبيق الخاصة
 *     · /downloads read-only · denylist الشبكة · قصّ المهلة · تنقية البيئة (خلع DEEPSEEK_API_KEY/OPENAI_API_KEY).
 *  2) ProotRunnerCore: بناء argv/bind — لا shared_prefs/databases/raw /data أبداً · -0 · -r · -w /workspace
 *     · PROOT_NO_SECCOMP=1 · /usr/bin/env -i · بيئة مضيف بلا أسرار.
 *  3) SandboxExportPolicy: سجن canonical (رفض ../../shared_prefs/x.xml · /data/data/... · امتداد ممنوع)
 *     + sanitizeDestFilename + mime.
 *  4) SandboxCatalog: ثقة الروابط (https + مضيف مغلق) · تحقق SHA-256 (متجه معروف + ملف) · سلامة الحِزم.
 *  5) SandboxTarExtractor: فكّ tarball · بت التنفيذ · رفض tar-slip (.. و / مطلق).
 *  6) WorkspaceSnapshot: جديد/معدّل + استثناء _agent_step_*.
 *  7) LocalVlmClient: parseActionJson لـ run_python/run_linux/sandbox_export/delegate_harness.
 *  8) التوصيل: StepReviewPolicy · SpeculativePlanner · ToolBatchPolicy · AutomationPolicy.
 */
class SandboxEngineLevel3Test {

    private val client = LocalVlmClient()

    // ==================== 1) SandboxCommandPolicy ====================

    @Test
    fun commandPolicy_blocksForkBombs() {
        val classic = SandboxCommandPolicy.checkShellCommand(":(){ :|:& };:")
        assertFalse(classic.allowed)
        assertTrue(classic.ruleId.startsWith("fork_bomb"))

        val named = SandboxCommandPolicy.checkShellCommand("bomb(){ bomb|bomb& }; bomb")
        assertFalse(named.allowed)
        assertTrue(named.ruleId.startsWith("fork_bomb"))

        // أوامر عادية لا تشبه fork bomb
        assertTrue(SandboxCommandPolicy.checkShellCommand("awk '{print \$1}' /workspace/a.csv").allowed)
    }

    @Test
    fun commandPolicy_blocksProcEnvironReads() {
        for (cmd in listOf(
            "cat /proc/1/environ",
            "cat /proc/self/environ",
            "cat /proc/*/environ",
            "cat /proc/\$\$/environ",
            "tr '\\0' '\\n' < /proc/1234/environ",
            "cat /proc/\$PPID/environ"
        )) {
            val v = SandboxCommandPolicy.checkShellCommand(cmd)
            assertFalse("يجب رفض: $cmd", v.allowed)
            assertTrue("rule=${v.ruleId} للـ: $cmd", v.ruleId == "proc_environ" || v.ruleId == "proc_root_environ")
        }
        // قراءة /proc/self/status ليست environ ⇒ مسموحة
        assertTrue(SandboxCommandPolicy.checkShellCommand("cat /proc/self/status").allowed)
    }

    @Test
    fun commandPolicy_blocksRmRoot_butAllowsWorkspaceRm() {
        for (cmd in listOf("rm -rf /", "rm -fr /", "rm -rf /*", "rm -rf ~", "rm -r -f /")) {
            val v = SandboxCommandPolicy.checkShellCommand(cmd)
            assertFalse("يجب رفض: $cmd", v.allowed)
            assertTrue("rule=${v.ruleId} للـ: $cmd", v.ruleId.startsWith("rm_root"))
        }
        assertTrue(SandboxCommandPolicy.checkShellCommand("rm -rf /workspace/tmp_dir").allowed)
        assertTrue(SandboxCommandPolicy.checkShellCommand("rm -f /workspace/old.xlsx").allowed)
    }

    @Test
    fun commandPolicy_blocksEtcPasswdWrites_butAllowsReads() {
        for (cmd in listOf(
            "echo 'root::0:0::/:/bin/sh' >> /etc/passwd",
            "sed -i 's/x/y/' /etc/shadow",
            "cp /workspace/fake /etc/passwd",
            "tee /etc/sudoers < /workspace/s",
            "chmod 777 /etc/passwd",
            "printf 'x' > /etc/group"
        )) {
            val v = SandboxCommandPolicy.checkShellCommand(cmd)
            assertFalse("يجب رفض: $cmd", v.allowed)
            assertEquals("etc_passwd_write", v.ruleId)
        }
        assertTrue(SandboxCommandPolicy.checkShellCommand("cat /etc/passwd").allowed)
        assertTrue(SandboxCommandPolicy.checkShellCommand("cat /etc/os-release").allowed)
    }

    @Test
    fun commandPolicy_blocksAppPrivatePathsAndStorageHostPaths() {
        for (cmd in listOf(
            "ls /data/data/com.localskydive.agent/shared_prefs",
            "cat /data/user/0/com.localskydive.agent/databases/x.db",
            "ls /data/system",
            "cat /data/misc/keystore/.masterkey",
            "ls /storage/emulated/0/Download",
            "grep token shared_prefs/local_skydive_prefs.xml"
        )) {
            val v = SandboxCommandPolicy.checkShellCommand(cmd)
            assertFalse("يجب رفض: $cmd", v.allowed)
            assertTrue("rule=${v.ruleId} للـ: $cmd", v.ruleId == "app_private_paths" || v.ruleId == "storage_host_paths")
        }
    }

    @Test
    fun commandPolicy_downloadsReadOnly_blocksWritesAllowsReads() {
        for (cmd in listOf(
            "echo hi > /downloads/x.txt",
            "cp /workspace/a.pdf /downloads/a.pdf",
            "rm /downloads/old.txt",
            "mkdir /downloads/newdir",
            "sed -i 's/a/b/' /downloads/a.txt"
        )) {
            val v = SandboxCommandPolicy.checkShellCommand(cmd)
            assertFalse("يجب رفض الكتابة: $cmd", v.allowed)
            assertEquals("downloads_write", v.ruleId)
        }
        assertTrue(SandboxCommandPolicy.checkShellCommand("ls -la /downloads").allowed)
        assertTrue(SandboxCommandPolicy.checkShellCommand("cat /downloads/readme.txt").allowed)
    }

    @Test
    fun commandPolicy_networkToggle_blocksFetchWhenDisabled() {
        val blocked = SandboxCommandPolicy.checkShellCommand("curl https://example.com", networkEnabled = false)
        assertFalse(blocked.allowed)
        assertEquals("network_disabled", blocked.ruleId)

        val pipBlocked = SandboxCommandPolicy.checkShellCommand("pip install requests", networkEnabled = false)
        assertFalse(pipBlocked.allowed)

        val allowed = SandboxCommandPolicy.checkShellCommand("curl https://example.com", networkEnabled = true)
        assertTrue(allowed.allowed)
        assertTrue(allowed.requiresApproval) // الشل يحتاج تأكيداً ما لم يكن sandboxAutoApprove
    }

    @Test
    fun commandPolicy_allowsNormalSafeCommands() {
        for (cmd in listOf(
            "python3 --version",
            "python3 /workspace/_agent_step_1.py",
            "ls -la /workspace",
            "awk -F, '{print \$1}' /workspace/data.csv",
            "jq '.items[]' /workspace/a.json",
            "cat /etc/os-release",
            "wc -l /workspace/report.csv"
        )) {
            val v = SandboxCommandPolicy.checkShellCommand(cmd)
            assertTrue("يجب السماح: $cmd (${v.ruleId}: ${v.reason})", v.allowed)
        }
        assertFalse(SandboxCommandPolicy.checkShellCommand("   ").allowed)
        assertTrue(SandboxCommandPolicy.checkShellCommand("mount /dev/block/x /mnt").ruleId == "mount_umount")
        assertTrue(SandboxCommandPolicy.checkShellCommand("dd if=/dev/zero of=/dev/block/mmcblk0").ruleId == "raw_device_write")
    }

    @Test
    fun pythonCodePolicy_blocksAppPrivateReferences() {
        val ok = SandboxCommandPolicy.checkPythonCode("import openpyxl\nwb = openpyxl.Workbook()\nwb.save('/workspace/a.xlsx')")
        assertTrue(ok.allowed)

        val bad = SandboxCommandPolicy.checkPythonCode("print(open('/data/data/com.localskydive.agent/shared_prefs/x.xml').read())")
        assertFalse(bad.allowed)
        assertEquals("app_private_paths", bad.ruleId)

        assertFalse(SandboxCommandPolicy.checkPythonCode("   ").allowed)
    }

    @Test
    fun commandPolicy_timeoutClamp_default30_max120() {
        assertEquals(30, SandboxCommandPolicy.DEFAULT_TIMEOUT_SEC)
        assertEquals(120, SandboxCommandPolicy.MAX_TIMEOUT_SEC)
        assertEquals(30, SandboxCommandPolicy.effectiveTimeoutSec(null))
        assertEquals(30, SandboxCommandPolicy.effectiveTimeoutSec(0))
        assertEquals(30, SandboxCommandPolicy.effectiveTimeoutSec(-5))
        assertEquals(1, SandboxCommandPolicy.effectiveTimeoutSec(1))
        assertEquals(45, SandboxCommandPolicy.effectiveTimeoutSec(45))
        assertEquals(120, SandboxCommandPolicy.effectiveTimeoutSec(121))
        assertEquals(120, SandboxCommandPolicy.effectiveTimeoutSec(9999))
        assertEquals(256 * 1024, SandboxCommandPolicy.MAX_CAPTURE_BYTES)
        assertEquals(14_000, SandboxCommandPolicy.MAX_MODEL_CHARS)
        assertEquals(1_500L, SandboxCommandPolicy.TERM_WAIT_MS)
    }

    @Test
    fun environmentSanitizer_stripsApiKeysAndUnknownKeys() {
        val input = mapOf(
            "DEEPSEEK_API_KEY" to "sk-deepseek-xxx",
            "OPENAI_API_KEY" to "sk-openai-xxx",
            "GEMINI_API_KEY" to "AIza-xxx",
            "OPENROUTER_API_KEY" to "or-xxx",
            "BRAVE_SEARCH_API_KEY" to "brave-xxx",
            "MY_CUSTOM_TOKEN" to "tok",
            "UNKNOWN_VAR" to "value",
            "PATH" to "/usr/bin",
            "HOME" to "/root",
            "PROOT_NO_SECCOMP" to "1"
        )
        val clean = SandboxCommandPolicy.sanitizeEnvironment(input)
        assertFalse(clean.containsKey("DEEPSEEK_API_KEY"))
        assertFalse(clean.containsKey("OPENAI_API_KEY"))
        assertFalse(clean.containsKey("GEMINI_API_KEY"))
        assertFalse(clean.containsKey("OPENROUTER_API_KEY"))
        assertFalse(clean.containsKey("BRAVE_SEARCH_API_KEY"))
        assertFalse(clean.containsKey("MY_CUSTOM_TOKEN"))
        assertFalse(clean.containsKey("UNKNOWN_VAR"))
        assertEquals("/usr/bin", clean["PATH"])
        assertEquals("/root", clean["HOME"])
        assertEquals("1", clean["PROOT_NO_SECCOMP"])
        assertTrue(SandboxCommandPolicy.isSensitiveEnvKey("DEEPSEEK_API_KEY"))
        assertFalse(SandboxCommandPolicy.isSensitiveEnvKey("PATH"))
    }

    @Test
    fun buildSandboxEnv_isMinimal_noSecrets_andCarriesNetworkFlag() {
        val env = SandboxCommandPolicy.buildSandboxEnv(
            networkEnabled = false,
            extra = mapOf("DEEPSEEK_API_KEY" to "sk-leak", "DSH_PROFILE" to "headless", "PATH" to "/evil")
        )
        assertFalse(env.containsKey("DEEPSEEK_API_KEY"))
        assertEquals("1", env["PROOT_NO_SECCOMP"])
        assertEquals("/tmp", env["PROOT_TMP_DIR"])
        assertEquals("0", env["SANDBOX_NETWORK"])
        assertEquals("1", env["SANDBOX"])
        assertEquals("headless", env["DSH_PROFILE"])
        assertEquals("/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", env["PATH"])
        assertEquals("utf-8", env["PYTHONIOENCODING"])

        val netOn = SandboxCommandPolicy.buildSandboxEnv(networkEnabled = true)
        assertEquals("1", netOn["SANDBOX_NETWORK"])

        val envp = SandboxCommandPolicy.toEnvpArray(env)
        assertTrue(envp.all { it.contains("=") })
        assertTrue(envp.none { it.startsWith("DEEPSEEK_API_KEY=") })
    }

    // ==================== 2) ProotRunnerCore (args + binds) ====================

    private val appData = "/data/user/0/com.localskydive.agent"
    private val workspacePath = "$appData/files/sandbox/workspace"
    private val tmpPath = "$appData/cache/sandbox_tmp"
    private val sensitive = listOf(
        "$appData/shared_prefs",
        "$appData/databases",
        "$appData/app_keystore",
        "/data/misc/keystore"
    )

    private fun defaultBinds(mountDownloads: Boolean = false, hasAllFiles: Boolean = false): List<SandboxBindSpec> =
        SandboxCommandPolicy.buildBindMounts(
            workspaceHost = workspacePath,
            tmpHost = tmpPath,
            downloadsHost = "/storage/emulated/0/Download",
            mountDownloads = mountDownloads,
            hasAllFilesAccess = hasAllFiles
        ) + SandboxCommandPolicy.systemBindMounts()

    @Test
    fun bindMounts_whitelistOnly_downloadsIsOptionalAndReadOnly() {
        val plain = SandboxCommandPolicy.buildBindMounts(workspacePath, tmpPath)
        assertEquals(2, plain.size)
        assertEquals("/workspace", plain[0].guestPath)
        assertFalse(plain[0].readOnly)
        assertEquals("/tmp", plain[1].guestPath)
        assertTrue(plain.none { it.guestPath == "/downloads" })

        // طلب downloads بدون إذن الملفات → لا يُربط
        val noPerm = SandboxCommandPolicy.buildBindMounts(workspacePath, tmpPath, "/storage/emulated/0/Download", true, false)
        assertTrue(noPerm.none { it.guestPath == "/downloads" })

        // بدون تفعيل المستخدم → لا يُربط
        val notEnabled = SandboxCommandPolicy.buildBindMounts(workspacePath, tmpPath, "/storage/emulated/0/Download", false, true)
        assertTrue(notEnabled.none { it.guestPath == "/downloads" })

        // مع الاثنين → يُربط readOnly دائماً
        val mounted = SandboxCommandPolicy.buildBindMounts(workspacePath, tmpPath, "/storage/emulated/0/Download", true, true)
        val dl = mounted.firstOrNull { it.guestPath == "/downloads" }
        assertNotNull(dl)
        assertTrue(dl!!.readOnly)
    }

    @Test
    fun validateBinds_rejectsSharedPrefsDatabasesKeystoreAndRawData() {
        val badHosts = listOf(
            "$appData/shared_prefs",
            "$appData/shared_prefs/x.xml",
            "$appData/databases",
            "$appData/databases/app.db",
            "$appData/app_keystore",
            "/data/misc/keystore",
            "/data",
            "/data/data",
            "/data/user/0",
            appData
        )
        for (host in badHosts) {
            assertTrue("يجب رفض المضيف: $host", SandboxCommandPolicy.isForbiddenBindHostPath(host, appData, sensitive))
            var threw = false
            try {
                SandboxCommandPolicy.validateBinds(
                    listOf(SandboxBindSpec(host, "/workspace")), appData, sensitive
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("validateBinds يجب أن يرمي للـ: $host", threw)
        }

        // المسارات المسموحة
        for (host in listOf(workspacePath, tmpPath, "/dev", "/dev/urandom", "/proc", "/storage/emulated/0/Download")) {
            assertFalse("يجب السماح: $host", SandboxCommandPolicy.isForbiddenBindHostPath(host, appData, sensitive))
        }
        // guest ممنوع
        var threwGuest = false
        try {
            SandboxCommandPolicy.validateBinds(
                listOf(SandboxBindSpec(workspacePath, "/data/data")), appData, sensitive
            )
        } catch (_: IllegalArgumentException) {
            threwGuest = true
        }
        assertTrue(threwGuest)

        // /downloads يجب أن يكون read-only
        var threwRo = false
        try {
            SandboxCommandPolicy.validateBinds(
                listOf(SandboxBindSpec("/storage/emulated/0/Download", "/downloads", readOnly = false)), appData, sensitive
            )
        } catch (_: IllegalArgumentException) {
            threwRo = true
        }
        assertTrue(threwRo)

        // القائمة الافتراضية سليمة
        SandboxCommandPolicy.validateBinds(defaultBinds(), appData, sensitive)
        SandboxCommandPolicy.validateBinds(defaultBinds(mountDownloads = true, hasAllFiles = true), appData, sensitive)
    }

    @Test
    fun prootArgv_containsMandatoryFlags_andNeverMountsPrivateDirs() {
        val binds = defaultBinds()
        SandboxCommandPolicy.validateBinds(binds, appData, sensitive)
        val env = SandboxCommandPolicy.buildSandboxEnv(networkEnabled = false)
        val argv = ProotRunnerCore.buildPythonArgv(
            prootBin = "/data/app/pkg/lib/arm64/libproot_bin.so",
            rootfsDir = "$appData/files/sandbox/rootfs",
            binds = binds,
            env = env,
            pythonArgs = listOf("/workspace/_agent_step_1.py")
        )
        assertEquals("/data/app/pkg/lib/arm64/libproot_bin.so", argv[0])
        assertTrue(argv.contains("--link2symlink"))
        assertTrue(argv.contains("-0"))
        // -r rootfs
        val rIdx = argv.indexOf("-r")
        assertTrue(rIdx > 0)
        assertEquals("$appData/files/sandbox/rootfs", argv[rIdx + 1])
        // -w /workspace
        val wIdx = argv.indexOf("-w")
        assertTrue(wIdx > 0)
        assertEquals("/workspace", argv[wIdx + 1])
        // binds
        assertTrue(argv.contains("$workspacePath:/workspace"))
        assertTrue(argv.contains("$tmpPath:/tmp"))
        assertTrue(argv.contains("/dev:/dev"))
        assertTrue(argv.contains("/proc:/proc"))
        assertFalse(argv.any { it.contains("/downloads") }) // غير مفعّل ⇒ غير مربوط
        // /usr/bin/env -i ثم متغيرات البيئة ثم python3
        val envIdx = argv.indexOf("/usr/bin/env")
        assertTrue(envIdx > 0)
        assertEquals("-i", argv[envIdx + 1])
        assertTrue(argv.contains("PROOT_NO_SECCOMP=1"))
        assertTrue(argv.contains("SANDBOX=1"))
        assertTrue(argv.contains("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"))
        assertEquals("python3", argv[argv.size - 2])
        assertEquals("/workspace/_agent_step_1.py", argv[argv.size - 1])

        // لا شيء من المسارات الخاصة في أي وسيط (لا host ولا guest)
        val joined = argv.joinToString("\u0001").lowercase()
        assertFalse(joined.contains("shared_prefs"))
        assertFalse(joined.contains("app_keystore"))
        assertFalse(joined.contains("/databases"))
        assertFalse(joined.contains("local_skydive_prefs"))
        assertFalse(joined.contains("keystore"))
        assertFalse(argv.any { it == "/data" || it == "/data/data" || it == appData })
    }

    @Test
    fun prootArgv_shellShape_andDownloadsBindWhenEnabled() {
        val binds = defaultBinds(mountDownloads = true, hasAllFiles = true)
        SandboxCommandPolicy.validateBinds(binds, appData, sensitive)
        val argv = ProotRunnerCore.buildShellArgv(
            prootBin = "/native/libproot_bin.so",
            rootfsDir = "/rootfs",
            binds = binds,
            env = mapOf("PATH" to "/usr/bin", "SANDBOX" to "1"),
            shellCommand = "ls -la /workspace"
        )
        assertTrue(argv.contains("/storage/emulated/0/Download:/downloads"))
        assertEquals("/bin/sh", argv[argv.size - 3])
        assertEquals("-c", argv[argv.size - 2])
        assertEquals("ls -la /workspace", argv[argv.size - 1])
        // البيئة مرتبة أبجدياً (toSortedMap)
        val idx = argv.indexOf("-i")
        assertTrue(argv[idx + 1] == "PATH=/usr/bin")
        assertEquals("SANDBOX=1", argv[idx + 2])
    }

    @Test
    fun hostEnv_neverCarriesApiKeys() {
        val env = ProotRunnerCore.hostEnv("/tmp/t", "/native/libproot_loader.so")
        assertEquals("1", env["PROOT_NO_SECCOMP"])
        assertEquals("/tmp/t", env["PROOT_TMP_DIR"])
        assertEquals("/native/libproot_loader.so", env["PROOT_LOADER"])
        assertEquals("/system/bin:/system/xbin:/vendor/bin", env["PATH"])
        assertTrue(env.keys.none { SandboxCommandPolicy.isSensitiveEnvKey(it) })
        val noLoader = ProotRunnerCore.hostEnv("/tmp/t", null)
        assertFalse(noLoader.containsKey("PROOT_LOADER"))
    }

    // ==================== 3) WorkspaceSnapshot ====================

    @Test
    fun workspaceSnapshot_detectsNewAndModifiedAndIgnoresStepScripts() {
        val ws = Files.createTempDirectory("skydive-ws").toFile()
        ws.deleteOnExit()
        File(ws, "old.txt").writeText("v1")
        val before = WorkspaceSnapshot.capture(ws)

        File(ws, "report.xlsx").writeText("new-file")
        Thread.sleep(15)
        File(ws, "old.txt").writeText("v2-modified")
        File(ws, "_agent_step_1.py").writeText("print('x')")

        val diff = WorkspaceSnapshot.diff(before, ws)
        assertEquals(listOf("report.xlsx"), diff.created)
        assertEquals(listOf("old.txt"), diff.modified)
    }

    // ==================== 4) SandboxExportPolicy (canonical jail) ====================

    private fun tempWorkspace(): File {
        val ws = Files.createTempDirectory("skydive-export-ws").toFile()
        ws.deleteOnExit()
        File(ws, "report.xlsx").writeText("xlsx-bytes")
        File(ws, "sub").mkdirs()
        File(ws, "sub/data.csv").writeText("a,b\n1,2\n")
        return ws
    }

    @Test
    fun exportJail_acceptsInsidePaths_withOrWithoutWorkspacePrefix() {
        val ws = tempWorkspace()
        val bare = SandboxExportPolicy.resolveSource(ws, "report.xlsx")
        assertTrue(bare.ok)
        assertEquals("report.xlsx", bare.relativePath)
        assertEquals(File(ws.canonicalFile, "report.xlsx").canonicalPath, bare.file?.path)

        val prefixed = SandboxExportPolicy.resolveSource(ws, "/workspace/report.xlsx")
        assertTrue(prefixed.ok)
        assertEquals("report.xlsx", prefixed.relativePath)

        val nested = SandboxExportPolicy.resolveSource(ws, "/workspace/sub/data.csv")
        assertTrue(nested.ok)
        assertEquals("sub/data.csv", nested.relativePath)

        val dotted = SandboxExportPolicy.resolveSource(ws, "./sub/./data.csv")
        assertTrue(dotted.ok)
    }

    @Test
    fun exportJail_rejectsTraversalAndOutsideAbsolutePaths() {
        val ws = tempWorkspace()
        for (bad in listOf(
            "../../shared_prefs/x.xml",
            "/workspace/../shared_prefs/x.xml",
            "../databases/app.db",
            "sub/../../shared_prefs/local_skydive_prefs.xml",
            "/data/data/com.localskydive.agent/shared_prefs/x.xml",
            "/data/user/0/com.localskydive.agent/files/sandbox/workspace/report.xlsx",
            "/etc/passwd",
            "/workspace",
            "/workspace/",
            ""
        )) {
            val r = SandboxExportPolicy.resolveSource(ws, bad)
            assertFalse("يجب رفض: '$bad'", r.ok)
        }
        // ملف غير موجود داخل workspace → رفض واضح
        val missing = SandboxExportPolicy.resolveSource(ws, "/workspace/nope.xlsx")
        assertFalse(missing.ok)
        assertTrue(missing.reason.contains("غير موجود"))
    }

    @Test
    fun exportJail_rejectsDisallowedExtensions() {
        val ws = tempWorkspace()
        File(ws, "script.sh").writeText("#!/bin/sh")
        File(ws, "noext").writeText("x")
        assertFalse(SandboxExportPolicy.resolveSource(ws, "/workspace/script.sh").ok)
        assertFalse(SandboxExportPolicy.resolveSource(ws, "/workspace/noext").ok)
    }

    @Test
    fun exportJail_rejectsSymlinkEscape() {
        val ws = tempWorkspace()
        val outside = Files.createTempDirectory("skydive-outside").toFile()
        outside.deleteOnExit()
        File(outside, "secret.xlsx").writeText("secret")
        val linkOk = try {
            Files.createSymbolicLink(File(ws, "escape").toPath(), outside.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (linkOk) {
            val r = SandboxExportPolicy.resolveSource(ws, "/workspace/escape/secret.xlsx")
            assertFalse(r.ok)
            assertTrue(r.reason.contains("canonical"))
        } else {
            // النظام لا يسمح بإنشاء symlink (Windows بلا صلاحية) — نتحقق من سجن canonical بمسارات نسبية ملتوية بدلاً منه
            val r = SandboxExportPolicy.resolveSource(ws, "sub/./../../escape/secret.xlsx")
            assertFalse(r.ok)
            val ok = SandboxExportPolicy.resolveSource(ws, "/workspace/sub/../report.xlsx")
            assertFalse(ok.ok) // مقطع .. مرفوض حتى لو بقي داخل workspace
        }
    }

    @Test
    fun sanitizeDestFilename_andMime() {
        assertEquals("x.xlsx", SandboxExportPolicy.sanitizeDestFilename("../../x.xlsx"))
        assertEquals("report.pdf", SandboxExportPolicy.sanitizeDestFilename("dir/sub/report.pdf"))
        assertEquals("sandbox_output.txt", SandboxExportPolicy.sanitizeDestFilename("   "))
        assertTrue(SandboxExportPolicy.sanitizeDestFilename("").startsWith("sandbox_output"))
        val arabic = SandboxExportPolicy.sanitizeDestFilename("تقرير المبيعات 2026.xlsx")
        assertTrue(arabic.contains("تقرير"))
        assertFalse(arabic.contains(" "))
        assertTrue(arabic.endsWith(".xlsx"))
        assertEquals("evil.txt", SandboxExportPolicy.sanitizeDestFilename("evil.exe"))
        val long = SandboxExportPolicy.sanitizeDestFilename("a".repeat(200) + ".xlsx")
        assertTrue(long.length <= SandboxExportPolicy.MAX_FILENAME_CHARS)
        assertTrue(long.endsWith(".xlsx"))

        assertEquals(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            SandboxExportPolicy.mimeTypeFor("report.xlsx")
        )
        assertEquals("application/pdf", SandboxExportPolicy.mimeTypeFor("a.PDF"))
        assertEquals("image/png", SandboxExportPolicy.mimeTypeFor("img.png"))
        assertEquals("text/csv", SandboxExportPolicy.mimeTypeFor("d.csv"))
        assertEquals("application/octet-stream", SandboxExportPolicy.mimeTypeFor("x.bin"))
        assertTrue("pdf" in SandboxExportPolicy.ALLOWED_EXTENSIONS)
        assertFalse("exe" in SandboxExportPolicy.ALLOWED_EXTENSIONS)
    }

    // ==================== 5) SandboxCatalog ====================

    @Test
    fun catalog_trustedUrlsOnlyHttpsAllowlistedHost() {
        assertTrue(SandboxCatalog.isTrustedUrl(SandboxCatalog.ROOTFS_TARBALL.url))
        assertTrue(SandboxCatalog.isTrustedUrl("https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/aarch64/x.tar.gz"))
        assertFalse(SandboxCatalog.isTrustedUrl("http://dl-cdn.alpinelinux.org/alpine/x.tar.gz"))
        assertFalse(SandboxCatalog.isTrustedUrl("https://evil.example.com/x.tar.gz"))
        assertFalse(SandboxCatalog.isTrustedUrl("https://dl-cdn.alpinelinux.org.evil.com/x.tar.gz"))
        assertFalse(SandboxCatalog.isTrustedUrl("https://user@dl-cdn.alpinelinux.org/x.tar.gz"))
        assertFalse(SandboxCatalog.isTrustedUrl("file:///etc/passwd"))
        assertFalse(SandboxCatalog.isTrustedUrl(""))
    }

    @Test
    fun catalog_sha256VectorsAndFileVerification() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SandboxCatalog.sha256Hex("abc".toByteArray(Charsets.US_ASCII))
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            SandboxCatalog.sha256Hex(ByteArray(0))
        )
        assertEquals(64, SandboxCatalog.normalizeSha256("61AC877F".padEnd(64, '0'))?.length)
        assertNull(SandboxCatalog.normalizeSha256("abc"))
        assertNull(SandboxCatalog.normalizeSha256("z".repeat(64)))
        assertEquals(
            SandboxCatalog.ROOTFS_TARBALL.sha256,
            SandboxCatalog.normalizeSha256("  ${SandboxCatalog.ROOTFS_TARBALL.sha256}  alpine-minirootfs.tar.gz")
        )

        val f = Files.createTempFile("skydive-sha", ".bin").toFile()
        f.deleteOnExit()
        f.writeText("abc")
        assertTrue(SandboxCatalog.verifySha256(f, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))
        assertTrue(SandboxCatalog.verifySha256(f, "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"))
        assertFalse(SandboxCatalog.verifySha256(f, "0".repeat(64)))
        assertFalse(SandboxCatalog.verifySha256(f, "not-a-hash"))
        assertFalse(SandboxCatalog.verifySha256(File(f.parentFile, "does-not-exist.bin"), "0".repeat(64)))
    }

    @Test
    fun catalog_artifactsAndPacksAreIntegrityValid() {
        val rootfs = SandboxCatalog.ROOTFS_TARBALL
        assertNull(SandboxCatalog.validateArtifact(rootfs))
        assertEquals("aarch64", rootfs.url.substringAfterLast("-").substringBefore(".tar.gz"))
        assertTrue(rootfs.url.endsWith("alpine-minirootfs-${SandboxCatalog.ALPINE_VERSION}-aarch64.tar.gz"))
        assertEquals(64, rootfs.sha256.length)
        assertTrue(rootfs.sizeBytes > 1_000_000L)
        assertEquals("rootfs", rootfs.extractSubdir)

        val packs = SandboxCatalog.packs()
        assertEquals(2, packs.size)
        val py = SandboxCatalog.packById(SandboxCatalog.PACK_PYTHON_DATA)
        assertNotNull(py)
        assertTrue(py!!.isDefault)
        assertTrue(py.recipeSteps.any { it.contains("apk add") && it.contains("python3") })
        assertTrue(py.recipeSteps.any { it.contains("pip install") })
        assertTrue(py.verifyCommand.contains("python3 --version"))
        for (pkg in listOf(
            "openpyxl", "xlsxwriter", "pypdf", "python-docx", "pillow",
            "beautifulsoup4", "markdown", "tabulate", "requests"
        )) {
            assertTrue("الحزمة الناقصة: $pkg", SandboxCatalog.PYTHON_DATA_PACKAGES.contains(pkg))
            assertTrue(py.recipeSteps.any { it.contains(pkg) })
        }
        val dev = SandboxCatalog.packById(SandboxCatalog.PACK_DEV_HARNESS)
        assertNotNull(dev)
        assertFalse(dev!!.isDefault)
        assertTrue(dev.recipeSteps.any { it.contains("nodejs") && it.contains("npm") && it.contains("git") })
        assertNull(SandboxCatalog.packById("nope"))
        assertEquals(2, SandboxCatalog.packs().map { it.id }.distinct().size)
    }

    // ==================== 6) SandboxTarExtractor ====================

    private data class TarSpec(val name: String, val content: String, val mode: Int = 0b110_100_100, val dir: Boolean = false)

    private fun tarHeader(name: String, size: Long, mode: Int, typeFlag: Char): ByteArray {
        val h = ByteArray(512)
        fun put(off: Int, s: String) {
            val b = s.toByteArray(Charsets.ISO_8859_1)
            System.arraycopy(b, 0, h, off, minOf(b.size, h.size - off))
        }
        put(0, name)
        put(100, "%07o\u0000".format(mode))
        put(108, "0000000\u0000")
        put(116, "0000000\u0000")
        put(124, "%011o\u0000".format(size))
        put(136, "%011o\u0000".format(0))
        // checksum: مسافات مؤقتاً ثم يُحسب كمجموع البايتات
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        put(156, typeFlag.toString())
        put(257, "ustar\u0000")
        put(263, "00")
        var sum = 0L
        for (b in h) sum += (b.toInt() and 0xFF)
        put(148, "%06o\u0000 ".format(sum))
        return h
    }

    private fun buildTarGz(entries: List<TarSpec>): File {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { gz ->
            for (e in entries) {
                val type = if (e.dir) '5' else '0'
                val bytes = e.content.toByteArray(Charsets.UTF_8)
                val size = if (e.dir) 0L else bytes.size.toLong()
                gz.write(tarHeader(e.name, size, e.mode, type))
                if (!e.dir && bytes.isNotEmpty()) {
                    gz.write(bytes)
                    val pad = ((512 - (bytes.size % 512)) % 512)
                    if (pad > 0) gz.write(ByteArray(pad))
                }
            }
            gz.write(ByteArray(1024)) // كتلتا نهاية
        }
        val f = Files.createTempFile("skydive-rootfs", ".tar.gz").toFile()
        f.deleteOnExit()
        f.writeBytes(bos.toByteArray())
        return f
    }

    @Test
    fun tarExtractor_extractsFilesDirsAndExecutableBit() {
        val archive = buildTarGz(
            listOf(
                TarSpec("bin/", "", dir = true, mode = 0b111_101_101),
                TarSpec("bin/busybox", "#!/bin/sh\n", mode = 0b111_101_101),
                TarSpec("etc/os-release", "ID=alpine\nVERSION_ID=3.20.10\n", mode = 0b110_100_100),
                TarSpec("usr/bin/python3", "python", mode = 0b111_101_101)
            )
        )
        val dest = Files.createTempDirectory("skydive-rootfs-out").toFile()
        dest.deleteOnExit()
        val report = SandboxTarExtractor.extractTarGz(archive, dest)
        assertEquals(3, report.files)
        assertEquals(1, report.dirs)
        assertTrue(File(dest, "bin/busybox").isFile)
        assertEquals("ID=alpine\nVERSION_ID=3.20.10\n", File(dest, "etc/os-release").readText())
        assertTrue("بت التنفيذ للأداة", File(dest, "bin/busybox").canExecute())
        assertTrue(File(dest, "usr/bin/python3").canExecute())
        if (!System.getProperty("os.name", "").lowercase().contains("win")) {
            assertFalse(File(dest, "etc/os-release").canExecute())
        }
    }

    @Test
    fun tarExtractor_acceptsLeadingDotSlashRootDir_likeAlpineMinirootfs() {
        val archive = buildTarGz(
            listOf(
                TarSpec("./", "", dir = true, mode = 0b111_101_101),
                TarSpec(".", "", dir = true, mode = 0b111_101_101),
                TarSpec("./bin/", "", dir = true, mode = 0b111_101_101),
                TarSpec("./bin/busybox", "#!/bin/sh\n", mode = 0b111_101_101),
                TarSpec("./etc/alpine-release", "3.20.10\n", mode = 0b110_100_100)
            )
        )
        val dest = Files.createTempDirectory("skydive-alpine-dot").toFile()
        dest.deleteOnExit()
        val report = SandboxTarExtractor.extractTarGz(archive, dest)
        assertEquals(2, report.files)
        assertEquals("3.20.10\n", File(dest, "etc/alpine-release").readText())
        assertTrue(File(dest, "bin/busybox").isFile)
    }

    @Test
    fun tarExtractor_rejectsTarSlipEntries() {
        val dest = Files.createTempDirectory("skydive-slip").toFile()
        dest.deleteOnExit()
        for (evil in listOf("../evil.txt", "/etc/evil.txt", "ok/../../evil.txt", "a/../../evil.txt")) {
            val archive = buildTarGz(listOf(TarSpec(evil, "pwn")))
            var threw = false
            try {
                SandboxTarExtractor.extractTarGz(archive, dest)
            } catch (_: SandboxTarExtractor.UnsafeTarEntryException) {
                threw = true
            }
            assertTrue("يجب رفض المدخل: $evil", threw)
            assertFalse(File(dest.parentFile, "evil.txt").exists())
        }
        // safeRelativePath مباشرة
        var threw2 = false
        try {
            SandboxTarExtractor.safeRelativePath("../../shared_prefs/x.xml", dest)
        } catch (_: SandboxTarExtractor.UnsafeTarEntryException) {
            threw2 = true
        }
        assertTrue(threw2)
    }

    // ==================== 7) LocalVlmClient JSON parsing ====================

    @Test
    fun parseActionJson_parsesRunPython_withTimeoutClamp() {
        val a = client.parseActionJson(
            """{"action":"run_python","code":"import openpyxl\nwb = openpyxl.Workbook()\nwb.save('/workspace/r.xlsx')\nprint('OK')","timeout_sec":45,"reason":"build xlsx"}""",
            1000, 2000
        )
        assertTrue(a is VlmAction.RunPython)
        a as VlmAction.RunPython
        assertTrue(a.code.contains("openpyxl"))
        assertEquals(45, a.timeoutSec)
        assertEquals("build xlsx", a.reason)

        val clampedHigh = client.parseActionJson(
            """{"action":"run_python","code":"print(1)","timeout_sec":999}""", 1000, 2000
        ) as VlmAction.RunPython
        assertEquals(120, clampedHigh.timeoutSec)

        val defaulted = client.parseActionJson(
            """{"action":"python","code":"print(2)"}""", 1000, 2000
        ) as VlmAction.RunPython
        assertEquals(30, defaulted.timeoutSec)

        val stringTimeout = client.parseActionJson(
            """{"action":"run_python","code":"print(3)","timeout":"20"}""", 1000, 2000
        ) as VlmAction.RunPython
        assertEquals(20, stringTimeout.timeoutSec)

        val empty = client.parseActionJson("""{"action":"run_python","reason":"x"}""", 1000, 2000)
        assertTrue(empty is VlmAction.Error)
        assertTrue((empty as VlmAction.Error).message.contains("code"))
    }

    @Test
    fun parseActionJson_parsesRunLinux() {
        val a = client.parseActionJson(
            """{"action":"run_linux","command":"ls -la /workspace && python3 --version","timeout_sec":60,"reason":"check"}""",
            1000, 2000
        )
        assertTrue(a is VlmAction.RunLinux)
        a as VlmAction.RunLinux
        assertEquals("ls -la /workspace && python3 --version", a.command)
        assertEquals(60, a.timeoutSec)

        val alias = client.parseActionJson(
            """{"action":"run_sh","cmd":"uname -a"}""", 1000, 2000
        ) as VlmAction.RunLinux
        assertEquals("uname -a", alias.command)
        assertEquals(30, alias.timeoutSec)

        val empty = client.parseActionJson("""{"action":"run_linux","reason":"x"}""", 1000, 2000)
        assertTrue(empty is VlmAction.Error)
    }

    @Test
    fun parseActionJson_parsesSandboxExportAndDelegateHarness() {
        val export = client.parseActionJson(
            """{"action":"sandbox_export","src_path":"/workspace/report.xlsx","dest_filename":"تقرير.xlsx","reason":"deliver"}""",
            1000, 2000
        )
        assertTrue(export is VlmAction.SandboxExport)
        export as VlmAction.SandboxExport
        assertEquals("/workspace/report.xlsx", export.srcPath)
        assertEquals("تقرير.xlsx", export.destFilename)

        val alias = client.parseActionJson(
            """{"action":"export","file":"report.pdf"}""", 1000, 2000
        ) as VlmAction.SandboxExport
        assertEquals("report.pdf", alias.srcPath)
        assertEquals("", alias.destFilename)

        val missing = client.parseActionJson("""{"action":"sandbox_export","reason":"x"}""", 1000, 2000)
        assertTrue(missing is VlmAction.Error)

        val harness = client.parseActionJson(
            """{"action":"delegate_harness","driver":"dsh","task":"summarize repo","reason":"cli"}""",
            1000, 2000
        )
        assertTrue(harness is VlmAction.DelegateHarness)
        harness as VlmAction.DelegateHarness
        assertEquals("dsh", harness.driver)
        assertEquals("summarize repo", harness.task)

        val defaultDriver = client.parseActionJson(
            """{"action":"delegate_harness","prompt":"do it"}""", 1000, 2000
        ) as VlmAction.DelegateHarness
        assertEquals("dsh", defaultDriver.driver)
        assertEquals("do it", defaultDriver.task)

        val emptyHarness = client.parseActionJson("""{"action":"delegate_harness","driver":"dsh"}""", 1000, 2000)
        assertTrue(emptyHarness is VlmAction.Error)
    }

    // ==================== 8) التوصيل بالسياسات ====================

    @Test
    fun policies_coverNewSandboxActions() {
        val runPy = VlmAction.RunPython("print(1)")
        val runSh = VlmAction.RunLinux("ls /workspace")
        val export = VlmAction.SandboxExport("/workspace/a.xlsx", "a.xlsx")
        val harness = VlmAction.DelegateHarness("dsh", "task")

        assertEquals("run_python", StepReviewPolicy.policyKindOf(runPy))
        assertEquals("run_linux", StepReviewPolicy.policyKindOf(runSh))
        assertEquals("sandbox_export", StepReviewPolicy.policyKindOf(export))
        assertEquals("delegate_harness", StepReviewPolicy.policyKindOf(harness))
        assertTrue(StepReviewPolicy.describeAction("run_python").contains("Python"))
        assertTrue(StepReviewPolicy.describeAction("run_linux", detail = "ls").contains("Linux"))
        assertTrue(StepReviewPolicy.describeAction("sandbox_export", detail = "a.xlsx").contains("تصدير"))
        assertTrue(StepReviewPolicy.describeAction("delegate_harness", detail = "dsh").contains("تفويض"))
        assertEquals("ls /workspace", StepReviewPolicy.detailOf(runSh))
        assertEquals("/workspace/a.xlsx", StepReviewPolicy.detailOf(export))

        // خلفية بلا شاشة (المخطط الاستباقي)
        assertTrue(SpeculativePlanner.isScreenIndependentAction(runPy))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(runSh))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(export))
        assertTrue(SpeculativePlanner.isScreenIndependentAction(harness))

        // مرفوضة داخل tool_batch (أثر خارجي)
        assertEquals("run_python", ToolBatchPolicy.kindOf(runPy))
        assertEquals("run_linux", ToolBatchPolicy.kindOf(runSh))
        assertEquals("sandbox_export", ToolBatchPolicy.kindOf(export))
        assertEquals("delegate_harness", ToolBatchPolicy.kindOf(harness))
        assertFalse(ToolBatchPolicy.isAllowed(runPy))
        assertFalse(ToolBatchPolicy.isAllowed(runSh))
        val v = ToolBatchPolicy.validate(listOf(VlmAction.ListDownloads(), runSh))
        assertEquals(listOf("run_linux"), v.rejectedKinds)
        assertEquals(1, v.accepted.size)
    }

    @Test
    fun approvalDecision_askVsAutoApproveVsAutomaticRun() {
        // الشل يحتاج تأكيداً افتراضياً
        assertTrue(SandboxCommandPolicy.needsUserConfirmation("run_linux", sandboxAutoApprove = false))
        assertFalse(SandboxCommandPolicy.needsUserConfirmation("run_linux", sandboxAutoApprove = true))
        assertFalse(SandboxCommandPolicy.needsUserConfirmation("run_python", sandboxAutoApprove = false))

        // مستخدم حاضر + بدون موافقة تلقائية ⇒ المستدعي يسأل ask_user (approved=false بلا رسالة رفض)
        val ask = SandboxCommandPolicy.decideForRun("run_linux", sandboxAutoApprove = false, isAutomatic = false)
        assertFalse(ask.approved)
        assertTrue(ask.refusalHistory.isEmpty())

        // تشغيل آلي + يحتاج موافقة ⇒ رفض آمن برسالة في الـhistory (لا حوار)
        val auto = SandboxCommandPolicy.decideForRun("run_linux", sandboxAutoApprove = false, isAutomatic = true)
        assertFalse(auto.approved)
        assertTrue(auto.refusalHistory.contains("BLOCKED"))
        assertTrue(auto.refusalHistory.contains("run_linux"))

        // موافقة تلقائية مفعّلة ⇒ يمرّ
        val approved = SandboxCommandPolicy.decideForRun("run_linux", sandboxAutoApprove = true, isAutomatic = true)
        assertTrue(approved.approved)
        assertTrue(approved.refusalHistory.isEmpty())

        // run_python لا يسأل
        assertTrue(SandboxCommandPolicy.decideForRun("run_python", sandboxAutoApprove = false, isAutomatic = true).approved)
    }

    @Test
    fun runResult_formatForModel_capsAt14k_andListsFiles() {
        val big = "x".repeat(40_000)
        val res = SandboxRunResult(
            exitCode = 0, stdout = big, stderr = "warn", timedOut = false, truncated = true, durationMs = 1234L,
            commandLabel = "run_python step#1", createdFiles = listOf("report.xlsx"), modifiedFiles = listOf("old.csv")
        )
        val text = res.formatForModel()
        assertTrue(text.length <= SandboxCommandPolicy.MAX_MODEL_CHARS)
        assertTrue(text.contains("exit_code=0"))
        assertTrue(text.contains("timed_out=no"))
        assertTrue(text.contains("files_created: report.xlsx"))
        assertTrue(text.contains("files_modified: old.csv"))
        assertTrue(text.contains("truncated"))
        assertTrue(res.ok)

        val err = SandboxRunResult(127, "", "", false, false, 0L, error = "sandbox not built")
        assertEquals("Sandbox error: sandbox not built", err.formatForModel())
        assertFalse(err.ok)

        val timedOut = SandboxRunResult(143, "partial", "", true, false, 30_000L)
        assertFalse(timedOut.ok)
        assertTrue(timedOut.formatForModel().contains("timed_out=yes"))

        val trunc = SandboxCommandPolicy.truncateForModel("y".repeat(20_000))
        assertTrue(trunc.length <= SandboxCommandPolicy.MAX_MODEL_CHARS)
        assertTrue(trunc.contains("read_artifact"))
    }

    @Test
    fun harnessBridge_driverRegistry() {
        val ids = CliHarnessBridge.drivers().map { it.id }
        assertTrue(ids.contains("dsh"))
        assertNotNull(CliHarnessBridge.driverById("dsh"))
        assertNotNull(CliHarnessBridge.driverById("deepseek"))
        assertNotNull(CliHarnessBridge.driverById("claude"))
        assertNull(CliHarnessBridge.driverById("nope"))
        val dsh = CliHarnessBridge.driverById("dsh")!!
        assertTrue(dsh.displayName.contains("dsh"))
        assertTrue(dsh.displayName.contains("--profile headless"))
    }
}
