package com.localskydive.agent.ink

import org.json.JSONObject

/** مستقبِل ضربات المعاينة أثناء بث الرد (يُنفَّذ عادةً عبر [InkOverlayController]). */
fun interface InkStrokeSink {
    fun onInkStrokes(strokes: List<InkStroke>)
}

/**
 * Freedive Phase 5 — محلّل ضربات الرسم من بث الرد (SSE) خطاً بخط
 * (مبني على `InkStream.kt` من LarryWg/freedive · رخصة MIT).
 *
 * لا تُمرَّر إلى صفحة الرسم إلا الصفوف المكتملة `<stroke>]` بعد التحقق من صحتها بنفس حدود
 * [InkDrawing.Builder] (ألوان 0..7 · عرض 1..8 · إحداثيات 0..100 · 2..64 نقطة/ضربة · ≤64 ضربة ·
 * ≤768 نقطة). أي صف تالف أو قوس إغلاق خارجي أو تجاوز حد الرد يوقف البث فوراً — فيبقى الرسم المبتور
 * غير معاين، والتحليل النهائي (`parseActionJson`) يرفض الرسم الكامل إن كان مقطوعاً أو خارج الحدود.
 *
 * الصيغة المتوقعة: `{"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."}`
 */
class InkStreamParser(private val emit: InkStrokeSink? = null) {

    private val builder = InkDrawing.Builder()
    private val pending = StringBuilder()
    private val preview = mutableListOf<InkStroke>()
    private var prefix = FIRST
    private var remaining = MAX_REPLY_CHARS

    /** توقف المعاينة (صف تالف/قوس إغلاق/تجاوز الحد) — لا مزيد من الضربات بعدها. */
    var stopped: Boolean = false
        private set

    /** الضربات الكاملة الصالحة التي شوهدت في البث حتى اللحظة. */
    val previewStrokes: List<InkStroke> get() = preview

    /** يُغذّى بمقاطع النص (delta) كما تصل من بث SSE؛ لا يرمي أي استثناء. */
    fun feed(delta: String) {
        if (stopped || delta.isEmpty()) return
        var rows: MutableList<InkStroke>? = null
        for (c in delta) {
            if (remaining == 0) {
                stopped = true
                break
            }
            remaining--
            if (c != ']') {
                pending.append(c)
                continue
            }
            val stroke = readStroke()
            pending.setLength(0)
            // An outer closing bracket or a malformed row ends the preview stream.
            if (stroke == null) {
                stopped = true
                break
            }
            prefix = NEXT
            preview.add(stroke)
            if (rows == null) rows = mutableListOf()
            rows.add(stroke)
        }
        // One UI update even when a provider sends the whole page at once.
        rows?.let { emit?.onInkStrokes(it) }
    }

    private fun readStroke(): InkStroke? {
        val start = prefix.find(pending)?.range?.last ?: return null
        val values = pending.substring(start + 1).split(',', limit = InkDrawing.MAX_ROW + 1)
        if (values.size > InkDrawing.MAX_ROW) return null
        val row = ArrayList<Int>(values.size)
        for (value in values) {
            val token = value.trim(' ', '\t', '\r', '\n')
            if (!INTEGER.matches(token)) return null
            row.add(token.toIntOrNull() ?: return null)
        }
        return builder.add(row) ?: run {
            // Missing closing bracket / short row / out-of-range value → reject and end preview.
            null
        }
    }

    companion object {
        const val MAX_REPLY_CHARS = 16_384
        private const val WS = """[ \t\r\n]*"""
        private val FIRST = Regex("""^$WS\{$WS"action"$WS:$WS"draw_ink"$WS,$WS"strokes"$WS:$WS\[$WS\[""")
        private val NEXT = Regex("""^$WS,$WS\[$WS""")
        private val INTEGER = Regex("""0|[1-9][0-9]{0,2}""")
    }
}

/**
 * قراءة أحداث SSE الخاصة بـChat Completions (OpenAI-compatible) — دوال نقية قابلة للاختبار:
 * `data: {...}` → استخراج `choices[0].delta.content` و`finish_reason` و`usage.completion_tokens`.
 */
object InkSse {
    /** يعيد حمولة `data:` من سطر SSE أو null لسطر غير بيانات/تعليق. */
    fun dataOf(line: String): String? {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith(":")) return null
        if (!t.startsWith("data:")) return null
        return t.removePrefix("data:").trim()
    }

    fun isDone(payload: String?): Boolean = payload?.trim() == "[DONE]"

    /** نص delta من حدث chunk واحد؛ null لأحداث usage/الفارغة. */
    fun deltaContent(payload: String): String? {
        if (payload.isBlank() || isDone(payload)) return null
        return try {
            val root = JSONObject(payload)
            val choices = root.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val choice = choices.optJSONObject(0) ?: return null
            val delta = choice.optJSONObject("delta") ?: return null
            if (delta.isNull("content")) null else delta.optString("content", "")
        } catch (_: Exception) {
            null
        }
    }

    /** سبب إنهاء الرد من chunk (stop/length/...) أو null. */
    fun finishReason(payload: String): String? {
        if (payload.isBlank() || isDone(payload)) return null
        return try {
            val choices = JSONObject(payload).optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val fr = choices.optJSONObject(0)?.optString("finish_reason", "").orEmpty()
            fr.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    /** عدد توكنز الإخراج من chunk usage إن وُجد (0 خلاف ذلك). */
    fun completionTokens(payload: String): Int {
        if (payload.isBlank() || isDone(payload)) return 0
        return try {
            JSONObject(payload).optJSONObject("usage")?.optInt("completion_tokens", 0) ?: 0
        } catch (_: Exception) {
            0
        }
    }
}
