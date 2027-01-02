package com.localskydive.agent.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.localskydive.agent.R
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class AgentWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        try {
            val appCtx = context.applicationContext ?: context
            if (appWidgetIds.isEmpty()) return
            val pending = goAsync()
            AgentWidgetRuntime.refreshIds(appCtx, appWidgetIds) {
                try {
                    pending?.finish()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle?
    ) {
        try {
            val pending = goAsync()
            AgentWidgetRuntime.refreshIds(context.applicationContext ?: context, intArrayOf(appWidgetId), cachedOnly = true) {
                try {
                    pending?.finish()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        AgentWidgetRuntime.forget(context.applicationContext ?: context, appWidgetIds)
    }

    override fun onDisabled(context: Context) {
        AgentWidgetRuntime.cancelTick(context.applicationContext ?: context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            super.onReceive(context, intent)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.localskydive.agent.ACTION_AGENT_WIDGET_REFRESH"

        const val ACTION_TICK = "com.localskydive.agent.ACTION_AGENT_WIDGET_TICK"

        const val ACTION_TAP = "com.localskydive.agent.ACTION_AGENT_WIDGET_TAP"

        const val ACTION_PINNED = "com.localskydive.agent.ACTION_AGENT_WIDGET_PINNED"
        const val EXTRA_DESIGN_ID = "design_id"
        const val EXTRA_INDEX = "index"
        const val EXTRA_BUTTON_LABEL = "button_label"
        const val EXTRA_WIDGET_ID = "widget_id"

        fun isPinSupported(context: Context): Boolean = try {
            AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported
        } catch (_: RuntimeException) {
            false
        }

        fun requestPin(context: Context, designId: String): Boolean = try {
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported) {
                false
            } else {
                manager.requestPinAppWidget(
                    ComponentName(context, AgentWidgetProvider::class.java),
                    null,
                    PendingIntent.getBroadcast(
                        context,
                        9804,
                        Intent(context, AgentWidgetButtonReceiver::class.java).setAction(ACTION_PINNED)
                            .setData(android.net.Uri.parse("skydive://agent-widget/pin/$designId"))
                            .putExtra(EXTRA_DESIGN_ID, designId),
                        PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    )
                )
            }
        } catch (_: RuntimeException) {
            false
        }

        fun refreshAll(
            context: Context,
            force: Boolean = false,
            showBusy: Boolean = false,
            cachedOnly: Boolean = false,
            onDone: () -> Unit = {}
        ) {
            refresh(context, ids(context), force, showBusy, cachedOnly, onDone)
        }

        fun ids(context: Context): IntArray = try {
            AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, AgentWidgetProvider::class.java)) ?: IntArray(0)
        } catch (_: Throwable) {
            IntArray(0)
        }

        fun refresh(
            context: Context,
            ids: IntArray,
            force: Boolean = false,
            showBusy: Boolean = false,
            cachedOnly: Boolean = false,
            onDone: () -> Unit = {}
        ) {
            val appCtx = context.applicationContext ?: context
            if (showBusy) AgentWidgetRuntime.showBusy(appCtx, ids)
            AgentWidgetRuntime.refreshIds(appCtx, ids, force, cachedOnly, onDone = onDone)
        }
    }
}

object AgentWidgetRuntime {
    private val ioExec: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "skydive-widget").apply { isDaemon = true } }
    }

    private val refreshExec: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "skydive-widget-refresh").apply { isDaemon = true } }
    }

    fun refreshIds(
        appCtx: Context,
        ids: IntArray,
        force: Boolean = false,
        cachedOnly: Boolean = false,
        bindTo: String? = null,
        onDone: () -> Unit = {}
    ) {
        val copy = ids.copyOf()
        if (copy.isEmpty()) {
            onDone()
            return
        }
        try {
            refreshExec.execute {
                try {
                    val library = WidgetLibraryStore.get(appCtx)
                    if (bindTo != null) copy.forEach { library.bind(it, bindTo) }
                    library.adopt(copy)
                    for ((designId, widgets) in copy.groupBy { library.designOf(it) }) {
                        try {
                            val stored = library.load(designId)
                            val spec = (stored as? WidgetStored.Spec)?.spec
                            val snapshot = AgentWidgetData.loadSnapshot(
                                appCtx, spec, force, cachedOnly, designId ?: WidgetLibrary.MAIN
                            )
                            applyUpdates(appCtx, stored, snapshot, widgets.toIntArray())
                            if (spec != null && designId != null) {
                                val at = nextRefresh(spec, snapshot)
                                val planned = ticks[designId]?.takeIf { cachedOnly && it > System.currentTimeMillis() }
                                ticks[designId] = minOf(at, planned ?: at)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    scheduleTick(appCtx, library)
                } catch (_: Throwable) {
                } finally {
                    onDone()
                }
            }
        } catch (_: Throwable) {
            onDone()
        }
    }

    fun showBusy(appCtx: Context, ids: IntArray) {
        if (ids.isEmpty()) return
        try {
            val rv = RemoteViews(appCtx.packageName, R.layout.widget_agent_canvas)
            rv.setTextViewText(R.id.txtWidgetBadge, "⏳")
            rv.setViewVisibility(R.id.txtWidgetBadge, android.view.View.VISIBLE)
            AppWidgetManager.getInstance(appCtx).partiallyUpdateAppWidget(ids, rv)
        } catch (_: Throwable) {
        }
    }

    private fun tickIntent(appCtx: Context): PendingIntent = PendingIntent.getBroadcast(
        appCtx,
        9802,
        Intent(appCtx, AgentWidgetButtonReceiver::class.java).setAction(AgentWidgetProvider.ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private val ticks = HashMap<String, Long>()

    private fun nextRefresh(spec: AgentWidgetSpec, snapshot: WidgetDataSnapshot): Long {
        val now = java.time.ZonedDateTime.now()
        return WidgetTimes.nextRefreshAt(
            spec, AgentWidgetResolver.resolveEvent(spec, snapshot.copy(now = now)), snapshot.webStale, now
        )
    }

    private fun scheduleTick(appCtx: Context, library: WidgetLibrary) {
        val shown = AgentWidgetProvider.ids(appCtx).toList().mapNotNull { library.designOf(it) }.toSet()
        ticks.keys.retainAll(shown)
        for (id in shown - ticks.keys) {
            val spec = (library.load(id) as? WidgetStored.Spec)?.spec ?: continue
            ticks[id] = nextRefresh(spec, AgentWidgetData.loadSnapshot(appCtx, spec, cachedOnly = true, designId = id))
        }
        val at = ticks.values.minOrNull() ?: return cancelTick(appCtx)
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val exact = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        val pi = tickIntent(appCtx)
        if (exact) {
            try {
                am.setExact(AlarmManager.RTC, at, pi)
            } catch (_: SecurityException) {
                am.set(AlarmManager.RTC, at, pi)
            }
        } else {
            am.set(AlarmManager.RTC, at, pi)
        }
    }

    fun forget(appCtx: Context, ids: IntArray) {
        try {
            val copy = ids.copyOf()
            refreshExec.execute {
                try {
                    val library = WidgetLibraryStore.get(appCtx)
                    library.unbind(copy)
                    scheduleTick(appCtx, library)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun cancelTick(appCtx: Context) {
        try {
            (appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(tickIntent(appCtx))
        } catch (_: Throwable) {
        }
    }

    private fun applyUpdates(appCtx: Context, stored: WidgetStored, snapshot: WidgetDataSnapshot, ids: IntArray) {
        val manager = try {
            AppWidgetManager.getInstance(appCtx)
        } catch (_: Throwable) {
            return
        }
        for (id in ids) {
            try {
                val views = AgentWidgetViews.build(appCtx, stored, snapshot, id)
                manager.updateAppWidget(id, views)
            } catch (_: Throwable) {
                try {
                    manager.updateAppWidget(id, AgentWidgetViews.buildError(appCtx, WidgetStoreCodec.MSG_DEFAULT_INVALID))
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun handleTap(appCtx: Context, widgetId: Int, index: Int, label: String?, onDone: () -> Unit) {
        try {
            ioExec.execute {
                var refreshing = false
                try {
                    val library = WidgetLibraryStore.get(appCtx)
                    val designId = library.designOf(widgetId)
                    val spec = (library.load(designId) as? WidgetStored.Spec)?.spec
                    val button = spec?.buttons?.getOrNull(index)?.takeIf { it.label == label }
                    when (button?.action) {
                        WidgetButton.ADD, WidgetButton.SET, WidgetButton.TOGGLE -> {
                            spec.vars.firstOrNull { it.id == button.target }
                                ?.let { WidgetStateStore.tap(appCtx, designId ?: WidgetLibrary.MAIN, it, button) }
                            val same = AgentWidgetProvider.ids(appCtx).filter { library.designOf(it) == designId }.toIntArray()
                            refreshing = true
                            AgentWidgetProvider.refresh(appCtx, same, cachedOnly = true, onDone = onDone)
                        }
                        else -> {
                            refreshing = true
                            AgentWidgetProvider.refreshAll(appCtx, onDone = onDone)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    if (!refreshing) onDone()
                }
            }
        } catch (_: Throwable) {
            onDone()
        }
    }
}
