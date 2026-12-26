package com.localskydive.agent.engine

import okio.BufferedSource
import org.json.JSONObject
import java.util.Locale

/**
 * F01 — قارئ بث SSE لردود Chat Completions (`stream=true`) — Kotlin نقي (okio + org.json فقط).
 *
 * - يجمع `reasoning_content` و`content` **منفصلين** (لا يخلط التفكير بالنص).
 * - يتجاهل الأسطر الفارغة والتعليقات (`: keep-alive`) وحقول `event:`/`id:`/`retry:`.
 * - يقبل حمولة `data:` موزّعة على أكثر من سطر (تُجمع حتى يكتمل JSON).
 * - يقرأ `finish_reason` و`usage` (مع `stream_options.include_usage`) و`[DONE]`.
 * - لا يعتبر البث مكتملاً بلا `[DONE]` ولا `finish_reason` (انقطاع).
 */
class ChatStreamReader(private val listener: Listener? = null) {

    interface Listener {
        /** يُستدعى لكل جزء نصّي وصل (تفكير أو محتوى) مع أطوالهما التراكمية. */
        fun onDelta(phase: Phase, reasoningChars: Int, contentChars: Int) {}
    }

    enum class Phase(val labelAr: String) {
        THINKING("🧠 يفكّر…"),
        WRITING("✍️ يكتب الملف…")
    }

    data class StreamToolCall(
        val index: Int = 0,
        val name: String = "",
        val arguments: String = ""
    )

    data class Outcome(
        val content: String = "",
        val reasoning: String = "",
        val toolCalls: List<StreamToolCall> = emptyList(),
        val unhandledDeltaKeys: Set<String> = emptySet(),
        val finishReason: String = "",
        val completionTokens: Int = 0,
        val promptTokens: Int = 0,
        /** F03 — توكنز التفكير من `usage.completion_tokens_details.reasoning_tokens` إن وُجد. */
        val reasoningTokens: Int = 0,
        /** F03 — انتهت مهلة الخمول أثناء قراءة البث (SocketTimeoutException). */
        val timedOut: Boolean = false,
        val doneSeen: Boolean = false,
        val eventCount: Int = 0,
        val error: String = ""
    ) {
        /** اكتمل البث: ظهر [DONE] أو finish_reason، وبلا خطأ قراءة/انقطاع. */
        val complete: Boolean get() = error.isBlank() && (doneSeen || finishReason.isNotBlank())
    }

    fun read(source: BufferedSource): Outcome {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val pending = StringBuilder()
        val toolCallAcc = linkedMapOf<Int, Pair<StringBuilder, StringBuilder>>()
        var toolCallChars = 0
        val unhandledDeltaKeys = linkedSetOf<String>()
        var finishReason = ""
        var completionTokens = 0
        var promptTokens = 0
        var reasoningTokens = 0
        var timedOut = false
        var doneSeen = false
        var eventCount = 0
        var error = ""
        var stop = false

        fun appendToolCallChunk(idx: Int, namePart: String, argsPart: String) {
            if (namePart.isEmpty() && argsPart.isEmpty()) return
            val pair = toolCallAcc.getOrPut(idx) { StringBuilder() to StringBuilder() }
            if (namePart.isNotEmpty()) {
                pair.first.append(namePart)
                toolCallChars += namePart.length
            }
            if (argsPart.isNotEmpty()) {
                pair.second.append(argsPart)
                toolCallChars += argsPart.length
            }
            listener?.onDelta(Phase.WRITING, reasoning.length, content.length + toolCallChars)
        }

        fun dispatch(payload: String) {
            if (stop) return
            val text = payload.trim()
            if (text.isEmpty()) return
            if (text == "[DONE]") {
                doneSeen = true
                stop = true
                return
            }
            val obj = try {
                JSONObject(text)
            } catch (e: Exception) {
                error = "سطر SSE غير صالح: ${e.javaClass.simpleName}"
                stop = true
                return
            }
            if (obj.has("error") && !obj.isNull("error")) {
                val errObj = obj.optJSONObject("error")
                val msg = if (errObj != null) optText(errObj, "message") else optText(obj, "error")
                error = msg.ifBlank { "خطأ من المزود أثناء البث" }
                stop = true
                return
            }
            eventCount++
            val choice = obj.optJSONArray("choices")?.optJSONObject(0)
            if (choice != null) {
                val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                if (delta != null) {
                    val rc = optText(delta, "reasoning_content")
                        .ifEmpty { optText(delta, "reasoning") }
                        .ifEmpty { extractReasoningDetails(delta) }
                    if (rc.isNotEmpty()) {
                        reasoning.append(rc)
                        listener?.onDelta(
                            if (content.isEmpty() && toolCallChars == 0) Phase.THINKING else Phase.WRITING,
                            reasoning.length, content.length + toolCallChars
                        )
                    }
                    val c = optText(delta, "content")
                    if (c.isNotEmpty()) {
                        content.append(c)
                        listener?.onDelta(Phase.WRITING, reasoning.length, content.length + toolCallChars)
                    }
                    val tcArr = delta.optJSONArray("tool_calls")
                    if (tcArr != null) {
                        for (i in 0 until tcArr.length()) {
                            val tc = tcArr.optJSONObject(i) ?: continue
                            val idx = tc.optInt("index", i)
                            val fn = tc.optJSONObject("function")
                            val namePart = if (fn != null) optText(fn, "name") else optText(tc, "name")
                            val argsPart = if (fn != null) optText(fn, "arguments") else optText(tc, "arguments")
                            appendToolCallChunk(idx, namePart, argsPart)
                        }
                    }
                    val legacyFn = delta.optJSONObject("function_call")
                    if (legacyFn != null) {
                        appendToolCallChunk(0, optText(legacyFn, "name"), optText(legacyFn, "arguments"))
                    }
                    val keysIter = delta.keys()
                    while (keysIter.hasNext()) {
                        val k = keysIter.next()
                        if (k in KNOWN_DELTA_KEYS) continue
                        val v = delta.opt(k)
                        val nonEmpty = when (v) {
                            null, JSONObject.NULL -> false
                            is String -> v.isNotBlank()
                            is org.json.JSONArray -> v.length() > 0
                            is JSONObject -> v.length() > 0
                            else -> true
                        }
                        if (nonEmpty) unhandledDeltaKeys.add(k)
                    }
                }
                val fr = optText(choice, "finish_reason")
                if (fr.isNotEmpty()) finishReason = fr
            }
            val usage = obj.optJSONObject("usage")
            if (usage != null) {
                val ct = usage.optInt("completion_tokens", 0)
                if (ct > 0) completionTokens = ct
                val pt = usage.optInt("prompt_tokens", 0)
                if (pt > 0) promptTokens = pt
                val details = usage.optJSONObject("completion_tokens_details")
                val rt = details?.optInt("reasoning_tokens", 0)?.takeIf { it > 0 }
                    ?: usage.optInt("reasoning_tokens", 0)
                if (rt > 0) reasoningTokens = rt
            }
        }

        try {
            while (!stop) {
                val line = source.readUtf8Line() ?: break
                if (line.isEmpty()) {
                    if (pending.isNotEmpty()) {
                        val payload = pending.toString()
                        pending.clear()
                        dispatch(payload)
                    }
                    continue
                }
                if (line.startsWith(":")) continue
                if (!line.startsWith("data:")) continue
                val value = line.removePrefix("data:").trim()
                if (value == "[DONE]") {
                    doneSeen = true
                    stop = true
                    break
                }
                if (pending.isNotEmpty()) pending.append('\n')
                pending.append(value)
                val buffered = pending.toString().trim()
                if (buffered.endsWith("}") && looksCompleteJson(buffered)) {
                    pending.clear()
                    dispatch(buffered)
                } else if (pending.length > MAX_EVENT_CHARS) {
                    error = "حدث SSE أطول من الحد ($MAX_EVENT_CHARS حرفاً)"
                    stop = true
                }
            }
            if (!stop && pending.isNotEmpty()) dispatch(pending.toString())
        } catch (e: Exception) {
            if (error.isBlank()) error = "انقطع البث: ${e.javaClass.simpleName}: ${e.message}"
            if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException ||
                e.message?.contains("timeout", ignoreCase = true) == true
            ) timedOut = true
        }
        val toolCalls = toolCallAcc.entries
            .sortedBy { it.key }
            .map { (idx, pair) -> StreamToolCall(idx, pair.first.toString(), pair.second.toString()) }
            .filter { it.name.isNotBlank() || it.arguments.isNotBlank() }
        return Outcome(
            content = content.toString(),
            reasoning = reasoning.toString(),
            toolCalls = toolCalls,
            unhandledDeltaKeys = unhandledDeltaKeys.toSet(),
            finishReason = finishReason,
            completionTokens = completionTokens,
            promptTokens = promptTokens,
            reasoningTokens = reasoningTokens,
            timedOut = timedOut,
            doneSeen = doneSeen,
            eventCount = eventCount,
            error = error
        )
    }

    companion object {
        const val MAX_EVENT_CHARS = 262_144
        const val PROGRESS_INTERVAL_MS = 2_000L
        const val CHARS_PER_ESTIMATED_TOKEN = 4

        private val KNOWN_DELTA_KEYS = setOf(
            "role", "content", "reasoning_content", "reasoning",
            "reasoning_details", "tool_calls", "function_call"
        )

        private fun looksCompleteJson(text: String): Boolean = try {
            JSONObject(text)
            true
        } catch (_: Exception) {
            false
        }

        /** تقدير التوكنز المستهلكة أثناء البث (العدد الدقيق يأتي في usage عند الاكتمال). */
        fun estimateTokens(reasoningChars: Int, contentChars: Int): Int {
            val chars = reasoningChars.coerceAtLeast(0) + contentChars.coerceAtLeast(0)
            if (chars <= 0) return 0
            return (chars + CHARS_PER_ESTIMATED_TOKEN - 1) / CHARS_PER_ESTIMATED_TOKEN
        }

        /** «🧠 يفكّر… 12,400 توكن» / «✍️ يكتب الملف… 8,200 توكن» — بلا أي نص تفكير. */
        fun progressLabel(phase: Phase, tokens: Int): String =
            "${phase.labelAr} ${String.format(Locale.US, "%,d", tokens.coerceAtLeast(0))} توكن"

        internal fun optText(obj: JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            val raw = obj.opt(key)
            return if (raw is String) raw else ""
        }

        /** يستخرج نص التفكير من مصفوفة `reasoning_details` (صيغة OpenRouter/Vercel) إن وُجدت. */
        internal fun extractReasoningDetails(obj: JSONObject): String {
            val arr = obj.optJSONArray("reasoning_details") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val t = optText(item, "text").ifEmpty { optText(item, "summary") }
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString()
        }

        /** يستخرج `tool_calls` أو `function_call` من كائن رسالة غير مبثوثة (`message`). */
        internal fun extractToolCalls(msgObj: JSONObject): List<StreamToolCall> {
            val out = mutableListOf<StreamToolCall>()
            val tcArr = msgObj.optJSONArray("tool_calls")
            if (tcArr != null) {
                for (i in 0 until tcArr.length()) {
                    val tc = tcArr.optJSONObject(i) ?: continue
                    val idx = tc.optInt("index", i)
                    val fn = tc.optJSONObject("function")
                    val name = if (fn != null) optText(fn, "name") else optText(tc, "name")
                    val args = if (fn != null) optText(fn, "arguments") else optText(tc, "arguments")
                    if (name.isNotBlank() || args.isNotBlank()) {
                        out.add(StreamToolCall(idx, name, args))
                    }
                }
            }
            if (out.isEmpty()) {
                val legacyFn = msgObj.optJSONObject("function_call")
                if (legacyFn != null) {
                    val name = optText(legacyFn, "name")
                    val args = optText(legacyFn, "arguments")
                    if (name.isNotBlank() || args.isNotBlank()) {
                        out.add(StreamToolCall(0, name, args))
                    }
                }
            }
            return out
        }
    }
}
