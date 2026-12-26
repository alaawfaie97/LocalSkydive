package com.localskydive.agent.engine

import com.localskydive.agent.safety.PromptInjectionSanitizer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thinking Brain v3 — Level 1 (3.2): محرّك المراجعة الذاتية (Self-Reflection / Critic Engine).
 *
 * المشغّلات الحتمية (بلا أي توكنز إضافية أثناء المسار السلس — الاستدعاء يحدث فقط عند وجود إشارة):
 *  1. [ReflectorSignals.stagnantSteps] ≥ [ReflectorEngine.STAGNANT_THRESHOLD] (الشاشة/الحالة بلا تغيّر خطوتين متتاليتين).
 *  2. فشلان متتاليان في أدوات (نتائج `Tool(...) => Error/⚠️/Blocked`) أو تحذيرا TurnVerifier «بلا أثر» متتاليان.
 *  3. قفل حلقة (Anti-Loop) أو تكرار قراءة نفس المستند ([ReflectorSignals.loopBreakerFired]).
 *  4. النموذج نفسه يطلبها: `{"action":"reflect","reason":"..."}` ([VlmAction.Reflect]).
 *
 * التهدئة والميزانية (في [ReflectorState.decide]): انعكاس واحد كل [ReflectorEngine.COOLDOWN_STEPS] خطوات على الأكثر،
 * وبحد أقصى [ReflectorEngine.MAX_REFLECTIONS_PER_RUN] لكل تشغيل، ويُتخطّى كلياً عند اقتراب ميزانية CostGuard.
 *
 * ناتج الاستدعاء (JSON صارم) يُطبَّق على [LivingPlan] عبر [ReflectorEngine.applyCritique]:
 * `revision++` · إضافة `ban_approach` إلى `bannedApproaches` · استبدال الخطوات المتبقية بـ`revised_plan`.
 *
 * كل الدوال هنا نقية (JVM بلا أندرويد) — الاختبارات في ThinkingBrainLevel1Test.
 */
enum class ReflectionTrigger(val arabicLabel: String) {
    STAGNANT_STEPS("جمود — الشاشة/الحالة بلا تغيّر"),
    CONSECUTIVE_FAILURES("فشلان متتاليان / بلا أثر"),
    LOOP_BREAKER("تكرار حلقة — قراءة/نقرة مكررة"),
    MODEL_REFLECT("طلب النموذج مراجعة ذاتية")
}

/** إشارات المرشّحين الملتقطة من حلقة الوكيل (كلها أعداد/أعلام حتمية). */
data class ReflectorSignals(
    val stagnantSteps: Int = 0,
    val consecutiveFailures: Int = 0,
    val loopBreakerFired: Boolean = false,
    val explicitReflect: Boolean = false
)

/** نتيجة قرار المراجعة الذاتية (رقم المراجعة 1..3 + المشغّل). */
data class ReflectionRequest(
    val trigger: ReflectionTrigger,
    val revisionNumber: Int
)

/** نتيجة JSON الصارمة المهيكلة من النموذج (root_cause / ban_approach / new_strategy / revised_plan). */
data class ReflectionCritique(
    val rootCause: String = "",
    val banApproach: String = "",
    val newStrategy: String = "",
    val revisedPlan: List<String> = emptyList()
) {
    val isEmpty: Boolean
        get() = rootCause.isBlank() && banApproach.isBlank() && newStrategy.isBlank() && revisedPlan.isEmpty()
}

/**
 * حالة المراجعة الذاتية لكل تشغيلة (موجودة في `CommandRunContext`): العدّاد + آخر خطوة + قرار `decide`.
 */
class ReflectorState {
    var reflectionsUsed: Int = 0
        private set
    var lastReflectionStep: Int = -1_000
        private set

    /**
     * يعيد [ReflectionRequest] إذا استحقّت المراجعة الآن، أو null للامتناع (بلا مشغّل/تهدئة/سقف/ميزانية).
     * استدعاء `decide` الذي يعيد طلباً يستهلك العدد (لأن استدعاء الموديل يُنفَّذ فعلاً بعدها).
     */
    fun decide(step: Int, signals: ReflectorSignals, budgetNearLimit: Boolean = false): ReflectionRequest? {
        if (budgetNearLimit) return null
        if (reflectionsUsed >= ReflectorEngine.MAX_REFLECTIONS_PER_RUN) return null
        if (step - lastReflectionStep < ReflectorEngine.COOLDOWN_STEPS) return null
        val trigger = ReflectorEngine.pickTrigger(signals) ?: return null
        reflectionsUsed++
        lastReflectionStep = step
        return ReflectionRequest(trigger = trigger, revisionNumber = reflectionsUsed)
    }
}

object ReflectorEngine {
    const val STAGNANT_THRESHOLD = 2
    const val CONSECUTIVE_FAILURES_THRESHOLD = 2
    const val COOLDOWN_STEPS = 3
    const val MAX_REFLECTIONS_PER_RUN = 3

    const val MAX_ROOT_CAUSE_CHARS = 200
    const val MAX_BAN_CHARS = 120
    const val MAX_STRATEGY_CHARS = 220
    const val MAX_RECENT_ACTIONS = 4
    const val MAX_RECENT_LINE_CHARS = 240

    /** برومبت النظام لاستدعاء النقد النصي فقط (بلا لقطة شاشة). */
    const val CRITIQUE_SYSTEM_PROMPT: String =
        "You are the self-critique module of an Android GUI agent. You DO NOT act. " +
            "Analyze why the current approach is stuck and propose a concrete alternative route on this phone. " +
            "Reply with ONLY one JSON object (no markdown, no prose): " +
            "{\"root_cause\":\"why the current approach failed\",\"ban_approach\":\"exact action/route to stop repeating\"," +
            "\"new_strategy\":\"concrete alternative route\",\"revised_plan\":[\"Step 1\",\"Step 2\",\"Step 3\"]}"

    /** هل هناك أي مشغّل حتمي نشط؟ (فقط لتقرير هل نستشير `ReflectorState.decide`). */
    fun pickTrigger(signals: ReflectorSignals): ReflectionTrigger? = when {
        signals.explicitReflect -> ReflectionTrigger.MODEL_REFLECT
        signals.loopBreakerFired -> ReflectionTrigger.LOOP_BREAKER
        signals.consecutiveFailures >= CONSECUTIVE_FAILURES_THRESHOLD -> ReflectionTrigger.CONSECUTIVE_FAILURES
        signals.stagnantSteps >= STAGNANT_THRESHOLD -> ReflectionTrigger.STAGNANT_STEPS
        else -> null
    }

    fun hasTrigger(signals: ReflectorSignals): Boolean = pickTrigger(signals) != null

    /**
     * نتيجة أداة فاشلة في `history`: `Tool(...) => Error...` / `=> ⚠️` / `=> Blocked` / `=> Failed` / `=> ⛔` / `=> REJECTED`.
     * تُستخدم لعدّ «فشلان متتاليان» بلا أي استدعاء إضافي.
     */
    fun isFailedToolResult(entry: String): Boolean {
        if (!entry.startsWith("Tool(")) return false
        val idx = entry.indexOf("=>")
        if (idx < 0) return false
        val body = entry.substring(idx + 2).trim().lowercase()
        if (body.isEmpty()) return false
        if (body.startsWith("error") || body.startsWith("⚠️") || body.startsWith("⛔")) return true
        if (body.startsWith("blocked") || body.startsWith("failed") || body.startsWith("rejected")) return true
        return body.contains("not enabled/granted")
    }

    /** سطر نتيجة أداة ناجحة/محايدة (تفيد في تصفير عدّاد الفشل المتتالي). */
    fun isSuccessfulToolResult(entry: String): Boolean =
        entry.startsWith("Tool(") && !isFailedToolResult(entry)

    /**
     * JSON صارم للنقد: يستخرج أول كائن JSON متوازن (مع أو بلا سياج ```)، ويقرأ
     * `root_cause` / `ban_approach` / `new_strategy` / `revised_plan` (مصفوفة نصوص أو أسطر).
     * يعيد null إن لم يوجد كائن صالح أو كانت كل الحقول فارغة.
     */
    fun parseCritique(raw: String): ReflectionCritique? {
        if (raw.isBlank()) return null
        val obj = extractJsonObject(raw) ?: return null
        val root = LivingPlan.clip(
            obj.optString("root_cause", obj.optString("rootCause", "")),
            MAX_ROOT_CAUSE_CHARS
        )
        val ban = LivingPlan.clip(
            obj.optString("ban_approach", obj.optString("banApproach", obj.optString("ban", ""))),
            MAX_BAN_CHARS
        )
        val strategy = LivingPlan.clip(
            obj.optString("new_strategy", obj.optString("newStrategy", obj.optString("strategy", ""))),
            MAX_STRATEGY_CHARS
        )
        val revised = ArrayList<String>()
        val arr: JSONArray? = obj.optJSONArray("revised_plan") ?: obj.optJSONArray("revisedSteps")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)?.takeIf { it != JSONObject.NULL }?.toString().orEmpty()
                    .replace(Regex("""^[\s\-*•\d.)]+"""), "")
                val clean = LivingPlan.cleanStepTitle(item)
                if (clean.isNotBlank()) revised.add(clean)
                if (revised.size >= LivingPlan.MAX_STEPS) break
            }
        } else {
            val text = obj.optString("revised_plan", "").trim()
            if (text.isNotEmpty()) {
                text.lines().map { LivingPlan.cleanStepTitle(it.replace(Regex("""^[\s\-*•\d.)]+"""), "")) }
                    .filter { it.isNotBlank() }
                    .take(LivingPlan.MAX_STEPS)
                    .forEach { revised.add(it) }
            }
        }
        val critique = ReflectionCritique(root, ban, strategy, revised)
        return if (critique.isEmpty) null else critique
    }

    /**
     * تطبيق النقد على الخطة الحيّة:
     *  - `revision + 1` · `strategy` ← `new_strategy` · `lastCritique` ← «root_cause → new_strategy».
     *  - إضافة `ban_approach` إلى `bannedApproaches` (بلا تكرار · سقف [LivingPlan.MAX_BANNED]).
     *  - الخطوات المتبقية (غير DONE/SKIPPED) تُستبدل بـ`revised_plan` (أول خطوة IN_PROGRESS والباقي PENDING)،
     *    مع الحفاظ على الخطوات المنجزة وإعادة ترقيم المعرّفات 1..N وسقف [LivingPlan.MAX_STEPS].
     */
    fun applyCritique(plan: LivingPlan, critique: ReflectionCritique): LivingPlan {
        if (critique.isEmpty) return plan
        val doneSteps = plan.steps.filter { it.status == PlanStepStatus.DONE || it.status == PlanStepStatus.SKIPPED }
        val keptDone = if (doneSteps.size >= LivingPlan.MAX_STEPS) doneSteps.takeLast(LivingPlan.MAX_STEPS - 1) else doneSteps
        val pendingNow = plan.steps.filter { it.status != PlanStepStatus.DONE && it.status != PlanStepStatus.SKIPPED }
        val revisedTitles = critique.revisedPlan.map { LivingPlan.cleanStepTitle(it) }.filter { it.isNotBlank() }
        val remainingSource = if (revisedTitles.isNotEmpty()) revisedTitles else pendingNow.map { it.title }
        val room = (LivingPlan.MAX_STEPS - keptDone.size).coerceAtLeast(0)
        val remaining = remainingSource.take(room)
        val newSteps = ArrayList<PlanStep>(keptDone.size + remaining.size)
        var nextId = 1
        for (step in keptDone) {
            newSteps.add(step.copy(id = nextId++))
        }
        remaining.forEachIndexed { index, title ->
            newSteps.add(
                PlanStep(
                    id = nextId++,
                    title = title,
                    status = if (index == 0) PlanStepStatus.IN_PROGRESS else PlanStepStatus.PENDING
                )
            )
        }
        val bannedApproach = LivingPlan.clip(critique.banApproach, MAX_BAN_CHARS)
        val banned = if (bannedApproach.isBlank()) {
            plan.bannedApproaches
        } else {
            (plan.bannedApproaches + bannedApproach).distinct().takeLast(LivingPlan.MAX_BANNED)
        }
        val strategy = if (critique.newStrategy.isNotBlank()) {
            LivingPlan.clip(critique.newStrategy, LivingPlan.MAX_STRATEGY_CHARS)
        } else {
            plan.strategy
        }
        val critiqueLine = listOf(critique.rootCause, critique.newStrategy)
            .filter { it.isNotBlank() }
            .joinToString(" → ")
        return plan.copy(
            steps = newSteps,
            revision = plan.revision + 1,
            strategy = strategy,
            lastCritique = LivingPlan.clip(critiqueLine, LivingPlan.MAX_CRITIQUE_CHARS),
            bannedApproaches = banned
        )
    }

    /**
     * برومبت النقد النصي: الهدف + الخطة الحالية + آخر [MAX_RECENT_ACTIONS] إجراءات/نتائج فاشلة أو جامدة +
     * سطر الحالة. كل سطر خارجي يمرّ عبر [PromptInjectionSanitizer] قبل الحقن (بيانات لا أوامر).
     */
    fun buildCritiquePrompt(
        userGoal: String,
        plan: LivingPlan?,
        recentActions: List<String>,
        stateLine: String,
        trigger: ReflectionTrigger,
        sanitize: Boolean = true
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Trigger: ${trigger.name} — ${trigger.arabicLabel}")
        sb.appendLine("User goal: ${LivingPlan.clip(userGoal, 300)}")
        if (stateLine.isNotBlank()) {
            val safeState = if (sanitize) {
                PromptInjectionSanitizer.sanitizeScreenText(stateLine, enabled = true).text
            } else stateLine
            sb.appendLine("Current screen state: ${LivingPlan.clip(safeState, 260)}")
        }
        val planText = plan?.formatForPrompt() ?: ""
        if (planText.isNotBlank()) {
            sb.appendLine("Current plan:")
            sb.appendLine(planText)
        } else {
            sb.appendLine("Current plan: (none yet — propose one in revised_plan)")
        }
        val recent = recentActions.filter { it.isNotBlank() }.takeLast(MAX_RECENT_ACTIONS)
        if (recent.isNotEmpty()) {
            sb.appendLine("Last actions & results (failed/stagnant):")
            for (line in recent) {
                val safe = if (sanitize) {
                    PromptInjectionSanitizer.sanitizeScreenText(line, enabled = true).text
                } else line
                sb.appendLine("- ${LivingPlan.clip(safe, MAX_RECENT_LINE_CHARS)}")
            }
        }
        sb.appendLine("Reply ONLY with the strict JSON critique object.")
        return sb.toString().trimEnd()
    }

    /** سطر اللوق/الأثر: «🪞 [مراجعة ذاتية #N] root_cause → new_strategy (خطة جديدة: k خطوات)». */
    fun formatLogLine(revisionNumber: Int, critique: ReflectionCritique): String {
        val parts = ArrayList<String>(4)
        if (critique.rootCause.isNotBlank()) parts += "السبب: ${LivingPlan.clip(critique.rootCause, 140)}"
        if (critique.banApproach.isNotBlank()) parts += "ممنوع: ${LivingPlan.clip(critique.banApproach, 80)}"
        if (critique.newStrategy.isNotBlank()) parts += "البديل: ${LivingPlan.clip(critique.newStrategy, 140)}"
        if (critique.revisedPlan.isNotEmpty()) parts += "خطة جديدة (${critique.revisedPlan.size} خطوات)"
        return "🪞 [مراجعة ذاتية #$revisionNumber] " + parts.joinToString(" · ")
    }

    /** استخراج أول كائن JSON متوازن من نص (يقبل سياج ```json ... ```). */
    internal fun extractJsonObject(raw: String): JSONObject? {
        val cleaned = Regex("""```(?:json)?\s*([\s\S]*?)\s*```""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1) ?: raw
        var start = cleaned.indexOf('{')
        while (start != -1) {
            val candidate = balancedJsonAt(cleaned, start)
            if (candidate != null) {
                try {
                    return JSONObject(candidate)
                } catch (_: Exception) {
                    // جرّب الكائن التالي
                }
            }
            start = cleaned.indexOf('{', start + 1)
        }
        return null
    }

    private fun balancedJsonAt(text: String, start: Int): String? {
        if (start < 0 || start >= text.length || text[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
