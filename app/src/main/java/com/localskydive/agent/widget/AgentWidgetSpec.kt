package com.localskydive.agent.widget

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

object AgentWidgetFormat {
    const val SCHEMA_VERSION = 1

    const val MAX_LINES = 6

    const val MAX_BUTTONS = 8

    const val MAX_TITLE_CHARS = 40
    const val MAX_LINE_CHARS = 80
    const val MAX_BUTTON_LABEL_CHARS = 22
    const val MAX_SUFFIX_CHARS = 6
    const val MAX_STATIC_NUMBER = 999_999
    const val PROGRESS_MAX = 100
    const val MAX_ERROR_CHARS = 220
    const val MAX_RESOLVED_TITLE_CHARS = 60
    const val MAX_RESOLVED_LINE_CHARS = 80

    private val WS = Regex("""\s+""")

    fun collapse(raw: String?): String = WS.replace(raw?.trim().orEmpty(), " ").trim()

    fun clip(raw: String?, max: Int): String {
        val s = collapse(raw)
        if (s.length <= max) return s
        return s.take((max - 1).coerceAtLeast(1)).trimEnd() + "…"
    }

    fun latinDigits(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '٠'..'٩' -> sb.append(('0' + (ch - '٠')))
                in '۰'..'۹' -> sb.append(('0' + (ch - '۰')))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun parseDate(raw: String?): LocalDate? {
        val s = latinDigits(raw?.trim().orEmpty())
        if (!Regex("""\d{4}-\d{2}-\d{2}""").matches(s)) return null
        return try {
            LocalDate.parse(s)
        } catch (_: Throwable) {
            null
        }
    }
}

enum class WidgetSource(val id: String, val arabicLabel: String) {
    TEXT("text", "static text"),
    BATTERY("battery", "battery"),
    DATE("date", "today's date"),
    COUNTDOWN("countdown", "countdown to a date"),
    NOTIFICATION_COUNT("notification_count", "notification count");

    companion object {
        fun fromId(raw: String?): WidgetSource? = entries.firstOrNull { it.id == raw?.trim()?.lowercase() }
        val ALLOWED_IDS: String get() = entries.joinToString(" · ") { it.id }
    }
}

enum class WidgetNumberSource(val id: String) {
    BATTERY("battery"),
    COUNTDOWN("countdown"),
    NOTIFICATION_COUNT("notification_count"),
    STATIC("static"),
    TEMPLATE("template");

    companion object {
        fun fromId(raw: String?): WidgetNumberSource? = entries.firstOrNull { it.id == raw?.trim()?.lowercase() }
        val ALLOWED_IDS: String get() = entries.joinToString(" · ") { it.id }
    }
}

enum class WidgetProgressSource(val id: String) {
    BATTERY("battery"),
    COUNTDOWN("countdown"),
    STATIC("static"),
    TEMPLATE("template");

    companion object {
        fun fromId(raw: String?): WidgetProgressSource? = entries.firstOrNull { it.id == raw?.trim()?.lowercase() }
        val ALLOWED_IDS: String get() = entries.joinToString(" · ") { it.id }
    }
}

data class WidgetText(
    val source: WidgetSource,
    val value: String = "",
    val date: String = ""
) {
    companion object {
        fun static(value: String): WidgetText = WidgetText(WidgetSource.TEXT, value = value)
        fun battery(): WidgetText = WidgetText(WidgetSource.BATTERY)
        fun date(): WidgetText = WidgetText(WidgetSource.DATE)
        fun notificationCount(): WidgetText = WidgetText(WidgetSource.NOTIFICATION_COUNT)
        fun countdown(date: String): WidgetText = WidgetText(WidgetSource.COUNTDOWN, date = date)
    }
}

data class WidgetBigNumber(
    val source: WidgetNumberSource,
    val value: Int = 0,
    val date: String = "",
    val suffix: String? = null,
    val text: String = ""
) {
    companion object {
        fun battery(suffix: String? = null): WidgetBigNumber = WidgetBigNumber(WidgetNumberSource.BATTERY, suffix = suffix)
        fun notificationCount(suffix: String? = null): WidgetBigNumber =
            WidgetBigNumber(WidgetNumberSource.NOTIFICATION_COUNT, suffix = suffix)
        fun countdown(date: String, suffix: String? = null): WidgetBigNumber =
            WidgetBigNumber(WidgetNumberSource.COUNTDOWN, date = date, suffix = suffix)
        fun static(value: Int, suffix: String? = null): WidgetBigNumber =
            WidgetBigNumber(WidgetNumberSource.STATIC, value = value, suffix = suffix)
    }
}

data class WidgetProgress(
    val source: WidgetProgressSource,
    val value: Int = 0,
    val date: String = "",
    val start: String = "",
    val text: String = ""
) {
    companion object {
        fun battery(): WidgetProgress = WidgetProgress(WidgetProgressSource.BATTERY)
        fun static(value: Int): WidgetProgress = WidgetProgress(WidgetProgressSource.STATIC, value = value)
        fun countdown(start: String, date: String): WidgetProgress =
            WidgetProgress(WidgetProgressSource.COUNTDOWN, date = date, start = start)
    }
}

data class WidgetButton(
    val label: String,
    val action: String,
    val target: String = "",
    val value: Int = 1
) {
    companion object {
        const val COMMAND = "command"
        const val REFRESH = "refresh"
        const val OPEN_URL = "open_url"
        const val OPEN_APP = "open_app"
        const val ADD = "add"
        const val SET = "set"
        const val TOGGLE = "toggle"
        const val EDIT = "edit"
        const val MAX_COMMAND_CHARS = 300
        val PACKAGE_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

        val TARGET_KEYS = mapOf(
            COMMAND to "command", REFRESH to "", OPEN_URL to "url", OPEN_APP to "app",
            ADD to "var", SET to "var", TOGGLE to "var", EDIT to "field"
        )
    }

    fun describe(): String = when (action) {
        COMMAND -> "Fills in the command “$target”"
        REFRESH -> "Refreshes"
        OPEN_URL -> "Opens $target"
        OPEN_APP -> "Opens the app $target"
        EDIT -> if (target.isEmpty()) "Opens the input screen" else "Updates “$target”"
        else -> "Changes “$target”"
    }
}

data class AgentWidgetSpec(
    val version: Int = AgentWidgetFormat.SCHEMA_VERSION,
    val title: WidgetText,
    val lines: List<WidgetText> = emptyList(),
    val bigNumber: WidgetBigNumber? = null,
    val progress: WidgetProgress? = null,
    val buttons: List<WidgetButton> = emptyList(),
    val data: List<WidgetDataSource> = emptyList(),
    val nextEvent: WidgetNextEvent? = null,
    val style: WidgetStyle? = null,
    val vars: List<WidgetVar> = emptyList(),
    val fields: List<WidgetField> = emptyList(),
    val calc: List<WidgetCalc> = emptyList(),
    val items: List<WidgetRankedItem> = emptyList(),
    val design: String = "",
    val compact: String = ""
)

sealed class WidgetSpecResult {
    data class Ok(val spec: AgentWidgetSpec) : WidgetSpecResult()
    data class Invalid(val errors: List<String>) : WidgetSpecResult() {
        val message: String
            get() = errors.joinToString(" · ").let {
                if (it.length <= AgentWidgetFormat.MAX_ERROR_CHARS) it
                else it.take(AgentWidgetFormat.MAX_ERROR_CHARS - 1).trimEnd() + "…"
            }
    }
}

object AgentWidgetSchema {
    private const val MAX_ERRORS = 8
    private val ROOT_KEYS = setOf(
        "v", "title", "lines", "big_number", "progress", "buttons", "data", "next_event", "style", "vars",
        "fields", "calc", "items", "design", "compact"
    )

    fun extractJsonObject(raw: String?): String {
        var text = raw?.replace("\uFEFF", "")?.trim().orEmpty()
        val fenceStart = text.indexOf("```")
        if (fenceStart >= 0) {
            val after = text.substring(fenceStart + 3)
            val nl = after.indexOf('\n')
            val firstLine = if (nl >= 0) after.substring(0, nl).trim() else ""
            val lang = firstLine.all { it.isLetterOrDigit() || it == '-' || it == '_' }
            val inner = if (nl >= 0 && lang) after.substring(nl + 1) else after
            val fenceEnd = inner.lastIndexOf("```")
            text = (if (fenceEnd >= 0) inner.substring(0, fenceEnd) else inner).trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        return if (start >= 0 && end > start) text.substring(start, end + 1) else text
    }

    fun parse(raw: String?): WidgetSpecResult {
        if (raw?.trim().isNullOrEmpty()) {
            return WidgetSpecResult.Invalid(listOf("The reply is empty — one JSON object in the fixed schema (v=1) is required"))
        }
        val jsonText = extractJsonObject(raw)
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return WidgetSpecResult.Invalid(
                listOf("The reply is not valid JSON — return exactly one JSON object, no code and no explanation")
            )
        }
        return parseObject(root)
    }

    private fun addErr(errors: MutableList<String>, message: String) {
        if (errors.size < MAX_ERRORS) errors.add(message)
    }

    private fun parseObject(root: JSONObject): WidgetSpecResult {
        val errors = ArrayList<String>()
        for (key in root.keys()) {
            if (key !in ROOT_KEYS) addErr(errors, "unknown key in the schema: “${key.take(24)}”")
        }
        if (!root.has("v") || root.isNull("v")) {
            addErr(errors, "the field v is required (v=1)")
        } else {
            val rawV = root.opt("v")
            val n = if (rawV is Number) rawV.toInt() else -1
            if (n != AgentWidgetFormat.SCHEMA_VERSION) {
                addErr(errors, "unsupported schema version (v=$rawV) — only v=1 is supported")
            }
        }
        val titleEl = if (root.has("title") && !root.isNull("title")) root.opt("title") else null
        val title: WidgetText? = if (titleEl == null) {
            addErr(errors, "title is required")
            null
        } else {
            parseTextItem(titleEl, "title", AgentWidgetFormat.MAX_TITLE_CHARS, errors)
        }

        val lines = ArrayList<WidgetText>()
        if (root.has("lines") && !root.isNull("lines")) {
            val arr = root.opt("lines")
            if (arr !is JSONArray) {
                addErr(errors, "lines must be an array of texts/sources (up to 6)")
            } else {
                if (arr.length() > AgentWidgetFormat.MAX_LINES) {
                    addErr(
                        errors,
                        "lines exceed the limit of ${AgentWidgetFormat.MAX_LINES} (found ${arr.length()})"
                    )
                }
                val limit = minOf(arr.length(), AgentWidgetFormat.MAX_LINES)
                for (i in 0 until limit) {
                    val item = parseTextItem(
                        if (arr.isNull(i)) null else arr.opt(i),
                        "lines[$i]",
                        AgentWidgetFormat.MAX_LINE_CHARS,
                        errors
                    )
                    if (item != null) lines.add(item)
                }
            }
        }

        val bigNumber: WidgetBigNumber? = if (root.has("big_number") && !root.isNull("big_number")) {
            parseBigNumber(root.opt("big_number"), errors)
        } else null

        val progress: WidgetProgress? = if (root.has("progress") && !root.isNull("progress")) {
            parseProgress(root.opt("progress"), errors)
        } else null

        val buttons = ArrayList<WidgetButton>()
        if (root.has("buttons") && !root.isNull("buttons")) {
            val arr = root.opt("buttons")
            if (arr !is JSONArray) {
                addErr(errors, "buttons must be an array of {\"label\",\"action\"} objects (up to ${AgentWidgetFormat.MAX_BUTTONS})")
            } else {
                if (arr.length() > AgentWidgetFormat.MAX_BUTTONS) {
                    addErr(
                        errors,
                        "buttons exceed the limit of ${AgentWidgetFormat.MAX_BUTTONS} (found ${arr.length()})"
                    )
                }
                val limit = minOf(arr.length(), AgentWidgetFormat.MAX_BUTTONS)
                for (i in 0 until limit) {
                    val o = if (arr.isNull(i)) null else arr.optJSONObject(i)
                    if (o == null) {
                        addErr(errors, "buttons[$i] must be an object {\"label\",\"action\"}")
                        continue
                    }
                    parseButton(o, "buttons[$i]", errors)?.let { buttons.add(it) }
                }
            }
        }

        val data = parseData(root, errors)
        val nextEvent = parseNextEvent(root, errors)
        val style = parseStyle(root, errors)
        val vars = parseVars(root, errors)
        val fields = parseFields(root, errors)
        val calc = parseCalc(root, errors)
        val items = parseItems(root, errors)
        val design = parseDesign(root, "design", errors)
        val compact = parseDesign(root, "compact", errors)

        val spec = AgentWidgetSpec(
            version = AgentWidgetFormat.SCHEMA_VERSION,
            title = title ?: WidgetText.static("LocalSkydive"),
            lines = lines,
            bigNumber = bigNumber,
            progress = progress,
            buttons = buttons,
            data = data,
            nextEvent = nextEvent,
            style = style,
            vars = vars,
            fields = fields,
            calc = calc,
            items = items,
            design = design,
            compact = compact
        )
        if (errors.isEmpty()) {
            val baseIds = data.map { it.id }.toSet() + vars.map { "var:${it.id}" } + fields.map { "field:${it.id}" }
            val seenCalcs = HashSet<String>()
            for ((i, c) in calc.withIndex()) {
                val allowedForCalc = baseIds + seenCalcs
                for (tok in WidgetExpr.tokenRefs(c.expr)) {
                    WidgetTemplate.tokenError(tok, allowedForCalc, itemCount = 0)
                        ?.let { addErr(errors, "calc[$i]: $it") }
                }
                seenCalcs.add("calc:${c.id}")
            }
            val allIds = baseIds + calc.map { "calc:${it.id}" }
            for ((i, item) in items.withIndex()) {
                for (tok in WidgetExpr.tokenRefs(item.score)) {
                    WidgetTemplate.tokenError(tok, allIds, itemCount = 0)?.let { addErr(errors, "items[$i].score: $it") }
                }
                WidgetTemplate.errors(item.subtitle, allIds, itemCount = 0).forEach { addErr(errors, "items[$i].subtitle: $it") }
                for (tok in WidgetExpr.tokenRefs(item.progress)) {
                    WidgetTemplate.tokenError(tok, allIds, itemCount = 0)?.let { addErr(errors, "items[$i].progress: $it") }
                }
                if (item.status.isNotEmpty() && !WidgetFormulaEvaluator.isStaticStatus(item.status)) {
                    for (tok in WidgetExpr.tokenRefs(item.status)) {
                        WidgetTemplate.tokenError(tok, allIds, itemCount = 0)?.let { addErr(errors, "items[$i].status: $it") }
                    }
                }
            }
            for ((where, text) in templates(spec)) {
                WidgetTemplate.errors(text, allIds, itemCount = items.size).forEach { addErr(errors, "$where: $it") }
            }
            buttons.forEachIndexed { i, b ->
                when (b.action) {
                    WidgetButton.ADD, WidgetButton.SET, WidgetButton.TOGGLE ->
                        if ("var:${b.target}" !in baseIds) addErr(errors, "buttons[$i].var: “${b.target}” is not defined in vars")
                    WidgetButton.EDIT -> when {
                        fields.isEmpty() -> addErr(errors, "buttons[$i]: action=edit requires fields")
                        b.target.isNotEmpty() && "field:${b.target}" !in baseIds ->
                            addErr(errors, "buttons[$i].field: “${b.target}” is not defined in fields")
                    }
                }
            }
            checkDesign(spec, "design", design, allIds, errors)
            checkDesign(spec, "compact", compact, allIds, errors)
        }
        if (errors.isNotEmpty()) return WidgetSpecResult.Invalid(errors.toList())
        return WidgetSpecResult.Ok(spec)
    }

    private fun parseButton(o: JSONObject, where: String, errors: MutableList<String>): WidgetButton? {
        val before = errors.size
        val action = str(o, "action")
        val key = WidgetButton.TARGET_KEYS[action]
        if (key == null) {
            addErr(errors, "$where.action is unknown (allowed: ${WidgetButton.TARGET_KEYS.keys.joinToString(" ")})")
            return null
        }
        val allowed = setOf("label", "action", key) + if (action == WidgetButton.ADD || action == WidgetButton.SET) setOf("value") else emptySet()
        for (k in o.keys()) if (k !in allowed) addErr(errors, "$where: unknown field: “${k.take(24)}”")
        val label = str(o, "label")
        if (label.isEmpty()) {
            addErr(errors, "$where: label is required")
        } else if (label.length > AgentWidgetFormat.MAX_BUTTON_LABEL_CHARS) {
            addErr(errors, "$where: label is longer than ${AgentWidgetFormat.MAX_BUTTON_LABEL_CHARS} characters")
        }
        val target = if (key.isEmpty()) "" else str(o, key)
        when (action) {
            WidgetButton.COMMAND -> if (target.length !in 3..WidgetButton.MAX_COMMAND_CHARS) {
                addErr(errors, "$where.command is required (up to ${WidgetButton.MAX_COMMAND_CHARS} characters)")
            }
            WidgetButton.OPEN_URL -> (WidgetUrlPolicy.error(target) ?: if (target.contains('{')) "no variables allowed" else null)
                ?.let { addErr(errors, "$where.url: $it") }
            WidgetButton.OPEN_APP -> if (!WidgetButton.PACKAGE_REGEX.matches(target)) addErr(errors, "$where.app must be a package name like com.whatsapp")
        }
        val value = if (o.has("value")) (o.opt("value") as? Number)?.toInt() else 1
        if (value == null) addErr(errors, "$where.value must be an integer")
        if (errors.size != before) return null
        return WidgetButton(label, action = action, target = target, value = value ?: 1)
    }

    private fun parseVars(root: JSONObject, errors: MutableList<String>): List<WidgetVar> {
        if (!root.has("vars") || root.isNull("vars")) return emptyList()
        val arr = root.opt("vars") as? JSONArray
        if (arr == null || arr.length() > WidgetVar.MAX_VARS) {
            addErr(errors, "vars must be an array (up to ${WidgetVar.MAX_VARS})")
            return emptyList()
        }
        val out = ArrayList<WidgetVar>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                addErr(errors, "vars[$i] must be an object")
                continue
            }
            checkKeys(o, setOf("id", "initial", "min", "max", "daily", "wrap"), "vars[$i]", errors)
            val id = str(o, "id")
            if (!WidgetDataSource.ID_REGEX.matches(id) || out.any { it.id == id }) addErr(errors, "vars[$i].id is invalid or duplicated")
            val min = o.optInt("min", 0)
            val max = o.optInt("max", 999_999)
            val initial = o.optInt("initial", min)
            if (min >= max || initial !in min..max) addErr(errors, "vars[$i]: min must be < max with initial between them")
            out.add(WidgetVar(id, initial, min, max, o.optBoolean("daily", false), o.optBoolean("wrap", false)))
        }
        return out
    }

    private fun parseFields(root: JSONObject, errors: MutableList<String>): List<WidgetField> {
        if (!root.has("fields") || root.isNull("fields")) return emptyList()
        val arr = root.opt("fields") as? JSONArray
        if (arr == null || arr.length() > WidgetField.MAX_FIELDS) {
            addErr(errors, "fields must be an array of fields (up to ${WidgetField.MAX_FIELDS})")
            return emptyList()
        }
        val out = ArrayList<WidgetField>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            val where = "fields[$i]"
            if (o == null) {
                addErr(errors, "$where must be an object")
                continue
            }
            checkKeys(o, setOf("id", "label", "type", "initial", "unit", "history"), where, errors)
            val id = str(o, "id")
            if (!WidgetDataSource.ID_REGEX.matches(id) || out.any { it.id == id }) {
                addErr(errors, "$where.id is invalid or duplicated")
            }
            val label = str(o, "label")
            if (label.isEmpty() || label.length > WidgetField.MAX_LABEL_CHARS) {
                addErr(errors, "$where.label is required (up to ${WidgetField.MAX_LABEL_CHARS} characters)")
            }
            val type = str(o, "type").ifEmpty { WidgetField.TYPE_NUMBER }.lowercase()
            if (type !in WidgetField.TYPES) {
                addErr(errors, "$where.type: ${WidgetField.TYPES.joinToString(" or ")}")
            }
            val rawInit = o.opt("initial")?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
            if (rawInit.length > WidgetField.MAX_VALUE_CHARS) {
                addErr(errors, "$where.initial is longer than ${WidgetField.MAX_VALUE_CHARS} characters")
            } else if (rawInit.isNotEmpty()) {
                when (type) {
                    WidgetField.TYPE_DATE -> if (!rawInit.equals("today", ignoreCase = true) && AgentWidgetFormat.parseDate(rawInit) == null) {
                        addErr(errors, "$where.initial: YYYY-MM-DD or today")
                    }
                    WidgetField.TYPE_NUMBER -> if (AgentWidgetFormat.latinDigits(rawInit).toDoubleOrNull()?.isFinite() != true) {
                        addErr(errors, "$where.initial is not a valid number")
                    }
                }
            }
            val unit = str(o, "unit")
            if (unit.length > WidgetField.MAX_UNIT_CHARS) {
                addErr(errors, "$where.unit is longer than ${WidgetField.MAX_UNIT_CHARS} characters")
            }
            val history = o.optBoolean("history", false)
            if (history && type != WidgetField.TYPE_NUMBER) {
                addErr(errors, "$where.history is only supported for number fields")
            }
            out.add(WidgetField(id, label, type, rawInit, unit, history))
        }
        return out
    }

    private fun parseCalc(root: JSONObject, errors: MutableList<String>): List<WidgetCalc> {
        if (!root.has("calc") || root.isNull("calc")) return emptyList()
        val arr = root.opt("calc") as? JSONArray
        if (arr == null || arr.length() > WidgetCalc.MAX_CALCS) {
            addErr(errors, "calc must be an array of calculations (up to ${WidgetCalc.MAX_CALCS})")
            return emptyList()
        }
        val out = ArrayList<WidgetCalc>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            val where = "calc[$i]"
            if (o == null) {
                addErr(errors, "$where must be an object {\"id\",\"expr\"}")
                continue
            }
            checkKeys(o, setOf("id", "expr"), where, errors)
            val id = str(o, "id")
            if (!WidgetDataSource.ID_REGEX.matches(id) || out.any { it.id == id }) {
                addErr(errors, "$where.id is invalid or duplicated")
            }
            val expr = o.opt("expr")?.let { it as? String }?.trim().orEmpty()
            WidgetExpr.validate(expr)?.let { addErr(errors, "$where.expr: $it") }
            out.add(WidgetCalc(id, expr))
        }
        return out
    }

    private fun parseItems(root: JSONObject, errors: MutableList<String>): List<WidgetRankedItem> {
        if (!root.has("items") || root.isNull("items")) return emptyList()
        val arr = root.opt("items") as? JSONArray
        if (arr == null || arr.length() > WidgetRankedItem.MAX_ITEMS) {
            addErr(errors, "items must be an array of items (up to ${WidgetRankedItem.MAX_ITEMS})")
            return emptyList()
        }
        val out = ArrayList<WidgetRankedItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            val where = "items[$i]"
            if (o == null) {
                addErr(errors, "$where must be an object {\"id\",\"label\",\"score\"}")
                continue
            }
            checkKeys(o, setOf("id", "label", "score", "subtitle", "progress", "status"), where, errors)
            val id = str(o, "id")
            if (!WidgetDataSource.ID_REGEX.matches(id) || out.any { it.id == id }) {
                addErr(errors, "$where.id is invalid or duplicated")
            }
            val label = str(o, "label")
            if (label.isEmpty() || label.length > WidgetRankedItem.MAX_LABEL_CHARS) {
                addErr(errors, "$where.label is required (up to ${WidgetRankedItem.MAX_LABEL_CHARS} characters)")
            }
            val score = o.opt("score")?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
            WidgetExpr.validate(score)?.let { addErr(errors, "$where.score: $it") }
            val subtitle = str(o, "subtitle")
            if (subtitle.length > WidgetTemplate.MAX_TEMPLATE_CHARS) {
                addErr(errors, "$where.subtitle is too long")
            }
            val progress = o.opt("progress")?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
            if (progress.isNotEmpty()) WidgetExpr.validate(progress)?.let { addErr(errors, "$where.progress: $it") }
            val status = o.opt("status")?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
            if (status.isNotEmpty() && !WidgetFormulaEvaluator.isStaticStatus(status)) {
                WidgetExpr.validate(status)?.let { addErr(errors, "$where.status: $it") }
            }
            out.add(WidgetRankedItem(id, label, score, subtitle, progress, status))
        }
        return out
    }

    private fun parseDesign(root: JSONObject, key: String, errors: MutableList<String>): String {
        if (!root.has(key) || root.isNull(key)) return ""
        val o = root.optJSONObject(key)
        if (o == null) {
            addErr(errors, "$key must be an element object {\"type\":…}")
            return ""
        }
        val found = ArrayList<String>()
        WidgetDesignParser.parse(o, key, found)
        found.forEach { addErr(errors, it) }
        return o.toString()
    }

    private fun checkDesign(spec: AgentWidgetSpec, name: String, json: String, ids: Set<String>, errors: MutableList<String>) {
        val root = WidgetDesignParser.parseStored(json) ?: return
        val tapped = HashSet<Int>()
        root.walk(name) { where, n ->
            for (t in listOf(n.text, n.value, n.colorExpr, n.bgExpr)) {
                WidgetTemplate.errors(t, ids, derived = true, itemCount = spec.items.size).forEach { addErr(errors, "$where: $it") }
                if (spec.nextEvent == null && t.contains("{next_")) addErr(errors, "$where: {next_…} needs next_event")
            }
            if (n.showIf.isNotEmpty()) {
                val refs = WidgetExpr.tokenRefs(n.showIf)
                if (refs.isNotEmpty()) {
                    refs.forEach { tok ->
                        WidgetTemplate.tokenError(tok, ids, derived = true, itemCount = spec.items.size)
                            ?.let { addErr(errors, "$where.show_if: $it") }
                        if (spec.nextEvent == null && tok.startsWith("next_")) addErr(errors, "$where.show_if: {next_…} needs next_event")
                    }
                } else {
                    WidgetTemplate.errors(n.showIf, ids, derived = true, itemCount = spec.items.size)
                        .forEach { addErr(errors, "$where.show_if: $it") }
                }
            }
            if (n.type == "countdown" && spec.nextEvent == null) addErr(errors, "$where: countdown needs next_event")
            if (n.tap >= 0) {
                tapped.add(n.tap)
                if (n.tap >= spec.buttons.size) addErr(errors, "$where.tap: there is no button ${n.tap} in buttons")
            }
        }
        if (name == "design") spec.buttons.indices.filter { it !in tapped }
            .forEach { addErr(errors, "$name: button $it is not placed in the design (use tap)") }
    }

    fun charts(spec: AgentWidgetSpec): List<Pair<String, String>> = buildList {
        for ((name, json) in listOf("design" to spec.design, "compact" to spec.compact)) {
            WidgetDesignParser.parseStored(json)?.walk(name) { where, n -> if (n.type == "chart") add(where to n.value) }
        }
    }

    fun templates(spec: AgentWidgetSpec): List<Pair<String, String>> = buildList {
        if (spec.title.source == WidgetSource.TEXT) add("title" to spec.title.value)
        spec.lines.forEachIndexed { i, l -> if (l.source == WidgetSource.TEXT) add("lines[$i]" to l.value) }
        spec.bigNumber?.let { if (it.source == WidgetNumberSource.TEMPLATE) add("big_number" to it.text) }
        spec.progress?.let { if (it.source == WidgetProgressSource.TEMPLATE) add("progress" to it.text) }
        spec.nextEvent?.items?.forEachIndexed { i, e -> add("next_event.items[$i].at" to e.at) }
    }

    fun designTemplates(spec: AgentWidgetSpec): List<Pair<String, String>> = buildList {
        for ((name, json) in listOf("design" to spec.design, "compact" to spec.compact)) {
            WidgetDesignParser.parseStored(json)?.walk(name) { where, n ->
                if (n.text.isNotEmpty()) add(where to n.text)
                if (n.value.isNotEmpty() && n.type != "chart") add(where to n.value)
                if (n.colorExpr.isNotEmpty()) add(where to n.colorExpr)
                if (n.bgExpr.isNotEmpty()) add(where to n.bgExpr)
            }
        }
    }

    fun unsupportedReason(raw: String?): String? = try {
        JSONObject(extractJsonObject(raw)).opt("unsupported")
            .let { it as? String }?.let { AgentWidgetFormat.clip(it, 400) }?.ifEmpty { null }
    } catch (_: Throwable) {
        null
    }

    private fun str(o: JSONObject, key: String): String =
        (o.opt(key) as? String)?.let { AgentWidgetFormat.collapse(it) }.orEmpty()

    private fun checkKeys(o: JSONObject, allowed: Set<String>, where: String, errors: MutableList<String>) {
        for (k in o.keys()) if (k !in allowed) addErr(errors, "$where: unknown field: “${k.take(24)}”")
    }

    private fun parseData(root: JSONObject, errors: MutableList<String>): List<WidgetDataSource> {
        if (!root.has("data") || root.isNull("data")) return emptyList()
        val arr = root.opt("data") as? JSONArray
        if (arr == null || arr.length() > WidgetDataSource.MAX_SOURCES) {
            addErr(errors, "data must be an array of sources (up to ${WidgetDataSource.MAX_SOURCES})")
            return emptyList()
        }
        val out = ArrayList<WidgetDataSource>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                addErr(errors, "data[$i] must be an object {\"id\",\"url\"}")
                continue
            }
            checkKeys(o, setOf("id", "url", "calendar", "refresh_minutes"), "data[$i]", errors)
            val id = str(o, "id")
            if (!WidgetDataSource.ID_REGEX.matches(id) || id == "var" || id == WidgetTemplate.DAYS_TO) {
                addErr(errors, "data[$i].id is invalid — lowercase letters and digits (up to 16)")
            } else if (out.any { it.id == id }) {
                addErr(errors, "data[$i].id is duplicated: “$id”")
            }
            val url = (o.opt("url") as? String)?.trim().orEmpty()
            val calendar = if (o.has("calendar")) o.opt("calendar") as? String else null
            when {
                !o.has("calendar") -> WidgetUrlPolicy.error(url)?.let { addErr(errors, "data[$i].url: $it") }
                calendar == null || calendar.length > WidgetCalendar.MAX_QUERY_CHARS || o.has("url") ->
                    addErr(errors, "data[$i].calendar must be a search text (up to ${WidgetCalendar.MAX_QUERY_CHARS} characters, or \"\" for all) without url")
            }
            val minutes = if (!o.has("refresh_minutes") || o.isNull("refresh_minutes")) {
                WidgetDataSource.DEFAULT_REFRESH_MINUTES
            } else {
                (o.opt("refresh_minutes") as? Number)?.toInt() ?: -1
            }
            if (minutes !in WidgetDataSource.MIN_REFRESH_MINUTES..WidgetDataSource.MAX_REFRESH_MINUTES) {
                addErr(
                    errors,
                    "data[$i].refresh_minutes must be from ${WidgetDataSource.MIN_REFRESH_MINUTES} to ${WidgetDataSource.MAX_REFRESH_MINUTES}"
                )
            }
            out.add(WidgetDataSource(id, url, minutes, calendar?.trim()))
        }
        return out
    }

    private fun parseNextEvent(root: JSONObject, errors: MutableList<String>): WidgetNextEvent? {
        if (!root.has("next_event") || root.isNull("next_event")) return null
        val o = root.optJSONObject("next_event")
        val arr = o?.optJSONArray("items")
        if (o == null || arr == null || arr.length() !in 1..WidgetNextEvent.MAX_ITEMS) {
            addErr(errors, "next_event must be {\"items\":[{\"label\",\"at\"}]} (1 to ${WidgetNextEvent.MAX_ITEMS})")
            return null
        }
        checkKeys(o, setOf("items", "tz"), "next_event", errors)
        val tz = str(o, "tz")
        if (tz.isNotEmpty()) {
            try {
                java.time.ZoneId.of(tz)
            } catch (_: Throwable) {
                addErr(errors, "next_event.tz is invalid (example: Asia/Riyadh)")
            }
        }
        val items = ArrayList<WidgetEventItem>()
        for (i in 0 until arr.length()) {
            val where = "next_event.items[$i]"
            val e = arr.optJSONObject(i)
            if (e == null) {
                addErr(errors, "$where must be an object {\"label\",\"at\"}")
                continue
            }
            checkKeys(e, setOf("label", "at"), where, errors)
            val label = str(e, "label")
            if (label.isEmpty() || label.length > WidgetNextEvent.MAX_LABEL_CHARS || WidgetTemplate.isTemplate(label)) {
                addErr(errors, "$where.label must be static text (up to ${WidgetNextEvent.MAX_LABEL_CHARS} characters)")
            }
            val at = str(e, "at")
            val badTemplate = WidgetTemplate.isTemplate(at) && at.length > WidgetTemplate.MAX_TEMPLATE_CHARS
            if (badTemplate || (!WidgetTemplate.isTemplate(at) && WidgetTimes.clock(at) == null)) {
                addErr(errors, "$where.at must be an HH:mm time or a variable like {id:path} (for an occasion days away, drop next_event and use {days_to:MM-DD} in the text)")
            }
            items.add(WidgetEventItem(label, at))
        }
        return WidgetNextEvent(items, tz)
    }

    private fun parseStyle(root: JSONObject, errors: MutableList<String>): WidgetStyle? {
        if (!root.has("style") || root.isNull("style")) return null
        val o = root.optJSONObject("style")
        if (o == null) {
            addErr(errors, "style must be an object {\"accent\",\"background\",\"text_size\"}")
            return null
        }
        checkKeys(o, setOf("accent", "background", "text_size"), "style", errors)
        val accent = str(o, "accent")
        val background = str(o, "background")
        for ((k, v) in listOf("accent" to accent, "background" to background)) {
            if (v.isNotEmpty() && !WidgetStyle.COLOR_REGEX.matches(v)) addErr(errors, "style.$k must be a #RRGGBB color")
        }
        val size = str(o, "text_size").ifEmpty { WidgetStyle.SIZE_MEDIUM }
        if (size !in WidgetStyle.SIZES) addErr(errors, "style.text_size: small, medium or large")
        return WidgetStyle(accent, background, size)
    }

    private fun templateField(el: JSONObject, where: String, errors: MutableList<String>): String {
        val text = str(el, "text")
        if (text.isEmpty() || text.length > WidgetTemplate.MAX_TEMPLATE_CHARS) {
            addErr(errors, "$where.text must be a template like {id:path} (up to ${WidgetTemplate.MAX_TEMPLATE_CHARS} characters)")
        }
        return text
    }

    private fun limitFor(text: String, maxChars: Int): Int =
        if (WidgetTemplate.isTemplate(text)) WidgetTemplate.MAX_TEMPLATE_CHARS else maxChars

    private fun parseTextItem(el: Any?, where: String, maxChars: Int, errors: MutableList<String>): WidgetText? {
        val before = errors.size
        if (el == null || el == JSONObject.NULL) {
            addErr(errors, "$where is empty")
            return null
        }
        if (el is String) {
            val clean = AgentWidgetFormat.collapse(el)
            if (clean.isEmpty()) {
                addErr(errors, "$where is empty")
                return null
            }
            val limit = limitFor(clean, maxChars)
            if (clean.length > limit) {
                addErr(errors, "$where is longer than $limit characters")
                return null
            }
            return WidgetText.static(clean)
        }
        if (el !is JSONObject) {
            addErr(errors, "$where must be static text or an object with a data source")
            return null
        }
        val source = WidgetSource.fromId(if (el.opt("source") is String) el.optString("source") else null)
        if (source == null) {
            val raw = el.opt("source")?.toString()?.take(20) ?: "—"
            addErr(errors, "$where: unknown data source: “$raw” (allowed: ${WidgetSource.ALLOWED_IDS})")
            return null
        }
        val allowed = when (source) {
            WidgetSource.TEXT -> setOf("source", "value")
            WidgetSource.COUNTDOWN -> setOf("source", "date")
            else -> setOf("source")
        }
        for (k in el.keys()) {
            if (k !in allowed) addErr(errors, "$where: the field “${k.take(24)}” is not allowed for the source “${source.id}”")
        }
        when (source) {
            WidgetSource.TEXT -> {
                val rawValue = el.opt("value")
                val clean = if (rawValue is String) AgentWidgetFormat.collapse(rawValue) else ""
                if (clean.isEmpty()) {
                    addErr(errors, "$where.value text is required for text")
                } else if (clean.length > limitFor(clean, maxChars)) {
                    addErr(errors, "$where.value is longer than ${limitFor(clean, maxChars)} characters")
                }
            }
            WidgetSource.COUNTDOWN -> {
                val rawDate = el.opt("date")
                val parsed = if (rawDate is String) AgentWidgetFormat.parseDate(rawDate) else null
                if (parsed == null) {
                    addErr(errors, "$where: invalid date — use YYYY-MM-DD")
                }
            }
            WidgetSource.BATTERY, WidgetSource.DATE, WidgetSource.NOTIFICATION_COUNT -> Unit
        }
        if (errors.size != before) return null
        return when (source) {
            WidgetSource.TEXT -> WidgetText.static(AgentWidgetFormat.collapse(el.optString("value")))
            WidgetSource.COUNTDOWN -> WidgetText.countdown(
                AgentWidgetFormat.parseDate(el.optString("date"))?.toString() ?: el.optString("date")
            )
            WidgetSource.BATTERY -> WidgetText.battery()
            WidgetSource.DATE -> WidgetText.date()
            WidgetSource.NOTIFICATION_COUNT -> WidgetText.notificationCount()
        }
    }

    private fun parseBigNumber(el: Any?, errors: MutableList<String>): WidgetBigNumber? {
        val before = errors.size
        if (el !is JSONObject) {
            addErr(errors, "big_number must be an object {\"source\": …} (allowed: ${WidgetNumberSource.ALLOWED_IDS})")
            return null
        }
        val source = WidgetNumberSource.fromId(if (el.opt("source") is String) el.optString("source") else null)
        if (source == null) {
            val raw = el.opt("source")?.toString()?.take(20) ?: "—"
            addErr(errors, "big_number: unknown source: “$raw” (allowed: ${WidgetNumberSource.ALLOWED_IDS})")
            return null
        }
        val allowed = when (source) {
            WidgetNumberSource.STATIC -> setOf("source", "value", "suffix")
            WidgetNumberSource.COUNTDOWN -> setOf("source", "date", "suffix")
            WidgetNumberSource.TEMPLATE -> setOf("source", "text", "suffix")
            else -> setOf("source", "suffix")
        }
        for (k in el.keys()) {
            if (k !in allowed) addErr(errors, "big_number: the field “${k.take(24)}” is not allowed for the source “${source.id}”")
        }
        var suffix: String? = null
        if (el.has("suffix") && !el.isNull("suffix")) {
            val raw = el.opt("suffix")
            if (raw !is String) {
                addErr(errors, "big_number.suffix must be text (up to ${AgentWidgetFormat.MAX_SUFFIX_CHARS} characters)")
            } else {
                val clean = Regex("""\s+""").replace(raw, " ").let { if (it.isBlank()) "" else it }
                if (clean.length > AgentWidgetFormat.MAX_SUFFIX_CHARS) {
                    addErr(errors, "big_number.suffix is longer than ${AgentWidgetFormat.MAX_SUFFIX_CHARS} characters")
                } else {
                    suffix = clean
                }
            }
        }
        var value = 0
        var date = ""
        var text = ""
        when (source) {
            WidgetNumberSource.TEMPLATE -> text = templateField(el, "big_number", errors)
            WidgetNumberSource.STATIC -> {
                val raw = el.opt("value")
                val d = (raw as? Number)?.toDouble()
                if (d == null || d < 0 || d > AgentWidgetFormat.MAX_STATIC_NUMBER.toDouble() || d != Math.floor(d)) {
                    addErr(errors, "big_number.value must be an integer from 0 to ${AgentWidgetFormat.MAX_STATIC_NUMBER}")
                } else {
                    value = d.toInt()
                }
            }
            WidgetNumberSource.COUNTDOWN -> {
                val rawDate = el.opt("date")
                val parsed = if (rawDate is String) AgentWidgetFormat.parseDate(rawDate) else null
                if (parsed == null) addErr(errors, "big_number: invalid date — use YYYY-MM-DD") else date = parsed.toString()
            }
            WidgetNumberSource.BATTERY, WidgetNumberSource.NOTIFICATION_COUNT -> Unit
        }
        if (errors.size != before) return null
        return WidgetBigNumber(source = source, value = value, date = date, suffix = suffix, text = text)
    }

    private fun parseProgress(el: Any?, errors: MutableList<String>): WidgetProgress? {
        val before = errors.size
        if (el !is JSONObject) {
            addErr(errors, "progress must be an object {\"source\": …} (allowed: ${WidgetProgressSource.ALLOWED_IDS})")
            return null
        }
        val source = WidgetProgressSource.fromId(if (el.opt("source") is String) el.optString("source") else null)
        if (source == null) {
            val raw = el.opt("source")?.toString()?.take(20) ?: "—"
            addErr(errors, "progress: unknown source: “$raw” (allowed: ${WidgetProgressSource.ALLOWED_IDS})")
            return null
        }
        val allowed = when (source) {
            WidgetProgressSource.STATIC -> setOf("source", "value")
            WidgetProgressSource.COUNTDOWN -> setOf("source", "date", "start")
            WidgetProgressSource.BATTERY -> setOf("source")
            WidgetProgressSource.TEMPLATE -> setOf("source", "text")
        }
        for (k in el.keys()) {
            if (k !in allowed) addErr(errors, "progress: the field “${k.take(24)}” is not allowed for the source “${source.id}”")
        }
        var value = 0
        var date = ""
        var start = ""
        var text = ""
        when (source) {
            WidgetProgressSource.TEMPLATE -> text = templateField(el, "progress", errors)
            WidgetProgressSource.STATIC -> {
                val raw = el.opt("value")
                val d = (raw as? Number)?.toDouble()
                if (d == null || d < 0 || d > AgentWidgetFormat.PROGRESS_MAX.toDouble() || d != Math.floor(d)) {
                    addErr(errors, "progress.value must be an integer from 0 to ${AgentWidgetFormat.PROGRESS_MAX}")
                } else {
                    value = d.toInt()
                }
            }
            WidgetProgressSource.COUNTDOWN -> {
                val rawStart = el.opt("start")
                val rawDate = el.opt("date")
                val pStart = if (rawStart is String) AgentWidgetFormat.parseDate(rawStart) else null
                val pDate = if (rawDate is String) AgentWidgetFormat.parseDate(rawDate) else null
                if (pStart == null) addErr(errors, "progress: start is required as YYYY-MM-DD")
                if (pDate == null) addErr(errors, "progress: date is required as YYYY-MM-DD")
                if (pStart != null && pDate != null) {
                    if (!pStart.isBefore(pDate)) {
                        addErr(errors, "progress: start must be before date")
                    } else {
                        start = pStart.toString()
                        date = pDate.toString()
                    }
                }
            }
            WidgetProgressSource.BATTERY -> Unit
        }
        if (errors.size != before) return null
        return WidgetProgress(source = source, value = value, date = date, start = start, text = text)
    }

    fun toJson(spec: AgentWidgetSpec): JSONObject {
        val root = JSONObject()
        root.put("v", AgentWidgetFormat.SCHEMA_VERSION)
        val title = textJson(spec.title)
        if (title is String) root.put("title", title) else root.put("title", title)
        if (spec.lines.isNotEmpty()) {
            val arr = JSONArray()
            spec.lines.forEach { t ->
                val j = textJson(t)
                if (j is String) arr.put(j) else arr.put(j)
            }
            root.put("lines", arr)
        }
        spec.bigNumber?.let { bn ->
            val o = JSONObject()
            o.put("source", bn.source.id)
            when (bn.source) {
                WidgetNumberSource.STATIC -> o.put("value", bn.value)
                WidgetNumberSource.COUNTDOWN -> o.put("date", bn.date)
                WidgetNumberSource.TEMPLATE -> o.put("text", bn.text)
                else -> Unit
            }
            bn.suffix?.let { o.put("suffix", it) }
            root.put("big_number", o)
        }
        spec.progress?.let { p ->
            val o = JSONObject()
            o.put("source", p.source.id)
            when (p.source) {
                WidgetProgressSource.STATIC -> o.put("value", p.value)
                WidgetProgressSource.COUNTDOWN -> {
                    o.put("date", p.date)
                    o.put("start", p.start)
                }
                WidgetProgressSource.TEMPLATE -> o.put("text", p.text)
                WidgetProgressSource.BATTERY -> Unit
            }
            root.put("progress", o)
        }
        if (spec.buttons.isNotEmpty()) {
            val arr = JSONArray()
            spec.buttons.forEach { b ->
                val o = JSONObject().put("label", b.label)
                o.put("action", b.action)
                WidgetButton.TARGET_KEYS[b.action]?.takeIf { it.isNotEmpty() && (b.action != WidgetButton.EDIT || b.target.isNotEmpty()) }
                    ?.let { o.put(it, b.target) }
                if (b.action == WidgetButton.ADD || b.action == WidgetButton.SET) o.put("value", b.value)
                arr.put(o)
            }
            root.put("buttons", arr)
        }
        if (spec.data.isNotEmpty()) {
            val arr = JSONArray()
            spec.data.forEach { d ->
                val o = JSONObject().put("id", d.id).put("refresh_minutes", d.refreshMinutes)
                arr.put(if (d.calendar != null) o.put("calendar", d.calendar) else o.put("url", d.url))
            }
            root.put("data", arr)
        }
        spec.nextEvent?.let { e ->
            val arr = JSONArray()
            e.items.forEach { arr.put(JSONObject().put("label", it.label).put("at", it.at)) }
            val o = JSONObject().put("items", arr)
            if (e.tz.isNotEmpty()) o.put("tz", e.tz)
            root.put("next_event", o)
        }
        spec.style?.let { s ->
            val o = JSONObject().put("text_size", s.textSize)
            if (s.accent.isNotEmpty()) o.put("accent", s.accent)
            if (s.background.isNotEmpty()) o.put("background", s.background)
            root.put("style", o)
        }
        if (spec.vars.isNotEmpty()) {
            val arr = JSONArray()
            spec.vars.forEach { v ->
                arr.put(
                    JSONObject().put("id", v.id).put("initial", v.initial).put("min", v.min).put("max", v.max)
                        .put("daily", v.daily).put("wrap", v.wrap)
                )
            }
            root.put("vars", arr)
        }
        if (spec.fields.isNotEmpty()) {
            val arr = JSONArray()
            spec.fields.forEach { f ->
                val o = JSONObject().put("id", f.id).put("label", f.label).put("type", f.type)
                if (f.initial.isNotEmpty()) o.put("initial", f.initial)
                if (f.unit.isNotEmpty()) o.put("unit", f.unit)
                if (f.history) o.put("history", true)
                arr.put(o)
            }
            root.put("fields", arr)
        }
        if (spec.calc.isNotEmpty()) {
            val arr = JSONArray()
            spec.calc.forEach { c -> arr.put(JSONObject().put("id", c.id).put("expr", c.expr)) }
            root.put("calc", arr)
        }
        if (spec.items.isNotEmpty()) {
            val arr = JSONArray()
            spec.items.forEach { item ->
                val o = JSONObject().put("id", item.id).put("label", item.label).put("score", item.score)
                if (item.subtitle.isNotEmpty()) o.put("subtitle", item.subtitle)
                if (item.progress.isNotEmpty()) o.put("progress", item.progress)
                if (item.status.isNotEmpty()) o.put("status", item.status)
                arr.put(o)
            }
            root.put("items", arr)
        }
        if (spec.design.isNotEmpty()) root.put("design", JSONObject(spec.design))
        if (spec.compact.isNotEmpty()) root.put("compact", JSONObject(spec.compact))
        return root
    }

    fun toJsonString(spec: AgentWidgetSpec): String = toJson(spec).toString()

    private fun textJson(t: WidgetText): Any {
        if (t.source == WidgetSource.TEXT) return t.value
        val o = JSONObject()
        o.put("source", t.source.id)
        when (t.source) {
            WidgetSource.COUNTDOWN -> o.put("date", t.date)
            else -> Unit
        }
        return o
    }
}

data class WidgetDataSnapshot(
    val batteryPercent: Int = -1,
    val notificationCount: Int = 0,
    val today: LocalDate = LocalDate.of(2026, 1, 1),
    val web: Map<String, Any> = emptyMap(),
    val webAtMs: Long = 0L,
    val webStale: Boolean = false,
    val now: ZonedDateTime = ZonedDateTime.now(),
    val varDefs: List<WidgetVar> = emptyList(),
    val vars: Map<String, Int> = emptyMap(),
    val fields: Map<String, WidgetFieldEntry> = emptyMap(),
    val fieldsConfigured: Boolean = false,
    val calcs: Map<String, String> = emptyMap(),
    val rankedItems: List<ResolvedRankedItem> = emptyList(),
    val extra: Map<String, String> = emptyMap()
)

data class ResolvedWidgetButton(val label: String)

data class ResolvedWidget(
    val title: String,
    val lines: List<String>,
    val bigNumber: String?,
    val progressPercent: Int?,
    val buttons: List<ResolvedWidgetButton>,
    val event: ResolvedEvent? = null,
    val style: WidgetStyle? = null,
    val updatedLabel: String = ""
)

object AgentWidgetResolver {
    fun resolve(spec: AgentWidgetSpec, snapshot: WidgetDataSnapshot): ResolvedWidget {
        val s = WidgetFormulaEvaluator.evaluate(spec, snapshot)
        val title = AgentWidgetFormat.clip(resolveText(spec.title, s), AgentWidgetFormat.MAX_RESOLVED_TITLE_CHARS)
        val lines = spec.lines.take(AgentWidgetFormat.MAX_LINES).map {
            AgentWidgetFormat.clip(resolveText(it, s), AgentWidgetFormat.MAX_RESOLVED_LINE_CHARS)
        }
        val big = spec.bigNumber?.let { resolveBigNumber(it, s) }
        val progress = spec.progress?.let { resolveProgress(it, s) }
        val buttons = spec.buttons.take(AgentWidgetFormat.MAX_BUTTONS).map { ResolvedWidgetButton(it.label) }
        return ResolvedWidget(
            title = title.ifBlank { "—" },
            lines = lines,
            bigNumber = big,
            progressPercent = progress,
            buttons = buttons,
            event = resolveEvent(spec, s),
            style = spec.style,
            updatedLabel = updatedLabel(s)
        )
    }

    fun resolveEvent(spec: AgentWidgetSpec, snapshot: WidgetDataSnapshot): ResolvedEvent? = spec.nextEvent?.let { e ->
        WidgetTimes.next(e.items.map { it.label to WidgetTemplate.renderOrNull(it.at, snapshot) }, e.tz, snapshot.now)
    }

    private fun updatedLabel(s: WidgetDataSnapshot): String {
        if (s.webStale && s.webAtMs <= 0L) return "⚠️ No data"
        val at = if (s.webAtMs > 0L) java.time.Instant.ofEpochMilli(s.webAtMs).atZone(s.now.zone) else s.now
        return (if (s.webStale) "⚠️ " else "🔄 ") + WidgetTimes.display(at.toLocalTime())
    }

    fun resolveText(text: WidgetText, snapshot: WidgetDataSnapshot): String {
        return when (text.source) {
            WidgetSource.TEXT -> AgentWidgetFormat.collapse(WidgetTemplate.render(text.value, snapshot))
            WidgetSource.BATTERY -> {
                val p = snapshot.batteryPercent
                if (p in 0..100) "🔋 $p%" else "🔋 —"
            }
            WidgetSource.DATE -> "📅 ${snapshot.today}"
            WidgetSource.COUNTDOWN -> {
                val target = AgentWidgetFormat.parseDate(text.date)
                if (target == null) {
                    "⏳ —"
                } else {
                    val days = ChronoUnit.DAYS.between(snapshot.today, target)
                    when {
                        days > 0L -> "⏳ ${remainingDaysLabel(days)}"
                        days == 0L -> "⏳ Today"
                        else -> "⏳ ${endedDaysLabel(-days)}"
                    }
                }
            }
            WidgetSource.NOTIFICATION_COUNT -> "🔔 ${notificationsLabel(snapshot.notificationCount)}"
        }
    }

    fun resolveBigNumber(big: WidgetBigNumber, snapshot: WidgetDataSnapshot): String = when (big.source) {
        WidgetNumberSource.BATTERY -> {
            val p = snapshot.batteryPercent
            if (p in 0..100) "$p${big.suffix ?: "%"}" else "—"
        }
        WidgetNumberSource.NOTIFICATION_COUNT -> "${snapshot.notificationCount.coerceAtLeast(0)}${big.suffix ?: ""}"
        WidgetNumberSource.COUNTDOWN -> {
            val target = AgentWidgetFormat.parseDate(big.date)
            if (target == null) {
                "—"
            } else {
                val days = ChronoUnit.DAYS.between(snapshot.today, target).coerceAtLeast(0L)
                "$days${big.suffix ?: if (days == 1L) " day" else " days"}"
            }
        }
        WidgetNumberSource.STATIC -> "${big.value}${big.suffix ?: ""}"
        WidgetNumberSource.TEMPLATE -> WidgetTemplate.renderOrNull(big.text, snapshot)
            ?.let { AgentWidgetFormat.clip(it, 16) + (big.suffix ?: "") } ?: WidgetTemplate.UNKNOWN
    }

    fun resolveProgress(progress: WidgetProgress, snapshot: WidgetDataSnapshot): Int = when (progress.source) {
        WidgetProgressSource.STATIC -> progress.value.coerceIn(0, AgentWidgetFormat.PROGRESS_MAX)
        WidgetProgressSource.TEMPLATE -> WidgetTemplate.renderOrNull(progress.text, snapshot)
            ?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()?.coerceIn(0, AgentWidgetFormat.PROGRESS_MAX) ?: 0
        WidgetProgressSource.BATTERY -> {
            val p = snapshot.batteryPercent
            if (p in 0..100) p else 0
        }
        WidgetProgressSource.COUNTDOWN -> {
            val start = AgentWidgetFormat.parseDate(progress.start)
            val target = AgentWidgetFormat.parseDate(progress.date)
            if (start == null || target == null || !start.isBefore(target)) {
                0
            } else {
                val total = ChronoUnit.DAYS.between(start, target).coerceAtLeast(1L)
                val remain = ChronoUnit.DAYS.between(snapshot.today, target)
                val elapsed = total - remain
                ((elapsed * 100L) / total).toInt().coerceIn(0, AgentWidgetFormat.PROGRESS_MAX)
            }
        }
    }

    fun remainingDaysLabel(days: Long): String = if (days == 1L) "1 day left" else "$days days left"

    fun endedDaysLabel(days: Long): String = if (days == 1L) "Ended 1 day ago" else "Ended $days days ago"

    fun notificationsLabel(count: Int): String = when (val n = count.coerceAtLeast(0)) {
        0 -> "No notifications"
        1 -> "1 notification"
        else -> "$n notifications"
    }
}
