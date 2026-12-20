package com.localskydive.agent.engine

/**
 * Freedive Phase 3 — الوضع اليدوي المتسلسل بدون موديل (0 توكنز · مبني على ControlCommands.kt وControlPlan.kt
 * من LarryWg/freedive · MIT).
 *
 * أوامر محلية مباشرة (عربي/إنجليزي):
 *   - `اضغط "بحث"` · `Tap "Search"` · `انقر على «الإعدادات»`
 *   - `اكتب "نص" في "العنوان"` · `Type "x" into "Title"` · `اكتب مرحبا في العنوان`
 *   - `مرر للأسفل حتى "التنزيلات"` · `Scroll down until "Downloads"` · `مرّر للأعلى حتى "X"`
 *   - `أشر إلى "المؤقت"` · `Point to "Timer"`
 * سلاسل حتى 6 خطوات عبر `ثم` أو `->` أو `→` (الفواصل داخل علامات التنصيص لا تُقسَّم).
 * تتوقف السلسلة تلقائياً عند تغيّر التطبيق أو النافذة ([chainStopReason]).
 */
enum class ManualStepKind { TAP, TYPE, SCROLL_UNTIL, POINT }

data class ManualStep(
    val kind: ManualStepKind,
    val label: String = "",
    val text: String = "",
    val direction: String = ""
) {
    /** وصف عربي قصير للخطوة يُعرض في نتيجة التنفيذ. */
    fun describe(): String = when (kind) {
        ManualStepKind.TAP -> "اضغط «$label»"
        ManualStepKind.TYPE -> "اكتب «$text» في «$label»"
        ManualStepKind.SCROLL_UNTIL -> "مرّر ${directionArabic(direction)} حتى «$label»"
        ManualStepKind.POINT -> "أشر إلى «$label»"
    }

    companion object {
        fun directionArabic(direction: String): String = when (direction.trim().lowercase()) {
            "up" -> "للأعلى"
            "left" -> "لليسار"
            "right" -> "لليمين"
            "down" -> "للأسفل"
            else -> "للأسفل"
        }
    }
}

enum class ManualChainStop { NONE, APP_CHANGED, WINDOW_CHANGED }

object ManualCommandParser {
    const val MAX_STEPS = 6
    const val MAX_COMMAND_CHARS = 512
    const val MAX_LABEL_CHARS = 64
    const val MAX_TEXT_CHARS = 200

    private val UNSAFE_CONTROL = Regex("""[\p{Cc}\p{Cf}\p{Cs}]""")
    private val AR_MARKS = Regex("""[\u064B-\u0652\u0670\u0640]""")
    private val SPACES = Regex("""\s+""")

    private val QUOTED_FULL = Regex(
        """^(?:"([^"]*)"|“([^”]*)”|«([^»]*)»|「([^」]*)」|'([^']*)')$"""
    )
    private val QUOTED_PREFIX = Regex(
        """^(?:"([^"]*)"|“([^”]*)”|«([^»]*)»|「([^」]*)」|'([^']*)')(.*)$"""
    )

    // ---- الأفعال ----
    private val TAP_AR = Regex("""^(?:اضغط|انقر|دوس|المس)(?:\s+على)?\s+(.+)$""")
    private val TAP_EN = Regex("""^(?:tap|click|press)(?:\s+on)?\s+(.+)$""", RegexOption.IGNORE_CASE)

    private val TYPE_AR_VERB = Regex("""^اكتب\s+(.+)$""")
    private val TYPE_EN_VERB = Regex("""^(?:type|write|enter)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val TYPE_AR_CONN = Regex("""^(?:في حقل|بحقل|داخل|في)\s+(.+)$""")
    private val TYPE_EN_CONN = Regex("""^(?:into|inside|in)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val TYPE_AR_CONN_SPLIT = Regex("""\s+(?:في حقل|بحقل|داخل|في)\s+""")
    private val TYPE_EN_CONN_SPLIT = Regex("""\s+(?:into|inside|in)\s+""", RegexOption.IGNORE_CASE)

    private val SCROLL_AR_VERB = Regex("""^(?:مرر|مرّر|اسحب|حرك|حرّك|أمرر|امرر)\s+(.+)$""")
    private val SCROLL_EN = Regex("""^(?:scroll|swipe)\s+(down|up|left|right)\s+until\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val SCROLL_UNTIL_SPLIT = Regex("""^(.+?)\s+(?:حتى|إلى|الى)\s+(.+)$""")

    private val POINT_AR = Regex("""^(?:أشر|اشر|أشير|اشير|دل|دلّ)(?:\s+(?:إلى|الى|على))?\s+(.+)$""")
    private val POINT_EN = Regex("""^(?:point\s+(?:to|at))\s+(.+)$""", RegexOption.IGNORE_CASE)

    /**
     * يحلّل الأمر إلى قائمة خطوات يدوية (1..6) أو null إذا لم يكن أمراً يدوياً صالحاً.
     * يقبل علامات تنصيص: "..." · “...” · «...» · 「...» · '...'
     */
    fun parse(raw: String?): List<ManualStep>? {
        val original = raw?.trim().orEmpty()
        if (original.isEmpty() || original.length > MAX_COMMAND_CHARS) return null
        if (UNSAFE_CONTROL.containsMatchIn(original)) return null
        val text = AR_MARKS.replace(original, "")
        val parts = splitChain(text) ?: return null
        if (parts.isEmpty() || parts.size > MAX_STEPS) return null
        val steps = ArrayList<ManualStep>(parts.size)
        for (part in parts) {
            steps.add(parseStep(part) ?: return null)
        }
        return steps
    }

    /** هل تتوقف السلسلة عند تغيّر التطبيق أو جيل النافذة عن بدايتها؟ */
    fun chainStopReason(
        startPackage: String,
        startWindowGeneration: Long,
        currentPackage: String,
        currentWindowGeneration: Long
    ): ManualChainStop = when {
        currentPackage != startPackage -> ManualChainStop.APP_CHANGED
        currentWindowGeneration != startWindowGeneration -> ManualChainStop.WINDOW_CHANGED
        else -> ManualChainStop.NONE
    }

    // ===== تقسيم السلسلة مع احترام علامات التنصيص =====

    private fun splitChain(text: String): List<String>? {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        var quoteEnd: Char? = null
        while (i < text.length) {
            val c = text[i]
            if (quoteEnd != null) {
                cur.append(c)
                if (c == quoteEnd) quoteEnd = null
                i++
                continue
            }
            val prevIsSpaceOrStart = i == 0 || text[i - 1].isWhitespace()
            if (c == '"') { quoteEnd = '"'; cur.append(c); i++; continue }
            if (c == '“') { quoteEnd = '”'; cur.append(c); i++; continue }
            if (c == '«') { quoteEnd = '»'; cur.append(c); i++; continue }
            if (c == '「') { quoteEnd = '」'; cur.append(c); i++; continue }
            if (c == '\'' && prevIsSpaceOrStart) { quoteEnd = '\''; cur.append(c); i++; continue }
            if (c == '-' && i + 1 < text.length && text[i + 1] == '>') {
                parts.add(cur.toString()); cur.setLength(0); i += 2; continue
            }
            if (c == '→') {
                parts.add(cur.toString()); cur.setLength(0); i++; continue
            }
            // «ثم» ككلمة مستقلة (بمسافات قبلها وبعدها)
            if (c == 'ث' && i + 1 < text.length && text[i + 1] == 'م' &&
                i > 0 && text[i - 1].isWhitespace() &&
                (i + 2 >= text.length || text[i + 2].isWhitespace() || text[i + 2] == '،' || text[i + 2] == ',')
            ) {
                parts.add(cur.toString()); cur.setLength(0)
                i += 2
                while (i < text.length && (text[i].isWhitespace() || text[i] == '،' || text[i] == ',')) i++
                continue
            }
            cur.append(c)
            i++
        }
        if (quoteEnd != null) return null
        parts.add(cur.toString())
        val cleaned = parts.map { it.trim().trim(',', '،').trim() }.filter { it.isNotEmpty() }
        return cleaned.ifEmpty { null }
    }

    // ===== تحليل خطوة واحدة =====

    private fun parseStep(text: String): ManualStep? {
        val body = text.trim().trim(',', '،').trim()
        if (body.isEmpty() || body.length > MAX_COMMAND_CHARS) return null
        parseTap(body)?.let { return it }
        parseType(body)?.let { return it }
        parseScrollUntil(body)?.let { return it }
        parsePoint(body)?.let { return it }
        return null
    }

    private fun parseTap(text: String): ManualStep? {
        val rest = TAP_AR.matchEntire(text)?.groupValues?.get(1)
            ?: TAP_EN.matchEntire(text)?.groupValues?.get(1)
            ?: return null
        val label = parseLabel(rest) ?: return null
        return ManualStep(kind = ManualStepKind.TAP, label = label)
    }

    private fun parseType(text: String): ManualStep? {
        val arRest = TYPE_AR_VERB.matchEntire(text)?.groupValues?.get(1)
        val enRest = if (arRest == null) TYPE_EN_VERB.matchEntire(text)?.groupValues?.get(1) else null
        val rest = arRest ?: enRest ?: return null
        val arabic = arRest != null

        // (1) النص بين علامتي تنصيص في البداية: "نص" في "الحقل" / "text" into "Field"
        val quoted = QUOTED_PREFIX.matchEntire(rest)
        if (quoted != null) {
            val rawText = firstQuoted(quoted) ?: return null
            val after = quoted.groupValues[6].trim()
            val conn = (if (arabic) TYPE_AR_CONN else TYPE_EN_CONN).matchEntire(after) ?: return null
            val label = parseLabel(conn.groupValues[1]) ?: return null
            val cleanText = cleanText(rawText) ?: return null
            return ManualStep(kind = ManualStepKind.TYPE, label = label, text = cleanText)
        }
        // (2) نص غير مقتبس: يفصل أول رابط (في/داخل/into/in)
        val split = (if (arabic) TYPE_AR_CONN_SPLIT else TYPE_EN_CONN_SPLIT).find(rest) ?: return null
        val rawText = rest.substring(0, split.range.first).trim()
        val rawLabel = rest.substring(split.range.last + 1).trim()
        val cleanText = cleanText(rawText) ?: return null
        val label = parseLabel(rawLabel) ?: return null
        return ManualStep(kind = ManualStepKind.TYPE, label = label, text = cleanText)
    }

    private fun parseScrollUntil(text: String): ManualStep? {
        // إنجليزي: «Scroll down until "Downloads"»
        SCROLL_EN.matchEntire(text)?.let { m ->
            val direction = normalizeDirectionEn(m.groupValues[1]) ?: return null
            val label = parseLabel(m.groupValues[2]) ?: return null
            return ManualStep(kind = ManualStepKind.SCROLL_UNTIL, label = label, direction = direction)
        }
        // عربي: «مرر للأسفل حتى "التنزيلات"» / «مرّر إلى الأسفل حتى "X"»
        val rest = SCROLL_AR_VERB.matchEntire(text)?.groupValues?.get(1) ?: return null
        val split = SCROLL_UNTIL_SPLIT.matchEntire(rest) ?: return null
        val direction = directionForArabicPhrase(split.groupValues[1]) ?: return null
        val label = parseLabel(split.groupValues[2]) ?: return null
        return ManualStep(kind = ManualStepKind.SCROLL_UNTIL, label = label, direction = direction)
    }

    private fun parsePoint(text: String): ManualStep? {
        val ar = POINT_AR.matchEntire(text)?.groupValues?.get(1)
        val en = if (ar == null) POINT_EN.matchEntire(text)?.groupValues?.get(1) else null
        val rest = ar ?: en ?: return null
        val label = parseLabel(rest) ?: return null
        return ManualStep(kind = ManualStepKind.POINT, label = label)
    }

    // ===== مساعدات النصوص =====

    private fun firstQuoted(match: MatchResult): String? {
        // المجموعات 1..5 هي محتوى علامات التنصيص؛ المجموعة 6 هي بقية النص.
        for (g in 1..5) {
            val v = match.groupValues.getOrNull(g).orEmpty()
            if (v.isNotEmpty()) return v
        }
        return null
    }

    private fun cleanText(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val quoted = QUOTED_FULL.matchEntire(t)
        val value = if (quoted != null) {
            firstQuoted(quoted) ?: return null
        } else {
            if (t.any { it == '"' || it == '“' || it == '”' || it == '«' || it == '»' || it == '「' || it == '」' }) return null
            t
        }
        val clean = collapse(value)
        if (clean.isEmpty() || clean.length > MAX_TEXT_CHARS) return null
        if (UNSAFE_CONTROL.containsMatchIn(clean)) return null
        return clean
    }

    private fun parseLabel(raw: String): String? {
        var t = raw.trim()
        while (t.isNotEmpty() && t.last() in ".!؟?,،;؛") t = t.dropLast(1).trimEnd()
        if (t.isEmpty()) return null
        val quoted = QUOTED_FULL.matchEntire(t)
        val value = if (quoted != null) {
            firstQuoted(quoted) ?: return null
        } else {
            if (t.any { it == '"' || it == '“' || it == '”' || it == '«' || it == '»' || it == '「' || it == '」' }) return null
            t
        }
        val clean = collapse(value)
        if (clean.isEmpty() || clean.length > MAX_LABEL_CHARS) return null
        if (UNSAFE_CONTROL.containsMatchIn(clean)) return null
        return clean
    }

    private fun collapse(s: String): String = SPACES.replace(s, " ").trim()

    private fun normalizeDirectionEn(raw: String): String? = when (raw.trim().lowercase()) {
        "down" -> "down"
        "up" -> "up"
        "left" -> "left"
        "right" -> "right"
        else -> null
    }

    /** يطبّع عبارة الاتجاه العربية (للأسفل/لأسفل/إلى الأسفل/تحت…) إلى down|up|left|right. */
    private fun directionForArabicPhrase(raw: String): String? {
        val norm = arabicNorm(raw)
        return when {
            norm in setOf("للاسفل", "لاسفل", "اسفل", "الي الاسفل", "بالاسفل", "تحت", "لتحت") -> "down"
            norm in setOf("للاعلي", "لاعلي", "اعلي", "الي الاعلي", "بالاعلي", "فوق", "لفوق") -> "up"
            norm in setOf("لليمين", "يمين", "الي اليمين") -> "right"
            norm in setOf("لليسار", "يسار", "الي اليسار") -> "left"
            else -> null
        }
    }

    private fun arabicNorm(raw: String): String {
        val s = raw.trim().lowercase()
            .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
            .replace('ى', 'ي').replace('ة', 'ه')
        return SPACES.replace(s, " ").trim()
    }
}
