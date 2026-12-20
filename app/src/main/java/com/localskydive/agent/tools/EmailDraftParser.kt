package com.localskydive.agent.tools

/**
 * Freedive Phase 2 — تحليل وتنظيف مسودة الإيميل النصية الصافية.
 *
 * إعادة تكييف لـ `EmailDraft.kt` من مشروع LarryWg/freedive (رخصة MIT) بدون أي اعتماديات أندرويد
 * (قابل للاختبار بالكامل على JVM). الأداة `draft_email(subject, body)` تعرض مسودة في بطاقة
 * عائمة مستقلة بزرّين فقط: «نسخ المسودة» و«فتح في تطبيق البريد» عبر `ACTION_SENDTO` `mailto:`
 * بمستلم **فارغ** — لا إرسال تلقائي أبداً.
 */
data class EmailDraft(val subject: String, val body: String) {
    /** النص الذي يُنسخ للحافظة: الموضوع ثم سطر فارغ ثم الجسم. */
    val clipboardText: String
        get() = "$subject\n\n$body"
}

object EmailDraftParser {
    const val SUBJECT_LIMIT = 96
    const val BODY_LIMIT = 1200
    const val MAX_BODY_LINE_BREAKS = 40

    /** URI فتح المسودة في تطبيق البريد — بلا مستلم (لا `to=` ولا `@`) — لا إرسال تلقائي أبداً. */
    const val MAILTO_URI = "mailto:"

    /** بادئات تسميات يصدّرها النموذج أحياناً قبل القيمة الحقيقية (تُنظَّف). */
    private val subjectLabelPrefix = Regex(
        """^\s*(?:subject|主题|الموضوع|موضوع)\s*[:：]\s*""",
        RegexOption.IGNORE_CASE
    )
    private val bodyLabelPrefix = Regex(
        """^\s*(?:body|message|content|النص|المحتوى|نص الرسالة)\s*[:：]\s*""",
        RegexOption.IGNORE_CASE
    )

    /**
     * أي سطر يبدأ بترويسة بريد (To/Cc/Bcc/Subject/Content-Type/Attachment/MIME/…) — يمنع
     * حقن مستلمين أو ترويسات داخل المسودة (حتى لو أُرسلت لاحقاً من تطبيق البريد).
     */
    private val headerLine = Regex(
        """^\s*(?:to|from|cc|bcc|reply-to|subject|content-type|content-transfer-encoding|attachment|mime-version|date|message-id|sender|return-path|收件人|抄送|密送|发件人|主题)\s*[:：]""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    private val englishDraftRequest = Regex(
        """\b(?:draft|write|compose|prepare|create|put together)\b[^.!?\n]{0,60}\be-?mails?\b""",
        RegexOption.IGNORE_CASE
    )
    private val arabicWriteVerbs = listOf("اكتب", "اكتبي", "اكتبلي", "صغ", "جهز", "حضر", "سوي", "اعمل", "حرر", "اعد")
    private val arabicEmailNouns = listOf("ايميل", "بريد", "بريد الكتروني")

    /**
     * تحليل + تنظيف المسودة. يعيد null إذا كانت الحقول غير صالحة (فارغة/أطول من الحد/تحتوي
     * محارف تحكم أو اتجاه خفية/ترويسات بريد محقونة) حتى يطلب الوكيل من النموذج إعادة الصياغة.
     */
    fun parse(subjectRaw: String?, bodyRaw: String?): EmailDraft? {
        val subject = cleanSubject(subjectRaw) ?: return null
        val body = cleanBody(bodyRaw) ?: return null
        return EmailDraft(subject, body)
    }

    /** تنظيف الموضوع: سطر واحد، بلا ترويسة مكررة ولا اقتباس خارجي ولا محارف خطرة. */
    fun cleanSubject(raw: String?): String? {
        if (raw == null) return null
        var s = raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
        s = s.replace(Regex("""\s+"""), " ").trim()
        s = s.trim('"', '“', '”', '\'', '«', '»').trim()
        s = subjectLabelPrefix.replaceFirst(s, "").trim()
        s = s.trim('"', '“', '”', '\'', '«', '»').trim()
        if (s.isEmpty() || s.length > SUBJECT_LIMIT) return null
        if (hasForbiddenChars(s, allowNewline = false)) return null
        if (headerLine.containsMatchIn(s)) return null
        return s
    }

    /** تنظيف الجسم: توحيد الأسطر، إزالة أسوار الكود، قصّ الفراغات الطرفية، رفض الترويسات. */
    fun cleanBody(raw: String?): String? {
        if (raw == null) return null
        var body = raw.replace("\r\n", "\n").replace('\r', '\n')
        body = stripCodeFence(body)
        body = body.lines().joinToString("\n") { it.trimEnd() }
        body = bodyLabelPrefix.replaceFirst(body.trimStart(), "").trim()
        body = Regex("""\n{3,}""").replace(body, "\n\n")
        body = body.trim()
        if (body.isEmpty() || body.length > BODY_LIMIT) return null
        if (body.count { it == '\n' } > MAX_BODY_LINE_BREAKS) return null
        if (hasForbiddenChars(body, allowNewline = true)) return null
        if (headerLine.containsMatchIn(body)) return null
        return body
    }

    /** هل نص الطلب يطلب كتابة/صياغة مسودة إيميل (عربي أو إنجليزي)؟ */
    fun wantsDraftRequest(goal: String): Boolean {
        val text = goal.trim()
        if (text.isEmpty()) return false
        if (englishDraftRequest.containsMatchIn(text)) return true
        val lite = normalizeArabic(text)
        return arabicWriteVerbs.any { lite.contains(it) } && arabicEmailNouns.any { lite.contains(it) }
    }

    private fun stripCodeFence(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```") || !t.endsWith("```") || t.length < 6) return raw
        val firstNl = t.indexOf('\n')
        if (firstNl < 0) return raw
        return t.substring(firstNl + 1, t.length - 3).trim('\n')
    }

    private fun hasForbiddenChars(text: String, allowNewline: Boolean): Boolean {
        for (ch in text) {
            if (allowNewline && ch == '\n') continue
            if (ch.isISOControl()) return true
            val code = ch.code
            // محارف التحكم بالاتجاه (Override/Isolate) — تسمح بانتحال نص مرئي مختلف عن المخزّن.
            if (code in 0x202A..0x202E || code in 0x2066..0x2069) return true
        }
        return false
    }

    private fun normalizeArabic(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\u064B', '\u064C', '\u064D', '\u064E', '\u064F', '\u0650', '\u0651', '\u0652',
                '\u0653', '\u0654', '\u0655', '\u0670' -> Unit
                'أ', 'إ', 'آ', 'ٱ' -> sb.append('ا')
                'ى' -> sb.append('ي')
                'ة' -> sb.append('ه')
                'ؤ' -> sb.append('و')
                'ئ' -> sb.append('ي')
                else -> sb.append(ch)
            }
        }
        return sb.toString().lowercase()
    }
}
