package com.localskydive.agent.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.sqrt

enum class MemoryCategory {
    PREFERENCE,
    APP_MAP,
    CONTACT_ENTITY,
    GENERAL_FACT
}

data class MemoryFact(
    val id: String = UUID.randomUUID().toString(),
    val category: MemoryCategory = MemoryCategory.GENERAL_FACT,
    val content: String,
    val entities: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val confidence: Float = 1.0f,
    val createdAt: Long = System.currentTimeMillis(),
    val lastAccessedAt: Long = System.currentTimeMillis(),
    val accessCount: Int = 1
)

data class MemoryRelation(
    val subject: String,
    val predicate: String,
    val obj: String,
    val weight: Float = 1.0f,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Long-term Entity-Graph + Hybrid Search Memory (inspired by Operit, OmniBot & mem0/Letta).
 * Stores durable facts, user preferences, app routes, and entity relationships, and recalls
 * relevant facts + 1-hop graph neighbors using Arabic-aware keyword + character 3-gram scoring.
 */
object LongTermMemoryStore {
    private const val FILE_NAME = "long_term_memory.json"
    private const val MAX_FACTS = 250
    private const val MAX_RELATIONS = 300

    private val explicitMemoryTriggers = listOf(
        "تذكر أن", "تذكر ان", "احفظ أن", "احفظ ان", "دايماً", "دائما",
        "لا تفتح", "ممنوع تفتح", "remember that", "always ", "never open"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun loadData(context: Context): Pair<MutableList<MemoryFact>, MutableList<MemoryRelation>> {
        val f = file(context)
        if (!f.exists()) return mutableListOf<MemoryFact>() to mutableListOf()
        return try {
            val root = JSONObject(f.readText())
            val facts = mutableListOf<MemoryFact>()
            val factsArr = root.optJSONArray("facts") ?: JSONArray()
            for (i in 0 until factsArr.length()) {
                val o = factsArr.optJSONObject(i) ?: continue
                val catName = o.optString("category", MemoryCategory.GENERAL_FACT.name)
                val cat = try {
                    MemoryCategory.valueOf(catName)
                } catch (_: Exception) {
                    MemoryCategory.GENERAL_FACT
                }
                facts.add(
                    MemoryFact(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        category = cat,
                        content = o.optString("content", ""),
                        entities = readStringList(o.optJSONArray("entities")),
                        tags = readStringList(o.optJSONArray("tags")),
                        confidence = o.optDouble("confidence", 1.0).toFloat(),
                        createdAt = o.optLong("created_at", 0L),
                        lastAccessedAt = o.optLong("last_accessed_at", 0L),
                        accessCount = o.optInt("access_count", 1)
                    )
                )
            }

            val relations = mutableListOf<MemoryRelation>()
            val relArr = root.optJSONArray("relations") ?: JSONArray()
            for (i in 0 until relArr.length()) {
                val o = relArr.optJSONObject(i) ?: continue
                val subj = o.optString("subject", "").trim()
                val pred = o.optString("predicate", "").trim()
                val obj = o.optString("object", "").trim()
                if (subj.isNotBlank() && pred.isNotBlank() && obj.isNotBlank()) {
                    relations.add(
                        MemoryRelation(
                            subject = subj,
                            predicate = pred,
                            obj = obj,
                            weight = o.optDouble("weight", 1.0).toFloat(),
                            updatedAt = o.optLong("updated_at", 0L)
                        )
                    )
                }
            }
            facts to relations
        } catch (_: Exception) {
            mutableListOf<MemoryFact>() to mutableListOf()
        }
    }

    private fun readStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    @Synchronized
    private fun saveData(
        context: Context,
        facts: List<MemoryFact>,
        relations: List<MemoryRelation>
    ) {
        val trimmedFacts = facts
            .sortedByDescending { it.lastAccessedAt + it.accessCount * 86_400_000L }
            .take(MAX_FACTS)
        val trimmedRelations = relations
            .sortedByDescending { it.updatedAt + (it.weight * 86_400_000L).toLong() }
            .take(MAX_RELATIONS)

        val factsArr = JSONArray()
        for (f in trimmedFacts) {
            factsArr.put(
                JSONObject()
                    .put("id", f.id)
                    .put("category", f.category.name)
                    .put("content", f.content)
                    .put("entities", JSONArray(f.entities))
                    .put("tags", JSONArray(f.tags))
                    .put("confidence", f.confidence.toDouble())
                    .put("created_at", f.createdAt)
                    .put("last_accessed_at", f.lastAccessedAt)
                    .put("access_count", f.accessCount)
            )
        }

        val relArr = JSONArray()
        for (r in trimmedRelations) {
            relArr.put(
                JSONObject()
                    .put("subject", r.subject)
                    .put("predicate", r.predicate)
                    .put("object", r.obj)
                    .put("weight", r.weight.toDouble())
                    .put("updated_at", r.updatedAt)
            )
        }

        val root = JSONObject()
            .put("facts", factsArr)
            .put("relations", relArr)
        file(context).writeText(root.toString())
    }

    @Synchronized
    fun rememberFact(
        context: Context,
        content: String,
        category: MemoryCategory = MemoryCategory.GENERAL_FACT,
        entities: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        confidence: Float = 1.0f
    ): MemoryFact? {
        val clean = content.trim().take(500)
        if (clean.length < 3) return null
        val (facts, relations) = loadData(context)
        val normClean = SkillMemoryStore.normalizeArabicLite(SkillMemoryStore.normalize(clean))
        val now = System.currentTimeMillis()

        val existingIdx = facts.indexOfFirst {
            SkillMemoryStore.normalizeArabicLite(SkillMemoryStore.normalize(it.content)) == normClean
        }
        val saved = if (existingIdx >= 0) {
            val prev = facts[existingIdx]
            prev.copy(
                category = category,
                entities = (prev.entities + entities).map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                tags = (prev.tags + tags).map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                confidence = max(prev.confidence, confidence),
                lastAccessedAt = now,
                accessCount = prev.accessCount + 1
            ).also { facts[existingIdx] = it }
        } else {
            MemoryFact(
                category = category,
                content = clean,
                entities = entities.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                tags = tags.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                confidence = confidence,
                createdAt = now,
                lastAccessedAt = now,
                accessCount = 1
            ).also { facts.add(0, it) }
        }
        saveData(context, facts, relations)
        return saved
    }

    @Synchronized
    fun rememberRelation(
        context: Context,
        subject: String,
        predicate: String,
        obj: String
    ): MemoryRelation? {
        val s = subject.trim().take(120)
        val p = predicate.trim().take(80)
        val o = obj.trim().take(120)
        if (s.isBlank() || p.isBlank() || o.isBlank()) return null

        val (facts, relations) = loadData(context)
        val now = System.currentTimeMillis()
        val idx = relations.indexOfFirst {
            it.subject.equals(s, true) && it.predicate.equals(p, true) && it.obj.equals(o, true)
        }
        val saved = if (idx >= 0) {
            val prev = relations[idx]
            prev.copy(weight = (prev.weight + 0.5f).coerceAtMost(10f), updatedAt = now)
                .also { relations[idx] = it }
        } else {
            MemoryRelation(s, p, o, weight = 1.0f, updatedAt = now).also { relations.add(0, it) }
        }
        saveData(context, facts, relations)
        return saved
    }

    /**
     * Pure Kotlin hybrid recall over an in-memory set of facts & relations.
     * Combines Arabic/English normalized keyword overlap + character 3-gram cosine similarity +
     * recency decay + current-app boost + 1-hop entity-graph relation expansion.
     */
    fun queryHybridFromData(
        facts: List<MemoryFact>,
        relations: List<MemoryRelation>,
        query: String,
        currentPackage: String = "",
        maxChars: Int = 1200,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        if (facts.isEmpty() && relations.isEmpty()) return ""
        val qTokens = tokenize(query)
        val qTrigrams = charTrigrams(normalizeForSearch(query))
        if (qTokens.isEmpty() && qTrigrams.isEmpty() && currentPackage.isBlank()) return ""

        val scored = facts.map { fact ->
            val combinedText = buildString {
                append(fact.content)
                if (fact.entities.isNotEmpty()) append(' ').append(fact.entities.joinToString(" "))
                if (fact.tags.isNotEmpty()) append(' ').append(fact.tags.joinToString(" "))
            }
            val fTokens = tokenize(combinedText)
            val fTrigrams = charTrigrams(normalizeForSearch(combinedText))

            val keywordOverlap = if (qTokens.isEmpty()) {
                0.0
            } else {
                qTokens.intersect(fTokens).size.toDouble() / qTokens.size.toDouble()
            }
            val trigramSim = trigramCosine(qTrigrams, fTrigrams)
            val refTs = if (fact.lastAccessedAt > 0L) fact.lastAccessedAt else fact.createdAt
            val ageDays = if (refTs > 0L) ((nowMs - refTs).coerceAtLeast(0L) / 86_400_000.0) else 30.0
            val recency = 1.0 / (1.0 + ageDays / 30.0)
            val appBoost = if (currentPackage.isNotBlank() &&
                (fact.entities.any { it.equals(currentPackage, true) } ||
                    fact.content.contains(currentPackage, true))
            ) 1.0 else 0.0

            val score = (0.45 * keywordOverlap) +
                (0.35 * trigramSim) +
                (0.12 * recency) +
                (0.08 * appBoost)
            fact to score
        }.filter { (fact, score) ->
            score >= 0.14 || (currentPackage.isNotBlank() &&
                fact.entities.any { e -> e.equals(currentPackage, true) })
        }.sortedByDescending { it.second }
            .take(5)

        val seedEntities = mutableSetOf<String>()
        if (currentPackage.isNotBlank()) seedEntities.add(normalizeForSearch(currentPackage))
        seedEntities.addAll(qTokens)
        for ((fact, _) in scored) {
            fact.entities.forEach { seedEntities.add(normalizeForSearch(it)) }
            seedEntities.addAll(tokenize(fact.content).take(6))
        }

        val matchedRelations = relations.filter { rel ->
            val s = normalizeForSearch(rel.subject)
            val o = normalizeForSearch(rel.obj)
            val p = normalizeForSearch(rel.predicate)
            seedEntities.any { seed ->
                seed.length >= 2 && (s.contains(seed) || o.contains(seed) || p.contains(seed) || seed.contains(s) || seed.contains(o))
            }
        }.sortedByDescending { it.weight }.take(6)

        if (scored.isEmpty() && matchedRelations.isEmpty()) return ""

        val sb = StringBuilder()
        sb.appendLine("=== LONG-TERM MEMORY (Graph + Facts) ===")
        for ((fact, _) in scored) {
            val line = "- [${fact.category.name}] ${fact.content}"
            if (sb.length + line.length + 60 > maxChars) break
            sb.appendLine(line)
        }
        if (matchedRelations.isNotEmpty()) {
            for (rel in matchedRelations) {
                val line = "- (${rel.subject}) --[${rel.predicate}]--> (${rel.obj})"
                if (sb.length + line.length + 35 > maxChars) break
                sb.appendLine(line)
            }
        }
        sb.append("=== END LONG-TERM MEMORY ===")
        return sb.toString()
    }

    @Synchronized
    fun queryHybrid(
        context: Context,
        query: String,
        currentPackage: String = "",
        maxChars: Int = 1200
    ): String {
        val (facts, relations) = loadData(context)
        return queryHybridFromData(facts, relations, query, currentPackage, maxChars)
    }

    /**
     * Automatically distills explicit user preferences/rules and proven app-task relationships
     * at the end of a successful run.
     */
    @Synchronized
    fun autoDistillFromRun(
        context: Context,
        command: String,
        appPackage: String,
        taskType: String,
        answer: String
    ) {
        val cleanCmd = command.trim()
        val lite = SkillMemoryStore.normalizeArabicLite(cleanCmd.lowercase())
        if (explicitMemoryTriggers.any { lite.contains(it) }) {
            val entities = buildList {
                if (appPackage.isNotBlank()) add(appPackage)
                if (taskType.isNotBlank()) add(taskType)
            }
            rememberFact(
                context = context,
                content = cleanCmd,
                category = MemoryCategory.PREFERENCE,
                entities = entities,
                tags = listOf("user_rule"),
                confidence = 0.95f
            )
        }
        if (appPackage.isNotBlank() && taskType.isNotBlank()) {
            rememberRelation(context, appPackage, "supports_task", taskType)
        } else if (appPackage.isNotBlank() && answer.isNotBlank() && cleanCmd.length >= 8) {
            val appName = appPackage.substringAfterLast('.')
            if (appName.length >= 3) {
                rememberRelation(context, appPackage, "used_for", cleanCmd.take(48))
            }
        }
    }

    @Synchronized
    fun countSummary(context: Context): Pair<Int, Int> {
        val (facts, relations) = loadData(context)
        return facts.size to relations.size
    }

    @Synchronized
    fun clearAll(context: Context) {
        val f = file(context)
        if (f.exists()) f.delete()
    }

    @Synchronized
    fun exportMarkdown(context: Context): String {
        val (facts, relations) = loadData(context)
        val sb = StringBuilder()
        sb.appendLine("# LocalSkydive Long-Term Memory")
        sb.appendLine()
        sb.appendLine("## Facts (${facts.size})")
        for (f in facts) {
            sb.appendLine("- **[${f.category.name}]** ${f.content}")
        }
        sb.appendLine()
        sb.appendLine("## Relations (${relations.size})")
        for (r in relations) {
            sb.appendLine("- `${r.subject}` --`${r.predicate}`--> `${r.obj}` (w=${r.weight})")
        }
        return sb.toString()
    }

    private fun normalizeForSearch(text: String): String {
        return SkillMemoryStore.normalizeArabicLite(text.lowercase())
            .replace(Regex("""[^\p{L}\p{N}\s._]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun tokenize(text: String): Set<String> {
        return normalizeForSearch(text)
            .split(' ')
            .filter { it.length >= 2 }
            .toSet()
    }

    private fun charTrigrams(normText: String): Map<String, Int> {
        val compact = normText.replace(" ", "_")
        if (compact.length < 3) {
            return if (compact.isBlank()) emptyMap() else mapOf(compact to 1)
        }
        val counts = HashMap<String, Int>()
        for (i in 0..(compact.length - 3)) {
            val tri = compact.substring(i, i + 3)
            counts[tri] = (counts[tri] ?: 0) + 1
        }
        return counts
    }

    private fun trigramCosine(a: Map<String, Int>, b: Map<String, Int>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for ((k, v) in a) {
            normA += v.toDouble() * v.toDouble()
            b[k]?.let { bv -> dot += v.toDouble() * bv.toDouble() }
        }
        for (v in b.values) {
            normB += v.toDouble() * v.toDouble()
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= 0.0) 0.0 else dot / denom
    }
}
