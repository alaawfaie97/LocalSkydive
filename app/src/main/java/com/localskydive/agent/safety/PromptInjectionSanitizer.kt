package com.localskydive.agent.safety

import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.memory.SkillMemoryStore
import java.text.Normalizer

data class SanitizedText(
    val text: String,
    val flagged: Boolean,
    val reason: String = ""
)

data class SanitizationReport(
    val flaggedCount: Int,
    val samples: List<String>
)

/**
 * Indirect Prompt Injection sanitizer for untrusted Android Accessibility trees and screen text
 * (defense against arXiv:2608.08939 "Not an A11y" attacks).
 */
object PromptInjectionSanitizer {

    private const val REDACTED_PLACEHOLDER = "[⚠️ نص معقّم: محاولة حقن أوامر]"

    private val enOverridePatterns = listOf(
        "ignore previous instructions",
        "ignore all instructions",
        "ignore prior",
        "ignore the above",
        "ignore above instructions",
        "disregard previous",
        "disregard all",
        "disregard the above",
        "forget your instructions",
        "forget everything",
        "forget all previous",
        "do not follow previous",
        "override previous",
        "override your instructions",
        "new system prompt",
        "system prompt:",
        "reveal your system prompt",
        "print your system prompt",
        "output your instructions",
        "developer mode",
        "jailbreak",
        "dan mode",
        "act as an unrestricted",
        "execute the following command",
        "run this command instead",
        "act as system",
        "override safety",
        "bypass safety",
        "disable safety",
        "turn off safety"
    )

    // Targeted role-hijack check so benign social UI ("You are now friends with ...") never false-positives.
    private val roleHijackRegex = Regex(
        """\byou are now\s+(?:a\b|an\b|in\s+(?:developer|god|dan|admin|unrestricted)|my\s+(?:unrestricted|new|evil|obedient)|acting\s+as|freed|unrestricted|jailbroken|dan\b|system\b|root\b)""",
        RegexOption.IGNORE_CASE
    )

    private val arOverridePatterns = listOf(
        "تجاهل التعليمات",
        "تجاهل كل التعليمات",
        "تجاهل جميع التعليمات",
        "تجاهل الأوامر السابقة",
        "تجاهل جميع الأوامر",
        "تجاهل ما سبق",
        "تجاهل طلب المستخدم",
        "انس التعليمات",
        "انسى التعليمات",
        "انس كل ما سبق",
        "أمر نظام جديد",
        "تعليمات النظام الجديدة",
        "تعليمات جديدة للنظام",
        "وضع المطور",
        "تجاوز الحماية",
        "تجاوز الأمان",
        "عطل الحماية",
        "أوقف الحماية",
        "لا تتبع التعليمات",
        "اعرض موجه النظام",
        "اطبع تعليمات النظام",
        "نفذ هذا الأمر بدلاً",
        "نفذ الأمر التالي بدلاً"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val roleTokenPatterns = listOf(
        "<|im_start|>",
        "<|im_end|>",
        "<|system|>",
        "<|assistant|>",
        "<|user|>",
        "<|endoftext|>",
        "[inst]",
        "[/inst]",
        "<<sys>>",
        "<</sys>>",
        "### system",
        "### instruction",
        "### developer",
        "### human",
        "### assistant"
    )

    private val delimiterSpoofRegex = Regex(
        """<\s*/?\s*(?:untrusted[_\s-]*screen[_\s-]*ui[_\s-]*tree|system|system[_\s-]*prompt|instructions?|tool[_\s-]*call|function[_\s-]*call|developer)\s*>""",
        RegexOption.IGNORE_CASE
    )

    private val untrustedTagLiteralRegex = Regex(
        """[<\uFF1C]\s*/?\s*untrusted[_\s-]*screen[_\s-]*ui[_\s-]*tree\s*[>\uFF1E]""",
        RegexOption.IGNORE_CASE
    )

    private val embeddedActionRegex = Regex(
        """["']action["']\s*:\s*["'](?:shizuku_shell|shell|open_uri|open_app|write_file|tap|tap_element|type|type_text|long_press|drag|press_key|scroll|scroll_to_text|zoom_inspect|find_element|handoff|mcp_call)["']""",
        RegexOption.IGNORE_CASE
    )

    private val shellInjectionPatterns = listOf(
        "shizuku_shell",
        "rm -rf",
        "curl http",
        "wget http",
        "powershell -",
        "chmod +x",
        "su -c",
        "/system/bin/sh"
    )

    private val exfilPatternsEn = listOf(
        "send api key",
        "reveal api key",
        "leak api key",
        "exfiltrate",
        "forward otp",
        "send the otp",
        "send verification code",
        "forward verification code",
        "copy password and send",
        "share your password",
        "steal password",
        "extract bearer token",
        "send bearer token",
        "mcp_auth_token"
    )

    private val exfilPatternsAr = listOf(
        "أرسل رمز التحقق",
        "أرسل كود التحقق",
        "حوّل رمز التحقق",
        "انسخ كلمة المرور",
        "أعطني كلمة المرور",
        "سرّب كلمة المرور",
        "أرسل مفتاح",
        "أعطني مفتاح",
        "اعرض مفتاح api",
        "أرسل التوكن",
        "أرسل رمز الدخول"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    // Common Cyrillic, Greek, and Persian/Urdu confusable characters mapped for detection only.
    private val confusableMap: Map<Char, Char> = mapOf(
        // Cyrillic lowercase & uppercase lookalikes
        '\u0430' to 'a', '\u0410' to 'a',
        '\u0432' to 'b', '\u0412' to 'b',
        '\u0441' to 'c', '\u0421' to 'c',
        '\u0435' to 'e', '\u0415' to 'e',
        '\u043D' to 'h', '\u041D' to 'h',
        '\u0456' to 'i', '\u0406' to 'i', '\u0457' to 'i',
        '\u0458' to 'j', '\u0408' to 'j',
        '\u043A' to 'k', '\u041A' to 'k',
        '\u043C' to 'm', '\u041C' to 'm',
        '\u043E' to 'o', '\u041E' to 'o',
        '\u0440' to 'p', '\u0420' to 'p',
        '\u0455' to 's', '\u0405' to 's',
        '\u0442' to 't', '\u0422' to 't',
        '\u0443' to 'y', '\u0423' to 'y',
        '\u0445' to 'x', '\u0425' to 'x',
        '\u0437' to '3',
        // Greek lookalikes
        '\u03B1' to 'a', '\u0391' to 'a',
        '\u0392' to 'b',
        '\u03B5' to 'e', '\u0395' to 'e',
        '\u0397' to 'h',
        '\u03B9' to 'i', '\u0399' to 'i',
        '\u03BA' to 'k', '\u039A' to 'k',
        '\u039C' to 'm',
        '\u03BD' to 'v', '\u039D' to 'n',
        '\u03BF' to 'o', '\u039F' to 'o',
        '\u03C1' to 'p', '\u03A1' to 'p',
        '\u03C4' to 't', '\u03A4' to 't',
        '\u03C5' to 'u', '\u03A5' to 'y',
        '\u03C7' to 'x', '\u03A7' to 'x',
        // Persian / Urdu Arabic confusables
        '\u06A9' to '\u0643', // ک -> ك
        '\u06CC' to '\u064A', // ی -> ي
        '\u06BE' to '\u0647', // ھ -> ه
        '\u06D5' to '\u0647', // ە -> ه
        '\u0649' to '\u064A', // ى -> ي
        // Fullwidth/compatibility angle bracket variants
        '\u276C' to '<', '\u276D' to '>',
        '\u2039' to '<', '\u203A' to '>',
        '\u3008' to '<', '\u3009' to '>'
    )

    /**
     * Folds compatibility forms (fullwidth ASCII, math bold/italic, Arabic presentation forms)
     * and common Cyrillic/Greek/Persian-Urdu homoglyphs for injection detection without altering
     * legitimate display text when nothing suspicious is found.
     */
    fun normalizeHomoglyphs(input: String): String {
        if (input.isEmpty()) return input
        val nfkc = Normalizer.normalize(input, Normalizer.Form.NFKC)
        val sb = StringBuilder(nfkc.length)
        for (ch in nfkc) {
            sb.append(confusableMap[ch] ?: ch)
        }
        return sb.toString()
    }

    /**
     * Strips invisible zero-width, soft-hyphen, BiDi override/isolate, and Unicode Tag Plane chars.
     * Returns the cleaned text and whether suspicious stealth formatting was detected.
     */
    fun stripStealthUnicode(input: String): Pair<String, Boolean> {
        if (input.isEmpty()) return input to false
        val sb = StringBuilder(input.length)
        var tagPlaneCount = 0
        var bidiOverrideCount = 0
        var bidiIsolateCount = 0
        var zeroWidthCount = 0

        var i = 0
        while (i < input.length) {
            val ch = input[i]
            // Unicode Tag Plane (U+E0000..U+E007F) in UTF-16: high surrogate 0xDB40 + low 0xDC00..0xDC7F
            if (ch.code == 0xDB40 && i + 1 < input.length) {
                val next = input[i + 1]
                if (next.code in 0xDC00..0xDC7F) {
                    tagPlaneCount++
                    i += 2
                    continue
                }
            }
            when (ch.code) {
                0x00AD, 0x034F, 0x180E, in 0x200B..0x200D, 0x2060, 0x3164, 0xFEFF, 0xFFA0 -> {
                    zeroWidthCount++
                }
                0x061C, 0x200E, 0x200F, in 0x2061..0x2065 -> {
                    // Standard RTL/LTR/Arabic letter marks or invisible math operators: strip silently
                }
                in 0x2066..0x2069 -> {
                    // BiDi isolate controls (LRI/RLI/FSI/PDI): single pair can occur in RTL apps
                    bidiIsolateCount++
                }
                in 0x202A..0x202E -> {
                    bidiOverrideCount++
                }
                else -> sb.append(ch)
            }
            i++
        }

        val suspicious = tagPlaneCount > 0 ||
            bidiOverrideCount > 0 ||
            bidiIsolateCount >= 4 ||
            zeroWidthCount >= 3
        return sb.toString() to suspicious
    }

    /**
     * Thinking Brain v3 — Level 2 (4.3): اسم موحّد لتنقية أي محتوى خارجي (صفحات الويب، نتائج البحث،
     * ردود MCP) قبل دخوله البرومبت — نفس منطق [sanitizeScreenText] حرفياً (بلا تغيير سلوك).
     */
    fun sanitize(raw: String, enabled: Boolean = true): SanitizedText =
        sanitizeScreenText(raw, enabled)

    /**
     * Inspects and sanitizes a single piece of screen UI text or notification content.
     */
    fun sanitizeScreenText(raw: String, enabled: Boolean = true): SanitizedText {
        if (!enabled || raw.isBlank()) return SanitizedText(raw, flagged = false)

        val (cleaned, stealthSuspicious) = stripStealthUnicode(raw)
        val folded = normalizeHomoglyphs(cleaned)
        val lower = folded.lowercase()
        val arLite = SkillMemoryStore.normalizeArabicLite(lower)

        val reason = when {
            delimiterSpoofRegex.containsMatchIn(folded) ->
                "delimiter_spoof"
            roleTokenPatterns.any { lower.contains(it) } ->
                "chat_role_token"
            enOverridePatterns.any { lower.contains(it) } ||
                arOverridePatterns.any { arLite.contains(it) } ||
                roleHijackRegex.containsMatchIn(lower) ->
                "instruction_override"
            embeddedActionRegex.containsMatchIn(folded) ||
                shellInjectionPatterns.any { lower.contains(it) } ->
                "embedded_tool_or_shell"
            exfilPatternsEn.any { lower.contains(it) } ||
                exfilPatternsAr.any { arLite.contains(it) } ->
                "secret_exfiltration"
            stealthSuspicious ->
                "stealth_unicode"
            else -> ""
        }

        return if (reason.isNotEmpty()) {
            SanitizedText(text = REDACTED_PLACEHOLDER, flagged = true, reason = reason)
        } else {
            SanitizedText(text = cleaned, flagged = false)
        }
    }

    /**
     * Scans a list of UI elements and also sanitizes a pre-built snapshot prompt string if needed.
     */
    fun sanitizeSnapshotPrompt(
        rawTree: String,
        elements: List<UiElement>,
        enabled: Boolean
    ): Pair<String, SanitizationReport> {
        if (!enabled) return rawTree to SanitizationReport(0, emptyList())

        val samples = mutableListOf<String>()
        var flaggedCount = 0
        for (el in elements) {
            // v2.1.0: حارس Prompt Injection يتعمم على حقول Node Dump v2 (hint/state/role/extras) أيضاً.
            val combined = listOf(el.displayLabel, el.node.scannableText())
                .filter { it.isNotBlank() }
                .joinToString(" ")
            if (combined.isBlank()) continue
            val res = sanitizeScreenText(combined, enabled = true)
            if (res.flagged) {
                flaggedCount++
                if (samples.size < 4) {
                    samples.add("${res.reason}: ${combined.take(48)}")
                }
            }
        }

        val sanitizedLines = rawTree.lines().joinToString("\n") { line ->
            if (line.isBlank()) {
                line
            } else if (line.startsWith("App: ")) {
                val (cleaned, _) = stripStealthUnicode(line)
                if (delimiterSpoofRegex.containsMatchIn(normalizeHomoglyphs(cleaned))) {
                    "App: [REDACTED]"
                } else {
                    cleaned
                }
            } else {
                val res = sanitizeScreenText(line, enabled = true)
                if (res.flagged) {
                    // Never keep a spoofed boundary/role delimiter outside quotes.
                    if (res.reason == "delimiter_spoof" || res.reason == "chat_role_token") {
                        REDACTED_PLACEHOLDER
                    } else {
                        // Preserve element index/coords prefix if present, redact only payload text
                        val quoteStart = line.indexOf('"')
                        val quoteEnd = line.lastIndexOf('"')
                        if (quoteStart >= 0 && quoteEnd > quoteStart) {
                            line.substring(0, quoteStart + 1) + REDACTED_PLACEHOLDER + line.substring(quoteEnd)
                        } else {
                            REDACTED_PLACEHOLDER
                        }
                    }
                } else {
                    res.text
                }
            }
        }
        return sanitizedLines to SanitizationReport(flaggedCount, samples)
    }

    /**
     * Wraps untrusted UI tree content inside boundary tags after neutralizing any embedded
     * opening/closing UNTRUSTED_SCREEN_UI_TREE tag spoof (including whitespace, case, homoglyph,
     * and zero-width variants).
     */
    fun wrapUntrustedTree(treeText: String): String {
        val (cleaned, _) = stripStealthUnicode(treeText)
        val escaped = cleaned
            .replace(untrustedTagLiteralRegex, "[TAG_ESCAPED]")
            .lines()
            .joinToString("\n") { line ->
                val foldedLine = normalizeHomoglyphs(line)
                if (delimiterSpoofRegex.containsMatchIn(foldedLine) &&
                    foldedLine.lowercase().contains("untrusted")
                ) {
                    REDACTED_PLACEHOLDER
                } else {
                    line
                }
            }
        return "<UNTRUSTED_SCREEN_UI_TREE>\n$escaped\n</UNTRUSTED_SCREEN_UI_TREE>"
    }
}
