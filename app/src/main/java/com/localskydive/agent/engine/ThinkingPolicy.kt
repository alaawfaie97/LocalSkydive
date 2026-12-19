package com.localskydive.agent.engine

/**
 * Per-model «مستوى التفكير» (thinking level) policy.
 *
 * One shared UI scale — تلقائي (auto) · إيقاف (off) · منخفض (low) · متوسط (medium) · عالي (high) ·
 * أقصى (max) — mapped to each provider:
 *
 *  - LOCAL llama-server: `--reasoning-budget` tokens (off = 0, low = 256, medium = 1024,
 *    high = 4096, max = 8192) and request field `chat_template_kwargs.enable_thinking`
 *    (true only when the budget > 0). AUTO defaults to OFF so the local engine stays fast.
 *  - GEMINI (/v1beta/openai): `reasoning_effort` per Google's OpenAI-compatibility table
 *    (minimal/low/medium/high; xhigh only for gemini-4-neon & gemini-4-hydrogen; "none" is
 *    only accepted by Gemini 2.5 models — Gemini 3/4 cannot turn thinking off, so OFF becomes
 *    "minimal", the lowest available level). AUTO defaults to HIGH for gemini-4-* (the main
 *    model must actually reason rather than defaulting to hard-coded "low") and LOW
 *    for the other Gemini models.
 *  - OPENAI_COMPAT (DeepSeek / OpenCode Go / OpenRouter / custom): `reasoning_effort`
 *    (none/low/medium/high) — OpenRouter gets `reasoning: {effort: ...}`. AUTO defaults to LOW.
 *    If a provider rejects the field with HTTP 400 the client walks the retry ladder
 *    (Gemini xhigh → high, Gemini minimal → low) and then retries without the field, logging
 *    «المزود لا يدعم reasoning_effort» (see retryEfforts).
 */
object ThinkingPolicy {

    enum class Provider(val id: String, val labelAr: String) {
        LOCAL("local", "Local (llama-server)"),
        GEMINI("gemini", "Gemini (OpenAI-compatible)"),
        OPENAI_COMPAT("openai", "OpenAI-compatible");

        companion object {
            fun fromId(id: String?): Provider =
                values().firstOrNull { it.id == id?.trim()?.lowercase() } ?: OPENAI_COMPAT
        }
    }

    enum class Level(val id: String, val labelAr: String, val shortAr: String) {
        AUTO("auto", "Auto (model default)", "Auto"),
        OFF("off", "Off — no thinking", "Off"),
        LOW("low", "Low", "Low"),
        MEDIUM("medium", "Medium", "Medium"),
        HIGH("high", "High", "High"),
        MAX("max", "Max", "Max");

        companion object {
            fun fromId(id: String?): Level =
                values().firstOrNull { it.id == id?.trim()?.lowercase() } ?: AUTO
        }
    }

    data class ThinkingSpec(
        val provider: Provider,
        val requested: Level,
        val effective: Level,
        val effort: String?,
        val useReasoningObject: Boolean,
        val localBudget: Int,
        val enableThinking: Boolean
    ) {
        val isAuto: Boolean get() = requested == Level.AUTO

        /** The real value applied, e.g. "thinking=high" or "thinking=off (budget=0)". */
        fun logLabel(): String = when (provider) {
            Provider.LOCAL ->
                if (localBudget > 0) "thinking=${effective.id} (budget=$localBudget)"
                else "thinking=off (budget=0)"
            else -> "thinking=${effort ?: "default"}"
        }

        /** Log line shown every ReAct round: «🧠 thinking=high (gemini-4-helium)». */
        fun logLine(modelName: String): String {
            val autoTag = if (isAuto) " [auto]" else ""
            return "🧠 ${logLabel()}$autoTag ($modelName)"
        }

        /** Short human label for the settings UI and toasts. */
        fun shortActual(): String = when (provider) {
            Provider.LOCAL ->
                if (localBudget > 0) "${effective.shortAr} · budget=$localBudget"
                else "Off · budget=0"
            else -> effort ?: "default"
        }
    }

    fun detectProvider(baseUrl: String, modelName: String, isExternal: Boolean): Provider {
        if (!isExternal) return Provider.LOCAL
        val u = baseUrl.lowercase()
        val m = modelName.lowercase()
        return if (u.contains("generativelanguage.googleapis.com") || m.startsWith("gemini-")) {
            Provider.GEMINI
        } else {
            Provider.OPENAI_COMPAT
        }
    }

    /** Smart default used while the level is left on AUTO. */
    fun defaultLevel(provider: Provider, modelName: String): Level {
        val m = modelName.lowercase()
        return when (provider) {
            Provider.LOCAL -> Level.OFF
            Provider.GEMINI -> if (m.startsWith("gemini-4")) Level.HIGH else Level.LOW
            Provider.OPENAI_COMPAT -> Level.LOW
        }
    }

    fun resolveLevel(provider: Provider, modelName: String, levelId: String?): Level {
        val requested = Level.fromId(levelId)
        return if (requested == Level.AUTO) defaultLevel(provider, modelName) else requested
    }

    /** Maps a resolved (non-AUTO) level to the provider's reasoning_effort value. */
    fun effortFor(provider: Provider, effective: Level, modelName: String): String? {
        val m = modelName.lowercase()
        return when (provider) {
            Provider.LOCAL -> null
            Provider.OPENAI_COMPAT -> when (effective) {
                Level.OFF -> "none"
                Level.MEDIUM -> "medium"
                Level.HIGH, Level.MAX -> "high"
                else -> "low"
            }
            Provider.GEMINI -> when (effective) {
                Level.OFF -> if (m.startsWith("gemini-2.5")) "none" else "minimal"
                Level.LOW -> "low"
                Level.MEDIUM -> "medium"
                Level.HIGH -> "high"
                Level.MAX ->
                    if (m.startsWith("gemini-4-neon") || m.startsWith("gemini-4-hydrogen")) "xhigh"
                    else "high"
                else -> "low"
            }
        }
    }

    /** `--reasoning-budget` tokens for local llama-server (0 = thinking off). */
    fun localBudgetFor(effective: Level): Int = when (effective) {
        Level.LOW -> 256
        Level.MEDIUM -> 1024
        Level.HIGH -> 4096
        Level.MAX -> 8192
        else -> 0
    }

    /**
     * Effort candidates to try in order after an HTTP 400 (null = retry without the reasoning
     * field). Gemini MAX (xhigh) degrades to high first, and Gemini OFF (minimal on Gemini 3/4)
     * degrades to low before dropping the field; everything else drops the field once.
     */
    fun retryEfforts(provider: Provider, primary: String?): List<String?> {
        if (provider == Provider.LOCAL || primary == null) return emptyList()
        val list = mutableListOf<String?>()
        if (provider == Provider.GEMINI && primary == "xhigh") list.add("high")
        if (provider == Provider.GEMINI && primary == "minimal") list.add("low")
        list.add(null)
        return list
    }

    fun plan(baseUrl: String, modelName: String, isExternal: Boolean, levelId: String?): ThinkingSpec {
        val provider = detectProvider(baseUrl, modelName, isExternal)
        val requested = Level.fromId(levelId)
        val effective = if (requested == Level.AUTO) defaultLevel(provider, modelName) else requested
        val effort = effortFor(provider, effective, modelName)
        val budget = if (provider == Provider.LOCAL) localBudgetFor(effective) else 0
        return ThinkingSpec(
            provider = provider,
            requested = requested,
            effective = effective,
            effort = effort,
            useReasoningObject = provider == Provider.OPENAI_COMPAT &&
                baseUrl.lowercase().contains("openrouter.ai"),
            localBudget = budget,
            enableThinking = provider == Provider.LOCAL && budget > 0
        )
    }

    // --- Per-model persistence codec: tiny "model=level" lines stored in SharedPreferences ---

    fun normalizeModelKey(modelName: String): String = modelName.trim().lowercase()

    fun decodeLevels(raw: String?): Map<String, Level> {
        val out = linkedMapOf<String, Level>()
        raw?.lineSequence()?.forEach { line ->
            val t = line.trim()
            if (t.isEmpty()) return@forEach
            val sep = t.indexOf('=')
            if (sep <= 0) return@forEach
            val key = normalizeModelKey(t.substring(0, sep))
            val level = Level.fromId(t.substring(sep + 1))
            if (key.isNotEmpty() && level != Level.AUTO) out[key] = level
        }
        return out
    }

    fun encodeLevels(levels: Map<String, Level>): String =
        levels.entries
            .filter { normalizeModelKey(it.key).isNotEmpty() && it.value != Level.AUTO }
            .joinToString("\n") { "${normalizeModelKey(it.key)}=${it.value.id}" }

    fun levelFor(raw: String?, modelName: String): Level =
        decodeLevels(raw)[normalizeModelKey(modelName)] ?: Level.AUTO

    fun withLevel(raw: String?, modelName: String, level: Level): String {
        val map = decodeLevels(raw).toMutableMap()
        val key = normalizeModelKey(modelName)
        if (key.isEmpty()) return encodeLevels(map)
        if (level == Level.AUTO) map.remove(key) else map[key] = level
        return encodeLevels(map)
    }
}
