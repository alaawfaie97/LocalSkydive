package com.localskydive.agent.engine

import java.util.Locale

/**
 * F01 — «الرد الطويل يكتمل»: سياسة الحد الأقصى لتوكنز الرد (max_tokens) للموديلات الخارجية.
 *
 * `max_tokens` سقف وليس كمية تُستهلك دائماً، فرفعه لا يطيل الردود القصيرة.
 *
 * جدول الحدود (خارجي):
 *  - deepseek-* بلا تفكير (off):                 32768 ثم بعد رد مقطوع 65536
 *  - deepseek-* مع low / medium / high:           65536 ثم بعد رد مقطوع 131072
 *  - deepseek-* مع max:                          131072 ثم بعد رد مقطوع 262144
 *  - Gemini وخارجي غير معروف:                    32768 ثم بعد رد مقطوع 65536
 *  - المحلي كما هو الآن: 256 (أو 1536 لأهداف الرسم / inkOnly) · مخطط استباقي: 160 محلي / 4096 خارجي
 *
 * إعداد المستخدم «تلقائي / 32K / 64K / 128K / 256K» لكل موديل يتقدم على الجدول.
 * عند HTTP 400 بسبب max_tokens ينزل السلّم: 32768 ← 16384 ← 8192 ← 4096 (وليس إسقاط reasoning_effort).
 * كل الدوال هنا نقية (JVM) — الحالة الجلسية (المرفوض/المقبول/المقطوع/رفض البث) في [OutputBudgetSession].
 */
object OutputBudgetPolicy {

    // ===== الحدود المحلية (بلا تغيير عن ما قبل F01) =====
    const val LOCAL_DEFAULT_LIMIT = 256
    const val LOCAL_DRAWING_LIMIT = 1_536
    const val PLANNER_LOCAL_LIMIT = 160
    const val PLANNER_EXTERNAL_LIMIT = 4_096

    // ===== جدول الموديلات الخارجية =====
    const val DEEPSEEK_NO_THINKING_FIRST = 32_768
    const val DEEPSEEK_NO_THINKING_AFTER_TRUNCATION = 65_536
    const val DEEPSEEK_THINKING_FIRST = 65_536
    const val DEEPSEEK_THINKING_AFTER_TRUNCATION = 131_072
    const val DEEPSEEK_MAX_FIRST = 131_072
    const val DEEPSEEK_MAX_AFTER_TRUNCATION = 262_144
    const val EXTERNAL_DEFAULT_FIRST = 32_768
    const val EXTERNAL_DEFAULT_AFTER_TRUNCATION = 65_536
    const val MAX_OUTPUT_LIMIT = 262_144

    /** سلّم النزول عند رفض المزود قيمة max_tokens بـHTTP 400 — بالترتيب. */
    val STEP_DOWN_LIMITS: List<Int> = listOf(32_768, 16_384, 8_192, 4_096)

    /** إعداد المستخدم «الحد الأقصى للرد» لكل موديل. */
    enum class Choice(val id: String, val labelAr: String, val tokens: Int) {
        AUTO("auto", "تلقائي", 0),
        K32("32k", "32K", 32_768),
        K64("64k", "64K", 65_536),
        K128("128k", "128K", 131_072),
        K256("256k", "256K", 262_144);

        companion object {
            fun fromId(id: String?): Choice =
                values().firstOrNull { it.id == id?.trim()?.lowercase(Locale.US) } ?: AUTO
        }
    }

    enum class BadRequestCause { MAX_TOKENS, REASONING, STREAM, RESPONSE_FORMAT, UNKNOWN }

    fun isDeepSeek(modelName: String): Boolean =
        modelName.trim().lowercase(Locale.US).startsWith("deepseek")

    fun choiceFromId(id: String?): Choice = Choice.fromId(id)

    /** الحد الأول للموديلات الخارجية من الجدول (قبل أي إعداد مستخدم أو تصعيد). */
    fun tableFirst(modelName: String, effective: ThinkingPolicy.Level): Int {
        if (!isDeepSeek(modelName)) return EXTERNAL_DEFAULT_FIRST
        return when (effective) {
            ThinkingPolicy.Level.OFF -> DEEPSEEK_NO_THINKING_FIRST
            ThinkingPolicy.Level.MAX -> DEEPSEEK_MAX_FIRST
            else -> DEEPSEEK_THINKING_FIRST
        }
    }

    /** الحد التالي بعد رد مقطوع (finish_reason=length) من الجدول. */
    fun tableEscalated(modelName: String, effective: ThinkingPolicy.Level): Int {
        if (!isDeepSeek(modelName)) return EXTERNAL_DEFAULT_AFTER_TRUNCATION
        return when (effective) {
            ThinkingPolicy.Level.OFF -> DEEPSEEK_NO_THINKING_AFTER_TRUNCATION
            ThinkingPolicy.Level.MAX -> DEEPSEEK_MAX_AFTER_TRUNCATION
            else -> DEEPSEEK_THINKING_AFTER_TRUNCATION
        }
    }

    /**
     * الحد المطلوب (قبل مراعاة القيم التي رفضها المزود سابقاً).
     * للمحلي يرجع 0 (استخدم [localLimit]).
     * إعداد المستخدم الصريح يتقدم على الجدول: هو نقطة البداية، وبعد رد مقطوع يتضاعف مرة واحدة حتى 256K.
     */
    fun limitFor(
        modelName: String,
        isExternal: Boolean,
        effective: ThinkingPolicy.Level,
        choice: Choice,
        truncatedBefore: Boolean
    ): Int {
        if (!isExternal) return 0
        if (choice != Choice.AUTO) {
            val first = choice.tokens
            return if (truncatedBefore) minOf(first * 2, Choice.K256.tokens) else first
        }
        return if (truncatedBefore) tableEscalated(modelName, effective) else tableFirst(modelName, effective)
    }

    /**
     * F02 — الحد الفعلي الذي يُرسل الآن: للخارجي = المطلوب من الجدول/إعداد المستخدم بعد تخطي
     * القيم التي رفضها المزود سابقاً ([resolveLimit])؛ وللمحلي = [localLimit] كما هو.
     * تُستخدم في الطلب وفي سطر اللوج (المطلوب · المرسل · حد الرد) من مصدر واحد.
     */
    fun effectiveLimit(
        modelName: String,
        isExternal: Boolean,
        effective: ThinkingPolicy.Level,
        choice: Choice,
        truncatedBefore: Boolean,
        rejected: Set<Int> = emptySet(),
        inkDrawingGoal: Boolean = false,
        inkOnly: Boolean = false
    ): Int {
        if (!isExternal) return localLimit(inkDrawingGoal, inkOnly)
        val desired = limitFor(modelName, isExternal = true, effective = effective, choice = choice, truncatedBefore = truncatedBefore)
        return resolveLimit(desired, rejected)
    }

    fun localLimit(inkDrawingGoal: Boolean, inkOnly: Boolean): Int =
        if (inkDrawingGoal || inkOnly) LOCAL_DRAWING_LIMIT else LOCAL_DEFAULT_LIMIT

    // ===== Thinking Brain v3 — Level 2 (4.1): ميزانية سياق المحادثة المهيكلة (للمزوّدين الخارجيين فقط) =====
    const val STRUCTURED_CONTEXT_MIN_TOKENS = 8_000
    const val STRUCTURED_CONTEXT_MAX_TOKENS = 24_000

    /**
     * سقف توكنز الـprompt المسموح به لبناء رسائل متعدّدة الأدوار (`buildStructuredMessages`):
     * مشتق من حد الرد الفعّال (كلما اتسعت ميزانية الرد للموديل الخارجي رفعنا سقف سياق الـprompt ضمن حدود آمنة).
     * الموديل المحلي يبقى على الوضع المضغوط أحادي الدور (لا يستخدم هذه الميزانية).
     */
    fun structuredPromptTokenBudget(outputLimitTokens: Int): Int = when {
        outputLimitTokens >= 131_072 -> 24_000
        outputLimitTokens >= 65_536 -> 16_000
        outputLimitTokens >= 32_768 -> 12_000
        outputLimitTokens > 0 -> STRUCTURED_CONTEXT_MIN_TOKENS
        else -> STRUCTURED_CONTEXT_MIN_TOKENS
    }

    // ===== كشف القطع =====

    /**
     * كشف الرد المقطوع: `finish_reason == "length"` هو الدليل. إن غاب finish_reason
     * (ولا شيء غيره) قارن توكنز الإخراج بالحد المرسل فعلاً.
     */
    fun isTruncated(finishReason: String?, predictedTokens: Int, sentMaxTokens: Int): Boolean {
        val fr = finishReason?.trim()?.lowercase(Locale.US).orEmpty()
        if (fr == "length") return true
        if (fr.isNotEmpty()) return false
        return sentMaxTokens > 0 && predictedTokens >= sentMaxTokens
    }

    // ===== HTTP 400: فصل سبب رفض الحد عن سبب رفض التفكير عن رفض البث =====

    fun classifyBadRequest(body: String?): BadRequestCause {
        val b = body.orEmpty().lowercase(Locale.US)
        if (b.isBlank()) return BadRequestCause.UNKNOWN
        if (b.contains("max_tokens") || b.contains("max_completion_tokens") ||
            b.contains("max_output_tokens") || b.contains("max tokens")
        ) return BadRequestCause.MAX_TOKENS
        if (b.contains("response_format") || b.contains("json_object") || b.contains("json_schema")) {
            return BadRequestCause.RESPONSE_FORMAT
        }
        if (b.contains("reasoning") || b.contains("thinking") || b.contains("effort")) {
            return BadRequestCause.REASONING
        }
        if (b.contains("stream")) return BadRequestCause.STREAM
        return BadRequestCause.UNKNOWN
    }

    /** True when the provider rejects max_tokens / max_output_tokens entirely as unsupported (must omit field). */
    fun isMaxTokensUnsupported(body: String?): Boolean {
        val b = body.orEmpty().lowercase(Locale.US)
        if (b.isBlank()) return false
        val mentionsParam = b.contains("max_output_tokens") || b.contains("max_tokens") || b.contains("max_completion_tokens")
        return mentionsParam && (b.contains("not supported") || b.contains("unsupported") || b.contains("unknown field"))
    }

    /** التالي في سلّم النزول تحت القيمة الحالية، أو null إن لم يبقَ أقل منها في السلّم. */
    fun nextLowerLimit(current: Int): Int? = STEP_DOWN_LIMITS.firstOrNull { it < current }

    /** كل القيم التي يمكن تجربتها للوصول إلى حد مطلوب: المطلوب ثم السلّم تحتَه. */
    fun limitCandidates(desired: Int): List<Int> {
        val out = mutableListOf(desired)
        STEP_DOWN_LIMITS.forEach { if (it < desired) out.add(it) }
        return out.distinct()
    }

    /** يتخطى القيم التي رفضها المزود سابقاً (لنفس المزود+الموديل) بلا إعادة إرسالها. */
    fun resolveLimit(desired: Int, rejected: Set<Int>): Int =
        limitCandidates(desired).firstOrNull { it !in rejected } ?: STEP_DOWN_LIMITS.last()

    // ===== حارس write_file المقطوع =====

    /**
     * رد مقطوع داخل `write_file` لا يُنفَّذ أبداً — حتى لو أمكن إصلاح JSON — فلا يُحفظ ملف ناقص.
     * يعيد رسالة خطأ عربية (تُحوَّل إلى VlmAction.Error) أو null إن كان الإجراء مسموحاً.
     */
    fun rejectedTruncatedAction(action: VlmAction, wasTruncated: Boolean): String? {
        if (!wasTruncated) return null
        val write = action as? VlmAction.WriteFile ?: return null
        return "انقطع الرد عند حد التوكنز داخل write_file «${write.filename}» — لم يُحفظ الملف الناقص. " +
            "أعد إرسال الملف كاملاً في write_file واحد."
    }

    // ===== تخزين إعداد المستخدم لكل موديل (سطور model=choice مثل ThinkingPolicy) =====

    fun normalizeModelKey(modelName: String): String = modelName.trim().lowercase(Locale.US)

    fun decodeChoices(raw: String?): Map<String, Choice> {
        val out = linkedMapOf<String, Choice>()
        raw?.lineSequence()?.forEach { line ->
            val t = line.trim()
            if (t.isEmpty()) return@forEach
            val sep = t.indexOf('=')
            if (sep <= 0) return@forEach
            val key = normalizeModelKey(t.substring(0, sep))
            val choice = Choice.fromId(t.substring(sep + 1))
            if (key.isNotEmpty() && choice != Choice.AUTO) out[key] = choice
        }
        return out
    }

    fun encodeChoices(choices: Map<String, Choice>): String =
        choices.entries
            .filter { normalizeModelKey(it.key).isNotEmpty() && it.value != Choice.AUTO }
            .joinToString("\n") { "${normalizeModelKey(it.key)}=${it.value.id}" }

    fun choiceFor(raw: String?, modelName: String): Choice =
        decodeChoices(raw)[normalizeModelKey(modelName)] ?: Choice.AUTO

    fun withChoice(raw: String?, modelName: String, choice: Choice): String {
        val map = decodeChoices(raw).toMutableMap()
        val key = normalizeModelKey(modelName)
        if (key.isEmpty()) return encodeChoices(map)
        if (choice == Choice.AUTO) map.remove(key) else map[key] = choice
        return encodeChoices(map)
    }

    /** مفتاح الجلسة: المزود (baseUrl) + الموديل. */
    fun modelKey(baseUrl: String, modelName: String): String =
        baseUrl.trim().trimEnd('/').lowercase(Locale.US) + "|" + modelName.trim().lowercase(Locale.US)
}

/**
 * ذاكرة جلسة الحد الأقصى للرد (حتى إغلاق التطبيق — تعيش مع نسخة [LocalVlmClient]):
 * القيم التي رفضها المزود بـ400 (نتخطاها لاحقاً)، أعلى قيمة مقبولة، الموديلات التي أرجعت رداً مقطوعاً
 * (يرتفع حدها مرة واحدة)، والموديلات التي رفضت البث (نرجع للطلب العادي).
 */
class OutputBudgetSession {
    private val truncatedKeys = mutableSetOf<String>()
    private val rejectedLimits = mutableMapOf<String, MutableSet<Int>>()
    private val acceptedLimits = mutableMapOf<String, Int>()
    private val streamRejectedKeys = mutableSetOf<String>()
    private val responseFormatRejectedKeys = mutableSetOf<String>()

    @Synchronized
    fun isTruncatedBefore(key: String): Boolean = key in truncatedKeys

    @Synchronized
    fun markTruncated(key: String) {
        truncatedKeys.add(key)
    }

    @Synchronized
    fun rejectLimit(key: String, limit: Int) {
        rejectedLimits.getOrPut(key) { mutableSetOf() }.add(limit)
    }

    @Synchronized
    fun rejectedLimitsFor(key: String): Set<Int> = rejectedLimits[key]?.toSet() ?: emptySet()

    @Synchronized
    fun acceptedLimit(key: String): Int? = acceptedLimits[key]

    @Synchronized
    fun rememberAccepted(key: String, limit: Int) {
        if (limit <= 0) return
        val prev = acceptedLimits[key] ?: 0
        if (limit > prev) acceptedLimits[key] = limit
    }

    @Synchronized
    fun markStreamRejected(key: String) {
        streamRejectedKeys.add(key)
    }

    @Synchronized
    fun isStreamRejected(key: String): Boolean = key in streamRejectedKeys

    @Synchronized
    fun markResponseFormatRejected(key: String) {
        responseFormatRejectedKeys.add(key)
    }

    @Synchronized
    fun isResponseFormatRejected(key: String): Boolean = key in responseFormatRejectedKeys

    @Synchronized
    fun reset() {
        truncatedKeys.clear()
        rejectedLimits.clear()
        acceptedLimits.clear()
        streamRejectedKeys.clear()
        responseFormatRejectedKeys.clear()
    }
}
