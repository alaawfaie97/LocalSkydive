package com.localskydive.agent.engine

/**
 * Thinking Brain v3 — Level 1 (3.1): «الخطة الحيّة» (Living Plan).
 *
 * خطة متعدّدة الخطوات تعيش داخل تشغيلة الوكيل وتتحدّث في نفس JSON الإجراء (بلا أي استدعاء إضافي):
 *  - `"plan": ["Find latest CV", "Extract & save text", "Verify saved path"]` (تُنشئ أو تستبدل الخطة —
 *    سقف [LivingPlan.MAX_STEPS] خطوة × [LivingPlan.MAX_STEP_TITLE_CHARS] حرف لكل عنوان).
 *  - `"plan_done": [1]` / `"plan_current": 2` / `"plan_evidence": "Found Resume.pdf"` (تُحدّث الحالات
 *    والدليل على الخطوة الحالية/المُنجزة).
 *
 * [LivingPlan.formatForPrompt] يعيد قائمة مختصرة ≤ [LivingPlan.MAX_PROMPT_CHARS] حرفاً تُحقن في
 * `LocalVlmClient.decideNextAction` كقسم **pinned** مستقل عن «History & tool outputs» فلا يُقتطع بعد 6 أدوار.
 *
 * كل المنطق هنا نقي (JVM بلا أندرويد) ويُختبر في ThinkingBrainLevel1Test.
 */
enum class PlanStepStatus { PENDING, IN_PROGRESS, DONE, SKIPPED, BLOCKED }

data class PlanStep(
    val id: Int,
    val title: String,
    val status: PlanStepStatus = PlanStepStatus.PENDING,
    val evidence: String = ""
)

/**
 * فرق خطة مستخرج من JSON رد النموذج ([LocalVlmClient.extractPlanUpdate]).
 * كل الحقول اختيارية؛ [isEmpty] = true تعني «لا تحديث خطة في هذا الرد».
 */
data class PlanDelta(
    val plan: List<String>? = null,
    val done: List<Int> = emptyList(),
    val current: Int? = null,
    val evidence: String = ""
) {
    val isEmpty: Boolean
        get() = plan == null && done.isEmpty() && current == null && evidence.isBlank()
}

data class LivingPlan(
    val goal: String,
    val strategy: String = "",
    val steps: List<PlanStep> = emptyList(),
    val revision: Int = 1,
    val lastCritique: String = "",
    val bannedApproaches: List<String> = emptyList()
) {
    companion object {
        const val MAX_STEPS = 8
        const val MAX_STEP_TITLE_CHARS = 100
        const val MAX_PROMPT_CHARS = 700
        const val MAX_EVIDENCE_CHARS = 80
        const val MAX_BANNED = 6
        const val MAX_STRATEGY_CHARS = 160
        const val MAX_CRITIQUE_CHARS = 160
        const val MAX_PROGRESS_TITLE_CHARS = 40

        private const val MAX_STRATEGY_IN_PROMPT = 96
        private const val MAX_BANNED_IN_PROMPT = 44
        private const val MAX_CRITIQUE_IN_PROMPT = 72
        private const val MAX_EVIDENCE_IN_PROMPT = 34
        private const val MAX_BANNED_SHOWN = 2

        /** قصّ آمن: لا يتجاوز [max] حرفاً أبداً (مع «…» عند القص). */
        fun clip(raw: String, max: Int): String {
            if (max <= 0) return ""
            val s = raw.replace(Regex("""\s+"""), " ").trim()
            if (s.length <= max) return s
            if (max == 1) return "…"
            return s.take(max - 1).trimEnd() + "…"
        }

        /** تنظيف عنوان خطوة من النموذج (أسطر/مسافات زائدة + سقف 100 حرف). */
        fun cleanStepTitle(raw: String): String =
            raw.replace(Regex("""[\r\n\t]+"""), " ").replace(Regex(""" {2,}"""), " ").trim()
                .let { if (it.length > MAX_STEP_TITLE_CHARS) it.take(MAX_STEP_TITLE_CHARS).trimEnd() else it }

        /** يبني خطة أولية من عناوين (تُستخدم من `"plan": [...]` أو من اختبارات). */
        fun fromTitles(goal: String, titles: List<String>): LivingPlan {
            val cleaned = titles.map { cleanStepTitle(it) }.filter { it.isNotBlank() }.take(MAX_STEPS)
            return LivingPlan(
                goal = goal,
                steps = cleaned.mapIndexed { index, title -> PlanStep(id = index + 1, title = title) }
            )
        }

        /** رمز حالة قصير ثابت للعرض في البرومبت والاختبارات. */
        fun statusMark(status: PlanStepStatus): String = when (status) {
            PlanStepStatus.PENDING -> "[ ]"
            PlanStepStatus.IN_PROGRESS -> "[>]"
            PlanStepStatus.DONE -> "[x]"
            PlanStepStatus.SKIPPED -> "[-]"
            PlanStepStatus.BLOCKED -> "[!]"
        }
    }

    /** الخطوة الجارية: أول IN_PROGRESS ثم أول PENDING (null إن اكتملت كل الخطوات). */
    fun currentStep(): PlanStep? =
        steps.firstOrNull { it.status == PlanStepStatus.IN_PROGRESS }
            ?: steps.firstOrNull { it.status == PlanStepStatus.PENDING }

    /** عدد الخطوات المنجزة (DONE أو SKIPPED). */
    fun doneCount(): Int = steps.count { it.status == PlanStepStatus.DONE || it.status == PlanStepStatus.SKIPPED }

    /** شريحة التقدّم للعرض (Now Bar / الإعلان القصير): «2/4 · استخراج النص» أو فراغ. */
    fun progressLabel(): String {
        if (steps.isEmpty()) return ""
        val cur = currentStep() ?: return "${doneCount()}/${steps.size} · مكتمل"
        val pos = steps.indexOfFirst { it.id == cur.id }.coerceAtLeast(0) + 1
        return "$pos/${steps.size} · ${clip(cur.title, MAX_PROGRESS_TITLE_CHARS)}"
    }

    /**
     * تطبيق تحديث الخطة القادم من JSON النموذج:
     *  - وجود `plan` ⇒ استبدال كامل للخطوات (بحالات PENDING) مع الإبقاء على رقم المراجعة.
     *  - `plan_done` ⇒ تحويل الخطوات المحدّدة (1-based) إلى DONE.
     *  - `plan_current` ⇒ تعليم الخطوة المحدّدة IN_PROGRESS وترجيع IN_PROGRESS الأخرى إلى PENDING.
     *  - `plan_evidence` ⇒ يُلصق بآخر خطوة أُنجزت في هذا التحديث، وإلا بالخطوة الجارية، وإلا بآخر DONE.
     */
    fun applyDelta(delta: PlanDelta): LivingPlan {
        if (delta.isEmpty) return this
        if (delta.plan != null) {
            val titles = delta.plan.map { cleanStepTitle(it) }.filter { it.isNotBlank() }.take(MAX_STEPS)
            if (titles.isEmpty()) return this
            val newSteps = titles.mapIndexed { index, title -> PlanStep(id = index + 1, title = title) }
            return copy(steps = newSteps)
        }
        var stepsNow = steps
        if (stepsNow.isEmpty()) return this
        val doneIds = delta.done.filter { it in 1..stepsNow.size }.toSet()
        if (doneIds.isNotEmpty()) {
            stepsNow = stepsNow.map { step ->
                if (step.id in doneIds) step.copy(status = PlanStepStatus.DONE) else step
            }
        }
        delta.current?.takeIf { it in 1..stepsNow.size }?.let { currentId ->
            stepsNow = stepsNow.map { step ->
                when {
                    step.id == currentId -> step.copy(status = PlanStepStatus.IN_PROGRESS)
                    step.status == PlanStepStatus.IN_PROGRESS -> step.copy(status = PlanStepStatus.PENDING)
                    else -> step
                }
            }
        }
        val evidence = clip(delta.evidence, MAX_EVIDENCE_CHARS)
        if (evidence.isNotEmpty()) {
            val targetId = doneIds.maxOrNull()
                ?: stepsNow.firstOrNull { it.status == PlanStepStatus.IN_PROGRESS }?.id
                ?: stepsNow.lastOrNull { it.status == PlanStepStatus.DONE }?.id
            if (targetId != null) {
                stepsNow = stepsNow.map { step ->
                    if (step.id == targetId) step.copy(evidence = evidence) else step
                }
            }
        }
        return if (stepsNow == steps) this else copy(steps = stepsNow)
    }

    /**
     * قائمة الخطة المختصرة للبرومبت — **≤ [maxChars] حرفاً دائماً** (افتراضياً 700).
     * كل سطر: `id. [mark] title — evidence`؛ ثم Strategy / AVOID / Last critique بحدود قصيرة.
     * تُعيد "" إن كانت الخطة بلا خطوات وبلا استراتيجية/تقييدات.
     */
    fun formatForPrompt(maxChars: Int = MAX_PROMPT_CHARS): String {
        if (steps.isEmpty() && strategy.isBlank() && bannedApproaches.isEmpty() && lastCritique.isBlank()) return ""
        if (maxChars <= 0) return ""
        val header = "LIVING PLAN rev$revision · ${doneCount()}/${steps.size} done — update in the SAME JSON: " +
            "plan_done:[n], plan_current:n, plan_evidence:\"...\"; resend plan:[...] to replace."
        val trailerParts = ArrayList<String>(3)
        if (strategy.isNotBlank()) trailerParts += "Strategy: ${clip(strategy, MAX_STRATEGY_IN_PROMPT)}"
        if (bannedApproaches.isNotEmpty()) {
            trailerParts += "AVOID: " + bannedApproaches.takeLast(MAX_BANNED_SHOWN).joinToString(" | ") {
                clip(it, MAX_BANNED_IN_PROMPT)
            }
        }
        if (lastCritique.isNotBlank()) trailerParts += "Last critique: ${clip(lastCritique, MAX_CRITIQUE_IN_PROMPT)}"
        var trailer = trailerParts.joinToString("\n")
        // لو التذييل وحده يتجاوز السقف (خطة بلا خطوات) يُقصّ كاملاً.
        if (trailer.length > maxChars) trailer = clip(trailer, maxChars)
        val headerClipped = if (header.length > maxChars) header.take(maxChars) else header
        if (steps.isEmpty()) {
            val joined = listOf(headerClipped, trailer).filter { it.isNotBlank() }.joinToString("\n")
            return if (joined.length <= maxChars) joined else joined.take(maxChars)
        }
        val sb = StringBuilder(headerClipped)
        var used = headerClipped.length
        val trailerReserve = if (trailer.isNotEmpty()) trailer.length + 1 else 0
        for ((index, step) in steps.withIndex()) {
            val linesLeft = steps.size - index
            val avail = (maxChars - used - 1 - trailerReserve - (linesLeft - 1)) / linesLeft
            if (avail <= 0) break
            val line = buildStepLine(step, avail)
            if (line.isEmpty()) break
            sb.append('\n').append(line)
            used += 1 + line.length
        }
        if (trailer.isNotEmpty() && used + 1 + trailer.length <= maxChars) {
            sb.append('\n').append(trailer)
        }
        val out = sb.toString()
        return if (out.length <= maxChars) out else out.take(maxChars)
    }

    private fun buildStepLine(step: PlanStep, maxLen: Int): String {
        if (maxLen <= 0) return ""
        val prefix = "${step.id}. ${statusMark(step.status)} "
        if (maxLen <= prefix.length + 2) return prefix.take(maxLen)
        val bodyBudget = maxLen - prefix.length
        val evidence = clip(step.evidence, MAX_EVIDENCE_IN_PROMPT)
        if (evidence.isEmpty()) return prefix + clip(step.title, bodyBudget)
        val evidenceAllow = evidence.length
        val titleAllow = bodyBudget - 3 - evidenceAllow // « — »
        if (titleAllow < 10) return prefix + clip(step.title, bodyBudget)
        return prefix + clip(step.title, titleAllow) + " — " + evidence
    }
}
