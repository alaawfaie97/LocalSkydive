package com.localskydive.agent.widget

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale

data class WidgetCalendarEvent(val title: String, val start: LocalDateTime, val allDay: Boolean) {
    companion object {
        fun of(title: String, beginMs: Long, allDay: Boolean, zone: ZoneId): WidgetCalendarEvent =
            WidgetCalendarEvent(title, LocalDateTime.ofInstant(Instant.ofEpochMilli(beginMs), if (allDay) ZoneOffset.UTC else zone), allDay)
    }
}

object WidgetCalendar {
    const val MAX_EVENTS = 10
    const val MAX_QUERY_CHARS = 80
    private const val LOOKAHEAD_DAYS = 400L

    private fun normalize(s: String): String = AgentWidgetFormat.collapse(s).lowercase(Locale.ROOT)
        .replace(Regex("[\\u064B-\\u0652\\u0640]"), "")
        .replace(Regex("[أإآ]"), "ا").replace('ة', 'ه').replace('ى', 'ي')

    fun dayMonth(month: Int, day: Int): String =
        "${java.time.Month.of(month).getDisplayName(java.time.format.TextStyle.SHORT, Locale.US)} $day"

    fun matches(title: String, query: String): Boolean = score(title, query) > 0

    private fun score(title: String, query: String): Int {
        val t = normalize(title)
        val options = query.split('|').map { normalize(it) }.filter { it.isNotBlank() }
        if (options.isEmpty()) return 1
        return options.map { it.split(' ') }.filter { words -> words.all { t.contains(it) } }.flatten().distinct().size
    }

    private fun best(events: List<WidgetCalendarEvent>, query: String): List<WidgetCalendarEvent> {
        val scored = events.map { it to score(it.title, query) }.filter { it.second > 0 }
        val top = scored.maxOfOrNull { it.second } ?: return emptyList()
        return scored.filter { it.second == top }.map { it.first }
    }

    fun toJson(events: List<WidgetCalendarEvent>, query: String, now: LocalDateTime): JSONObject {
        val today = now.toLocalDate()
        val upcoming = events.filter { if (it.allDay) !it.start.toLocalDate().isBefore(today) else it.start.isAfter(now) }
        val found = best(upcoming, query)
            .sortedBy { it.start }
            .distinctBy { it.title to it.start }
            .take(MAX_EVENTS)
        val arr = JSONArray()
        for (e in found) {
            val d = e.start.toLocalDate()
            arr.put(
                JSONObject()
                    .put("title", AgentWidgetFormat.clip(AgentWidgetFormat.collapse(e.title), 60))
                    .put("date", d.toString())
                    .put("day_month", WidgetCalendar.dayMonth(d.monthValue, d.dayOfMonth))
                    .put("time", if (e.allDay) "All day" else WidgetTimes.display(e.start.toLocalTime()))
                    .put("start", e.start.truncatedTo(ChronoUnit.MINUTES).let { "$it" })
                    .put("days", ChronoUnit.DAYS.between(today, d))
            )
        }
        return JSONObject().put("count", found.size).put("events", arr)
    }

    fun sample(now: LocalDateTime): JSONObject = toJson(
        (1..MAX_EVENTS).map {
            WidgetCalendarEvent("Sample event $it", now.toLocalDate().plusDays(it * 15L).atTime(LocalTime.of(9 + it, 30)), false)
        },
        "", now
    )

    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun read(ctx: Context, query: String): JSONObject {
        val zone = ZoneId.systemDefault()
        val from = LocalDate.now(zone).minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val to = LocalDate.now(zone).plusDays(LOOKAHEAD_DAYS).atStartOfDay(zone).toInstant().toEpochMilli()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .let { ContentUris.appendId(it, from) }.let { ContentUris.appendId(it, to) }.build()
        val columns = arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY
        )
        val events = ArrayList<WidgetCalendarEvent>()
        ctx.contentResolver.query(uri, columns, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext()) {
                val title = c.getString(0).orEmpty()
                if (title.isNotBlank() && matches(title, query)) {
                    events.add(WidgetCalendarEvent.of(title, c.getLong(1), c.getInt(2) == 1, zone))
                }
            }
        }
        return toJson(events, query, LocalDateTime.now(zone))
    }

    fun addTo(ctx: Context, sources: List<WidgetDataSource>, web: WidgetWebResult): WidgetWebResult {
        var out = web
        for (s in sources) {
            val query = s.calendar ?: continue
            out = try {
                out.copy(values = out.values + (s.id to read(ctx, query)))
            } catch (_: SecurityException) {
                out.copy(stale = true, errors = out.errors + (s.id to "calendar permission not granted"))
            } catch (t: Throwable) {
                out.copy(stale = true, errors = out.errors + (s.id to "could not read the calendar (${t.javaClass.simpleName})"))
            }
        }
        return out
    }
}
