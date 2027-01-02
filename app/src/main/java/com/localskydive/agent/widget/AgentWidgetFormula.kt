package com.localskydive.agent.widget

import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/*
 * Manual fields, safe expressions, and dynamic item ranking for Describe-a-Widget
 * (pure JVM Kotlin, no Android dependencies, no arbitrary code execution).
 * Generic for any topic (car maintenance, budget, expenses, subscriptions, fitness, etc.) —
 * values stay strictly on the device.
 */

/** A manual input field stored locally on the device (`fields`). */
data class WidgetField(
    val id: String,
    val label: String,
    val type: String = TYPE_NUMBER,
    val initial: String = "",
    val unit: String = "",
    /** When true for a number field, keeps the previous reading and date to compute delta and daily rate. */
    val history: Boolean = false
) {
    fun defaultValue(today: LocalDate): String = when (type) {
        TYPE_DATE -> {
            val clean = AgentWidgetFormat.latinDigits(initial.trim())
            if (clean.isEmpty() || clean.equals("today", ignoreCase = true)) today.toString()
            else AgentWidgetFormat.parseDate(clean)?.toString() ?: today.toString()
        }
        TYPE_NUMBER -> {
            val clean = AgentWidgetFormat.latinDigits(initial.trim())
            clean.takeIf { it.toDoubleOrNull()?.isFinite() == true } ?: "0"
        }
        else -> initial.take(MAX_VALUE_CHARS)
    }

    companion object {
        const val TYPE_NUMBER = "number"
        const val TYPE_DATE = "date"
        const val TYPE_TEXT = "text"
        val TYPES = setOf(TYPE_NUMBER, TYPE_DATE, TYPE_TEXT)
        const val MAX_FIELDS = 16
        const val MAX_LABEL_CHARS = 32
        const val MAX_UNIT_CHARS = 12
        const val MAX_VALUE_CHARS = 80
    }
}

/** The persisted value for a manual field, with previous reading metadata when `history = true`. */
data class WidgetFieldEntry(
    val value: String,
    val updatedDate: String = "",
    val prevValue: String = "",
    val prevDate: String = ""
) {
    fun delta(): Double {
        val c = AgentWidgetFormat.latinDigits(value.trim()).toDoubleOrNull() ?: return 0.0
        val p = AgentWidgetFormat.latinDigits(prevValue.trim()).toDoubleOrNull() ?: return 0.0
        return if (c.isFinite() && p.isFinite()) c - p else 0.0
    }

    fun ratePerDay(): Double {
        val c = AgentWidgetFormat.latinDigits(value.trim()).toDoubleOrNull() ?: return 0.0
        val p = AgentWidgetFormat.latinDigits(prevValue.trim()).toDoubleOrNull() ?: return 0.0
        if (!c.isFinite() || !p.isFinite()) return 0.0
        val cd = AgentWidgetFormat.parseDate(updatedDate) ?: return 0.0
        val pd = AgentWidgetFormat.parseDate(prevDate) ?: return 0.0
        val days = ChronoUnit.DAYS.between(pd, cd)
        return if (days > 0L) (c - p) / days.toDouble() else 0.0
    }
}

/** Named calculation evaluated in order and exposed as `{calc:id}`. */
data class WidgetCalc(val id: String, val expr: String) {
    companion object {
        const val MAX_CALCS = 24
        const val MAX_EXPR_CHARS = 280
    }
}

/** Item sorted ascending by [score] (smallest = most urgent/nearest = `{item:0.*}`). */
data class WidgetRankedItem(
    val id: String,
    val label: String,
    val score: String,
    val subtitle: String = "",
    val progress: String = "",
    val status: String = ""
) {
    companion object {
        const val MAX_ITEMS = 12
        const val MAX_LABEL_CHARS = 32
    }
}

/** Evaluated and ranked item ready for rendering. */
data class ResolvedRankedItem(
    val id: String,
    val label: String,
    val score: Double,
    val subtitle: String,
    val progress: Int,
    val status: String,
    val color: String
)

/**
 * Safe, bounded recursive-descent expression evaluator: no eval, no reflection, no system access.
 * Supports arithmetic, comparison, logic, and an allowlist of pure functions.
 * Keeps `{token}` as a single atom so `YYYY-MM-DD` dates are never parsed as subtraction.
 */
object WidgetExpr {
    private const val MAX_TOKENS = 160
    private const val MAX_DEPTH = 32
    private val STRICT_NUM = Regex("""^-?\d+(?:\.\d+)?$""")

    private sealed class Val {
        data class Num(val n: Double) : Val()
        data class Str(val s: String) : Val()

        fun asNum(): Double = when (this) {
            is Num -> if (n.isFinite()) n else 0.0
            is Str -> AgentWidgetFormat.latinDigits(s.trim()).toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        }

        fun asStr(): String = when (this) {
            is Num -> formatNumber(n)
            is Str -> s
        }

        fun asBool(): Boolean = when (this) {
            is Num -> n.isFinite() && n != 0.0
            is Str -> s.isNotBlank() && s != "0" && !s.equals("false", ignoreCase = true)
        }
    }

    private enum class TokType {
        NUM, STR, VAR, ID, OP, LPAREN, RPAREN, COMMA, EOF
    }

    private data class Tok(val type: TokType, val text: String)

    fun formatNumber(d: Double): String {
        if (!d.isFinite()) return "0"
        val r = round(d)
        return if (abs(d - r) < 1e-6) r.toLong().toString()
        else String.format(Locale.US, "%.1f", d).trimEnd('0').trimEnd('.')
    }

    /** Extracts all `{...}` references in an expression (used for schema validation). */
    fun tokenRefs(expr: String): List<String> = try {
        tokenize(expr).filter { it.type == TokType.VAR }.map { it.text }
    } catch (_: Throwable) {
        emptyList()
    }

    /** Returns an error message or null when syntax, function names, and arities are valid. */
    fun validate(expr: String): String? {
        if (expr.isBlank()) return "empty expression"
        if (expr.length > WidgetCalc.MAX_EXPR_CHARS) return "expression is longer than ${WidgetCalc.MAX_EXPR_CHARS} characters"
        return try {
            val tokens = tokenize(expr)
            val p = Parser(tokens, LocalDate.of(2026, 1, 1), dryRun = true) { "0" }
            p.parseOr()
            if (p.cur.type != TokType.EOF) "unexpected token “${p.cur.text.take(16)}”" else null
        } catch (e: ExprError) {
            e.message ?: "invalid expression"
        } catch (_: Throwable) {
            "invalid expression"
        }
    }

    fun evalString(expr: String, today: LocalDate, resolveToken: (String) -> String?): String =
        eval(expr, today, resolveToken)?.first?.asStr().orEmpty()

    fun evalNumber(expr: String, today: LocalDate, resolveToken: (String) -> String?): Double =
        eval(expr, today, resolveToken)?.first?.asNum() ?: 0.0

    /** Returns null if parsing fails or any referenced `{token}` is missing (hides safely in `show_if`). */
    fun evalBool(expr: String, today: LocalDate, resolveToken: (String) -> String?): Boolean? {
        val (value, missing) = eval(expr, today, resolveToken) ?: return null
        return if (missing) null else value.asBool()
    }

    private fun eval(expr: String, today: LocalDate, resolveToken: (String) -> String?): Pair<Val, Boolean>? = try {
        val tokens = tokenize(expr)
        val p = Parser(tokens, today, dryRun = false, resolveToken)
        val v = p.parseOr()
        if (p.cur.type != TokType.EOF) null else (v to p.sawMissing)
    } catch (_: Throwable) {
        null
    }

    private class ExprError(msg: String) : RuntimeException(msg)

    private fun tokenize(raw: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        val n = raw.length
        while (i < n) {
            val ch = raw[i]
            when {
                ch.isWhitespace() -> i++
                ch == '(' -> {
                    out.add(Tok(TokType.LPAREN, "(")); i++
                }
                ch == ')' -> {
                    out.add(Tok(TokType.RPAREN, ")")); i++
                }
                ch == ',' -> {
                    out.add(Tok(TokType.COMMA, ",")); i++
                }
                ch == '{' -> {
                    val end = raw.indexOf('}', i + 1)
                    if (end < 0) throw ExprError("missing closing }")
                    val inner = raw.substring(i + 1, end).trim()
                    if (inner.isEmpty() || inner.contains('{')) throw ExprError("invalid {} reference")
                    out.add(Tok(TokType.VAR, inner))
                    i = end + 1
                }
                ch == '\'' || ch == '"' -> {
                    val quote = ch
                    i++
                    val start = i
                    while (i < n && raw[i] != quote) {
                        if (raw[i] == '\n' || raw[i] == '\r') throw ExprError("unterminated string")
                        i++
                    }
                    if (i >= n) throw ExprError("unterminated quote")
                    out.add(Tok(TokType.STR, raw.substring(start, i)))
                    i++
                }
                ch.isDigit() || (ch in '٠'..'٩') || (ch in '۰'..'۹') -> {
                    val start = i
                    var seenDot = false
                    while (i < n) {
                        val c = raw[i]
                        if (c.isDigit() || (c in '٠'..'٩') || (c in '۰'..'۹')) {
                            i++
                        } else if (c == '.' && !seenDot) {
                            seenDot = true; i++
                        } else {
                            break
                        }
                    }
                    out.add(Tok(TokType.NUM, AgentWidgetFormat.latinDigits(raw.substring(start, i))))
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i
                    while (i < n && (raw[i].isLetterOrDigit() || raw[i] == '_')) i++
                    out.add(Tok(TokType.ID, raw.substring(start, i)))
                }
                ch in "+-*/" -> {
                    out.add(Tok(TokType.OP, ch.toString())); i++
                }
                ch in "<>=!&|" -> {
                    val two = if (i + 1 < n) raw.substring(i, i + 2) else ""
                    if (two in setOf("<=", ">=", "!=", "==", "&&", "||")) {
                        out.add(Tok(TokType.OP, two)); i += 2
                    } else if (ch in "<>=!") {
                        out.add(Tok(TokType.OP, ch.toString())); i++
                    } else {
                        throw ExprError("unknown operator “$ch”")
                    }
                }
                else -> throw ExprError("unknown token “$ch”")
            }
            if (out.size > MAX_TOKENS) throw ExprError("expression is too complex")
        }
        out.add(Tok(TokType.EOF, ""))
        return out
    }

    private class Parser(
        private val tokens: List<Tok>,
        private val today: LocalDate,
        private val dryRun: Boolean,
        private val resolveToken: (String) -> String?
    ) {
        private var pos = 0
        private var depth = 0
        var sawMissing = false

        val cur: Tok get() = tokens[pos]
        private fun consume(): Tok = tokens[pos++]

        private fun enter() {
            if (++depth > MAX_DEPTH) throw ExprError("expression is nested too deeply")
        }

        private fun leave() {
            depth--
        }

        fun parseOr(): Val {
            enter()
            var left = parseAnd()
            while ((cur.type == TokType.ID && cur.text.equals("or", ignoreCase = true)) ||
                (cur.type == TokType.OP && cur.text == "||")
            ) {
                consume()
                val right = parseAnd()
                left = Val.Num(if (left.asBool() || right.asBool()) 1.0 else 0.0)
            }
            leave()
            return left
        }

        private fun parseAnd(): Val {
            enter()
            var left = parseNot()
            while ((cur.type == TokType.ID && cur.text.equals("and", ignoreCase = true)) ||
                (cur.type == TokType.OP && cur.text == "&&")
            ) {
                consume()
                val right = parseNot()
                left = Val.Num(if (left.asBool() && right.asBool()) 1.0 else 0.0)
            }
            leave()
            return left
        }

        private fun parseNot(): Val {
            enter()
            val v = if ((cur.type == TokType.ID && cur.text.equals("not", ignoreCase = true)) ||
                (cur.type == TokType.OP && cur.text == "!")
            ) {
                consume()
                Val.Num(if (parseNot().asBool()) 0.0 else 1.0)
            } else {
                parseCmp()
            }
            leave()
            return v
        }

        private fun parseCmp(): Val {
            var left = parseAdd()
            while (cur.type == TokType.OP && cur.text in setOf("=", "==", "!=", "<", "<=", ">", ">=")) {
                val op = consume().text
                val right = parseAdd()
                val lStr = left.asStr().trim()
                val rStr = right.asStr().trim()
                val lNum = if (left is Val.Num) left.n else AgentWidgetFormat.latinDigits(lStr).takeIf { STRICT_NUM.matches(it) }?.toDoubleOrNull()
                val rNum = if (right is Val.Num) right.n else AgentWidgetFormat.latinDigits(rStr).takeIf { STRICT_NUM.matches(it) }?.toDoubleOrNull()
                val cmp = if (lNum != null && rNum != null) lNum.compareTo(rNum) else lStr.lowercase(Locale.ROOT).compareTo(rStr.lowercase(Locale.ROOT))
                val ok = when (op) {
                    "=", "==" -> cmp == 0
                    "!=" -> cmp != 0
                    "<" -> cmp < 0
                    "<=" -> cmp <= 0
                    ">" -> cmp > 0
                    else -> cmp >= 0
                }
                left = Val.Num(if (ok) 1.0 else 0.0)
            }
            return left
        }

        private fun parseAdd(): Val {
            var left = parseMul()
            while (cur.type == TokType.OP && (cur.text == "+" || cur.text == "-")) {
                val op = consume().text
                val right = parseMul()
                left = if (op == "+") Val.Num(left.asNum() + right.asNum()) else Val.Num(left.asNum() - right.asNum())
            }
            return left
        }

        private fun parseMul(): Val {
            var left = parseUnary()
            while (cur.type == TokType.OP && (cur.text == "*" || cur.text == "/")) {
                val op = consume().text
                val right = parseUnary()
                left = if (op == "*") {
                    Val.Num(left.asNum() * right.asNum())
                } else {
                    val d = right.asNum()
                    Val.Num(if (abs(d) < 1e-12) 0.0 else left.asNum() / d)
                }
            }
            return left
        }

        private fun parseUnary(): Val {
            enter()
            val v = if (cur.type == TokType.OP && (cur.text == "+" || cur.text == "-")) {
                val op = consume().text
                val inner = parseUnary().asNum()
                Val.Num(if (op == "-") -inner else inner)
            } else {
                parsePrimary()
            }
            leave()
            return v
        }

        private fun parsePrimary(): Val {
            val t = cur
            return when (t.type) {
                TokType.NUM -> {
                    consume()
                    Val.Num(t.text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0)
                }
                TokType.STR -> {
                    consume()
                    Val.Str(t.text)
                }
                TokType.VAR -> {
                    consume()
                    val resolved = resolveToken(t.text)
                    if (resolved == null) {
                        sawMissing = true
                        Val.Str("")
                    } else {
                        val trimmed = resolved.trim()
                        val latin = AgentWidgetFormat.latinDigits(trimmed)
                        if (STRICT_NUM.matches(latin)) Val.Num(latin.toDoubleOrNull() ?: 0.0) else Val.Str(trimmed)
                    }
                }
                TokType.LPAREN -> {
                    consume()
                    val inner = parseOr()
                    if (cur.type != TokType.RPAREN) throw ExprError("missing closing )")
                    consume()
                    inner
                }
                TokType.ID -> {
                    val name = consume().text.lowercase(Locale.ROOT)
                    when {
                        name == "true" && cur.type != TokType.LPAREN -> Val.Num(1.0)
                        name == "false" && cur.type != TokType.LPAREN -> Val.Num(0.0)
                        cur.type == TokType.LPAREN -> parseCall(name)
                        else -> throw ExprError("unknown identifier “$name” (wrap text in quotes and references in {})")
                    }
                }
                else -> throw ExprError("incomplete expression")
            }
        }

        private fun parseCall(name: String): Val {
            consume() // '('
            val args = ArrayList<Val>()
            if (cur.type != TokType.RPAREN) {
                args.add(parseOr())
                while (cur.type == TokType.COMMA) {
                    consume()
                    args.add(parseOr())
                }
            }
            if (cur.type != TokType.RPAREN) throw ExprError("missing closing ) after “$name”")
            consume()
            return call(name, args)
        }

        private fun requireArity(name: String, args: List<Val>, min: Int, max: Int = min) {
            if (args.size !in min..max) {
                throw ExprError(
                    if (min == max) "function $name expects $min argument(s)"
                    else "function $name expects $min to $max arguments"
                )
            }
        }

        private fun call(name: String, args: List<Val>): Val = when (name) {
            "min" -> {
                requireArity(name, args, 1, 12)
                Val.Num(args.minOf { it.asNum() })
            }
            "max" -> {
                requireArity(name, args, 1, 12)
                Val.Num(args.maxOf { it.asNum() })
            }
            "clamp" -> {
                requireArity(name, args, 3)
                val lo = minOf(args[1].asNum(), args[2].asNum())
                val hi = maxOf(args[1].asNum(), args[2].asNum())
                Val.Num(args[0].asNum().coerceIn(lo, hi))
            }
            "abs" -> {
                requireArity(name, args, 1)
                Val.Num(abs(args[0].asNum()))
            }
            "round" -> {
                requireArity(name, args, 1)
                Val.Num(round(args[0].asNum()))
            }
            "floor" -> {
                requireArity(name, args, 1)
                Val.Num(floor(args[0].asNum()))
            }
            "ceil" -> {
                requireArity(name, args, 1)
                Val.Num(ceil(args[0].asNum()))
            }
            "if" -> {
                requireArity(name, args, 3)
                if (args[0].asBool()) args[1] else args[2]
            }
            "today" -> {
                requireArity(name, args, 0)
                Val.Str(today.toString())
            }
            "days_to" -> {
                requireArity(name, args, 1)
                if (dryRun) Val.Num(0.0)
                else {
                    val raw = AgentWidgetFormat.latinDigits(args[0].asStr().trim())
                    val days = if (raw.length == 5) WidgetTimes.daysTo(raw, today)
                    else AgentWidgetFormat.parseDate(raw)?.let { ChronoUnit.DAYS.between(today, it) }
                    Val.Num(days?.toDouble() ?: 0.0)
                }
            }
            "days_between" -> {
                requireArity(name, args, 2)
                if (dryRun) Val.Num(0.0)
                else {
                    val d1 = AgentWidgetFormat.parseDate(args[0].asStr())
                    val d2 = AgentWidgetFormat.parseDate(args[1].asStr())
                    Val.Num(if (d1 != null && d2 != null) ChronoUnit.DAYS.between(d1, d2).toDouble() else 0.0)
                }
            }
            "add_days" -> {
                requireArity(name, args, 2)
                if (dryRun) Val.Str(today.toString())
                else Val.Str(AgentWidgetFormat.parseDate(args[0].asStr())?.plusDays(args[1].asNum().roundToLong())?.toString().orEmpty())
            }
            "add_months" -> {
                requireArity(name, args, 2)
                if (dryRun) Val.Str(today.toString())
                else Val.Str(AgentWidgetFormat.parseDate(args[0].asStr())?.plusMonths(args[1].asNum().roundToLong())?.toString().orEmpty())
            }
            "add_years" -> {
                requireArity(name, args, 2)
                if (dryRun) Val.Str(today.toString())
                else Val.Str(AgentWidgetFormat.parseDate(args[0].asStr())?.plusYears(args[1].asNum().roundToLong())?.toString().orEmpty())
            }
            else -> throw ExprError("unknown function “$name”")
        }
    }
}

/** Evaluates fields, calculations, and ranked items into a single [WidgetDataSnapshot]. */
object WidgetFormulaEvaluator {
    private val COLOR_HEX = Regex("""^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$""")

    fun normalizeStatus(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        "ok", "green" -> "green"
        "warn", "amber", "yellow" -> "yellow"
        "urgent", "danger", "red" -> "red"
        else -> raw.trim().lowercase(Locale.ROOT)
    }

    fun statusColor(status: String): String {
        val clean = status.trim()
        if (COLOR_HEX.matches(clean)) return clean
        return when (normalizeStatus(clean)) {
            "green" -> "#22C55E"
            "yellow" -> "#F59E0B"
            "red" -> "#EF4444"
            else -> "#8ED5FF"
        }
    }

    fun evaluate(spec: AgentWidgetSpec, snapshot: WidgetDataSnapshot): WidgetDataSnapshot {
        if (spec.fields.isEmpty() && spec.calc.isEmpty() && spec.items.isEmpty()) return snapshot
        val fieldMap = LinkedHashMap<String, WidgetFieldEntry>()
        for (f in spec.fields) {
            val saved = snapshot.fields[f.id]
            fieldMap[f.id] = if (saved != null && saved.value.isNotBlank()) saved
            else WidgetFieldEntry(f.defaultValue(snapshot.today), snapshot.today.toString())
        }
        var cur = snapshot.copy(fields = fieldMap)
        if (spec.calc.isNotEmpty()) {
            val calcs = LinkedHashMap<String, String>()
            for (c in spec.calc) {
                calcs[c.id] = WidgetExpr.evalString(c.expr, cur.today) { tok -> WidgetTemplate.resolveToken(tok, cur) }
                cur = cur.copy(calcs = calcs.toMap())
            }
        }
        if (spec.items.isNotEmpty()) {
            val ranked = spec.items.map { item ->
                val score = WidgetExpr.evalNumber(item.score, cur.today) { WidgetTemplate.resolveToken(it, cur) }
                    .let { if (it.isFinite()) it else Double.MAX_VALUE }
                val subtitle = if (item.subtitle.isEmpty()) "" else WidgetTemplate.render(item.subtitle, cur)
                val progress = if (item.progress.isEmpty()) 0
                else WidgetExpr.evalNumber(item.progress, cur.today) { WidgetTemplate.resolveToken(it, cur) }
                    .takeIf { it.isFinite() }?.roundToInt()?.coerceIn(0, 100) ?: 0
                val rawStatus = if (item.status.isEmpty()) ""
                else if (isStaticStatus(item.status)) item.status
                else WidgetExpr.evalString(item.status, cur.today) { WidgetTemplate.resolveToken(it, cur) }
                ResolvedRankedItem(
                    id = item.id,
                    label = item.label,
                    score = score,
                    subtitle = subtitle,
                    progress = progress,
                    status = normalizeStatus(rawStatus),
                    color = statusColor(rawStatus)
                )
            }.sortedBy { it.score }
            cur = cur.copy(rankedItems = ranked)
        }
        return cur
    }

    internal fun isStaticStatus(raw: String): Boolean {
        val s = raw.trim()
        return s.isNotEmpty() && !s.contains('(') && !s.contains('{') && !s.contains(' ') &&
            (COLOR_HEX.matches(s) || s.all { it.isLetterOrDigit() || it == '_' })
    }
}

/** Local JSON storage for manual widget fields (pure JVM, atomic `.tmp`→rename, IO thread only). */
class WidgetFieldStoreCore(val file: File) {
    private val lock = Any()

    private fun readRoot(): JSONObject = try {
        if (file.exists() && file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
    } catch (_: Throwable) {
        JSONObject()
    }

    private fun writeAtomic(root: JSONObject): Boolean = try {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString(), Charsets.UTF_8)
            tmp.delete()
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun sanitize(field: WidgetField, raw: String, today: LocalDate): String {
        val trimmed = raw.trim().take(WidgetField.MAX_VALUE_CHARS)
        return when (field.type) {
            WidgetField.TYPE_NUMBER -> {
                val latin = AgentWidgetFormat.latinDigits(trimmed)
                latin.takeIf { it.toDoubleOrNull()?.isFinite() == true } ?: field.defaultValue(today)
            }
            WidgetField.TYPE_DATE -> AgentWidgetFormat.parseDate(trimmed)?.toString() ?: field.defaultValue(today)
            else -> trimmed
        }
    }

    /** Returns `(valuesByFieldId, configured)`. */
    fun load(designId: String, fields: List<WidgetField>, today: LocalDate): Pair<Map<String, WidgetFieldEntry>, Boolean> =
        synchronized(lock) {
            if (fields.isEmpty()) return@synchronized emptyMap<String, WidgetFieldEntry>() to false
            val root = readRoot()
            val obj = root.optJSONObject(designId)
            val configured = obj?.optBoolean("_configured", false) == true
            val out = LinkedHashMap<String, WidgetFieldEntry>()
            for (f in fields) {
                val e = obj?.optJSONObject(f.id)
                out[f.id] = if (e != null) {
                    WidgetFieldEntry(
                        value = e.optString("v").ifEmpty { f.defaultValue(today) },
                        updatedDate = e.optString("d").ifEmpty { today.toString() },
                        prevValue = e.optString("pv"),
                        prevDate = e.optString("pd")
                    )
                } else {
                    WidgetFieldEntry(f.defaultValue(today), today.toString())
                }
            }
            out to configured
        }

    fun save(
        designId: String,
        fields: List<WidgetField>,
        updates: Map<String, String>,
        today: LocalDate,
        prevOverrides: Map<String, Pair<String, String>> = emptyMap()
    ): Boolean = synchronized(lock) {
        val root = readRoot()
        val obj = root.optJSONObject(designId) ?: JSONObject()
        val byId = fields.associateBy { it.id }
        for ((fid, rawVal) in updates) {
            val f = byId[fid] ?: continue
            val newVal = sanitize(f, rawVal, today)
            val old = obj.optJSONObject(fid)
            val entry = JSONObject().put("v", newVal).put("d", today.toString())
            if (f.history) {
                val override = prevOverrides[fid]
                when {
                    override != null && override.first.isNotBlank() -> {
                        val pv = sanitize(f, override.first, today)
                        val pd = AgentWidgetFormat.parseDate(override.second)?.toString() ?: today.toString()
                        entry.put("pv", pv).put("pd", pd)
                    }
                    old != null -> {
                        val oldVal = old.optString("v")
                        val oldDate = old.optString("d").ifEmpty { today.toString() }
                        if (oldVal.isNotEmpty() && oldVal != newVal) {
                            entry.put("pv", oldVal).put("pd", oldDate)
                        } else {
                            if (old.has("pv")) entry.put("pv", old.optString("pv"))
                            if (old.has("pd")) entry.put("pd", old.optString("pd"))
                        }
                    }
                }
            }
            obj.put(fid, entry)
        }
        for ((fid, override) in prevOverrides) {
            if (fid in updates) continue
            val f = byId[fid] ?: continue
            if (!f.history || override.first.isBlank()) continue
            val entry = obj.optJSONObject(fid) ?: JSONObject().put("v", f.defaultValue(today)).put("d", today.toString())
            entry.put("pv", sanitize(f, override.first, today))
            entry.put("pd", AgentWidgetFormat.parseDate(override.second)?.toString() ?: today.toString())
            obj.put(fid, entry)
        }
        obj.put("_configured", true)
        root.put(designId, obj)
        writeAtomic(root)
    }
}
