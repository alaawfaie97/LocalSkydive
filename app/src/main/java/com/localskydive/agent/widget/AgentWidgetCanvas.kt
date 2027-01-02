package com.localskydive.agent.widget

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

data class WidgetNode(
    val type: String,
    val children: List<WidgetNode> = emptyList(),
    val weight: Float = 0f,
    val pad: Float = 0f,
    val gap: Float = 0f,
    val radius: Float = 0f,
    val bg: List<Int> = emptyList(),
    val align: String = "",
    val justify: String = "",
    val text: String = "",
    val size: Float = 0f,
    val color: Int? = null,
    val bold: Boolean = false,
    val maxLines: Int = 1,
    val value: String = "",
    val track: Int? = null,
    val thickness: Float = 0f,
    val kind: String = "",
    val from: Int = 0,
    val count: Int = 0,
    val map: Map<String, String> = emptyMap(),
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val path: String = "",
    val whenNext: String = "",
    val activeBg: List<Int> = emptyList(),
    val activeColor: Int? = null,
    val tap: Int = -1,
    val showIf: String = "",
    /** Dynamic color templates such as `{item:0.color}`. */
    val colorExpr: String = "",
    val bgExpr: String = "",
    val points: List<Float> = emptyList()
) {
    val isContainer: Boolean get() = type == "column" || type == "row" || type == "stack"
    val stretches: Boolean get() = isContainer || type == "bar" || type == "chart" || type == "divider"

    fun walk(where: String, visit: (String, WidgetNode) -> Unit) {
        visit(where, this)
        children.forEachIndexed { i, c -> c.walk("$where.children[$i]", visit) }
    }
}

object WidgetDesignParser {
    const val MAX_NODES = 80
    const val MAX_DEPTH = 7
    private const val MAX_PATH_CHARS = 1_500
    private val PATH_REGEX = Regex("""^[MmLlHhVvCcSsQqTtAaZz0-9eE+\-.,\s]+$""")
    private val COLOR = Regex("""^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$""")
    private val TYPES = setOf(
        "column", "row", "stack", "text", "ring", "bar", "chart", "countdown", "divider", "spacer", "circle", "path", "button"
    )
    private val KEYS = setOf(
        "type", "children", "weight", "pad", "gap", "radius", "bg", "align", "justify", "text", "size", "color", "bold",
        "max_lines", "value", "track", "thickness", "kind", "values", "from", "count", "map", "x", "y", "d",
        "when_next", "active_bg", "active_color", "tap", "show_if"
    )

    fun parse(root: JSONObject, where: String, errors: MutableList<String>): WidgetNode? {
        val counter = intArrayOf(0)
        val node = node(root, where, 1, counter, errors)
        if (counter[0] > MAX_NODES) errors.add("$where: too many elements (limit $MAX_NODES)")
        if (node != null) {
            if (!node.isContainer) errors.add("$where: the root must be column, row or stack")
            var clocks = 0
            node.walk(where) { _, n -> if (n.type == "countdown") clocks++ }
            if (clocks > 1) errors.add("$where: only one countdown")
        }
        return node
    }

    fun parseStored(json: String): WidgetNode? = try {
        if (json.isEmpty()) null else parse(JSONObject(json), "design", ArrayList())
    } catch (_: Throwable) {
        null
    }

    fun color(raw: String): Int? {
        if (!COLOR.matches(raw)) return null
        val v = raw.drop(1).toLong(16)
        return (if (raw.length == 7) 0xFF000000L or v else ((v and 0xFF) shl 24) or (v ushr 8)).toInt()
    }

    private fun node(o: JSONObject, where: String, depth: Int, counter: IntArray, errors: MutableList<String>): WidgetNode? {
        if (++counter[0] > MAX_NODES) return null
        if (depth > MAX_DEPTH) {
            errors.add("$where: nesting deeper than $MAX_DEPTH")
            return null
        }
        val type = o.optString("type")
        if (type !in TYPES) {
            errors.add("$where: unknown type “${type.take(16)}” (allowed: ${TYPES.joinToString(" ")})")
            return null
        }
        for (k in o.keys()) if (k !in KEYS) errors.add("$where: unknown field “${k.take(16)}”")

        fun num(key: String, default: Float, range: ClosedFloatingPointRange<Float>): Float {
            if (!o.has(key) || o.isNull(key)) return default
            val v = (o.opt(key) as? Number)?.toFloat()
            if (v == null || v !in range) errors.add("$where.$key must be a number from ${range.start} to ${range.endInclusive}")
            return v?.coerceIn(range.start, range.endInclusive) ?: default
        }
        fun word(key: String, allowed: Set<String>): String {
            val v = o.optString(key, "")
            if (v.isNotEmpty() && v !in allowed) errors.add("$where.$key: ${allowed.joinToString(" or ")}")
            return v
        }
        fun isColorTemplate(raw: String): Boolean =
            raw.startsWith("{") && raw.endsWith("}") && raw.length in 3..WidgetTemplate.MAX_TEMPLATE_CHARS
        fun colors(key: String): List<Int> {
            val raw = when (val v = o.opt(key)) {
                null, JSONObject.NULL -> return emptyList()
                is JSONArray -> (0 until v.length()).map { v.optString(it) }
                else -> {
                    val s = v.toString().trim()
                    if (isColorTemplate(s)) return emptyList()
                    listOf(s)
                }
            }
            val parsed = raw.mapNotNull { color(it) }
            if (parsed.size != raw.size || raw.size !in 1..3) errors.add("$where.$key must be #RRGGBB or #RRGGBBAA, or an array of 2-3 colors for a gradient")
            return parsed.take(3)
        }
        fun colorTemplate(key: String): String =
            (o.opt(key) as? String)?.trim()?.takeIf { isColorTemplate(it) }.orEmpty()

        val kids = ArrayList<WidgetNode>()
        (o.opt("children") as? JSONArray)?.let { arr ->
            for (i in 0 until arr.length()) {
                val child = arr.optJSONObject(i)
                if (child == null) errors.add("$where.children[$i] must be an object")
                else node(child, "$where.children[$i]", depth + 1, counter, errors)?.let { kids.add(it) }
            }
        }
        if (kids.isNotEmpty() && type !in setOf("column", "row", "stack", "ring")) errors.add("$where: “$type” does not accept children")

        val text = AgentWidgetFormat.collapse(o.opt("text") as? String)
        if ((type == "text" || type == "button") && text.isEmpty()) errors.add("$where.text is required")
        if (text.length > WidgetTemplate.MAX_TEMPLATE_CHARS) errors.add("$where.text is too long")
        val value = (if (type == "chart") o.opt("values") else o.opt("value"))?.takeIf { it != JSONObject.NULL }?.toString()?.trim().orEmpty()
        if (type in setOf("ring", "bar", "chart") && value.isEmpty()) {
            errors.add("$where: " + if (type == "chart") "values is required, like {id:path} to an array of numbers" else "value is required (0..100 or a variable)")
        }
        if (value.length > WidgetTemplate.MAX_TEMPLATE_CHARS) errors.add("$where.value is too long")
        if (type == "chart" && value.isNotEmpty() && !value.startsWith("{")) errors.add("$where.values must be a variable {id:path}")
        val path = o.optString("d", "").trim()
        if (type == "path" && (path.length !in 1..MAX_PATH_CHARS || !PATH_REGEX.matches(path) || path[0] !in "Mm")) {
            errors.add("$where.d must be an SVG path on a 100×100 board (up to $MAX_PATH_CHARS characters)")
        }
        val map = HashMap<String, String>()
        o.optJSONObject("map")?.let { m -> for (k in m.keys()) map[k] = AgentWidgetFormat.clip(m.opt(k)?.toString(), 30) }
        val color = colors("color").firstOrNull()
        val showIf = o.optString("show_if", "").trim()
        if (showIf.isNotEmpty() && !WidgetTemplate.isCondition(showIf)) errors.add("$where.show_if must be a condition like {var:page}=1 or {battery}<20")
        if (type == "button" && !o.has("tap")) errors.add("$where.tap is required: the button index in buttons")

        return WidgetNode(
            type = type,
            children = kids,
            weight = num("weight", if (type == "spacer" && !o.has("size")) 1f else 0f, 0f..20f),
            pad = num("pad", 0f, 0f..40f),
            gap = num("gap", 0f, 0f..40f),
            radius = num("radius", 0f, 0f..80f),
            bg = colors("bg"),
            align = word("align", setOf("start", "center", "end")),
            justify = word("justify", setOf("start", "center", "end", "between")),
            text = text,
            size = when (type) {
                "circle" -> num("size", 0.5f, 0.01f..3f)
                "text", "countdown", "button" -> num("size", 14f, 8f..96f)
                "ring" -> num("size", 64f, 20f..200f)
                "chart" -> num("size", 48f, 16f..200f)
                "path" -> num("size", 0f, 0f..200f)
                else -> num("size", 0f, 0f..200f)
            },
            color = color,
            bold = o.optBoolean("bold", false),
            maxLines = num("max_lines", 1f, 1f..4f).toInt(),
            value = value,
            track = colors("track").firstOrNull(),
            thickness = num("thickness", 0f, 0f..30f),
            kind = word("kind", setOf("line", "bars")),
            from = num("from", 0f, 0f..500f).toInt(),
            count = num("count", 0f, 0f..60f).toInt(),
            map = map,
            x = num("x", 0.5f, -1f..2f),
            y = num("y", 0.5f, -1f..2f),
            path = path,
            whenNext = AgentWidgetFormat.collapse(o.optString("when_next", "")),
            activeBg = colors("active_bg"),
            activeColor = colors("active_color").firstOrNull(),
            tap = num("tap", -1f, -1f..(AgentWidgetFormat.MAX_BUTTONS - 1f)).toInt(),
            showIf = showIf,
            colorExpr = colorTemplate("color"),
            bgExpr = colorTemplate("bg")
        )
    }
}

sealed class DrawOp {
    data class Box(val x: Float, val y: Float, val w: Float, val h: Float, val radius: Float, val colors: List<Int>) : DrawOp()
    data class Text(
        val text: String, val x: Float, val y: Float, val w: Float, val h: Float,
        val size: Float, val bold: Boolean, val color: Int, val align: String, val maxLines: Int
    ) : DrawOp()
    data class Ring(val cx: Float, val cy: Float, val r: Float, val stroke: Float, val percent: Float, val color: Int, val track: Int) : DrawOp()
    data class Oval(val cx: Float, val cy: Float, val r: Float, val colors: List<Int>) : DrawOp()
    data class Path(val d: String, val x: Float, val y: Float, val w: Float, val h: Float, val color: Int, val stroke: Float) : DrawOp()
    data class Line(val points: List<Pair<Float, Float>>, val baseline: Float, val stroke: Float, val color: Int) : DrawOp()
    data class Clip(val x: Float, val y: Float, val w: Float, val h: Float, val radius: Float) : DrawOp()
    object Unclip : DrawOp()
    data class Countdown(val x: Float, val y: Float, val w: Float, val h: Float, val size: Float, val color: Int) : DrawOp()
    data class Button(val index: Int, val x: Float, val y: Float, val w: Float, val h: Float) : DrawOp()
}

data class TextBox(val w: Float, val h: Float, val truncated: Boolean)

fun interface WidgetTextMeasurer {
    fun measure(text: String, size: Float, bold: Boolean, maxWidth: Float, maxLines: Int): TextBox
}

data class WidgetLayoutResult(val ops: List<DrawOp>, val scale: Float, val fits: Boolean, val clipped: List<String>)

object WidgetCanvasLayout {
    private const val MAX_SCALE = 1.6f
    private const val MIN_SCALE = 0.45f
    const val WIDGET_RADIUS = 24f

    fun resolve(n: WidgetNode, s: WidgetDataSnapshot): WidgetNode {
        val active = n.whenNext.isNotEmpty() && n.whenNext == s.extra["next_label"]
        return resolve(n, s, if (active) n.activeColor else null, active)
    }

    private fun resolve(n: WidgetNode, s: WidgetDataSnapshot, inherited: Int?, active: Boolean): WidgetNode {
        val rendered = WidgetTemplate.render(n.text, s)
        val dynColor = n.colorExpr.takeIf { it.isNotEmpty() }
            ?.let { WidgetTemplate.renderOrNull(it, s)?.let(WidgetDesignParser::color) }
        val dynBg = n.bgExpr.takeIf { it.isNotEmpty() }
            ?.let { WidgetTemplate.renderOrNull(it, s)?.let(WidgetDesignParser::color)?.let(::listOf) }.orEmpty()
        return n.copy(
            children = n.children.filter { it.showIf.isEmpty() || WidgetTemplate.test(it.showIf, s) }.map {
                val own = it.whenNext.isNotEmpty() && it.whenNext == s.extra["next_label"]
                resolve(it, s, if (own) it.activeColor ?: inherited else inherited, own)
            },
            text = if (n.map.isEmpty()) rendered else n.map[rendered] ?: n.map["*"] ?: rendered,
            value = if (n.type == "chart") "" else WidgetTemplate.renderOrNull(n.value, s).orEmpty(),
            points = if (n.type == "chart") WidgetTemplate.numbers(n.value, s).drop(n.from).let { if (n.count > 0) it.take(n.count) else it.take(60) } else emptyList(),
            bg = if (active && n.activeBg.isNotEmpty()) n.activeBg else dynBg.ifEmpty { n.bg },
            color = inherited ?: dynColor ?: n.color
        )
    }

    fun layout(root: WidgetNode, w: Float, h: Float, palette: WidgetPalette, m: WidgetTextMeasurer): WidgetLayoutResult {
        var scale = MAX_SCALE
        while (true) {
            val pass = Pass(scale, palette, m)
            pass.root(root, w, h)
            if (pass.clipped.isEmpty() && !pass.overflow) return WidgetLayoutResult(pass.ops, scale, true, emptyList())
            if (scale <= MIN_SCALE) return WidgetLayoutResult(pass.ops, scale, false, pass.clipped.distinct())
            scale = max(MIN_SCALE, scale - 0.05f)
        }
    }

    private class Size(val w: Float, val h: Float)

    private class Pass(val k: Float, val palette: WidgetPalette, val m: WidgetTextMeasurer) {
        val ops = ArrayList<DrawOp>()
        val clipped = ArrayList<String>()
        var overflow = false

        fun root(n: WidgetNode, w: Float, h: Float) {
            val bg = n.bg.ifEmpty { listOf(palette.background) }
            val base = if (n.pad == 0f && n.type != "stack") n.copy(pad = 14f) else n
            ops.add(DrawOp.Clip(0f, 0f, w, h, WIDGET_RADIUS))
            place(base.copy(bg = bg, radius = 0f, justify = n.justify.ifEmpty { "between" }), 0f, 0f, w, h, "start")
            ops.add(DrawOp.Unclip)
        }

        private fun accent(n: WidgetNode) = n.color ?: palette.accent
        private fun ringStroke(n: WidgetNode) = (if (n.thickness > 0f) n.thickness else n.size * 0.11f) * k

        private fun textBox(n: WidgetNode, maxW: Float): TextBox = m.measure(n.text, n.size * k, n.bold, max(1f, maxW), n.maxLines)

        private fun natural(n: WidgetNode, maxW: Float): Size {
            val p = n.pad * k
            val inner = max(1f, maxW - 2 * p)
            val gaps = n.gap * k * max(0, n.children.size - 1)
            return when (n.type) {
                "column" -> {
                    val s = n.children.map { natural(it, inner) }
                    Size((s.maxOfOrNull { it.w } ?: 0f) + 2 * p, s.sumOf { it.h.toDouble() }.toFloat() + gaps + 2 * p)
                }
                "row" -> {
                    val widths = rowWidths(n, inner)
                    val hs = n.children.mapIndexed { i, c -> natural(c, widths[i]).h }
                    Size((if (n.children.any { it.weight > 0f }) inner else widths.sum() + gaps) + 2 * p, (hs.maxOrNull() ?: 0f) + 2 * p)
                }
                "stack" -> {
                    val s = n.children.map { natural(it, inner) }
                    Size((s.maxOfOrNull { it.w } ?: 0f) + 2 * p, (s.maxOfOrNull { it.h } ?: 0f) + 2 * p)
                }
                "text" -> textBox(n, inner).let { Size(it.w + 2 * p, it.h + 2 * p) }
                "button" -> textBox(n, inner).let { Size(it.w + 24 * k, it.h + 14 * k) }
                "countdown" -> m.measure("88:88:88", n.size * k, true, 10_000f, 1).let { Size(it.w + 2 * k, it.h) }
                "ring" -> Size(n.size * k, n.size * k)
                "bar" -> Size(24 * k, (if (n.thickness > 0f) n.thickness else 8f) * k)
                "chart" -> Size(40 * k, n.size * k)
                "divider" -> Size(1f, max(1f, n.thickness * k))
                "spacer" -> Size(n.size * k, n.size * k)
                "path" -> Size(n.size * k, n.size * k)
                else -> Size(0f, 0f)
            }
        }

        private fun rowWidths(n: WidgetNode, inner: Float): List<Float> {
            val gaps = n.gap * k * max(0, n.children.size - 1)
            val fixed = n.children.map { if (it.weight > 0f) 0f else natural(it, inner).w }
            val left = max(0f, inner - gaps - fixed.sum())
            val total = n.children.sumOf { it.weight.toDouble() }.toFloat()
            return n.children.mapIndexed { i, c -> if (c.weight > 0f) left * c.weight / total else fixed[i] }
        }

        private fun box(n: WidgetNode, x: Float, y: Float, w: Float, h: Float) {
            if (n.bg.isNotEmpty()) ops.add(DrawOp.Box(x, y, w, h, min(n.radius * k, min(w, h) / 2), n.bg))
        }

        private fun alignX(align: String, x: Float, space: Float, w: Float) = when (align) {
            "center" -> x + (space - w) / 2
            "end" -> x + space - w
            else -> x
        }

        private fun alignY(justify: String, y: Float, space: Float, h: Float) = when (justify) {
            "start" -> y
            "end" -> y + space - h
            else -> y + (space - h) / 2
        }

        private fun place(n: WidgetNode, x: Float, y: Float, w: Float, h: Float, inheritedAlign: String) {
            val p = n.pad * k
            val ix = x + p
            val iy = y + p
            val iw = w - 2 * p
            val ih = h - 2 * p
            val align = n.align.ifEmpty { inheritedAlign }
            if (n.tap >= 0) ops.add(DrawOp.Button(n.tap, x, y, w, h))
            when (n.type) {
                "column" -> {
                    box(n, x, y, w, h)
                    column(n, ix, iy, iw, ih, align)
                }
                "row" -> {
                    box(n, x, y, w, h)
                    row(n, ix, iy, iw, ih, align)
                }
                "stack" -> {
                    box(n, x, y, w, h)
                    ops.add(DrawOp.Clip(x, y, w, h, n.radius * k))
                    overlay(n.children, ix, iy, iw, ih, "center", if (n.pad == 0f) min(w, h) * 0.07f else 0f)
                    ops.add(DrawOp.Unclip)
                }
                "ring" -> {
                    val stroke = ringStroke(n)
                    val d = min(n.size * k, min(w, h))
                    if (d < n.size * k - 0.5f) overflow = true
                    val cx = x + w / 2
                    val cy = y + h / 2
                    val color = accent(n)
                    ops.add(
                        DrawOp.Ring(cx, cy, (d - stroke) / 2, stroke, percent(n), color, n.track ?: ((color and 0xFFFFFF) or (0x33 shl 24)))
                    )
                    val side = (d - 2 * stroke) * 0.86f
                    overlay(n.children, cx - side / 2, cy - side / 2, side, side, "center")
                }
                "bar" -> {
                    val color = accent(n)
                    ops.add(DrawOp.Box(x, y, w, h, h / 2, listOf(n.track ?: ((color and 0xFFFFFF) or (0x33 shl 24)))))
                    val fw = w * percent(n) / 100f
                    if (fw > 0f) ops.add(DrawOp.Box(x, y, max(fw, min(h, w)), h, h / 2, if (n.bg.isNotEmpty()) n.bg else listOf(color)))
                }
                "chart" -> chart(n, x, y, w, h)
                "divider" -> ops.add(DrawOp.Box(x, y, w, h, 0f, listOf(n.color ?: ((palette.primary and 0xFFFFFF) or (0x33 shl 24)))))
                "circle" -> ops.add(DrawOp.Oval(x + w * n.x, y + h * n.y, min(w, h) * n.size / 2, n.bg.ifEmpty { listOf(accent(n)) }))
                "path" -> ops.add(DrawOp.Path(n.path, x, y, w, h, accent(n), n.thickness * k))
                "countdown" -> ops.add(DrawOp.Countdown(x, y, w, h, n.size * k, accent(n)))
                "button" -> {
                    val bg = n.bg.ifEmpty { listOf(palette.accent) }
                    ops.add(DrawOp.Box(x, y, w, h, if (n.radius > 0f) min(n.radius * k, h / 2) else h / 2, bg))
                    val t = textBox(n, w - 8 * k)
                    if (t.truncated) clipped.add(n.text)
                    ops.add(DrawOp.Text(n.text, x + 4 * k, y + (h - t.h) / 2, w - 8 * k, t.h, n.size * k, n.bold, n.color ?: WidgetPalette.textOn(bg[0]), "center", 1))
                }
                "text" -> {
                    box(n, x, y, w, h)
                    val t = textBox(n, iw)
                    if (t.truncated || t.h > ih + 1f) clipped.add(n.text)
                    ops.add(
                        DrawOp.Text(n.text, ix, iy + (ih - t.h) / 2, iw, t.h, n.size * k, n.bold, n.color ?: palette.primary, align.ifEmpty { "start" }, n.maxLines)
                    )
                }
            }
        }

        private fun column(n: WidgetNode, x: Float, y: Float, w: Float, h: Float, align: String) {
            val sizes = n.children.map { natural(it, w) }
            val used = sizes.sumOf { it.h.toDouble() }.toFloat() + n.gap * k * max(0, n.children.size - 1)
            val left = h - used
            if (left < -0.5f) overflow = true
            val total = n.children.sumOf { it.weight.toDouble() }.toFloat()
            var cy = y
            var extra = 0f
            if (total == 0f && left > 0f) when (n.justify.ifEmpty { "center" }) {
                "center" -> cy += left / 2
                "end" -> cy += left
                "between" -> if (n.children.size > 1) extra = left / (n.children.size - 1) else cy += left / 2
            }
            n.children.forEachIndexed { i, c ->
                val ch = sizes[i].h + if (total > 0f) max(0f, left) * c.weight / total else 0f
                if (sizes[i].w > w + 0.5f) overflow = true
                val cw = if (c.stretches) w else min(w, sizes[i].w)
                place(c, alignX(align, x, w, cw), cy, cw, ch, align)
                cy += ch + n.gap * k + extra
            }
        }

        private fun row(n: WidgetNode, x: Float, y: Float, w: Float, h: Float, align: String) {
            val widths = rowWidths(n, w)
            val used = widths.sum() + n.gap * k * max(0, n.children.size - 1)
            val left = w - used
            if (left < -0.5f) overflow = true
            var left0 = x
            var extra = 0f
            if (left > 0f) when (n.justify.ifEmpty { "start" }) {
                "center" -> left0 += left / 2
                "end" -> left0 += left
                "between" -> if (n.children.size > 1) extra = left / (n.children.size - 1)
            }
            n.children.forEachIndexed { i, c ->
                val s = natural(c, widths[i])
                if (c.weight > 0f && s.w > widths[i] + 0.5f) overflow = true
                val ch = if (c.isContainer || c.type == "chart") h else min(h, s.h)
                place(c, left0, y + (h - ch) / 2, widths[i], ch, if (c.type == "column" || c.type == "row") "" else align)
                left0 += widths[i] + n.gap * k + extra
            }
        }

        private fun overlay(children: List<WidgetNode>, x: Float, y: Float, w: Float, h: Float, align: String, inset: Float = 0f) {
            for (c in children) {
                if (c.isContainer || c.type == "circle" || (c.type == "path" && c.size == 0f)) {
                    place(c, x, y, w, h, if (c.type == "stack") "center" else "")
                    continue
                }
                val iw = w - 2 * inset
                val ih = h - 2 * inset
                val s = natural(c, iw)
                if (s.h > ih + 0.5f || s.w > iw + 0.5f) overflow = true
                val cw = if (c.stretches) iw else min(iw, s.w)
                place(c, alignX(c.align.ifEmpty { align }, x + inset, iw, cw), alignY(c.justify, y + inset, ih, s.h), cw, s.h, align)
            }
        }

        private fun percent(n: WidgetNode): Float = n.value.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 100f) ?: 0f

        private fun chart(n: WidgetNode, x: Float, y: Float, w: Float, h: Float) {
            val v = n.points
            if (v.size < 2) return
            val lo = v.min()
            val span = (v.max() - lo).takeIf { it > 0f } ?: 1f
            val color = accent(n)
            val stroke = (if (n.thickness > 0f) n.thickness else 2.5f) * k
            if (n.kind == "bars") {
                val slot = w / v.size
                v.forEachIndexed { i, value ->
                    val bh = h * (0.12f + 0.88f * (value - lo) / span)
                    ops.add(DrawOp.Box(x + slot * (i + 0.16f), y + h - bh, slot * 0.68f, bh, slot * 0.25f, n.bg.ifEmpty { listOf(color) }))
                }
            } else {
                val top = y + stroke
                val usable = h - 2 * stroke
                ops.add(DrawOp.Line(v.mapIndexed { i, value -> (x + w * i / (v.size - 1)) to (top + usable * (1 - (value - lo) / span)) }, y + h, stroke, color))
            }
        }
    }
}

object WidgetDesigns {
    fun isCompact(w: Float, h: Float): Boolean = w < 210f || h < 105f

    fun pick(spec: AgentWidgetSpec, resolved: ResolvedWidget, snapshot: WidgetDataSnapshot, w: Float, h: Float): WidgetNode {
        val compact = isCompact(w, h)
        val own = WidgetDesignParser.parseStored(if (compact && spec.compact.isNotEmpty()) spec.compact else spec.design)
        return if (own != null && (!compact || spec.compact.isNotEmpty())) {
            val enriched = WidgetFormulaEvaluator.evaluate(spec, snapshot)
            WidgetCanvasLayout.resolve(own, withExtras(enriched, resolved))
        } else if (compact) defaultCompact(resolved) else defaultFull(resolved)
    }

    fun withExtras(s: WidgetDataSnapshot, r: ResolvedWidget): WidgetDataSnapshot = s.copy(
        extra = buildMap {
            put("title", r.title)
            put("updated", r.updatedLabel)
            r.bigNumber?.let { put("big", it) }
            r.lines.forEachIndexed { i, l -> put("line${i + 1}", l) }
            r.event?.let { e ->
                put("next_label", e.label)
                put("next_time", e.timeText)
                put("next_progress", e.percentAt(s.now.toInstant().toEpochMilli()).toString())
            }
        }
    )

    private fun gradient(r: ResolvedWidget): List<Int> {
        val bg = WidgetPalette.of(r.style).background
        return listOf(WidgetPalette.mix(bg, WidgetPalette.of(r.style).accent, 0.18f), bg)
    }

    private fun text(t: String, size: Float, bold: Boolean = false, color: Int? = null, lines: Int = 1) =
        WidgetNode("text", text = t, size = size, bold = bold, color = color, maxLines = lines)

    private fun buttons(r: ResolvedWidget) =
        r.buttons.mapIndexed { i, b -> WidgetNode("button", text = b.label, size = 12f, bold = true, tap = i, weight = 1f) }

    private fun defaultFull(r: ResolvedWidget): WidgetNode {
        val p = WidgetPalette.of(r.style)
        val kids = ArrayList<WidgetNode>()
        kids.add(text(r.title, 15f, true))
        r.event?.let { e ->
            kids.add(
                WidgetNode(
                    "row", gap = 10f, pad = 10f, radius = 18f, bg = listOf((p.accent and 0xFFFFFF) or (0x26 shl 24)),
                    children = listOf(
                        WidgetNode("column", weight = 1f, children = listOf(text(e.label, 22f, true), text(e.timeText, 13f, color = p.secondary))),
                        WidgetNode("countdown", size = 24f, color = p.accent)
                    )
                )
            )
        }
        r.bigNumber?.let { kids.add(text(it, if (r.event == null) 42f else 24f, true, p.accent)) }
        r.progressPercent?.let { kids.add(WidgetNode("bar", value = "$it", color = p.accent)) }
        if (r.lines.isNotEmpty()) kids.add(WidgetNode("column", gap = 4f, children = r.lines.map { text(it, 13f, color = p.secondary) }))
        buttons(r).chunked(4).forEach { kids.add(WidgetNode("row", gap = 6f, children = it)) }
        return WidgetNode("column", gap = 6f, pad = 14f, bg = gradient(r), children = kids)
    }

    private fun defaultCompact(r: ResolvedWidget): WidgetNode {
        val p = WidgetPalette.of(r.style)
        val kids = when {
            r.event != null -> listOf(text(r.event.label, 16f, true), WidgetNode("countdown", size = 22f, color = p.accent))
            r.bigNumber != null -> listOf(text(r.title, 12f, color = p.secondary), text(r.bigNumber, 30f, true, p.accent))
            else -> listOf(text(r.title, 15f, true)) + r.lines.take(1).map { text(it, 12f, color = p.secondary) }
        }
        return WidgetNode("column", gap = 2f, pad = 10f, align = "center", justify = "center", bg = gradient(r), children = kids)
    }

    val FULL_SIZES = listOf(330f to 170f, 330f to 330f)
    val COMPACT_SIZES = listOf(160f to 160f, 160f to 75f)

    fun visualProblems(spec: AgentWidgetSpec, resolved: ResolvedWidget, snapshot: WidgetDataSnapshot, m: WidgetTextMeasurer): List<String> {
        val out = LinkedHashSet<String>()
        val palette = WidgetPalette.of(spec.style)
        fun check(name: String, json: String, sizes: List<Pair<Float, Float>>) {
            if (json.isEmpty()) return
            val base = WidgetFormulaEvaluator.evaluate(spec, snapshot)
            val extra = ArrayList<WidgetDataSnapshot>()
            if (spec.items.isNotEmpty() && json.contains("{items:all_green}")) {
                val allGreen = base.rankedItems.isNotEmpty() && base.rankedItems.all { it.status == "green" }
                val targetStatus = if (allGreen) "red" else "green"
                val targetColor = WidgetFormulaEvaluator.statusColor(targetStatus)
                extra.add(base.copy(rankedItems = base.rankedItems.map { it.copy(status = targetStatus, color = targetColor) }))
            }
            val states = listOf(base) + extra + spec.vars.filter { json.contains("{var:${it.id}}") && json.contains("show_if") }
                .flatMap { v -> (v.min..minOf(v.max, v.min + 5)).map { base.copy(vars = base.vars + (v.id to it)) } }
            for ((w, h) in sizes) for (state in states) {
                val r = WidgetCanvasLayout.layout(pick(spec, resolved, state, w, h), w, h, palette, m)
                val at = "$name at ${w.toInt()}×${h.toInt()}"
                coveredText(r.ops, m)?.let { out.add("$at: a decorative circle overlaps the text “${AgentWidgetFormat.clip(it, 20)}” — move it away or make it transparent") }
                if (!r.fits) {
                    out.add("$at: the content does not fit" + (r.clipped.firstOrNull()?.let { " (cut off: “${AgentWidgetFormat.clip(it, 24)}”)" } ?: "") + " — use fewer or smaller elements")
                } else {
                    r.ops.filterIsInstance<DrawOp.Text>().filter { it.size < 9.5f }.minByOrNull { it.size }
                        ?.let { out.add("$at: the text “${AgentWidgetFormat.clip(it.text, 20)}” is too small (${it.size.toInt()}) — the content is crowded") }
                }
            }
            WidgetDesignParser.parseStored(json)?.let { contrast(it, name, palette.background, palette, out) }
        }
        check("design", spec.design, FULL_SIZES)
        check("compact", spec.compact, COMPACT_SIZES)
        return out.take(6)
    }

    private fun coveredText(ops: List<DrawOp>, m: WidgetTextMeasurer): String? {
        val circles = ops.filterIsInstance<DrawOp.Oval>().filter { WidgetPalette.average(it.colors) ushr 24 > 0x80 }
        return ops.filterIsInstance<DrawOp.Text>().firstOrNull { t ->
            val w = min(t.w, m.measure(t.text, t.size, t.bold, t.w, t.maxLines).w)
            val left = when (t.align) {
                "center" -> t.x + (t.w - w) / 2
                "end" -> t.x + t.w - w
                else -> t.x
            }
            circles.any { c ->
                val dx = c.cx - c.cx.coerceIn(left, left + w)
                val dy = c.cy - c.cy.coerceIn(t.y, t.y + t.h)
                val reach = c.r - 2f
                reach > 0 && dx * dx + dy * dy < reach * reach && WidgetPalette.contrast(WidgetPalette.average(c.colors), t.color) < 2.0
            }
        }?.text
    }

    private fun contrast(n: WidgetNode, where: String, under: Int, palette: WidgetPalette, out: MutableSet<String>) {
        val bg = if (n.bg.isEmpty() || n.type == "bar") under else WidgetPalette.over(WidgetPalette.average(n.bg), under)
        if (n.type == "text" || n.type == "countdown") {
            val color = WidgetPalette.over(n.color ?: if (n.type == "text") palette.primary else palette.accent, bg)
            if (WidgetPalette.contrast(color, bg) < 2.6) out.add("$where: the text color is too close to its background — increase the contrast")
        }
        n.children.forEachIndexed { i, c -> contrast(c, "$where.children[$i]", bg, palette, out) }
    }
}
