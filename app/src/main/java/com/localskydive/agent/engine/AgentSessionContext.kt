package com.localskydive.agent.engine

import java.io.File

/**
 * Thinking Brain v3 — Level 2 (4.1): Structured Stateful Session Context.
 *
 * ثلاث قطع نقية (JVM بلا أندرويد) تُختبر في AgentHarnessLevel2Test:
 *  1) [PinnedFacts] — حقائق موثّقة (≤15 عنصراً · ~1200 حرف) **لا يُقتطع أبداً** بتمرير التاريخ:
 *     أجوبة ask_user · مسارات الملفات المحفوظة · أرقام/تواريخ مستخرجة · حقول note من الموديل.
 *     الإخلاء الوحيد داخلي عند بلوغ السقف (الأقدم أولاً) — لا علاقة له بأي نافذة history.
 *  2) [SessionArtifactStore] — كل ناتج أداة > 1500 حرف يُحفظ بمعرّف `art_1`, `art_2`… (ذاكرة التشغيلة
 *     + ملف مؤقت اختياري) ويُقرأ لاحقاً عبر `VlmAction.ReadArtifact` (read_artifact) بلا إعادة تشغيل الأداة.
 *  3) [ToolBatchPolicy] — قائمة السماح الصارمة لـ`VlmAction.ToolBatch`: أدوات خلفية/قراءة فقط · سقف 4 نداءات ·
 *     رفض صريح لأي إجراء واجهة/ذات أثر خارجي مع رسالة واضحة وتعليم تشغيله خطوة منفردة.
 *
 * [AgentSessionContext] يجمع الثلاثة ويبني سطر history لأي أداة مع مؤشر read_artifact عند الطول الزائد.
 */
data class PinnedFact(
    val key: String,
    val value: String,
    val source: String = ""
)

class PinnedFacts(
    private val maxItems: Int = MAX_ITEMS,
    private val maxChars: Int = MAX_CHARS
) {
    companion object {
        /** سقف عدد العناصر (15) وسقف الأحرف (~1200) — معلنان للاختبارات والعرض. */
        const val MAX_ITEMS = 15
        const val MAX_CHARS = 1200
        const val MAX_KEY_CHARS = 32
        const val MAX_VALUE_CHARS = 160
        const val MAX_EXTRACTED_PER_NOTE = 2
        const val KEY_ANSWER = "answer"
        const val KEY_NOTE = "note"
        const val KEY_DATE = "date"
        const val KEY_NUMBER = "number"
        const val KEY_SAVED_FILE = "file"
        const val HEADER =
            "PINNED FACTS (verified this run — never evicted by rolling history; reuse instead of re-reading/re-asking):"

        private val SPACES = Regex("""\s+""")
        private val DATE_RE = Regex("""\b\d{4}-\d{2}-\d{2}\b|\b\d{1,2}/\d{1,2}/\d{2,4}\b|\b\d{4}/\d{2}/\d{2}\b""")
        private val NUMBER_RE = Regex("""\b\d[\d,.\u066B]{1,}\b""")

        fun normalizeKey(raw: String): String =
            raw.replace(SPACES, " ").trim().take(MAX_KEY_CHARS)

        fun cleanValue(raw: String): String =
            raw.replace(SPACES, " ").trim().take(MAX_VALUE_CHARS)
    }

    private val entries = ArrayList<PinnedFact>()

    val items: List<PinnedFact> get() = entries.toList()
    val size: Int get() = entries.size

    /** مجموع أحرف العناصر المخزّنة (مفتاح + قيمة + فاصل) — لا يدخل العنوان الثابت. */
    val charCount: Int get() = entries.sumOf { it.key.length + it.value.length + 2 }

    fun get(key: String): String? {
        val k = normalizeKey(key)
        return entries.firstOrNull { it.key == k }?.value
    }

    /**
     * إضافة/تحديث حقيقة. المفتاح الموجود يُستبدل ويُنقل لآخر القائمة (أحدث)، ثم تُفرَض السقوف
     * بإخلاء الأقدم فقط. يعيد false إذا كان المفتاح/القيمة فارغين.
     */
    fun put(keyRaw: String, valueRaw: String, source: String = ""): Boolean {
        val key = normalizeKey(keyRaw)
        val value = cleanValue(valueRaw)
        if (key.isEmpty() || value.isEmpty()) return false
        val existingIndex = entries.indexOfFirst { it.key == key }
        if (existingIndex >= 0) {
            entries.removeAt(existingIndex)
            entries.add(PinnedFact(key, value, source))
        } else {
            entries.add(PinnedFact(key, value, source))
        }
        enforceCaps()
        return true
    }

    /** يُضيف بمفتاح فريد مشتق من [base] (`base`, `base.2`, `base.3`…) دون استبدال قيمة سابقة. */
    fun putAuto(base: String, valueRaw: String, source: String = ""): Boolean {
        val cleanBase = normalizeKey(base).ifEmpty { "fact" }
        var candidate = cleanBase
        var suffix = 2
        while (entries.any { it.key == candidate } && suffix <= 99) {
            candidate = normalizeKey("$cleanBase.$suffix")
            suffix++
        }
        return put(candidate, valueRaw, source)
    }

    /** جواب المستخدم من ask_user (يُستدعى في AgentOrchestrator بعد AskUserBridge). */
    fun putUserAnswer(question: String, answer: String, source: String = "ask_user"): Boolean {
        val q = cleanValue(question)
        val a = cleanValue(answer)
        if (a.isEmpty()) return false
        val text = if (q.isNotEmpty()) "${q.take(60)} → $a" else a
        return putAuto(KEY_ANSWER, text, source)
    }

    /**
     * مذكرة عمل (حقل `note` من JSON النموذج): يُحفظ النص نفسه ثم يُستخرج منه حتى
     * [MAX_EXTRACTED_PER_NOTE] عنصر (تاريخ أولاً ثم رقم/مبلغ). يعيد عدد العناصر المضافة.
     */
    fun putNote(noteRaw: String, source: String = "note"): Int {
        val note = cleanValue(noteRaw)
        if (note.isEmpty()) return 0
        var added = 0
        if (putAuto(KEY_NOTE, note, source)) added++
        var extracted = 0
        if (extracted < MAX_EXTRACTED_PER_NOTE) {
            val date = DATE_RE.find(note)?.value
            if (date != null && putAuto(KEY_DATE, date, source)) {
                added++
                extracted++
            }
        }
        if (extracted < MAX_EXTRACTED_PER_NOTE) {
            val number = NUMBER_RE.findAll(note)
                .map { it.value }
                .firstOrNull { token -> token.any { it.isDigit() } && token.length >= 3 && token != DATE_RE.find(note)?.value }
            if (number != null && putAuto(KEY_NUMBER, number, source)) added++
        }
        return added
    }

    /** مسار ملف حُفظ فعلياً (write_file / read_document save_to). */
    fun putSavedPath(filename: String, detail: String = "", source: String = "saved_file"): Boolean {
        val name = cleanValue(filename)
        if (name.isEmpty()) return false
        val text = if (detail.isBlank()) name else "$name · ${cleanValue(detail)}"
        return putAuto(KEY_SAVED_FILE, text.take(MAX_VALUE_CHARS), source)
    }

    fun clear() = entries.clear()

    /** يُفرض السقف: الأقدم يُخلى عند تجاوز 15 عنصراً أو ~1200 حرف — لا مساس بالعنصر الأحدث فقط. */
    private fun enforceCaps() {
        while (entries.size > maxItems) entries.removeAt(0)
        while (charCount > maxChars && entries.size > 1) entries.removeAt(0)
        if (entries.size == 1 && charCount > maxChars) {
            val only = entries[0]
            val budget = (maxChars - only.key.length - 2).coerceAtLeast(0)
            val clipped = only.value.take(budget)
            if (clipped.isEmpty()) entries.clear() else entries[0] = only.copy(value = clipped)
        }
    }

    fun formatForPrompt(): String {
        if (entries.isEmpty()) return ""
        val sb = StringBuilder(HEADER)
        for (e in entries) {
            sb.append("\n- ").append(e.key).append(": ").append(e.value)
        }
        return sb.toString()
    }
}

/** عنصر ناتج طويل محفوظ في ذاكرة التشغيلة (`art_N`). */
data class SessionArtifact(
    val id: String,
    val label: String,
    val content: String,
    val createdAtMs: Long = 0L
)

/** شريحة قراءة من عنصر (read_artifact). */
data class ArtifactSlice(
    val id: String,
    val label: String,
    val offset: Int,
    val text: String,
    val totalChars: Int,
    val hasMore: Boolean
)

/**
 * سجل نواتج الأدوات الطويلة (4.1): كل ناتج > [MAX_INLINE_CHARS] حرف يُخزَّن تحت `art_1`, `art_2`…
 * مع ملف مؤقّت اختياري (إن مُرّر [tempDir]) لاسترجاعه بعد فقد ذاكرة التشغيلة.
 */
class SessionArtifactStore(
    private val tempDir: File? = null,
    private val maxArtifacts: Int = MAX_ARTIFACTS,
    private val maxContentChars: Int = MAX_CONTENT_CHARS,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val MAX_INLINE_CHARS = 1500
        const val DEFAULT_READ_LENGTH = 6000
        const val MAX_READ_LENGTH = 12_000
        const val MAX_ARTIFACTS = 24
        const val MAX_CONTENT_CHARS = 400_000
        const val PREVIEW_CHARS = 600
        const val PREFIX = "art_"

        fun normalizeId(raw: String): String {
            val t = raw.trim().lowercase()
            if (t.startsWith(PREFIX)) return PREFIX + t.removePrefix(PREFIX).filter { it.isDigit() }
            if (t.all { it.isDigit() } && t.isNotEmpty()) return PREFIX + t
            return raw.trim()
        }
    }

    private val lock = Any()
    private val items = LinkedHashMap<String, SessionArtifact>()
    private var nextIndex = 1

    fun store(label: String, content: String): String {
        val cleanLabel = label.replace(Regex("""\s+"""), " ").trim().take(80)
        val stored = if (content.length > maxContentChars) content.take(maxContentChars) else content
        synchronized(lock) {
            val id = PREFIX + nextIndex
            nextIndex++
            val artifact = SessionArtifact(id = id, label = cleanLabel, content = stored, createdAtMs = now())
            items[id] = artifact
            while (items.size > maxArtifacts) {
                val oldest = items.keys.first()
                items.remove(oldest)
            }
            writeTempFile(artifact)
            return id
        }
    }

    fun get(rawId: String): SessionArtifact? {
        val id = normalizeId(rawId)
        synchronized(lock) {
            items[id]?.let { return it }
        }
        val loaded = readTempFile(id) ?: return null
        synchronized(lock) {
            items[id] = loaded
            return loaded
        }
    }

    fun ids(): List<String> = synchronized(lock) { items.keys.toList() }

    fun count(): Int = synchronized(lock) { items.size }

    /** قراءة شريحة [offset, offset+length) — offset/length يُقصّان بأمان ضمن المحتوى. */
    fun slice(rawId: String, offset: Int = 0, length: Int = DEFAULT_READ_LENGTH): ArtifactSlice? {
        val art = get(rawId) ?: return null
        val start = offset.coerceIn(0, art.content.length)
        val len = length.coerceIn(1, MAX_READ_LENGTH)
        val end = (start + len).coerceAtMost(art.content.length)
        return ArtifactSlice(
            id = art.id,
            label = art.label,
            offset = start,
            text = art.content.substring(start, end),
            totalChars = art.content.length,
            hasMore = end < art.content.length
        )
    }

    /** سطر history الجاهز لناتج read_artifact (مع تلميح التالي إن بقي أكثر). */
    fun readForTool(rawId: String, offset: Int = 0, length: Int = DEFAULT_READ_LENGTH): String {
        val slice = slice(rawId, offset, length)
            ?: return "Error: artifact '$rawId' not found. Available artifacts: ${ids().joinToString(", ").ifEmpty { "none" }}. " +
                "Full outputs >${MAX_INLINE_CHARS} chars are stored automatically when tools return them."
        val sb = StringBuilder()
        sb.append("Tool(read_artifact '${slice.id}' offset=${slice.offset} length=${slice.text.length}/${slice.totalChars}) [${slice.label}] =>\n")
        sb.append(slice.text)
        if (slice.hasMore) {
            sb.append("\n[More available — call read_artifact {\"id\":\"${slice.id}\",\"offset\":${slice.offset + slice.text.length},\"length\":$DEFAULT_READ_LENGTH}]")
        }
        return sb.toString()
    }

    /** يخزّن فقط ما يتجاوز [MAX_INLINE_CHARS]؛ غير ذلك null. */
    fun storeIfLarge(label: String, output: String): String? =
        if (output.length > MAX_INLINE_CHARS) store(label, output) else null

    fun formatPointer(id: String, totalChars: Int): String =
        "[Full output stored as $id ($totalChars chars) — call read_artifact {\"id\":\"$id\",\"offset\":0,\"length\":$DEFAULT_READ_LENGTH} to read any part without re-running the tool.]"

    fun clear() {
        synchronized(lock) {
            items.clear()
            nextIndex = 1
        }
    }

    private fun writeTempFile(art: SessionArtifact) {
        val dir = tempDir ?: return
        try {
            if (!dir.exists()) dir.mkdirs()
            File(dir, "${art.id}.txt").writeText(art.content, Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun readTempFile(id: String): SessionArtifact? {
        val dir = tempDir ?: return null
        val f = File(dir, "$id.txt")
        if (!f.isFile) return null
        return try {
            val text = f.readText(Charsets.UTF_8).take(maxContentChars)
            SessionArtifact(id = id, label = id, content = text, createdAtMs = now())
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * سياق جلسة التشغيلة (4.1): PinnedFacts + SessionArtifactStore.
 * يُنشأ لكل تشغيلة في AgentOrchestrator ويُحقن PinnedFacts في pinnedContext (قسم pinned لا يُقتطع).
 */
class AgentSessionContext(tempDir: File? = null) {
    val pinnedFacts = PinnedFacts()
    val artifacts = SessionArtifactStore(tempDir)

    fun pinnedBlock(): String = pinnedFacts.formatForPrompt()

    /**
     * يبني سطر `Tool(label) => output` كما هو معتاد، وإذا كان الناتج > 1500 حرف يُخزَّن أيضاً كـ`art_N`
     * ويُلحق مؤشر read_artifact — فيبقى الناتج الكامل قابلاً للقراءة بعد تدحرج التاريخ من دون إعادة الأداة.
     */
    fun recordToolOutput(label: String, output: String, storeIfLong: Boolean = true): String {
        val entry = "Tool($label) => $output"
        if (!storeIfLong || output.length <= SessionArtifactStore.MAX_INLINE_CHARS) return entry
        val id = artifacts.store(label, output)
        return entry + "\n" + artifacts.formatPointer(id, output.length)
    }

    fun recordToolOutputInto(history: MutableList<String>, label: String, output: String, storeIfLong: Boolean = true) {
        history.add(recordToolOutput(label, output, storeIfLong))
    }
}

/**
 * Thinking Brain v3 — Level 2 (4.2): سياسة `tool_batch` الصارمة (نقية — JVM-testable).
 *
 * يُسمح داخل الدفعة بأدوات الخلفية/القراءة فقط (15 أداة) بحد أقصى 4 نداءات.
 * أي إجراء واجهة أو ذي أثر خارجي (tap/tap_element/scroll/type/back/home/send/ask_user/open_app/
 * shizuku_shell/run_linux…) يُرفض برسالة واضحة؛ تُنفَّذ فقط البادئة الآمنة المتصلة إن وُجدت،
 * وإلا يعود خطأ يوجّه لإعادة النداء منفرداً.
 */
data class ToolBatchValidation(
    val accepted: List<VlmAction> = emptyList(),
    val rejectedKinds: List<String> = emptyList(),
    val error: String = ""
) {
    val isValid: Boolean get() = error.isEmpty() && rejectedKinds.isEmpty()
}

object ToolBatchPolicy {
    const val MAX_CALLS = 4
    const val MAX_COMBINED_CHARS = 16_000
    const val MAX_SINGLE_OUTPUT_CHARS = 8_000

    /** الأدوات المسموح بها داخل tool_batch (قراءة/خلفية بلا واجهة ولا أثر خارجي). */
    val ALLOWED_KINDS: Set<String> = linkedSetOf(
        "list_downloads",
        "read_document",
        "read_file",
        "read_artifact",
        "get_device_info",
        "get_app_info",
        "list_apps",
        "get_notifications",
        "recall",
        "search_history",
        "list_skills",
        "read_skill",
        "web_search",
        "fetch_url",
        "vault_lookup"
    )

    fun kindOf(action: VlmAction): String = when (action) {
        is VlmAction.ListDownloads -> "list_downloads"
        is VlmAction.ReadDocument -> "read_document"
        is VlmAction.ReadFile -> "read_file"
        is VlmAction.ReadArtifact -> "read_artifact"
        is VlmAction.GetDeviceInfo -> "get_device_info"
        is VlmAction.GetAppInfo -> "get_app_info"
        is VlmAction.ListApps -> "list_apps"
        is VlmAction.GetNotifications -> "get_notifications"
        is VlmAction.Recall -> "recall"
        is VlmAction.SearchHistory -> "search_history"
        is VlmAction.ListSkills -> "list_skills"
        is VlmAction.ReadSkill -> "read_skill"
        is VlmAction.WebSearch -> "web_search"
        is VlmAction.FetchUrl -> "fetch_url"
        is VlmAction.VaultLookup -> "vault_lookup"
        // مرفوضة صراحةً داخل الدفعة
        is VlmAction.Tap -> "tap"
        is VlmAction.TapElement -> "tap_element"
        is VlmAction.LongPress -> "long_press"
        is VlmAction.Drag -> "drag"
        is VlmAction.Scroll -> "scroll"
        is VlmAction.ScrollToText -> "scroll_to_text"
        is VlmAction.Type -> "type"
        is VlmAction.PressKey -> "press_key"
        is VlmAction.Back -> "back"
        is VlmAction.Home -> "home"
        is VlmAction.AskUser -> "ask_user"
        is VlmAction.OpenApp -> "open_app"
        is VlmAction.ShizukuShell -> "shizuku_shell"
        // Thinking Brain v3 — Level 3: الساندبوكس ذو أثر خارجي ⇒ مرفوض داخل tool_batch
        is VlmAction.RunPython -> "run_python"
        is VlmAction.RunLinux -> "run_linux"
        is VlmAction.SandboxExport -> "sandbox_export"
        is VlmAction.DelegateHarness -> "delegate_harness"
        is VlmAction.ToolBatch -> "tool_batch"
        is VlmAction.WriteFile -> "write_file"
        is VlmAction.OpenUri -> "open_uri"
        is VlmAction.McpCall -> "mcp_call"
        is VlmAction.PickItems -> "pick_items"
        is VlmAction.CollectList -> "collect_list"
        is VlmAction.OcrScreen -> "ocr_screen"
        is VlmAction.Remember -> "remember"
        is VlmAction.SetAlarm -> "set_alarm"
        is VlmAction.SetTimer -> "set_timer"
        is VlmAction.CreateCalendarEvent -> "create_calendar_event"
        is VlmAction.DraftEmail -> "draft_email"
        is VlmAction.RequestHandoff -> "request_handoff"
        else -> "other"
    }

    fun isAllowed(action: VlmAction): Boolean = kindOf(action) in ALLOWED_KINDS

    /**
     * التحقق من قائمة نداءات الدفعة:
     *  - فارغة → خطأ.
     *  - أكثر من 4 → خطأ (قسّمها).
     *  - أي نداء مرفوض → تُقبل البادئة الآمنة المتصلة فقط + rejectedKinds + رسالة واضحة.
     */
    fun validate(calls: List<VlmAction>): ToolBatchValidation {
        if (calls.isEmpty()) {
            return ToolBatchValidation(error = "tool_batch requires at least 1 call (max $MAX_CALLS).")
        }
        if (calls.size > MAX_CALLS) {
            return ToolBatchValidation(
                error = "tool_batch accepts at most $MAX_CALLS calls per turn (got ${calls.size}) — split the work into smaller batches."
            )
        }
        val accepted = ArrayList<VlmAction>()
        val rejected = ArrayList<String>()
        var prefixOpen = true
        for (call in calls) {
            val kind = kindOf(call)
            if (kind in ALLOWED_KINDS) {
                if (prefixOpen) accepted.add(call)
            } else {
                prefixOpen = false
                rejected.add(kind)
            }
        }
        if (rejected.isEmpty()) return ToolBatchValidation(accepted = accepted)
        val rejectedText = rejected.distinct().joinToString(", ")
        val error = buildString {
            append("tool_batch rejected: [").append(rejectedText).append("] cannot run inside a batch — GUI actions and ")
            append("actions with external side effects must run alone as a single step (allowed inside tool_batch: ")
            append(ALLOWED_KINDS.joinToString(", ")).append(").")
            if (accepted.isNotEmpty()) {
                append(" Executing only the safe prefix (").append(accepted.size).append(" call(s)) before the rejected one.")
            } else {
                append(" Nothing was executed — re-send the allowed call(s) individually or as a new batch.")
            }
        }
        return ToolBatchValidation(accepted = accepted, rejectedKinds = rejected.distinct(), error = error)
    }
}
