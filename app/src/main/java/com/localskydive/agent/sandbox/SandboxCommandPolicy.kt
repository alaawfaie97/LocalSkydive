package com.localskydive.agent.sandbox

/**
 * Thinking Brain v3 — Level 3 (5.3): سياسة أوامر وبيئة ساندبوكس PRoot (نقية · JVM-testable بلا أندرويد).
 *
 * القواعد الصارمة:
 *  - bind-mount whitelist فقط: /workspace (rw) · /tmp (rw) · /downloads (ro · فقط عند إذن الملفات + تفعيل المستخدم).
 *  - ممنوع منعاً مطلقاً mount: shared_prefs · databases · Keystore · raw /data (أو أي أب/ابن لها).
 *  - مهلة افتراضية 30 ثانية وأقصى 120 (SIGTERM لمجموعة العملية ثم 1.5s ثم SIGKILL).
 *  - سقف التقاط 256KB وإرجاع ≤14,000 حرف للنموذج (الكامل يُحفظ في SessionArtifactStore).
 *  - تنقية البيئة: allowlist صارمة + رفض أي مفتاح حساس (DEEPSEEK_API_KEY / OPENAI_API_KEY / …).
 *  - denylist لـrun_linux: fork bombs · قراءة /proc/<pid>/environ · rm -rf / · تعديل /etc/passwd خارج rootfs
 *    · أي لمس لمسارات التطبيق الخاصة · كتابة على /downloads (read-only).
 */
data class SandboxPolicyVerdict(
    val allowed: Boolean,
    val ruleId: String = "",
    val reason: String = "",
    val requiresApproval: Boolean = false
)

/** ربط مجلد مضيف داخل ضيف PRoot. `readOnly` = تعهد سياسة (proot نفسه لا يدعم ro حقيقياً). */
data class SandboxBindSpec(
    val hostPath: String,
    val guestPath: String,
    val readOnly: Boolean = false
)

object SandboxCommandPolicy {
    const val DEFAULT_TIMEOUT_SEC = 30
    const val MIN_TIMEOUT_SEC = 1
    const val MAX_TIMEOUT_SEC = 120
    const val MAX_CAPTURE_BYTES = 256 * 1024
    const val MAX_MODEL_CHARS = 14_000
    const val MAX_COMMAND_CHARS = 4_000
    const val MAX_PYTHON_CHARS = 200_000
    const val TERM_WAIT_MS = 1_500L
    const val KILL_WAIT_MS = 1_000L

    const val SIGTERM = 15
    const val SIGKILL = 9

    const val GUEST_WORKSPACE = "/workspace"
    const val GUEST_TMP = "/tmp"
    const val GUEST_DOWNLOADS = "/downloads"

    /** سقف الناتج لكل من stdout/stderr بعد التقاط 256KB. */
    const val MAX_STREAM_CHARS = 6_500

    /** مفاتيح بيئة مسموحة فقط داخل الساندبوكس (allowlist صريحة — أي شيء آخر يُسقط). */
    val SAFE_ENV_KEYS: Set<String> = linkedSetOf(
        "PATH", "HOME", "TERM", "LANG", "LC_ALL", "TZ", "TMPDIR",
        "PYTHONHOME", "PYTHONPATH", "PYTHONDONTWRITEBYTECODE", "PYTHONUNBUFFERED",
        "PYTHONIOENCODING", "PYTHONUTF8",
        "PROOT_NO_SECCOMP", "PROOT_TMP_DIR", "PROOT_LOADER", "PROOT_LOADER_32",
        "LD_LIBRARY_PATH", "SANDBOX", "SANDBOX_NETWORK",
        "NODE_PATH", "NPM_CONFIG_CACHE", "NPM_CONFIG_PREFIX",
        "DSH_PROFILE", "DSH_HOME", "HARNESS_PROFILE"
    )

    /** مفاتيح بيئة محمية لا يجوز تجاوزها عبر `extra` (أمان الساندبوكس). */
    val PROTECTED_ENV_KEYS: Set<String> = linkedSetOf(
        "PATH", "HOME", "TMPDIR", "PROOT_NO_SECCOMP", "PROOT_TMP_DIR", "PROOT_LOADER",
        "LD_LIBRARY_PATH", "SANDBOX", "SANDBOX_NETWORK"
    )

    /** أنماط مفاتيح تعتبر سرّية دائماً (خط دفاع ثانٍ فوق الـallowlist). */
    private val SENSITIVE_KEY_RE = Regex(
        "(?i)(api[_-]?key|apikey|token|secret|password|passwd|credential|authorization|bearer|" +
            "cookie|session|deepseek|openai|anthropic|gemini|openrouter|brave|tavily|serper|shizuku|keystore)"
    )

    /** جذور /data الخام الممنوعة صراحةً. */
    private val RAW_DATA_ROOTS: Set<String> = setOf(
        "/data", "/data/data", "/data/user", "/data/user/0", "/data/system", "/data/misc", "/data/local", "/data/app"
    )

    /** شظايا مسار ممنوعة في أي bind (سلاسل صريحة — خط دفاع ثالث). */
    private val FORBIDDEN_BIND_FRAGMENTS: List<String> = listOf(
        "/shared_prefs", "/databases", "/app_keystore", "/keystore", "/local_skydive_prefs"
    )

    // ==================== denylist (run_linux) ====================

    private data class DenyRule(val id: String, val regex: Regex, val reason: String)

    private val DENY_RULES: List<DenyRule> = listOf(
        DenyRule(
            "fork_bomb",
            Regex(""":\s*\(\s*\)\s*\{[^}]*\|[^}]*&[^}]*\}"""),
            "fork bomb ممنوع في الساندبوكس"
        ),
        DenyRule(
            "fork_bomb_named",
            Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\s*\(\s*\)\s*\{[^}]*\b\1\b[^}]*\|[^}]*&"""),
            "دالة تفرّخ نفسها (fork bomb) ممنوعة"
        ),
        DenyRule(
            "proc_environ",
            Regex("""/proc/(?:\d+|\*|self|thread-self|\$\$|\${'$'}PPID|\{?[A-Za-z0-9_]+\}?)/environ""", RegexOption.IGNORE_CASE),
            "قراءة /proc/*/environ ممنوعة"
        ),
        DenyRule(
            "proc_root_environ",
            Regex("""/proc/(?:1|\*)/environ"""),
            "قراءة بيئة عمليات التطبيق/النظام ممنوعة"
        ),
        DenyRule(
            "rm_root",
            Regex("""\brm\b(?=[^;\n|&]*\s-[^\s]*[rR])(?=[^;\n|&]*\s-[^\s]*[fF])\s+(?:-\S+\s+)*(?:/\*?|~/?\*?)(?=\s|$|;|&|\||"|')"""),
            "rm -rf / ممنوع"
        ),
        DenyRule(
            "etc_passwd_write",
            Regex("""(?:>>?|\btee\b|\bsed\s+-i\b|\bcp\b|\bmv\b|\bchmod\b|\bchown\b|\btruncate\b|\bprintf\b|\becho\b|\binstall\b)[^;\n|&]*/etc/(?:passwd|shadow|group|sudoers|master\.passwd)"""),
            "تعديل /etc/passwd أو ملفات الحسابات ممنوع"
        ),
        DenyRule(
            "app_private_paths",
            Regex("""(?:shared_prefs|app_keystore|local_skydive_prefs|/data/data|/data/user|/data/system|/data/misc|/data/local)""", RegexOption.IGNORE_CASE),
            "الوصول لمسارات التطبيق الخاصة (/data/data · shared_prefs · keystore) ممنوع"
        ),
        DenyRule(
            "storage_host_paths",
            Regex("""/storage/emulated/(?:0|/)?(?:Download|DCIM|Android|Documents)?""", RegexOption.IGNORE_CASE),
            "استخدم /downloads (read-only) أو /workspace بدل مسارات /storage"
        ),
        DenyRule(
            "downloads_write",
            Regex("""(?:>>?|\btee\b|\bcp\b|\bmv\b|\brm\b|\bmkdir\b|\btouch\b|\btruncate\b|\bsed\s+-i\b|\bln\b|\bchmod\b)[^;\n|&]*/downloads(?:/|\b)"""),
            "/downloads للقراءة فقط — اكتب في /workspace ثم استخدم sandbox_export"
        ),
        DenyRule(
            "device_destructive",
            Regex("""\b(?:mkfs|mke2fs|fdisk|parted|insmod|rmmod|reboot|poweroff|shutdown|halt|wipefs|losetup)\b"""),
            "أوامر أجهزة/إقلاع ممنوعة في الساندبوكس"
        ),
        DenyRule(
            "raw_device_write",
            Regex("""\bdd\b[^;\n|&]*\bof=/dev/"""),
            "الكتابة المباشرة على /dev ممنوعة"
        ),
        DenyRule(
            "kill_all",
            Regex("""\bkill\s+(?:-\w+\s+)*-1\b|\bkillall\s+-9\b"""),
            "قتل جماعي لكل العمليات ممنوع"
        ),
        DenyRule(
            "mount_umount",
            Regex("""\b(?:mount|umount|chroot|pivot_root)\s"""),
            "mount/umount/chroot ممنوعة داخل الساندبوكس"
        )
    )

    /** أنماط مسارات التطبيق الخاصة الممنوعة حتى داخل كود Python. */
    private val FORBIDDEN_PATH_FRAGMENTS: List<String> = listOf(
        "shared_prefs", "app_keystore", "local_skydive_prefs", "/data/data", "/data/user/0", "/data/system", "/data/misc"
    )

    // ==================== فحص الأوامر ====================

    fun checkShellCommand(command: String, networkEnabled: Boolean = false): SandboxPolicyVerdict {
        val raw = command.trim()
        if (raw.isEmpty()) {
            return SandboxPolicyVerdict(false, "empty", "الأمر فارغ")
        }
        if (raw.length > MAX_COMMAND_CHARS) {
            return SandboxPolicyVerdict(false, "too_long", "الأمر أطول من $MAX_COMMAND_CHARS حرف")
        }
        for (rule in DENY_RULES) {
            if (rule.regex.containsMatchIn(raw)) {
                return SandboxPolicyVerdict(false, rule.id, rule.reason)
            }
        }
        if (!networkEnabled && looksLikeNetworkFetch(raw)) {
            return SandboxPolicyVerdict(
                allowed = false,
                ruleId = "network_disabled",
                reason = "الإنترنت داخل الساندبوكس مغلق — فعّله من «مختبر Linux و Python» أولاً"
            )
        }
        // أوامر الشل تحتاج تأكيد المستخدم إلا إذا كان sandboxAutoApprove مفعّلاً (يقرره المستدعي).
        return SandboxPolicyVerdict(allowed = true, ruleId = "", reason = "", requiresApproval = true)
    }

    private fun looksLikeNetworkFetch(command: String): Boolean {
        val lower = command.lowercase()
        if (Regex("""\b(?:curl|wget|nc|ncat|telnet|ssh|scp|ftp|ping|dig|nslookup|rsync)\b""").containsMatchIn(lower)) return true
        if (Regex("""\b(?:pip|pip3|apk|npm|yarn|pnpm|git)\s+(?:install|add|clone|fetch|pull|update|upgrade|search)\b""").containsMatchIn(lower)) return true
        if (Regex("""/dev/tcp/|/dev/udp/""").containsMatchIn(lower)) return true
        return false
    }

    /**
     * فحص كود Python: يمنع فقط الإشارة الصريحة لمسارات التطبيق الخاصة أو الجذور الخام.
     * (الوصول الفعلي محجوب أصلاً بعدم ربط أي مسار خاص داخل PRoot.)
     */
    fun checkPythonCode(code: String): SandboxPolicyVerdict {
        when {
            code.isBlank() -> return SandboxPolicyVerdict(false, "empty", "الكود فارغ")
            code.length > MAX_PYTHON_CHARS -> return SandboxPolicyVerdict(false, "too_long", "الكود أطول من $MAX_PYTHON_CHARS حرف")
        }
        for (frag in FORBIDDEN_PATH_FRAGMENTS) {
            if (code.contains(frag, ignoreCase = true)) {
                return SandboxPolicyVerdict(
                    allowed = false,
                    ruleId = "app_private_paths",
                    reason = "الكود يشير إلى مسار تطبيق خاص ($frag) — ممنوع في الساندبوكس"
                )
            }
        }
        return SandboxPolicyVerdict(allowed = true)
    }

    // ==================== البيئة ====================

    fun isSensitiveEnvKey(key: String): Boolean = SENSITIVE_KEY_RE.containsMatchIn(key)

    /**
     * تنقية أي خريطة بيئة: نحتفظ فقط بالمفاتيح ضمن [SAFE_ENV_KEYS] وليست حساسة.
     * أي مفتاح API (DEEPSEEK_API_KEY · OPENAI_API_KEY · …) يُسقط صامتاً هنا.
     */
    fun sanitizeEnvironment(input: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in input) {
            val key = k.trim()
            if (key.isEmpty()) continue
            if (isSensitiveEnvKey(key)) continue
            if (key !in SAFE_ENV_KEYS) continue
            out[key] = v
        }
        return out
    }

    /** البيئة الدنيا الكاملة لأي عملية داخل PRoot (لا تُورَث بيئة التطبيق إطلاقاً). */
    fun buildSandboxEnv(
        networkEnabled: Boolean = false,
        extra: Map<String, String> = emptyMap()
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["HOME"] = "/root"
        env["TERM"] = "dumb"
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["TMPDIR"] = GUEST_TMP
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        env["PYTHONUNBUFFERED"] = "1"
        env["PYTHONIOENCODING"] = "utf-8"
        env["PYTHONUTF8"] = "1"
        // إلزامي لـ Snapdragon 8 Elite / Android 16-17 (انظر README_SANDBOX_NATIVE.md)
        env["PROOT_NO_SECCOMP"] = "1"
        env["PROOT_TMP_DIR"] = GUEST_TMP
        env["SANDBOX"] = "1"
        env["SANDBOX_NETWORK"] = if (networkEnabled) "1" else "0"
        // نسمح فقط بمفاتيح إضافية آمنة (مثل DSH_PROFILE لحارنس مصرَّح له) — ولا يمكن تجاوز المفاتيح المحمية
        for ((k, v) in sanitizeEnvironment(extra)) {
            if (k !in PROTECTED_ENV_KEYS) env[k] = v
        }
        return env
    }

    fun toEnvpArray(env: Map<String, String>): Array<String> =
        env.entries.map { "${it.key}=${it.value}" }.toTypedArray()

    // ==================== bind mounts ====================

    /**
     * يبني قائمة الربط المسموحة فقط (whitelist). لا يقبل أي مسار خاص من المستدعي.
     * `/downloads` يُضاف فقط عند: mountDownloads && hasAllFilesAccess && downloadsHost غير فارغ،
     * ويكون readOnly = true دائماً.
     */
    fun buildBindMounts(
        workspaceHost: String,
        tmpHost: String,
        downloadsHost: String? = null,
        mountDownloads: Boolean = false,
        hasAllFilesAccess: Boolean = false
    ): List<SandboxBindSpec> {
        val out = ArrayList<SandboxBindSpec>()
        out.add(SandboxBindSpec(workspaceHost, GUEST_WORKSPACE, readOnly = false))
        out.add(SandboxBindSpec(tmpHost, GUEST_TMP, readOnly = false))
        if (mountDownloads && hasAllFilesAccess && !downloadsHost.isNullOrBlank()) {
            out.add(SandboxBindSpec(downloadsHost, GUEST_DOWNLOADS, readOnly = true))
        }
        return out
    }

    /** ربطات النظام الأساسية (لا تحتوي أي مسار تطبيق خاص). */
    fun systemBindMounts(hostDev: String = "/dev", hostProc: String = "/proc"): List<SandboxBindSpec> =
        listOf(
            SandboxBindSpec(hostDev, "/dev", readOnly = false),
            SandboxBindSpec("$hostDev/urandom", "/dev/random", readOnly = true),
            SandboxBindSpec(hostProc, "/proc", readOnly = true)
        )

    fun normalizeHostPath(raw: String): String {
        var p = raw.trim().replace('\\', '/')
        while (p.length > 1 && p.endsWith("/")) p = p.dropLast(1)
        return p.lowercase()
    }

    /**
     * هل هذا المسار المضيف ممنوع كـbind؟
     *  - ممنوع: /data الخام وجذوره (RAW_DATA_ROOTS).
     *  - ممنوع: مجلد التطبيق الخاص نفسه أو أي أب له (مثلاً /data/user/0/pkg أو /data/user/0).
     *  - ممنوع: أي مسار داخل shared_prefs / databases / app_keystore / keystore، أو أب لها.
     */
    fun isForbiddenBindHostPath(
        hostPath: String,
        appDataDir: String? = null,
        sensitiveDirs: List<String> = emptyList()
    ): Boolean {
        val h = normalizeHostPath(hostPath)
        if (h.isEmpty()) return true
        if (h in RAW_DATA_ROOTS) return true
        if (FORBIDDEN_BIND_FRAGMENTS.any { h.contains(it) }) return true
        val appData = appDataDir?.let { normalizeHostPath(it) }.orEmpty()
        if (appData.isNotEmpty()) {
            if (h == appData) return true
            if (appData.startsWith("$h/")) return true // h أب لمجلد بيانات التطبيق
        }
        for (raw in sensitiveDirs) {
            val s = normalizeHostPath(raw)
            if (s.isEmpty()) continue
            if (h == s || h.startsWith("$s/") || s.startsWith("$h/")) return true
        }
        return false
    }

    /** يتحقق أن كل bind في القائمة مسموح — يرمي IllegalArgumentException لو تسلّل أحدها. */
    fun validateBinds(
        binds: List<SandboxBindSpec>,
        appDataDir: String? = null,
        sensitiveDirs: List<String> = emptyList()
    ) {
        val allowedGuests = setOf(GUEST_WORKSPACE, GUEST_TMP, GUEST_DOWNLOADS, "/dev", "/dev/random", "/proc")
        for (b in binds) {
            require(b.guestPath in allowedGuests) { "bind guest مرفوض: ${b.guestPath}" }
            val guest = b.guestPath
            if (guest == GUEST_DOWNLOADS) {
                require(b.readOnly) { "/downloads يجب أن يكون read-only" }
            }
            require(!isForbiddenBindHostPath(b.hostPath, appDataDir, sensitiveDirs)) {
                "bind مضيف ممنوع: ${b.hostPath}"
            }
        }
    }

    // ==================== الحدود الزمنية/الحجم ====================

    /** مهلة فعّالة: افتراضي 30 ثم قصّ ضمن [1, 120]. */
    fun effectiveTimeoutSec(requested: Int?): Int {
        val v = requested ?: DEFAULT_TIMEOUT_SEC
        if (v <= 0) return DEFAULT_TIMEOUT_SEC
        return v.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
    }

    /** سقف التقاط البايتات (256KB). */
    fun captureCapBytes(requested: Int = MAX_CAPTURE_BYTES): Int = requested.coerceIn(1_024, MAX_CAPTURE_BYTES)

    /** يقتطع نصاً للنموذج بحد [maxChars] مع إشارة واضحة للاقتطاع. */
    fun truncateForModel(text: String, maxChars: Int = MAX_MODEL_CHARS): String {
        if (text.length <= maxChars) return text
        val tail = "\n… [truncated — full output stored in SessionArtifactStore (read_artifact)]"
        val keep = (maxChars - tail.length).coerceAtLeast(0)
        return text.take(keep) + tail
    }

    /**
     * هل نطلب تأكيد المستخدم لهذا الأمر؟
     *  - `sandboxAutoApprove=true` → لا تأكيد.
     *  - وإلا: نعم للشل (`run_linux`) فقط — و`run_python` لا يسأل (كود بايثون يُعطّله فقط
     *    [checkPythonCode] ثم يُنفّذ).
     */
    fun needsUserConfirmation(kind: String, sandboxAutoApprove: Boolean): Boolean {
        if (sandboxAutoApprove) return false
        return kind == "run_linux"
    }

    /**
     * قرار آمن للتشغيل الآلي (isAutomatic): لا ننتظر حواراً أبداً.
     * إن كان الأمر يحتاج تأكيداً ⇒ رفض واضح في الـhistory.
     */
    data class ApprovalDecision(val approved: Boolean, val refusalHistory: String = "")

    fun decideForRun(
        kind: String,
        sandboxAutoApprove: Boolean,
        isAutomatic: Boolean
    ): ApprovalDecision {
        if (!needsUserConfirmation(kind, sandboxAutoApprove)) return ApprovalDecision(approved = true)
        if (isAutomatic) {
            return ApprovalDecision(
                approved = false,
                refusalHistory = "BLOCKED: $kind requires explicit user approval (sandboxAutoApprove is OFF) " +
                    "and this is an unattended automatic run — no dialog can be shown. Ask the user to enable " +
                    "«موافقة تلقائية» in الأدوات ← مختبر Linux و Python, or run it manually when present."
            )
        }
        return ApprovalDecision(approved = false) // يحتاج ask_user من المستدعي
    }
}
