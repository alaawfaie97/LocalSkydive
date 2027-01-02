package com.localskydive.agent.widget

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

data class WidgetVar(
    val id: String,
    val initial: Int = 0,
    val min: Int = 0,
    val max: Int = 999_999,
    val daily: Boolean = false,
    val wrap: Boolean = false
) {
    fun percent(value: Int): Int =
        if (max <= min) 0 else ((value - min).toLong() * 100 / (max - min)).toInt().coerceIn(0, 100)

    fun after(current: Int, button: WidgetButton): Int = when (button.action) {
        WidgetButton.ADD -> {
            val next = current.toLong() + button.value
            when {
                next in min..max -> next.toInt()
                wrap -> (min + Math.floorMod(next - min, max.toLong() - min + 1)).toInt()
                else -> next.coerceIn(min.toLong(), max.toLong()).toInt()
            }
        }
        WidgetButton.SET -> button.value.coerceIn(min, max)
        WidgetButton.TOGGLE -> if (current == min) max else min
        else -> current
    }

    companion object {
        const val MAX_VARS = 12
    }
}

object WidgetStateStore {
    private val lock = Any()
    private fun file(ctx: Context) = File(WidgetSpecStore.file(ctx).parentFile, "state.json")

    private fun read(ctx: Context): JSONObject = try {
        JSONObject(file(ctx).readText(Charsets.UTF_8))
    } catch (_: Throwable) {
        JSONObject()
    }

    private fun key(designId: String, v: WidgetVar) = if (designId == WidgetLibrary.MAIN) v.id else "$designId/${v.id}"

    private fun value(root: JSONObject, key: String, v: WidgetVar, today: LocalDate): Int {
        val o = root.optJSONObject(key) ?: return v.initial
        if (v.daily && o.optString("day") != today.toString()) return v.initial
        return o.optInt("v", v.initial).coerceIn(v.min, v.max)
    }

    fun load(ctx: Context, designId: String, vars: List<WidgetVar>, today: LocalDate): Map<String, Int> {
        if (vars.isEmpty()) return emptyMap()
        val root = synchronized(lock) { read(ctx) }
        return vars.associate { it.id to value(root, key(designId, it), it, today) }
    }

    fun tap(ctx: Context, designId: String, v: WidgetVar, button: WidgetButton): Boolean = synchronized(lock) {
        try {
            val today = LocalDate.now()
            val root = read(ctx)
            val key = key(designId, v)
            root.put(key, JSONObject().put("v", v.after(value(root, key, v, today), button)).put("day", today.toString()))
            val f = file(ctx)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            tmp.renameTo(f)
        } catch (_: Throwable) {
            false
        }
    }

    private fun fieldsCore(ctx: Context): WidgetFieldStoreCore =
        WidgetFieldStoreCore(File(WidgetSpecStore.file(ctx).parentFile, "fields.json"))

    fun loadFields(
        ctx: Context,
        designId: String,
        fields: List<WidgetField>,
        today: LocalDate
    ): Pair<Map<String, WidgetFieldEntry>, Boolean> = synchronized(lock) {
        if (fields.isEmpty()) emptyMap<String, WidgetFieldEntry>() to false
        else fieldsCore(ctx).load(designId, fields, today)
    }

    fun saveFields(
        ctx: Context,
        designId: String,
        fields: List<WidgetField>,
        updates: Map<String, String>,
        today: LocalDate,
        prevOverrides: Map<String, Pair<String, String>> = emptyMap()
    ): Boolean = synchronized(lock) {
        fieldsCore(ctx).save(designId, fields, updates, today, prevOverrides)
    }
}
