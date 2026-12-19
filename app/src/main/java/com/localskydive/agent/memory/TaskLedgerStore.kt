package com.localskydive.agent.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Fixed task record for a multi-target task: the targets the user picked, what is already done,
 * what remains, and the latest UI evidence of success. Persisted so a follow-up / corrective
 * command ("انا مختار اسمين") resumes the same targets instead of re-opening pick_items.
 */
data class TaskLedger(
    val goal: String = "",
    val taskType: String = "",
    val appPackage: String = "",
    val targets: List<String> = emptyList(),
    val done: List<String> = emptyList(),
    val lastSuccessEvidence: String = "",
    val updatedAt: Long = 0L,
    /** Real Snapchat @handles discovered when a display-name target's profile was opened. */
    val handles: Map<String, String> = emptyMap()
) {
    val remaining: List<String>
        get() = targets.filter { t -> done.none { it.equals(t, ignoreCase = true) } }

    fun isDone(name: String): Boolean = done.any { it.equals(name, ignoreCase = true) }

    fun markDone(name: String): TaskLedger {
        if (name.isBlank() || isDone(name)) return this
        return copy(done = done + name, updatedAt = System.currentTimeMillis())
    }

    /** Stored real handle (without "@") for a target name, or "" when unknown. */
    fun handleFor(target: String): String =
        handles.entries.firstOrNull { it.key.equals(target, ignoreCase = true) }?.value.orEmpty()

    /**
     * Records the real @handle seen on a target's profile so the next run can open it directly
     * with snapchat://add/{handle} instead of ambiguous in-app navigation.
     */
    fun withHandle(target: String, handle: String): TaskLedger {
        val clean = handle.trim().removePrefix("@")
        if (target.isBlank() || !clean.matches(Regex("^[A-Za-z0-9._-]{3,30}$"))) return this
        val existing = handles.entries.firstOrNull { it.key.equals(target, ignoreCase = true) }
        if (existing != null && existing.value.equals(clean, ignoreCase = true)) return this
        val next = LinkedHashMap(handles)
        if (existing != null) next.remove(existing.key)
        next[target] = clean
        return copy(handles = next, updatedAt = System.currentTimeMillis())
    }
}

object TaskLedgerStore {
    private const val FILE_NAME = "task_ledger.json"
    private const val FOLLOWUP_WINDOW_MS = 2 * 60 * 60 * 1000L

    /** Wording that signals a correction / continuation of the previous session. */
    private val correctiveMarkers = listOf(
        "مختار", "اختيار", "اخترت", "كمل", "اكمل", "الباقي", "المتبقي", "بس", "صح", "وقفت",
        "دخلت", "لا تدخل", "مابدي", "مش عايز", "continue", "remaining", "selected", "next", "resume"
    )
    private val fileMentionRegex = Regex("""[\p{L}\p{N}_\-]+\.(?:txt|json|csv|md|log)\b""", RegexOption.IGNORE_CASE)
    private val explicitNewTaskMarkers = listOf("قائمه جديده", "قائمة جديدة", "من جديد")

    private val newSelectionRequestMarkers = listOf(
        "بدي حدد", "ابي احدد", "ابغي احدد", "اريد تحديد", "حدد من", "احدد من",
        "بدي اختار", "ابي اختار", "اختار من", "اختيار من", "بملف", "ملف خارجي",
        "من ملف", "من الملف", "قائمه الاصدقاء", "قائمه اصدقاء",
        "from file", "external file", "pick from", "select from", "choose from",
        "let me pick", "let me select", "let me choose"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val alreadySelectedMarkers = listOf(
        "انا مختار", "اخترت", "كمل الباقي", "اكمل الباقي", "الباقي", "المتبقي",
        "كمل", "اكمل", "resume", "continue", "remaining"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    /**
     * True when the user is explicitly asking to pick/select new items from a file or list,
     * so any older Task Ledger must be cleared instead of resumed.
     */
    fun requestsFreshSelection(command: String): Boolean {
        val lite = SkillMemoryStore.normalizeArabicLite(SkillMemoryStore.normalize(command))
        if (alreadySelectedMarkers.any { lite.contains(it) }) return false
        return fileMentionRegex.containsMatchIn(command) ||
            newSelectionRequestMarkers.any { lite.contains(it) } ||
            explicitNewTaskMarkers.any { lite.contains(SkillMemoryStore.normalizeArabicLite(it)) }
    }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun load(context: Context): TaskLedger? {
        val f = file(context)
        if (!f.exists()) return null
        return try {
            val obj = JSONObject(f.readText())
            TaskLedger(
                goal = obj.optString("goal", ""),
                taskType = obj.optString("task_type", ""),
                appPackage = obj.optString("app", ""),
                targets = readList(obj.optJSONArray("targets")),
                done = readList(obj.optJSONArray("done")),
                lastSuccessEvidence = obj.optString("evidence", ""),
                updatedAt = obj.optLong("updated_at", 0L),
                handles = readMap(obj.optJSONObject("handles"))
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun readMap(map: JSONObject?): Map<String, String> {
        if (map == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = map.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = map.optString(k, "").trim()
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun readList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    @Synchronized
    fun save(context: Context, ledger: TaskLedger) {
        try {
            val targetsArr = JSONArray()
            for (t in ledger.targets) targetsArr.put(t)
            val doneArr = JSONArray()
            for (d in ledger.done) doneArr.put(d)
            val obj = JSONObject()
                .put("goal", ledger.goal)
                .put("task_type", ledger.taskType)
                .put("app", ledger.appPackage)
                .put("targets", targetsArr)
                .put("done", doneArr)
                .put("evidence", ledger.lastSuccessEvidence)
                .put("updated_at", ledger.updatedAt)
            if (ledger.handles.isNotEmpty()) {
                val handlesObj = JSONObject()
                for ((k, v) in ledger.handles) handlesObj.put(k, v)
                obj.put("handles", handlesObj)
            }
            file(context).writeText(obj.toString())
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun clear(context: Context) {
        val f = file(context)
        if (f.exists()) f.delete()
    }

    /**
     * True when a new command looks like a follow-up/correction of the saved ledger
     * (same task type, same app, or corrective wording) so the saved targets should be restored.
     */
    fun isFollowUp(ledger: TaskLedger, command: String, @Suppress("UNUSED_PARAMETER") currentPackage: String = ""): Boolean {
        if (ledger.targets.isEmpty() || ledger.remaining.isEmpty()) return false
        if (ledger.updatedAt > 0L && System.currentTimeMillis() - ledger.updatedAt > FOLLOWUP_WINDOW_MS) return false
        val lite = SkillMemoryStore.normalizeArabicLite(SkillMemoryStore.normalize(command))
        val looksCorrective = correctiveMarkers.any { lite.contains(SkillMemoryStore.normalizeArabicLite(it)) }
        val mentionsFile = fileMentionRegex.containsMatchIn(command)
        val explicitNew = explicitNewTaskMarkers.any { lite.contains(SkillMemoryStore.normalizeArabicLite(it)) }
        val taskType = SkillMemoryStore.detectTaskType(command)
        val sameTask = ledger.taskType.isNotBlank() && taskType == ledger.taskType
        if (explicitNew) return false
        if (requestsFreshSelection(command)) return false
        return looksCorrective || (sameTask && !mentionsFile)
    }

    /**
     * Pinned context block injected on every step (never truncated): ledger state
     * (selected / done / remaining / last success evidence) + user selection + recent sessions.
     */
    fun buildPinnedBlock(
        ledger: TaskLedger?,
        userSelectionText: String = "",
        previousSession: Boolean = false,
        goalIsRemoveFriend: Boolean = false,
        recentSessionsText: String = ""
    ): String {
        val sb = StringBuilder()
        if (ledger != null && ledger.targets.isNotEmpty()) {
            sb.appendLine("=== TASK LEDGER (persistent — never forget) ===")
            sb.appendLine("Task: ${ledger.taskType.ifBlank { "general" }}")
            if (ledger.goal.isNotBlank()) sb.appendLine("Original goal: ${ledger.goal.take(240)}")
            if (ledger.appPackage.isNotBlank()) sb.appendLine("App: ${ledger.appPackage}")
            sb.appendLine("Selected targets (${ledger.targets.size}): ${ledger.targets.joinToString(", ")}")
            sb.appendLine("Done (${ledger.done.size}): ${ledger.done.joinToString(", ").ifBlank { "none yet" }}")
            sb.appendLine("Remaining (${ledger.remaining.size}): ${ledger.remaining.joinToString(", ").ifBlank { "none — all done" }}")
            if (ledger.handles.isNotEmpty()) {
                sb.appendLine(
                    "Known handles: " +
                        ledger.handles.entries.joinToString(", ") { "${it.key}=@${it.value}" }
                )
            }
            if (ledger.lastSuccessEvidence.isNotBlank()) {
                sb.appendLine("Last success evidence: ${ledger.lastSuccessEvidence.take(160)}")
            }
            if (previousSession) {
                sb.appendLine("NOTE: restored from the previous session — the user ALREADY chose these names. Do NOT call pick_items again; continue with the remaining targets.")
            }
            if (goalIsRemoveFriend) {
                sb.appendLine("Rule: while removing a friend NEVER open the target's chat/conversation (the other side may see it).")
                ledger.remaining.firstOrNull()?.let {
                    sb.appendLine("Next target: $it — finish it, then move to the next remaining target without opening chat.")
                }
            }
            sb.appendLine("=== END TASK LEDGER ===")
        }
        if (userSelectionText.isNotBlank()) {
            sb.appendLine("Selected by user (DO NOT FORGET):")
            sb.appendLine(userSelectionText)
        }
        if (recentSessionsText.isNotBlank()) {
            sb.appendLine("Recent sessions (context only):")
            sb.appendLine(recentSessionsText)
        }
        return sb.toString().trim()
    }
}
