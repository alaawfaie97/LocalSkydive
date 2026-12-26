package com.localskydive.agent.sandbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** نتيجة مهمة حارنس خارجي (dsh/claude CLI) داخل الساندبوكس. */
data class HarnessOutcome(
    val ok: Boolean,
    val output: String = "",
    val exitCode: Int = 127,
    val durationMs: Long = 0L,
    val error: String = ""
)

/**
 * Thinking Brain v3 — Level 3 (5.5): جسر «حارنس CLI خارجي» يعمل داخل نفس الـrootfs بعد تثبيت
 * Pack 2 (`dev-harness-pack`).
 *
 * كل مشغّل يُنفَّذ كعملية منفصلة تماماً عن التطبيق، ولا تُمرَّر له أي مفاتيح API من التطبيق
 * (البيئة تُنقّى عبر [SandboxCommandPolicy.buildSandboxEnv]) — إن احتاج الحارنس مفتاحاً فهو
 * يقرأه من إعداداته الخاصة داخل الـrootfs التي يضبطها المستخدم بنفسه.
 */
interface HarnessDriver {
    val id: String
    val displayName: String

    /** هل الأداة موجودة فعلاً داخل الـrootfs؟ (فحص `command -v`, زمنه ≤ 10 ثوانٍ). */
    suspend fun isInstalled(runner: ProotSandboxRunner): Boolean

    /** ينفّذ مهمة نصية عبر الحارنس داخل /workspace ويعيد الناتج (مع onStreamDelta كلما أمكن). */
    suspend fun runTask(
        runner: ProotSandboxRunner,
        workspace: String,
        prompt: String,
        env: Map<String, String> = emptyMap(),
        onStreamDelta: (String) -> Unit = {}
    ): HarnessOutcome
}

/** مشغّل DeepSeek Harness — `dsh --profile headless` مع مطالبة عبر stdin. */
class DeepSeekHarnessDriver(
    private val commandTemplate: String = "dsh --profile headless"
) : HarnessDriver {
    override val id: String = "dsh"
    override val displayName: String = "DeepSeek Harness (dsh --profile headless)"

    override suspend fun isInstalled(runner: ProotSandboxRunner): Boolean =
        runner.isDevPackInstalled() && CliHarnessBridge.probeBinary(runner, "dsh")

    override suspend fun runTask(
        runner: ProotSandboxRunner,
        workspace: String,
        prompt: String,
        env: Map<String, String>,
        onStreamDelta: (String) -> Unit
    ): HarnessOutcome = CliHarnessBridge.runHarnessCommand(runner, commandTemplate, prompt, env, onStreamDelta, label = "delegate_harness dsh")
}

/** مشغّل Claude Code CLI — `claude -p` (يحتاج تثبيت CLI داخل الـrootfs من المستخدم). */
class ClaudeCliDriver : HarnessDriver {
    override val id: String = "claude"
    override val displayName: String = "Claude Code CLI (claude -p)"

    override suspend fun isInstalled(runner: ProotSandboxRunner): Boolean =
        runner.isDevPackInstalled() && CliHarnessBridge.probeBinary(runner, "claude")

    override suspend fun runTask(
        runner: ProotSandboxRunner,
        workspace: String,
        prompt: String,
        env: Map<String, String>,
        onStreamDelta: (String) -> Unit
    ): HarnessOutcome = CliHarnessBridge.runHarnessCommand(runner, "claude -p", prompt, env, onStreamDelta, label = "delegate_harness claude")
}

object CliHarnessBridge {
    fun drivers(): List<HarnessDriver> = listOf(DeepSeekHarnessDriver(), ClaudeCliDriver())

    fun driverById(raw: String): HarnessDriver? {
        val key = raw.trim().lowercase()
        if (key.isEmpty()) return null
        return drivers().firstOrNull {
            it.id == key || it.displayName.lowercase().contains(key) ||
                (key == "deepseek" || key == "deepseek-harness") && it.id == "dsh"
        }
    }

    suspend fun installedDrivers(runner: ProotSandboxRunner): List<HarnessDriver> =
        drivers().filter { runCatching { it.isInstalled(runner) }.getOrDefault(false) }

    internal suspend fun probeBinary(runner: ProotSandboxRunner, binary: String): Boolean {
        val res = runner.runTrustedRecipeStep("command -v $binary >/dev/null 2>&1", timeoutSec = 10, label = "probe $binary")
        return res.ok && res.exitCode == 0
    }

    internal suspend fun runHarnessCommand(
        runner: ProotSandboxRunner,
        commandTemplate: String,
        prompt: String,
        @Suppress("UNUSED_PARAMETER") env: Map<String, String>,
        onStreamDelta: (String) -> Unit,
        label: String
    ): HarnessOutcome = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val ws = runner.workspaceDir()
        val promptFile = File(ws, "_harness_prompt_${started}.txt")
        try {
            promptFile.writeText(prompt, Charsets.UTF_8)
        } catch (t: Throwable) {
            return@withContext HarnessOutcome(false, error = "تعذّر كتابة مطالبة الحارنس: ${t.message}", durationMs = 0L)
        }
        val safeCommand = commandTemplate.replace(Regex("[^\n;|&<>`\$A-Za-z0-9 _./:=@+%,-]"), " ")
        val shell = "cd /workspace && $safeCommand < /workspace/${promptFile.name}"
        val res = runner.runTrustedRecipeStep(shell, timeoutSec = SandboxCommandPolicy.MAX_TIMEOUT_SEC, label = label)
        val out = res.stdout.ifBlank { res.stderr }
        if (out.isNotBlank()) onStreamDelta(out)
        HarnessOutcome(
            ok = res.ok,
            output = out,
            exitCode = res.exitCode,
            durationMs = System.currentTimeMillis() - started,
            error = res.error.ifBlank { if (res.ok) "" else res.stderr.take(400) }
        )
    }
}
