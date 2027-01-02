package com.localskydive.agent.widget

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.localskydive.agent.tools.SkydiveNotificationListener
import java.time.LocalDate

object AgentWidgetData {

    fun readBatteryPercent(appCtx: Context): Int {
        try {
            val bm = appCtx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val cap = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (cap in 0..100) return cap
        } catch (_: Throwable) {
        }
        return try {
            val sticky = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
        } catch (_: Throwable) {
            -1
        }
    }

    fun loadSnapshot(
        appCtx: Context,
        spec: AgentWidgetSpec? = null,
        force: Boolean = false,
        cachedOnly: Boolean = false,
        designId: String = WidgetLibrary.MAIN
    ): WidgetDataSnapshot {
        val web = try {
            WidgetCalendar.addTo(
                appCtx, spec?.data.orEmpty(), WidgetWebData.load(appCtx, spec?.data.orEmpty(), force, cachedOnly)
            )
        } catch (_: Throwable) {
            WidgetWebResult(stale = true)
        }
        val battery = readBatteryPercent(appCtx)
        val notificationCount = try {
            SkydiveNotificationListener.getRecentNotifications(Int.MAX_VALUE).size
        } catch (_: Throwable) {
            0
        }
        val today = LocalDate.now()
        val (fieldValues, fieldsConfigured) = try {
            WidgetStateStore.loadFields(appCtx, designId, spec?.fields.orEmpty(), today)
        } catch (_: Throwable) {
            emptyMap<String, WidgetFieldEntry>() to false
        }
        return WidgetDataSnapshot(
            batteryPercent = battery,
            notificationCount = notificationCount,
            today = today,
            web = web.values,
            webAtMs = web.atMs,
            webStale = web.stale,
            varDefs = spec?.vars.orEmpty(),
            vars = WidgetStateStore.load(appCtx, designId, spec?.vars.orEmpty(), today),
            fields = fieldValues,
            fieldsConfigured = fieldsConfigured
        )
    }
}
