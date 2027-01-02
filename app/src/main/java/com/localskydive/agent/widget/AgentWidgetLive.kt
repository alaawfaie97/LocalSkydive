package com.localskydive.agent.widget

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.Inet4Address
import java.net.InetAddress
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale

data class WidgetDataSource(
    val id: String,
    val url: String,
    val refreshMinutes: Int = DEFAULT_REFRESH_MINUTES,
    val calendar: String? = null
) {
    companion object {
        const val DEFAULT_REFRESH_MINUTES = 60
        const val MIN_REFRESH_MINUTES = 15
        const val MAX_REFRESH_MINUTES = 1440
        const val MAX_SOURCES = 3
        const val MAX_URL_CHARS = 400
        val ID_REGEX = Regex("""^[a-z][a-z0-9_]{0,15}$""")
    }
}

data class WidgetEventItem(val label: String, val at: String)

data class WidgetNextEvent(val items: List<WidgetEventItem>, val tz: String = "") {
    companion object {
        const val MAX_ITEMS = 12
        const val MAX_LABEL_CHARS = 24
    }
}

data class WidgetStyle(val accent: String = "", val background: String = "", val textSize: String = SIZE_MEDIUM) {
    companion object {
        const val SIZE_SMALL = "small"
        const val SIZE_MEDIUM = "medium"
        const val SIZE_LARGE = "large"
        val SIZES = setOf(SIZE_SMALL, SIZE_MEDIUM, SIZE_LARGE)
        val COLOR_REGEX = Regex("""^#[0-9A-Fa-f]{6}$""")
    }
}

data class ResolvedEvent(val label: String, val atMs: Long, val timeText: String = "", val fromMs: Long = 0L) {
    fun percentAt(nowMs: Long): Int =
        if (fromMs <= 0L || atMs <= fromMs) 0 else ((nowMs - fromMs) * 100 / (atMs - fromMs)).toInt().coerceIn(0, 100)
}

data class WidgetPalette(val background: Int, val primary: Int, val secondary: Int, val accent: Int) {
    companion object {
        private const val DEFAULT_BACKGROUND = 0xFF1B2024.toInt()
        private const val DEFAULT_ACCENT = 0xFF8ED5FF.toInt()
        private const val LIGHT_TEXT = 0xFFF1F5F9.toInt()
        private const val DARK_TEXT = 0xFF11181C.toInt()

        fun of(style: WidgetStyle?): WidgetPalette {
            val bg = parse(style?.background) ?: DEFAULT_BACKGROUND
            val primary = textOn(bg)
            val accent = (parse(style?.accent) ?: DEFAULT_ACCENT).let { if (contrast(it, bg) >= 3.0) it else primary }
            return WidgetPalette(bg, primary, (primary and 0x00FFFFFF) or (0xCC shl 24), accent)
        }

        private fun parse(hex: String?): Int? =
            hex?.takeIf { WidgetStyle.COLOR_REGEX.matches(it) }?.let { (0xFF000000L or it.drop(1).toLong(16)).toInt() }

        private fun luminance(color: Int): Double {
            fun channel(shift: Int): Double {
                val c = ((color shr shift) and 0xFF) / 255.0
                return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }

        fun textOn(bg: Int): Int = if (contrast(LIGHT_TEXT, bg) >= contrast(DARK_TEXT, bg)) LIGHT_TEXT else DARK_TEXT

        fun mix(a: Int, b: Int, t: Float): Int {
            fun ch(s: Int) = (((a shr s) and 0xFF) * (1 - t) + ((b shr s) and 0xFF) * t).toInt().coerceIn(0, 255) shl s
            return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
        }

        fun over(top: Int, bottom: Int): Int = mix(bottom, top, (top ushr 24) / 255f)

        fun average(colors: List<Int>): Int {
            fun avg(s: Int) = colors.sumOf { (it ushr s) and 0xFF } / colors.size
            return (avg(24) shl 24) or (avg(16) shl 16) or (avg(8) shl 8) or avg(0)
        }

        fun contrast(a: Int, b: Int): Double {
            val la = luminance(a)
            val lb = luminance(b)
            return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
        }
    }
}

object WidgetUrlPolicy {
    private val PLACEHOLDER = Regex("""\{([^{}]*)\}""")
    private val BLOCKED_SUFFIXES = listOf(".local", ".localhost", ".internal", ".lan", ".home", ".arpa")

    fun resolve(template: String, today: LocalDate): String = template
        .replace("{today}", today.toString())
        .replace("{today_dmy}", String.format(Locale.US, "%02d-%02d-%04d", today.dayOfMonth, today.monthValue, today.year))

    fun error(template: String): String? {
        if (template.length > WidgetDataSource.MAX_URL_CHARS) return "the URL is longer than ${WidgetDataSource.MAX_URL_CHARS} characters"
        val unknown = PLACEHOLDER.findAll(template).map { it.groupValues[1] }.firstOrNull { it != "today" && it != "today_dmy" }
        if (unknown != null) return "unknown variable in the URL: “${unknown.take(20)}” (allowed: today · today_dmy)"
        val url = resolve(template, LocalDate.of(2026, 1, 1)).toHttpUrlOrNull() ?: return "invalid URL"
        return if (isAllowed(url)) null else "the URL must be https on a public site (no IP addresses, local network or credentials)"
    }

    fun isAllowed(url: HttpUrl): Boolean {
        val host = url.host.lowercase().trimEnd('.')
        return url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            host.contains('.') && !host.contains(':') && !host.all { it.isDigit() || it == '.' } &&
            BLOCKED_SUFFIXES.none { host.endsWith(it) }
    }

    fun isPublicAddress(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        val b = a.address
        val b0 = b[0].toInt() and 0xFF
        return if (a is Inet4Address) {
            val b1 = b[1].toInt() and 0xFF
            b0 != 0 && b0 < 224 && !(b0 == 100 && b1 in 64..127)
        } else {
            (b0 and 0xFE) != 0xFC
        }
    }
}

object WidgetJsonPath {
    private val INDEX = Regex("""\[(\d+)\]""")

    fun parse(body: String): Any? = try {
        JSONTokener(body.trim().removePrefix("\uFEFF")).nextValue().takeIf { it is JSONObject || it is JSONArray }
    } catch (_: Throwable) {
        null
    }

    private fun node(root: Any?, path: String): Any? {
        var node: Any? = root
        for (token in INDEX.replace(path) { "." + it.groupValues[1] }.split('.').filter { it.isNotEmpty() }) {
            node = when (val n = node) {
                is JSONObject -> n.opt(token)
                is JSONArray -> token.toIntOrNull()?.let { n.opt(it) }
                else -> null
            }
        }
        return node
    }

    fun numbers(root: Any?, path: String): List<Float> {
        val arr = node(root, path) as? JSONArray ?: return emptyList()
        return (0 until minOf(arr.length(), 600)).mapNotNull { leaf(arr.opt(it))?.toFloatOrNull()?.takeIf { n -> n.isFinite() } }
    }

    fun read(root: Any?, path: String): String? = leaf(node(root, path))

    fun outline(root: Any?, max: Int = 50): List<String> {
        val out = ArrayList<String>()
        fun walk(node: Any?, path: String) {
            if (out.size >= max) return
            if (node is JSONArray && node.length() > 2 && node.opt(0) is Number) out.add("$path = array of ${node.length()} numbers")
            when (node) {
                is JSONObject -> for (k in node.keys()) walk(node.opt(k), if (path.isEmpty()) k else "$path.$k")
                is JSONArray -> for (i in 0 until minOf(node.length(), 2)) walk(node.opt(i), "$path[$i]")
                else -> leaf(node)?.let { out.add("$path = ${AgentWidgetFormat.clip(it, 30)}") }
            }
        }
        walk(root, "")
        return out
    }

    private fun leaf(node: Any?): String? = when (node) {
        is String -> node.trim().ifEmpty { null }
        is Boolean -> node.toString()
        is Number -> try {
            BigDecimal(node.toString()).let { if (it.signum() == 0) "0" else it.stripTrailingZeros().toPlainString() }
        } catch (_: NumberFormatException) {
            null
        }
        else -> null
    }
}

object WidgetTimes {
    private val CLOCK = Regex(
        """(?<!\d)(\d{1,2}):(\d{2})(?::\d{2})?[\s\u00A0\u202F\u200E\u200F]*(?:([AaPp]\.?[Mm]\.?)(?![A-Za-z])|(صباح[ا\u064B]*|مساء[ا\u064B]*|[صم]\.?)(?![\u0621-\u064A]))?"""
    )
    private val LOCAL_ISO = Regex("""^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(:\d{2})?""")
    private val UNIX = Regex("""^\d{10}$""")

    fun zone(tz: String, fallback: ZoneId): ZoneId = try {
        if (tz.isBlank()) fallback else ZoneId.of(tz)
    } catch (_: Throwable) {
        fallback
    }

    private fun instant(text: String, zone: ZoneId): Instant? {
        if (UNIX.matches(text)) return Instant.ofEpochSecond(text.toLong())
        try {
            return OffsetDateTime.parse(text).toInstant()
        } catch (_: Throwable) {
        }
        val local = LOCAL_ISO.find(text)?.value ?: return null
        return try {
            LocalDateTime.parse(local.replace(' ', 'T')).atZone(zone).toInstant()
        } catch (_: Throwable) {
            null
        }
    }

    fun clock(raw: String): LocalTime? {
        val m = CLOCK.find(AgentWidgetFormat.latinDigits(raw)) ?: return null
        var hour = m.groupValues[1].toInt()
        val en = m.groupValues[3].lowercase()
        val ar = m.groupValues[4]
        when {
            en.startsWith("p") || ar.startsWith("م") -> if (hour in 1..11) hour += 12
            en.startsWith("a") || ar.startsWith("ص") -> if (hour == 12) hour = 0
        }
        val minute = m.groupValues[2].toInt()
        return if (hour in 0..23 && minute in 0..59) LocalTime.of(hour, minute) else null
    }

    fun display(raw: String, zone: ZoneId): String? {
        val text = AgentWidgetFormat.latinDigits(raw.trim())
        val time = if (UNIX.matches(text)) Instant.ofEpochSecond(text.toLong()).atZone(zone).toLocalTime() else clock(text)
        return time?.let { display(it) }
    }

    fun display(t: LocalTime): String {
        val h = if (t.hour % 12 == 0) 12 else t.hour % 12
        return String.format(Locale.US, "%d:%02d %s", h, t.minute, if (t.hour < 12) "AM" else "PM")
    }

    fun next(items: List<Pair<String, String?>>, tz: String, now: ZonedDateTime): ResolvedEvent? {
        val zone = zone(tz, now.zone)
        val nowI = now.toInstant()
        val today = now.withZoneSameInstant(zone).toLocalDate()
        val all = items.flatMap { (label, raw) ->
            val text = AgentWidgetFormat.latinDigits(raw?.trim().orEmpty())
            val moments = instant(text, zone)?.let { listOf(it) }
                ?: clock(text)?.let { t -> (-1L..1L).map { today.plusDays(it).atTime(t).atZone(zone).toInstant() } }
                ?: emptyList()
            moments.map { label to it }
        }
        val next = all.filter { it.second.isAfter(nowI) }.minByOrNull { it.second } ?: return null
        val previous = all.filter { !it.second.isAfter(nowI) }.maxByOrNull { it.second }
        return ResolvedEvent(
            next.first, next.second.toEpochMilli(),
            display(next.second.atZone(zone).toLocalTime()), previous?.second?.toEpochMilli() ?: 0L
        )
    }

    fun daysTo(raw: String, today: LocalDate): Long? = try {
        val target = if (raw.length == 5) {
            val day = MonthDay.parse("--$raw")
            day.atYear(today.year).let { if (it.isBefore(today)) day.atYear(today.year + 1) else it }
        } else {
            LocalDate.parse(raw)
        }
        ChronoUnit.DAYS.between(today, target)
    } catch (_: Throwable) {
        null
    }

    fun nextRefreshAt(spec: AgentWidgetSpec, event: ResolvedEvent?, stale: Boolean, now: ZonedDateTime): Long {
        val nowMs = now.toInstant().toEpochMilli()
        val times = arrayListOf(now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant().toEpochMilli() + 5_000L)
        event?.let { times.add(it.atMs + 1_000L) }
        if (event != null && (spec.design + spec.compact).contains("next_progress")) times.add(nowMs + 10 * 60_000L)
        spec.data.minOfOrNull { it.refreshMinutes }?.let {
            times.add(nowMs + (if (stale) WidgetDataSource.MIN_REFRESH_MINUTES else it) * 60_000L)
        }
        return times.min().coerceAtLeast(nowMs + 5_000L)
    }
}

object WidgetTemplate {
    const val MAX_TEMPLATE_CHARS = 240
    const val UNKNOWN = "—"
    private val TOKEN = Regex("""\{([^{}]*)\}""")
    private val BUILTINS = setOf("battery", "notifications", "date", "day", "fields:configured")
    val DERIVED = setOf("next_label", "next_time", "next_progress", "updated", "title", "big") + (1..6).map { "line$it" }
    const val DAYS_TO = "days_to"
    private val FILTERS = setOf("time", "round", "pct")
    private val FIELD_PROPS = setOf("date", "prev", "prev_date", "delta", "rate")
    private val ITEM_PROPS = setOf("id", "label", "subtitle", "progress", "status", "color", "score")
    private val ITEMS_AGGS = setOf("count", "red", "yellow", "green", "all_green")
    private val CONDITION = Regex("""^(.+?)\s*(!=|=|<|>)\s*(.+)$""")
    private val COMPOUND_OP = Regex("""<=|>=|!=|=|<|>|\band\b|\bor\b|\bnot\b|&&|\|\||!""", RegexOption.IGNORE_CASE)

    fun isTemplate(text: String): Boolean = text.contains('{') || text.contains('}')

    fun literal(text: String): String = TOKEN.replace(text, " ")

    private fun split(token: String): Pair<String, List<String>> {
        val parts = token.split('|').map { it.trim() }
        return parts[0] to parts.drop(1)
    }

    /** [ids] contains data IDs, plus `var:id`, `field:id`, and `calc:id`. */
    fun errors(text: String, ids: Set<String>, derived: Boolean = false, itemCount: Int = 0): List<String> {
        if (!isTemplate(text)) return emptyList()
        val out = ArrayList<String>()
        if (isTemplate(literal(text))) out.add("unbalanced {} braces")
        for (m in TOKEN.findAll(text)) {
            tokenError(m.groupValues[1], ids, derived, itemCount)?.let { out.add(it) }
        }
        return out
    }

    /** Validates a single reference without surrounding `{}` braces. */
    fun tokenError(rawToken: String, ids: Set<String>, derived: Boolean = false, itemCount: Int = 0): String? {
        val (ref, filters) = split(rawToken)
        val badFilter = filters.firstOrNull { it !in FILTERS }
        if (badFilter != null) return "unknown filter “${badFilter.take(16)}” (allowed: time · round · pct)"
        val id = ref.substringBefore(':', "")
        val rest = ref.substringAfter(':', "")
        return when {
            ref in BUILTINS || (derived && ref in DERIVED) -> null
            id == DAYS_TO -> if (WidgetTimes.daysTo(rest, LocalDate.now()) == null) {
                "{${ref.take(30)}}: use MM-DD (yearly) or YYYY-MM-DD"
            } else null
            id == "var" -> if (ref !in ids) "the variable “${ref.take(20)}” is not defined in vars" else null
            id == "field" -> {
                val fid = rest.substringBefore('.')
                val prop = if (rest.contains('.')) rest.substringAfter('.') else ""
                when {
                    fid.isEmpty() || "field:$fid" !in ids -> "the field “${fid.take(20)}” is not defined in fields"
                    prop.isNotEmpty() && prop !in FIELD_PROPS -> "unknown field property “$prop”"
                    else -> null
                }
            }
            id == "calc" -> if (rest.isEmpty() || "calc:$rest" !in ids) "the calc “${rest.take(20)}” is not defined in calc" else null
            id == "item" -> {
                val idxStr = rest.substringBefore('.')
                val prop = if (rest.contains('.')) rest.substringAfter('.') else ""
                val idx = idxStr.toIntOrNull()
                when {
                    idx == null || idx !in 0 until itemCount -> "item index “${idxStr.take(6)}” is not found in items (count $itemCount)"
                    prop !in ITEM_PROPS -> "unknown item property “$prop”"
                    else -> null
                }
            }
            id == "items" -> when {
                itemCount <= 0 -> "{items:$rest} requires items"
                rest !in ITEMS_AGGS -> "unknown items aggregation “${rest.take(16)}”"
                else -> null
            }
            id.isEmpty() || rest.isBlank() -> "unknown variable “{${ref.take(30)}}”"
            id !in ids -> "the source “${id.take(16)}” is not defined in data"
            else -> null
        }
    }

    fun missing(text: String, snapshot: WidgetDataSnapshot): List<String> = TOKEN.findAll(text)
        .map { it.groupValues[1] }
        .filter {
            split(it).first.let { r -> r !in BUILTINS && r !in DERIVED && !r.startsWith("items:") } &&
                value(it, snapshot) == null
        }
        .toList()

    fun render(text: String, snapshot: WidgetDataSnapshot): String =
        if (!isTemplate(text)) text
        else TOKEN.replace(text) { value(it.groupValues[1], snapshot) ?: UNKNOWN }

    fun renderOrNull(text: String, snapshot: WidgetDataSnapshot): String? =
        if (missing(text, snapshot).isNotEmpty()) null else render(text, snapshot)

    fun numbers(text: String, s: WidgetDataSnapshot): List<Float> {
        val ref = TOKEN.find(text)?.groupValues?.get(1)?.let { split(it).first } ?: return emptyList()
        return WidgetJsonPath.numbers(s.web[ref.substringBefore(':', "")], ref.substringAfter(':'))
    }

    fun isCondition(text: String): Boolean =
        CONDITION.matches(text) || (COMPOUND_OP.containsMatchIn(text) && WidgetExpr.validate(text) == null)

    fun test(condition: String, s: WidgetDataSnapshot): Boolean {
        if (COMPOUND_OP.containsMatchIn(condition) &&
            (condition.contains("<=") || condition.contains(">=") || condition.contains("(") ||
                condition.contains("&&") || condition.contains("||") || condition.contains("!") ||
                Regex("""\b(and|or|not)\b""", RegexOption.IGNORE_CASE).containsMatchIn(condition))
        ) {
            return WidgetExpr.evalBool(condition, s.today) { value(it, s) } ?: false
        }
        val m = CONDITION.find(condition) ?: return WidgetExpr.evalBool(condition, s.today) { value(it, s) } ?: true
        val a = (renderOrNull(m.groupValues[1], s) ?: return false).trim()
        val b = (renderOrNull(m.groupValues[3], s) ?: return false).trim()
        val x = a.toDoubleOrNull()
        val y = b.toDoubleOrNull()
        val cmp = if (x != null && y != null) x.compareTo(y) else null
        return when (m.groupValues[2]) {
            "=" -> if (cmp != null) cmp == 0 else a == b
            "!=" -> if (cmp != null) cmp != 0 else a != b
            "<" -> cmp != null && cmp < 0
            else -> cmp != null && cmp > 0
        }
    }

    internal fun resolveToken(token: String, s: WidgetDataSnapshot): String? = value(token, s)

    private fun value(token: String, s: WidgetDataSnapshot): String? {
        val (ref, filters) = split(token)
        var v: String? = when (ref) {
            "battery" -> if (s.batteryPercent in 0..100) "${s.batteryPercent}" else null
            "notifications" -> "${s.notificationCount.coerceAtLeast(0)}"
            "date" -> s.today.toString()
            "day" -> dayName(s.today.dayOfWeek)
            "fields:configured" -> if (s.fieldsConfigured) "1" else "0"
            in DERIVED -> s.extra[ref]
            else -> when {
                ref.startsWith("$DAYS_TO:") -> WidgetTimes.daysTo(ref.substringAfter(':'), s.today)?.toString()
                ref.startsWith("var:") -> s.vars[ref.substring(4)]?.toString()
                ref.startsWith("field:") -> {
                    val rest = ref.substring(6)
                    val fid = rest.substringBefore('.')
                    val prop = if (rest.contains('.')) rest.substringAfter('.') else ""
                    val entry = s.fields[fid]
                    if (entry == null) null else when (prop) {
                        "" -> entry.value
                        "date" -> entry.updatedDate.ifEmpty { s.today.toString() }
                        "prev" -> entry.prevValue.ifEmpty { entry.value }
                        "prev_date" -> entry.prevDate.ifEmpty { entry.updatedDate.ifEmpty { s.today.toString() } }
                        "delta" -> WidgetExpr.formatNumber(entry.delta())
                        "rate" -> WidgetExpr.formatNumber(entry.ratePerDay())
                        else -> null
                    }
                }
                ref.startsWith("calc:") -> s.calcs[ref.substring(5)]
                ref.startsWith("item:") -> {
                    val rest = ref.substring(5)
                    val idx = rest.substringBefore('.').toIntOrNull()
                    val prop = if (rest.contains('.')) rest.substringAfter('.') else ""
                    val item = idx?.let { s.rankedItems.getOrNull(it) }
                    if (item == null) null else when (prop) {
                        "id" -> item.id
                        "label" -> item.label
                        "subtitle" -> item.subtitle
                        "progress" -> item.progress.toString()
                        "status" -> item.status
                        "color" -> item.color
                        "score" -> WidgetExpr.formatNumber(item.score)
                        else -> null
                    }
                }
                ref.startsWith("items:") -> when (ref.substring(6)) {
                    "count" -> s.rankedItems.size.toString()
                    "red" -> s.rankedItems.count { it.status == "red" }.toString()
                    "yellow" -> s.rankedItems.count { it.status == "yellow" }.toString()
                    "green" -> s.rankedItems.count { it.status == "green" }.toString()
                    "all_green" -> if (s.rankedItems.isNotEmpty() && s.rankedItems.all { it.status == "green" }) "1" else "0"
                    else -> null
                }
                else -> WidgetJsonPath.read(s.web[ref.substringBefore(':', "")], ref.substringAfter(':'))
            }
        }
        for (f in filters) {
            v = v?.let {
                when (f) {
                    "time" -> WidgetTimes.display(it, s.now.zone)
                    "round" -> it.toBigDecimalOrNull()?.setScale(0, RoundingMode.HALF_UP)
                        ?.let { n -> String.format(Locale.US, "%,d", n.toBigInteger()) }
                    "pct" -> if (ref.startsWith("$DAYS_TO:") || ref.endsWith("].days")) {
                        it.toLongOrNull()?.let { d -> (100 - d * 100 / 365).coerceIn(0, 100).toString() }
                    } else s.varDefs.firstOrNull { d -> "var:${d.id}" == ref }
                        ?.let { d -> d.percent(s.vars[d.id] ?: d.initial).toString() } ?: it
                    else -> it
                }
            }
        }
        return v
    }

    private fun dayName(d: DayOfWeek): String = when (d) {
        DayOfWeek.SATURDAY -> "Saturday"
        DayOfWeek.SUNDAY -> "Sunday"
        DayOfWeek.MONDAY -> "Monday"
        DayOfWeek.TUESDAY -> "Tuesday"
        DayOfWeek.WEDNESDAY -> "Wednesday"
        DayOfWeek.THURSDAY -> "Thursday"
        DayOfWeek.FRIDAY -> "Friday"
    }
}

object WidgetInventedFacts {
    private val TIME = Regex("""(?<!\d)(\d{1,2}):(\d{2})""")
    private const val NUM = """\d+(?:[.,]\d+)*"""
    private val MEASURE = Regex("""($NUM)\s*(?:%|٪|°|\$|€|£|dollars?|euros?|pounds?|degrees?|USD|EUR|GBP|SAR)|(?:\$|€|£)\s*($NUM)""", RegexOption.IGNORE_CASE)
    private val DAYS = Regex("""(\d+)\s*day""")
    private val HOUR_WORDS = listOf(
        "one", "two", "three", "four", "five", "six",
        "seven", "eight", "nine", "ten", "eleven", "twelve"
    )

    private val DAYS_TO_DATE = Regex("""\{days_to:(?:\d{4}-)?(\d{2})-(\d{2})""")

    fun guessedDates(spec: AgentWidgetSpec, description: String): List<String> {
        val numbers = Regex("""\d+""").findAll(AgentWidgetFormat.latinDigits(description)).mapNotNull { it.value.toIntOrNull() }.toSet()
        return (AgentWidgetSchema.templates(spec) + AgentWidgetSchema.designTemplates(spec))
            .flatMap { DAYS_TO_DATE.findAll(it.second).toList() }
            .filter { it.groupValues[2].toInt() !in numbers }
            .filter { it.groupValues[1].toInt() in 1..12 }
            .map { WidgetCalendar.dayMonth(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.distinct()
    }

    fun find(spec: AgentWidgetSpec, description: String): List<String> {
        val desc = AgentWidgetFormat.latinDigits(description)
        val numbers = Regex(NUM).findAll(desc).map { it.value }.toSet()
        val hours = numbers.mapNotNull { it.toIntOrNull() }.toMutableSet()
        HOUR_WORDS.forEachIndexed { i, w -> if (Regex("\\b$w\\b", RegexOption.IGNORE_CASE).containsMatchIn(desc)) hours.add(i + 1) }
        val out = ArrayList<String>()
        fun check(where: String, text: String) {
            val lit = AgentWidgetFormat.latinDigits(WidgetTemplate.literal(text))
            for (m in TIME.findAll(lit)) {
                val h = m.groupValues[1].toInt()
                if (!desc.contains(m.value) && h !in hours && (h + 12) % 24 !in hours) out.add("$where: the time “${m.value}”")
            }
            for (m in MEASURE.findAll(lit)) {
                val n = m.groupValues[1].ifEmpty { m.groupValues[2] }
                if (n !in numbers) out.add("$where: the value “${m.value.trim()}”")
            }
        }
        fun checkDays(where: String, text: String) {
            val lit = AgentWidgetFormat.latinDigits(WidgetTemplate.literal(text)).trim()
            val n = DAYS.find(lit)?.groupValues?.get(1) ?: lit.takeIf { it.length in 2..3 && (it.toIntOrNull() ?: 0) > 31 }
            if (n != null && n !in numbers) out.add("$where: the number “$n” (for days left use {days_to:MM-DD})")
        }
        if (spec.title.source == WidgetSource.TEXT) check("title", spec.title.value)
        spec.lines.forEachIndexed { i, l -> if (l.source == WidgetSource.TEXT) { check("lines[$i]", l.value); checkDays("lines[$i]", l.value) } }
        spec.nextEvent?.items?.forEachIndexed { i, e ->
            check("next_event.items[$i].label", e.label)
            check("next_event.items[$i].at", e.at)
        }
        spec.bigNumber?.let {
            if (it.source == WidgetNumberSource.STATIC && it.value.toString() !in numbers) out.add("big_number: the value “${it.value}”")
            if (it.source == WidgetNumberSource.TEMPLATE) check("big_number", it.text + (it.suffix ?: ""))
        }
        spec.progress?.let {
            if (it.source == WidgetProgressSource.STATIC && it.value.toString() !in numbers) out.add("progress: the value “${it.value}”")
        }
        for ((name, json) in listOf("design" to spec.design, "compact" to spec.compact)) {
            WidgetDesignParser.parseStored(json)?.walk(name) { where, n ->
                check("$where.text", n.text)
                checkDays("$where.text", n.text)
                n.value.toFloatOrNull()?.let { v ->
                    if (v != 0f && v != 100f && n.value !in numbers) out.add("$where.value: the value “${n.value}”")
                }
            }
        }
        return out.distinct().map { "$it is hard-coded but the user never gave it — bind it to a live source in data" }
    }
}
