package com.localskydive.agent.localtools

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * محرك الحساب المحلي (Freedive Phase 1 · 0 توكنز / بدون إنترنت).
 *
 * مبني على منطق `Calculations.kt` من مشروع LarryWg/freedive (رخصة MIT)، مع:
 * - دعم الأرقام العربية (٠١٢٣٤٥٦٧٨٩) والفارسية (۰۱۲۳۴۵۶۷۸۹) والأرقام بعرض كامل.
 * - دعم الرموز × ÷ − ٪ وعلامة الفاصلة العشرية العربية ٫.
 * - دعم كلمات عربية/إنجليزية للعمليات: زائد · ناقص · ضرب · مقسوم على · بالمئة / في المئة · plus · minus …
 * - النسب المئوية "20% of 50" / "٢٠٪ من ٥٠".
 * - كسور دقيقة حتى النهاية (BigDecimal) والنتيجة المعروضة فقط تُقرَّب.
 * - رفض المدخلات الملتبسة: التواريخ، أرقام الهاتف، المسارات، الرموز، الإشارات المتجاورة، القسمة على صفر.
 */
object LocalMathEngine {

    const val MAX_INPUT_LENGTH = 120
    private const val MIN_INPUT_LENGTH = 3

    private val numberShape = Regex("""(?:(?:0|[1-9][0-9]{0,8})(?:\.[0-9]{1,9})?|\.[0-9]{1,9})""")
    private val sign = Regex("""^(?:negative |minus |positive |[+-])""")
    private val spaces = Regex("""\p{Zs}+""")
    private val punctuation = Regex("""[?؟.,!]+$""")
    private val ending = Regex("""\s*(?:=|يساوي|تساوي|يعادل)$""")
    private val question = Regex(
        """^(?:(?:(?:please|can you|could you) )?(?:calculate|compute|what is|what's|what’s|how much is)\s+)?""" +
            """(?:احسب(?: لي|لي|وا)?|حوّل|حول|تحويل|كم يساوي|كم تبلغ|كم ناتج|كم هو|ما ناتج|ما هو ناتج|وش يساوي|وش ناتج|شو ناتج|ناتج|حساب)?""" +
            """\s*"""
    )

    private val percentOf = Regex("""(.+?)\s*(?:%|percent)\s*(?:of|من)\s*(.+)""")

    private val englishOperators = listOf(
        " multiplied by " to " × ",
        " divided by " to " ÷ ",
        " plus " to " + ",
        " minus " to " - ",
        " times " to " × ",
        " x " to " × "
    )
    private val arabicOperators = listOf(
        "مضروب في" to "×",
        "مقسوم على" to "÷",
        "قسمة على" to "÷",
        "تقسيم على" to "÷",
        "في المئة" to "%",
        "في الميه" to "%",
        "بالمئة" to "%",
        "بالميه" to "%",
        "ضرب" to "×",
        "زائد" to "+",
        "ناقص" to "-"
    )
    private val xBetweenDigits = Regex("""(?<=[0-9]) ?x ?(?=[0-9])""")

    private val adjacentSigns = Regex("""[+-]{2}""")
    private val tokens = Regex("""[()+×÷-]|[^()+×÷-]+""")

    private val dateOrCode = Regex(
        """(?<![0-9.])(?:[0-9]{4} *[-/] *[0-9]{1,2} *[-/] *[0-9]{1,2}""" +
            """|[0-9]{1,2} *[-/] *[0-9]{1,2} *[-/] *[0-9]{2,4}|[0-9]{1,2}[-/][0-9]{1,2}[-/][0-9]""" +
            """|(?:19|20)[0-9]{2}[-/][0-9]{1,2}""" +
            """|[0-9]{1,2}[-/](?:19|20)[0-9]{2}|[0-9]{3,}-[0-9]{3,})(?![0-9.])"""
    )
    private val spacedDivision = Regex("""[0-9]+ / ([0-9]{2}) / [0-9]+""")
    private val phone = Regex("""(?<![0-9.])\+?[0-9]+(?: *- *[0-9]+)+(?![0-9.])""")

    // Keep fractions exact through cancellation. Only the displayed result is rounded.
    private val limit = BigDecimal.TEN.pow(15)

    /**
     * يحسب تعبيراً رياضياً أو نسبة مئوية ويعيد نصاً مثل "2 + 2 = 4" أو "20% × 50 = 10".
     * يعيد null لأي مدخل ملتبس أو غير رياضي (لتفادي اختطاف الأوامر العادية).
     */
    fun calculate(text: String): String? {
        if (text.length !in MIN_INPUT_LENGTH..MAX_INPUT_LENGTH) return null
        if (text.any { it.isISOControl() }) return null
        val input = normalizeInput(text).lowercase().replace(spaces, " ").trim(' ')
        if (input.length !in MIN_INPUT_LENGTH..MAX_INPUT_LENGTH) return null

        var request = input.replaceFirst(question, "").replaceFirst(punctuation, "").trim(' ')
        request = request.replaceFirst(ending, "").trim(' ')
        if (request.isEmpty()) return null

        request = applyWordOperators(request)

        if (dateOrCode.containsMatchIn(request)) {
            // Only a whole, spaced division can rule out both a path and a calendar date.
            val middle = spacedDivision.matchEntire(request)?.groupValues?.get(1) ?: return null
            if (middle.toInt() <= 31) return null
        }
        if (phone.findAll(request).any(::looksLikePhone)) return null
        percentOf.matchEntire(request)?.let { return percentage(it.groupValues[1], it.groupValues[2]) }
        return arithmetic(request)
    }

    /** تطبيع الأرقام العربية/الفارسية/العرض الكامل والرموز العربية إلى صيغة ASCII قياسية. */
    fun normalizeDigitsAndSymbols(text: String): String = normalizeInput(text)

    private fun normalizeInput(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch in '٠'..'٩' -> sb.append('0' + (ch - '٠'))
                ch in '۰'..'۹' -> sb.append('0' + (ch - '۰'))
                ch in '０'..'９' -> sb.append('0' + (ch - '０'))
                ch == '٫' -> sb.append('.')
                ch == '٬' -> Unit
                ch == '−' || ch == '–' || ch == '—' -> sb.append('-')
                ch == '＋' -> sb.append('+')
                ch == '－' -> sb.append('-')
                ch == '＊' -> sb.append('*')
                ch == '／' -> sb.append('/')
                ch == '．' || ch == '。' -> sb.append('.')
                ch == '％' || ch == '٪' -> sb.append('%')
                ch == '（' -> sb.append('(')
                ch == '）' -> sb.append(')')
                ch == '？' -> sb.append('?')
                ch == '،' -> sb.append(',')
                ch == '’' || ch == '‘' -> sb.append('\'')
                ch == '\u00A0' || ch == '\u202F' -> sb.append(' ')
                ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640' -> Unit
                ch in '\u200B'..'\u200F' || ch == '\u061C' || ch == '\u00AD' ||
                    ch in '\u202A'..'\u202E' || ch == '\u2066' || ch == '\u2067' ||
                    ch == '\u2068' || ch == '\u2069' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun applyWordOperators(expr: String): String {
        var out = expr
        for ((word, symbol) in englishOperators) {
            if (word in out) out = out.replace(word, symbol)
        }
        for ((word, symbol) in arabicOperators) {
            out = Regex("(?<![\\p{L}])" + Regex.escape(word) + "(?![\\p{L}])").replace(out, symbol)
        }
        return out
    }

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()
    private fun BigDecimal.operand() = if (signum() < 0) "(${plain()})" else plain()

    private data class Fraction(val top: BigDecimal, val bottom: BigDecimal = BigDecimal.ONE) {
        fun combine(operator: String, right: Fraction): Fraction? {
            val result = when (operator) {
                "+" -> Fraction(top * right.bottom + right.top * bottom, bottom * right.bottom)
                "-" -> Fraction(top * right.bottom - right.top * bottom, bottom * right.bottom)
                "×" -> Fraction(top * right.top, bottom * right.bottom)
                "÷" -> Fraction(top * right.bottom, bottom * right.top)
                else -> return null
            }
            return result.takeIf { it.bottom.signum() != 0 && it.top.abs() < limit * it.bottom.abs() }
        }

        fun answer(equation: String): String? {
            val value = top.divide(bottom, 12, RoundingMode.HALF_UP)
            if (value.abs() >= limit || value.signum() == 0 && top.signum() != 0) return null
            val relation = if ((value * bottom).compareTo(top) == 0) "=" else "≈"
            return "$equation $relation ${value.plain()}"
        }
    }

    private fun number(raw: String): BigDecimal? {
        val trimmed = raw.trim()
        val prefix = sign.find(trimmed)?.value.orEmpty()
        val body = trimmed.substring(prefix.length).trim()
        if (!numberShape.matches(body)) return null
        val magnitude = body.toBigDecimal()
        return when (prefix) {
            "-", "negative ", "minus " -> -magnitude
            else -> magnitude
        }
    }

    private fun percentage(rate: String, base: String): String? {
        val percent = number(rate) ?: return null
        val amount = number(base) ?: return null
        return Fraction(percent * amount, BigDecimal("100")).answer("${percent.plain()}% × ${amount.operand()}")
    }

    private fun looksLikePhone(match: MatchResult): Boolean {
        val raw = match.value
        val groups = raw.removePrefix("+").split('-').map { it.trim(' ').length }
        return groups.sum() >= 7 && (raw.startsWith('+') || ' ' !in raw || groups.size > 2 || groups == listOf(3, 4))
    }

    private fun arithmetic(request: String): String? {
        var expression = request
        expression = xBetweenDigits.replace(expression, "×")
        expression = expression.replace('*', '×').replace('/', '÷')
        if (expression.none { it in "+-×÷" }) return null
        if (adjacentSigns.containsMatchIn(expression)) return null
        val parts = tokens.findAll(expression).map { it.value.trim(' ') }.filter { it.isNotEmpty() }.toList()
        var index = 0
        var operations = 0
        val equation = StringBuilder()

        // Only tighter operators belong to the right operand.
        fun read(minimum: Int, depth: Int): Fraction? {
            if (depth > 4) return null
            val token = parts.getOrNull(index++) ?: return null
            var left = if (token == "(") {
                equation.append("(")
                val inside = read(1, depth + 1) ?: return null
                if (parts.getOrNull(index++) != ")") return null
                equation.append(")")
                inside
            } else {
                val raw = if (token == "-" || token == "+") {
                    if (token == "+" && parts.getOrNull(index - 2) in listOf("+", "-")) return null
                    token + (parts.getOrNull(index++) ?: return null)
                } else token
                val value = number(raw) ?: return null
                equation.append(if (equation.lastOrNull() == ' ') value.operand() else value.plain())
                Fraction(value)
            }
            while (index < parts.size) {
                val operator = parts[index]
                val precedence = when (operator) {
                    "+", "-" -> 1
                    "×", "÷" -> 2
                    else -> break
                }
                if (precedence < minimum) break
                if (++operations > 12) return null
                index++
                equation.append(" $operator ")
                val right = read(precedence + 1, depth) ?: return null
                left = left.combine(operator, right) ?: return null
            }
            return left
        }

        val result = read(1, 0) ?: return null
        if (index != parts.size || operations == 0) return null
        return result.answer(equation.toString())
    }
}
