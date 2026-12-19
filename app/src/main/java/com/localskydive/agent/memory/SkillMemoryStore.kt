package com.localskydive.agent.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class LearnedStep(
    val action: String,
    val param1: String = "",
    val param2: String = ""
)

data class LearnedSkill(
    val normalizedPhrase: String,
    val originalPhrase: String,
    val kind: String = KIND_INSTANT, // "instant" (0-LLM replay) or "playbook" (guided steps for GUI/file tasks)
    val steps: List<LearnedStep> = emptyList(),
    val playbookHint: String = "",
    val usesCount: Int = 1,
    val taskType: String = "",          // e.g. "remove_friend" — lets the skill apply to a different list/names
    val appPackage: String = "",        // app the path was proven in (e.g. com.snapchat.android)
    val generalizedPhrase: String = "", // command fingerprint without file paths / filenames / digits
    val successCount: Int = 1,
    val failureCount: Int = 0,
    val lastUsedAt: Long = 0L,
    val lastResultNote: String = "",
    val disabled: Boolean = false,
    val revision: Int = 1,
    val source: String = "auto"         // "auto" or "skill_md"
) {
    val successRate: Double
        get() {
            val total = successCount + failureCount
            return if (total <= 0) 1.0 else successCount.toDouble() / total.toDouble()
        }

    companion object {
        const val KIND_INSTANT = "instant"
        const val KIND_PLAYBOOK = "playbook"
    }
}

/**
 * Two-Tier Local Auto-Learning Memory with Skill Evolution (Reflect -> Revise -> Reuse):
 * 1) INSTANT SKILLS: Deterministic OS / Shizuku tool commands -> replayed in <50ms with 0 LLM calls.
 * 2) LEARNED PLAYBOOKS: Multi-step GUI / file workflows -> remembered as real recorded steps (open_app,
 *    tap "label", type, scroll...) so the AI replays a proven path instead of guessing next time.
 *
 * Tracks per-skill success/failure outcomes, auto-revises to shorter proven paths, and auto-disables
 * persistently failing skills.
 */
object SkillMemoryStore {
    private const val FILE_NAME = "learned_skills.json"

    private val instantActions = setOf(
        "open_app", "open_uri", "open_settings", "media_control",
        "get_app_info", "get_device_info", "shizuku_shell"
    )

    /** App name keywords in a command -> canonical package (used to scope generalized playbook matches). */
    private val appKeywordMap: List<Pair<String, List<String>>> = listOf(
        "com.snapchat.android" to listOf("سناب شات", "سنابشات", "سناب", "snapchat"),
        "com.whatsapp" to listOf("واتساب", "واتس", "whatsapp"),
        "com.instagram.android" to listOf("انستقرام", "انستغرام", "انستا", "instagram"),
        "com.zhiliaoapp.musically" to listOf("تيك توك", "تيكتوك", "tiktok"),
        "com.twitter.android" to listOf("تويتر", "twitter"),
        "com.facebook.katana" to listOf("فيس بوك", "فيسبوك", "facebook"),
        "org.telegram.messenger" to listOf("تليجرام", "تلجرام", "telegram")
    )

    /** Task-type keywords: a playbook learned for one list/name applies to any similar command. */
    private val taskTypeKeywords: List<Pair<String, List<String>>> = listOf(
        "remove_friend" to listOf(
            "شيل الصداق", "نشيل الصداق", "ازاله الصداق", "الغاء الصداق", "حذف الصداق", "احذف الصداق",
            "مسح الصداق", "امسح الصداق", "شيل صداق", "نشيل صداق", "حذف صداق", "احذف صداق",
            "شيل صديق", "نشيل صديق", "حذف صديق", "احذف صديق", "ازاله صديق", "مسح صديق", "امسح صديق",
            "حذف صداقه", "احذف صداقه", "ازاله صداقه", "الغاء صداقه",
            "حذف الاصدقاء", "احذف الاصدقاء", "ازاله الاصدقاء", "شيل الاصدقاء", "شيل الاصدقا",
            "حذف الاصدقا", "احذف الاصدقا", "امسح الاصدقاء", "مسح الاصدقاء",
            "remove friend", "remove friends", "remove a friend", "unfriend", "delete friend",
            "delete friends", "remove from friends"
        )
    )

    private val removalVerbTokens = listOf(
        "احذف", "حذف", "شيل", "نشيل", "ازاله", "ازيل", "امسح", "مسح", "الغاء", "الغي",
        "remove", "delete", "unfriend"
    )
    private val friendNounTokens = listOf("صديق", "اصدقاء", "صداقه", "صداق", "friend")

    private val generalStopWords = setOf(
        "الملف", "ملف", "القائمه", "قائمه", "الاسماء", "اسماء", "التاليه", "اللي", "الموجودين",
        "الموجوده", "الموجود", "المختارين", "المختاره", "المختار", "كلهم", "كله", "جميع", "هذا",
        "هذه", "هال", "هاد", "من", "في", "على", "علي", "عن", "الى", "ال", "و",
        "list", "file", "files", "txt", "json", "csv", "md", "the", "from", "with", "for", "and",
        "all", "selected", "these", "those", "this", "that", "in", "on", "of", "to", "my"
    )

    private val generalStopWordsLite = generalStopWords.map { normalizeArabicLite(it) }.toSet()

    private val appAliasTokens = mapOf(
        "سناب" to "snapchat", "سنابشات" to "snapchat", "snapchat" to "snapchat",
        "واتساب" to "whatsapp", "واتس" to "whatsapp", "whatsapp" to "whatsapp",
        "انستا" to "instagram", "انستقرام" to "instagram", "انستغرام" to "instagram",
        "instagram" to "instagram", "تيكتوك" to "tiktok", "تيك" to "tiktok", "tiktok" to "tiktok"
    )

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun normalize(phrase: String): String {
        return phrase.trim()
            .lowercase()
            .replace(Regex("""[\p{Punct}؟،]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    /** Lowercase + strip Arabic diacritics/tatweel and unify alef / ta-marbuta / yaa. */
    fun normalizeArabicLite(text: String): String {
        return text.lowercase()
            .replace(Regex("""[\u064B-\u065F\u0670\u0640]"""), "")
            .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
            .replace('ة', 'ه').replace('ى', 'ي')
    }

    /** Detects the task type (e.g. remove_friend) from command keywords regardless of file/names. */
    fun detectTaskType(command: String): String {
        val norm = normalize(command)
        val lite = normalizeArabicLite(norm)
        for ((type, hints) in taskTypeKeywords) {
            if (hints.any { norm.contains(it) || lite.contains(normalizeArabicLite(it)) }) return type
        }
        if (removalVerbTokens.any { lite.contains(it) } && friendNounTokens.any { lite.contains(it) }) {
            return "remove_friend"
        }
        return ""
    }

    /** Best-effort app package hint from app names in the command ("" if none). */
    fun detectAppHint(command: String): String {
        val norm = normalize(command)
        val lite = normalizeArabicLite(norm)
        for ((pkg, hints) in appKeywordMap) {
            if (hints.any { norm.contains(it) || lite.contains(normalizeArabicLite(it)) }) return pkg
        }
        return ""
    }

    /**
     * Generalized command fingerprint: removes file paths, file names, usernames, digits and filler
     * words so two commands that only differ in list/file/target names produce the same key.
     */
    fun generalizeCommand(command: String): String {
        var s = command.lowercase()
        s = s.replace(Regex("""(?:[a-z]:)?[\\/][^\s]+"""), " ")
        s = s.replace(Regex("""[\p{L}\p{N}_\-]+\.(?:txt|json|csv|md|log|xlsx?|pdf)\b"""), " ")
        s = s.replace(Regex("""@[\w.\-]+"""), " ")
        val norm = normalizeArabicLite(normalize(s))
        val tokens = norm.split(' ').filter { tok ->
            tok.isNotBlank() && tok.length > 1 && !tok.all { it.isDigit() } &&
                tok !in generalStopWords && tok !in generalStopWordsLite
        }.map { appAliasTokens[it] ?: it }
        val deduped = mutableListOf<String>()
        for (t in tokens) {
            if (deduped.lastOrNull() != t) deduped.add(t)
        }
        return deduped.joinToString(" ")
    }

    private fun skillTaskType(skill: LearnedSkill): String =
        skill.taskType.ifBlank { detectTaskType(skill.originalPhrase) }

    private fun skillAppPackage(skill: LearnedSkill): String =
        skill.appPackage.ifBlank { detectAppHint(skill.originalPhrase) }

    private fun skillGeneralized(skill: LearnedSkill): String =
        skill.generalizedPhrase.ifBlank { generalizeCommand(skill.originalPhrase) }

    /** Legacy text-only playbooks are never trusted for destructive social tasks. */
    private fun isUsablePlaybook(skill: LearnedSkill): Boolean {
        if (skill.disabled) return false
        if (skill.kind != LearnedSkill.KIND_PLAYBOOK) return false
        if (skill.steps.isEmpty() && skillTaskType(skill) == "remove_friend" && skill.source != "skill_md") {
            return false
        }
        return true
    }

    fun describeStep(step: LearnedStep): String = when (step.action) {
        "open_app" -> "open_app(${step.param1})"
        "gui_tap" -> if (step.param1.isNotBlank()) "tap(\"${step.param1.take(48)}\")" else "tap"
        "gui_long_press" -> if (step.param1.isNotBlank()) "long_press(\"${step.param1.take(48)}\")" else "long_press"
        "gui_type" -> if (step.param1.isNotBlank()) "type(\"${step.param1.take(48)}\")" else "type"
        "gui_scroll" -> "scroll(${step.param1.ifBlank { "down" }})"
        "gui_back" -> "back"
        "gui_home" -> "home"
        "open_uri" -> "open_uri(${step.param1.take(64)})"
        "open_settings" -> "open_settings(${step.param1})"
        "media_control" -> "media_control(${step.param1})"
        "get_app_info" -> "get_app_info(${step.param1})"
        "shizuku_shell" -> "shizuku_shell(${step.param1.take(64)})"
        else -> step.action
    }

    /** Renders real recorded steps into a usable, compact path (open_app -> tap("...") -> type("...")). */
    fun buildPlaybookHint(steps: List<LearnedStep>, maxSteps: Int = 24): String {
        if (steps.isEmpty()) return ""
        val rendered = mutableListOf<String>()
        for (s in steps) {
            val d = describeStep(s).trim()
            if (d.isBlank()) continue
            if (rendered.lastOrNull() == d) continue
            rendered.add(d)
            if (rendered.size >= maxSteps) break
        }
        return rendered.joinToString(" -> ")
    }

    /** Optional caveat lines for a playbook of [taskType]. */
    fun playbookNotes(taskType: String): String = ""

    /** Appends [playbookNotes] caveats to a hint when applicable. */
    fun withPlaybookNotes(hint: String, taskType: String): String {
        val notes = playbookNotes(taskType)
        if (notes.isBlank() || hint.contains(notes)) return hint
        return if (hint.isBlank()) notes else "$hint | $notes"
    }

    /** Replaces variable target names in recorded steps with {target} so the path generalizes. */
    fun sanitizeSteps(
        steps: List<LearnedStep>,
        targetNames: List<String>,
        taskType: String
    ): List<LearnedStep> {
        val names = targetNames.map { it.trim() }.filter { it.length >= 2 }
        fun scrub(text: String): String {
            var out = text
            for (n in names) {
                out = out.replace(n, "{target}", ignoreCase = true)
            }
            return out
        }
        return steps.map { step ->
            when (step.action) {
                "gui_tap", "gui_long_press" -> step.copy(
                    param1 = scrub(step.param1),
                    param2 = step.param2
                )
                "gui_type" -> step.copy(
                    param1 = if (taskType == "remove_friend" && step.param1.isNotBlank()) {
                        "{target}"
                    } else {
                        scrub(step.param1)
                    }
                )
                "open_uri" -> step.copy(param1 = scrub(step.param1))
                else -> step
            }
        }
    }

    @Synchronized
    fun loadAll(context: Context): MutableList<LearnedSkill> {
        val f = file(context)
        if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText())
            val out = mutableListOf<LearnedSkill>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
                val steps = mutableListOf<LearnedStep>()
                for (j in 0 until stepsArr.length()) {
                    val s = stepsArr.getJSONObject(j)
                    steps.add(
                        LearnedStep(
                            action = s.getString("action"),
                            param1 = s.optString("p1", ""),
                            param2 = s.optString("p2", "")
                        )
                    )
                }
                val uses = obj.optInt("uses", 1).coerceAtLeast(1)
                out.add(
                    LearnedSkill(
                        normalizedPhrase = obj.getString("norm"),
                        originalPhrase = obj.optString("orig", obj.getString("norm")),
                        kind = obj.optString("kind", LearnedSkill.KIND_INSTANT),
                        steps = steps,
                        playbookHint = obj.optString("hint", ""),
                        usesCount = uses,
                        taskType = obj.optString("task_type", ""),
                        appPackage = obj.optString("app", ""),
                        generalizedPhrase = obj.optString("gen_norm", ""),
                        successCount = obj.optInt("success_count", uses),
                        failureCount = obj.optInt("failure_count", 0),
                        lastUsedAt = obj.optLong("last_used_at", 0L),
                        lastResultNote = obj.optString("last_result_note", ""),
                        disabled = obj.optBoolean("disabled", false),
                        revision = obj.optInt("revision", 1),
                        source = obj.optString("source", "auto")
                    )
                )
            }
            out
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun saveAll(context: Context, skills: List<LearnedSkill>) {
        val arr = JSONArray()
        for (skill in skills.takeLast(150)) {
            val stepsArr = JSONArray()
            for (s in skill.steps) {
                stepsArr.put(
                    JSONObject()
                        .put("action", s.action)
                        .put("p1", s.param1)
                        .put("p2", s.param2)
                )
            }
            arr.put(
                JSONObject()
                    .put("norm", skill.normalizedPhrase)
                    .put("orig", skill.originalPhrase)
                    .put("kind", skill.kind)
                    .put("hint", skill.playbookHint)
                    .put("uses", skill.usesCount)
                    .put("task_type", skill.taskType)
                    .put("app", skill.appPackage)
                    .put("gen_norm", skill.generalizedPhrase)
                    .put("success_count", skill.successCount)
                    .put("failure_count", skill.failureCount)
                    .put("last_used_at", skill.lastUsedAt)
                    .put("last_result_note", skill.lastResultNote)
                    .put("disabled", skill.disabled)
                    .put("revision", skill.revision)
                    .put("source", skill.source)
                    .put("steps", stepsArr)
            )
        }
        file(context).writeText(arr.toString())
    }

    @Synchronized
    fun findMatch(context: Context, command: String, currentPackage: String = ""): LearnedSkill? {
        val norm = normalize(command)
        if (norm.length < 3) return null
        val all = loadAll(context)
        val exactIdx = all.indexOfFirst {
            !it.disabled &&
                it.normalizedPhrase == norm &&
                (it.kind != LearnedSkill.KIND_PLAYBOOK || isUsablePlaybook(it))
        }
        val idx = if (exactIdx >= 0) exactIdx else findGeneralizedIndex(all, command, currentPackage)
        if (idx < 0) return null
        val hit = all[idx]
        val updated = hit.copy(
            usesCount = hit.usesCount + 1,
            lastUsedAt = System.currentTimeMillis()
        )
        all[idx] = updated
        saveAll(context, all)
        return updated
    }

    private fun findGeneralizedIndex(all: List<LearnedSkill>, command: String, currentPackage: String): Int {
        val playbookIdx = all.indices.filter { isUsablePlaybook(all[it]) }
        if (playbookIdx.isEmpty()) return -1
        val genQ = generalizeCommand(command)
        val appHint = detectAppHint(command)
        if (genQ.length >= 6) {
            val genCandidates = playbookIdx.filter { skillGeneralized(all[it]) == genQ }
            pickCandidate(all, genCandidates, appHint, currentPackage)?.let { return it }
        }
        val typeQ = detectTaskType(command)
        if (typeQ.isNotBlank()) {
            val typeCandidates = playbookIdx.filter { skillTaskType(all[it]) == typeQ }
            pickCandidate(all, typeCandidates, appHint, currentPackage)?.let { return it }
        }
        return -1
    }

    private fun rankScore(skill: LearnedSkill): Double =
        skill.successRate * skill.usesCount.coerceAtLeast(1)

    private fun pickCandidate(
        all: List<LearnedSkill>,
        candidates: List<Int>,
        appHint: String,
        currentPackage: String
    ): Int? {
        if (candidates.isEmpty()) return null
        if (appHint.isNotBlank()) {
            val byHint = candidates.filter { skillAppPackage(all[it]) == appHint }
            if (byHint.isEmpty()) return null
            return byHint.maxByOrNull { rankScore(all[it]) }
        }
        if (candidates.size == 1) return candidates.first()
        if (currentPackage.isNotBlank()) {
            val byPkg = candidates.filter { skillAppPackage(all[it]) == currentPackage }
            if (byPkg.size == 1) return byPkg.first()
        }
        val pkgSet = candidates.map { skillAppPackage(all[it]) }.toSet()
        if (pkgSet.size == 1) return candidates.maxByOrNull { rankScore(all[it]) }
        return null
    }

    /**
     * Keeps shorter proven playbooks intact: returns true only when an existing playbook has no
     * steps yet or the new candidate path is at least as concise as the existing proven path.
     */
    fun shouldReplacePlaybookSteps(
        existingSteps: List<LearnedStep>,
        candidateSteps: List<LearnedStep>
    ): Boolean {
        if (candidateSteps.isEmpty()) return false
        if (existingSteps.isEmpty()) return true
        return candidateSteps.size <= existingSteps.size
    }

    @Synchronized
    fun rememberSkill(
        context: Context,
        originalCommand: String,
        steps: List<LearnedStep>,
        cleanHistoryTrail: List<String> = emptyList(),
        appPackage: String = "",
        targetNames: List<String> = emptyList()
    ) {
        if (steps.isEmpty()) return
        val norm = normalize(originalCommand)
        if (norm.length < 3) return

        val taskType = detectTaskType(originalCommand)
        val genNorm = generalizeCommand(originalCommand)
        val resolvedApp = appPackage.ifBlank { detectAppHint(originalCommand) }
        val now = System.currentTimeMillis()

        val isPureInstant = steps.all { it.action in instantActions }
        val newSkill = if (isPureInstant) {
            LearnedSkill(
                normalizedPhrase = norm,
                originalPhrase = originalCommand.trim(),
                kind = LearnedSkill.KIND_INSTANT,
                steps = steps,
                playbookHint = "",
                usesCount = 1,
                taskType = taskType,
                appPackage = resolvedApp,
                generalizedPhrase = genNorm,
                successCount = 1,
                failureCount = 0,
                lastUsedAt = now,
                lastResultNote = "تم الحفظ التلقائي",
                disabled = false,
                revision = 1,
                source = "auto"
            )
        } else {
            val safeSteps = sanitizeSteps(steps, targetNames, taskType).take(60)
            val stepsHint = buildPlaybookHint(safeSteps)
            val fallbackSummary = cleanHistoryTrail
                .filterNot { it.startsWith("Blocked") || it.startsWith("⚠️") || it.startsWith("Previous response") }
                .distinct()
                .take(8)
                .joinToString(" -> ")
            val hint = stepsHint.ifBlank { fallbackSummary }
            if (hint.isBlank()) return
            LearnedSkill(
                normalizedPhrase = norm,
                originalPhrase = originalCommand.trim(),
                kind = LearnedSkill.KIND_PLAYBOOK,
                steps = safeSteps,
                playbookHint = hint,
                usesCount = 1,
                taskType = taskType,
                appPackage = resolvedApp,
                generalizedPhrase = genNorm,
                successCount = 1,
                failureCount = 0,
                lastUsedAt = now,
                lastResultNote = "تم الحفظ التلقائي",
                disabled = false,
                revision = 1,
                source = "auto"
            )
        }

        val loaded = loadAll(context)
        val all = if (newSkill.kind == LearnedSkill.KIND_PLAYBOOK && newSkill.taskType.isNotBlank()) {
            loaded.filterNot {
                it.kind == LearnedSkill.KIND_PLAYBOOK && it.steps.isEmpty() &&
                    skillTaskType(it) == newSkill.taskType && it.source != "skill_md"
            }.toMutableList()
        } else {
            loaded
        }
        val existingIdx = all.indexOfFirst { existing ->
            existing.normalizedPhrase == norm ||
                (newSkill.kind == LearnedSkill.KIND_PLAYBOOK &&
                    existing.kind == LearnedSkill.KIND_PLAYBOOK &&
                    newSkill.taskType.isNotBlank() &&
                    skillTaskType(existing) == newSkill.taskType &&
                    newSkill.appPackage.isNotBlank() &&
                    skillAppPackage(existing) == newSkill.appPackage)
        }
        if (existingIdx >= 0) {
            val prev = all[existingIdx]
            val keepShorterPrev = newSkill.kind == LearnedSkill.KIND_PLAYBOOK &&
                prev.kind == LearnedSkill.KIND_PLAYBOOK &&
                !shouldReplacePlaybookSteps(prev.steps, newSkill.steps)
            all[existingIdx] = if (keepShorterPrev) {
                prev.copy(
                    usesCount = prev.usesCount + 1,
                    successCount = prev.successCount + 1,
                    lastUsedAt = now,
                    disabled = false
                )
            } else {
                newSkill.copy(
                    usesCount = prev.usesCount + 1,
                    successCount = prev.successCount + 1,
                    failureCount = prev.failureCount,
                    revision = prev.revision + 1,
                    disabled = false
                )
            }
        } else {
            all.add(newSkill)
        }
        saveAll(context, all)
    }

    /**
     * Skill Evolution (Reflect -> Revise -> Reuse, arXiv:2609.17653):
     * Records run outcome, upgrades to a shorter proven path when found, and auto-quarantines
     * skills that fail repeatedly (<40% success after 3+ failures).
     */
    @Synchronized
    fun recordOutcome(
        context: Context,
        normalizedPhrase: String,
        succeeded: Boolean,
        revisedSteps: List<LearnedStep> = emptyList(),
        note: String = "",
        targetNames: List<String> = emptyList()
    ): LearnedSkill? {
        if (normalizedPhrase.isBlank()) return null
        val all = loadAll(context)
        val idx = all.indexOfFirst { it.normalizedPhrase == normalizedPhrase }
        if (idx < 0) return null

        val prev = all[idx]
        val now = System.currentTimeMillis()
        val updated = if (succeeded) {
            val shouldReviseSteps = revisedSteps.isNotEmpty() &&
                (prev.steps.isEmpty() || revisedSteps.size < prev.steps.size)
            if (shouldReviseSteps) {
                val safeSteps = sanitizeSteps(revisedSteps, targetNames, skillTaskType(prev)).take(60)
                val newHint = buildPlaybookHint(safeSteps).ifBlank { prev.playbookHint }
                prev.copy(
                    successCount = prev.successCount + 1,
                    lastUsedAt = now,
                    lastResultNote = note.ifBlank { "نجاح + تحسين المسار (${safeSteps.size} خطوة)" }.take(140),
                    steps = safeSteps,
                    playbookHint = newHint,
                    revision = prev.revision + 1,
                    disabled = false
                )
            } else {
                prev.copy(
                    successCount = prev.successCount + 1,
                    lastUsedAt = now,
                    lastResultNote = note.ifBlank { "نجاح التنفيذ" }.take(140),
                    disabled = false
                )
            }
        } else {
            val nextFail = prev.failureCount + 1
            val total = prev.successCount + nextFail
            val nextRate = if (total <= 0) 0.0 else prev.successCount.toDouble() / total.toDouble()
            val quarantine = nextFail >= 3 && nextRate < 0.4
            prev.copy(
                failureCount = nextFail,
                lastUsedAt = now,
                lastResultNote = note.ifBlank { "تعذر الإكمال" }.take(140),
                disabled = quarantine || prev.disabled
            )
        }
        all[idx] = updated
        saveAll(context, all)
        return updated
    }

    @Synchronized
    fun setDisabled(context: Context, normalizedPhrase: String, disabled: Boolean): Boolean {
        val all = loadAll(context)
        val idx = all.indexOfFirst { it.normalizedPhrase == normalizedPhrase }
        if (idx < 0) return false
        all[idx] = all[idx].copy(disabled = disabled)
        saveAll(context, all)
        return true
    }

    @Synchronized
    fun deleteSkill(context: Context, normalizedPhrase: String): Boolean {
        val all = loadAll(context)
        val removed = all.removeAll { it.normalizedPhrase == normalizedPhrase }
        if (removed) saveAll(context, all)
        return removed
    }

    @Synchronized
    fun upsertImportedSkill(context: Context, skill: LearnedSkill) {
        val all = loadAll(context)
        val idx = all.indexOfFirst { it.normalizedPhrase == skill.normalizedPhrase }
        if (idx >= 0) {
            val prev = all[idx]
            all[idx] = skill.copy(
                usesCount = prev.usesCount,
                successCount = prev.successCount,
                failureCount = prev.failureCount,
                revision = prev.revision + 1
            )
        } else {
            all.add(skill)
        }
        saveAll(context, all)
    }

    @Synchronized
    fun count(context: Context): Int = loadAll(context).size

    @Synchronized
    fun clearAll(context: Context) {
        val f = file(context)
        if (f.exists()) f.delete()
    }
}
