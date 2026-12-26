package com.localskydive.agent.engine

import android.content.Context
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.memory.AgentSkillLibrary
import com.localskydive.agent.safety.PromptInjectionSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thinking Brain v3 — Level 1 (3.3): تعلّم ما بعد التشغيل (Post-Run Self-Learning).
 *
 * بعد تشغيل **ناجح** استغرق [MIN_STEPS] خطوات فأكثر أو حدث فيه انعكاس واحد على الأقل، وبشرط
 * [AgentPreferences.autoLearnSkillsEnabled] (افتراضي true): كوروتين خلفي **غير حاجب** يستدعي الموديل
 * بحد [MAX_TOKENS] توكنز فقط ليسأل: هل هناك درس جديد عن هذا التطبيق؟
 *  - النتيجة `{"lesson": ""}` ⇒ لا شيء يُحفظ.
 *  - أو 1–3 نقاط ⇒ تُدمج في `filesDir/skills/learned_<app>.md` عبر [AgentSkillLibrary.appendLesson]
 *    (مهارة متعلمة مربوطة بحزمة التطبيق، تظهر في الفهرس المختصر للـsystem prompt).
 *
 * كل النصوص المستخرجة من التشغيل (الأخطاء/المسار الناجح) تمرّ عبر [PromptInjectionSanitizer] قبل البرومبت.
 * المنطق النقي ([eligible], [buildPrompt], [parseLesson]) يُختبر في ThinkingBrainLevel1Test.
 */
object PostRunReflector {
    const val MAX_TOKENS = 350
    const val MIN_STEPS = 4
    const val MAX_LESSONS = 3
    const val MAX_LESSON_CHARS = 140
    const val MAX_FAILURES_IN_PROMPT = 4

    const val SYSTEM_PROMPT: String =
        "You extract durable, reusable device/app lessons from one finished Android agent run. " +
            "Reply with ONLY one JSON object (no markdown): {\"lesson\":\"\"} when nothing novel was learned, " +
            "or {\"lessons\":[\"lesson 1\",\"lesson 2\"]} with at most 3 short bullet lessons " +
            "(each <=140 chars, specific to the app/package, actionable next time, no secrets/OTP/passwords)."

    /** مدخلات التشغيل المكتمل لتلخيص الدرس. */
    data class RunInput(
        val goal: String,
        val appsVisited: List<String> = emptyList(),
        val failures: List<String> = emptyList(),
        val workingPath: String = "",
        val steps: Int = 0,
        val reflections: Int = 0,
        val appPackage: String = ""
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val defaultClient = LocalVlmClient()

    /** شرط التشغيل: مفعّل + هدف غير فارغ + (خطوات ≥ 4 أو انعكاس ≥ 1). */
    fun eligible(input: RunInput, enabled: Boolean): Boolean =
        enabled && input.goal.isNotBlank() && (input.steps >= MIN_STEPS || input.reflections >= 1)

    /** برومبت المستخدم: الهدف + التطبيقات + الأخطاء + المسار الناجح (كل سطر عبر PromptInjectionSanitizer). */
    fun buildPrompt(input: RunInput): String {
        val sb = StringBuilder()
        sb.appendLine("Goal: ${LivingPlan.clip(input.goal, 300)}")
        val apps = (input.appsVisited + input.appPackage).map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (apps.isNotEmpty()) sb.appendLine("Apps/packages visited: ${apps.joinToString(", ")}")
        sb.appendLine("Steps: ${input.steps} · self-reflections: ${input.reflections}")
        if (input.failures.isNotEmpty()) {
            sb.appendLine("Failures encountered:")
            input.failures.filter { it.isNotBlank() }.take(MAX_FAILURES_IN_PROMPT).forEach { line ->
                val safe = PromptInjectionSanitizer.sanitizeScreenText(line, enabled = true).text
                sb.appendLine("- ${LivingPlan.clip(safe, 180)}")
            }
        }
        if (input.workingPath.isNotBlank()) {
            val safePath = PromptInjectionSanitizer.sanitizeScreenText(input.workingPath, enabled = true).text
            sb.appendLine("Final working path: ${LivingPlan.clip(safePath, 400)}")
        }
        sb.appendLine("Return {\"lesson\":\"\"} if nothing novel, or {\"lessons\":[...]} with 1-3 concise lessons.")
        return sb.toString().trimEnd()
    }

    /**
     * تحليل رد الموديل: JSON فيه `lesson` (نص، فارغ = لا شيء) أو `lessons` (مصفوفة نصوص).
     * يعيد 1..3 نقاط منظّفة (بلا رموز تعداد، سطر واحد، ≤ [MAX_LESSON_CHARS]) أو قائمة فارغة.
     */
    fun parseLesson(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val obj = ReflectorEngine.extractJsonObject(raw) ?: return emptyList()
        val out = ArrayList<String>()
        fun add(rawLine: String) {
            val cleaned = rawLine
                .replace(Regex("""[\r\n\t]+"""), " ")
                .replace(Regex("""^\s*[-*•\d.)]+\s*"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (cleaned.isBlank()) return
            val clipped = if (cleaned.length > MAX_LESSON_CHARS) cleaned.take(MAX_LESSON_CHARS).trimEnd() else cleaned
            if (out.none { it.equals(clipped, ignoreCase = true) }) out.add(clipped)
        }
        val arr: JSONArray? = obj.optJSONArray("lessons") ?: obj.optJSONArray("bullets")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_LESSONS) break
                val v = arr.opt(i) ?: continue
                if (v == JSONObject.NULL) continue
                add(v.toString())
            }
        } else {
            val text = obj.optString("lesson", obj.optString("lesson_text", "")).trim()
            if (text.isNotEmpty()) {
                if (!text.contains('\n') && !text.startsWith("- ") && !text.startsWith("* ")) {
                    add(text)
                } else {
                    text.lines().forEach { if (out.size < MAX_LESSONS) add(it) }
                }
            }
        }
        return out.take(MAX_LESSONS)
    }

    /**
     * إطلاق التعلّم الخلفي غير الحاجب بعد تشغيل ناجح. يعيد true إن أُطلق الكوروتين.
     * لا يرمي أي استثناء على مسار التشغيل (كل شيء داخل runCatching/launch).
     */
    fun launchIfEligible(
        context: Context,
        prefs: AgentPreferences,
        input: RunInput,
        client: LocalVlmClient = defaultClient,
        onDone: (List<String>) -> Unit = {}
    ): Boolean {
        val enabled = try {
            prefs.autoLearnSkillsEnabled
        } catch (_: Throwable) {
            false
        }
        if (!eligible(input, enabled)) return false
        val appCtx = try {
            context.applicationContext ?: context
        } catch (_: Throwable) {
            context
        }
        return try {
            scope.launch {
                val saved = try {
                    runOnce(appCtx, prefs, input, client)
                } catch (_: Throwable) {
                    emptyList()
                }
                try {
                    onDone(saved)
                } catch (_: Throwable) {
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** تنفيذ استدعاء واحد بحد [MAX_TOKENS] وحفظ النقاط في مهارة `learned_<app>.md`. */
    suspend fun runOnce(
        context: Context,
        prefs: AgentPreferences,
        input: RunInput,
        client: LocalVlmClient = defaultClient
    ): List<String> {
        val targetApp = input.appPackage.ifBlank { input.appsVisited.firstOrNull().orEmpty() }.trim()
        if (targetApp.isBlank()) return emptyList()
        val res = client.completeTextOnly(
            baseUrl = prefs.activeBaseUrl(),
            modelName = prefs.activeModelName(),
            apiKey = prefs.activeApiKey(),
            isExternal = prefs.useExternalApi,
            systemPrompt = SYSTEM_PROMPT,
            userPrompt = buildPrompt(input),
            maxTokens = MAX_TOKENS
        )
        if (res.error.isNotBlank()) {
            logQuietly("🌱 [تعلّم بعد التشغيل] تعذّر الاستدعاء: ${res.error.take(120)}")
            return emptyList()
        }
        val lessons = parseLesson(res.content)
        if (lessons.isEmpty()) {
            logQuietly("🌱 [تعلّم بعد التشغيل] لا جديد (${res.elapsedMs}ms)")
            return emptyList()
        }
        val ok = AgentSkillLibrary.appendLesson(context, targetApp, lessons)
        if (!ok) {
            logQuietly("🌱 [تعلّم بعد التشغيل] فشل حفظ الدرس لـ$targetApp")
            return emptyList()
        }
        logQuietly("🌱 [تعلّم بعد التشغيل] حُفظ ${lessons.size} درس في learned_${targetApp.lowercase()}.md: ${lessons.first().take(90)}")
        return lessons
    }

    private fun logQuietly(line: String) {
        try {
            AgentOrchestrator.logEvent(line)
        } catch (_: Throwable) {
        }
    }
}
