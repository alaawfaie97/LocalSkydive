package com.localskydive.agent.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.localskydive.agent.MainActivity
import com.localskydive.agent.R
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.overlay.FloatingOverlayService
import com.localskydive.agent.tile.SkydiveTileService

/**
 * Home Screen Widget inspired by Joyride's StartWidget.
 * Single tap starts/stops the LocalSkydive floating overlay directly from the home screen,
 * hides safely during active agent screen automation, and supports launcher pin requests.
 */
class SkydiveWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val active = isOverlayOrAgentActive()
        val hideForRun = isAgentRunning()
        val views = buildViews(context, active = active, hideWidget = hideForRun)
        for (widgetId in appWidgetIds) {
            try {
                appWidgetManager.updateAppWidget(widgetId, views)
            } catch (_: RuntimeException) {
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_TOGGLE_OVERLAY) {
            if (isAgentRunning()) {
                AgentOrchestrator.stopImmediately()
                refreshAll(context, active = FloatingOverlayService.isRunning, hideWhileAgentRunning = false)
                SkydiveTileService.requestSync(context)
                return
            }
            if (!Settings.canDrawOverlays(context)) {
                launchMainActivity(context)
                return
            }
            if (FloatingOverlayService.isRunning) {
                context.stopService(Intent(context, FloatingOverlayService::class.java))
                refreshAll(context, active = false)
                SkydiveTileService.requestSync(context)
            } else {
                val started = try {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, FloatingOverlayService::class.java)
                    )
                    true
                } catch (_: Throwable) {
                    false
                }
                if (started) {
                    refreshAll(context, active = true)
                    SkydiveTileService.requestSync(context)
                } else {
                    launchMainActivity(context)
                }
            }
        }
    }

    private fun launchMainActivity(context: Context) {
        try {
            val launch = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(launch)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION_TOGGLE_OVERLAY = "com.localskydive.agent.ACTION_TOGGLE_OVERLAY"

        /** Returns true if the current default launcher supports pinning this widget. */
        fun isPinSupported(context: Context): Boolean {
            return try {
                AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported
            } catch (_: RuntimeException) {
                false
            }
        }

        /** Requests the launcher to pin this widget to the home screen. */
        fun requestPin(context: Context): Boolean {
            return try {
                val manager = AppWidgetManager.getInstance(context)
                if (!manager.isRequestPinAppWidgetSupported) return false
                manager.requestPinAppWidget(
                    ComponentName(context, SkydiveWidgetProvider::class.java),
                    null,
                    null
                )
            } catch (_: RuntimeException) {
                false
            }
        }

        /** Refreshes all placed instances of this widget without crashing on launcher errors. */
        fun refreshAll(
            context: Context,
            active: Boolean = isOverlayOrAgentActive(),
            hideWhileAgentRunning: Boolean = isAgentRunning()
        ) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val provider = ComponentName(context, SkydiveWidgetProvider::class.java)
                val ids = manager.getAppWidgetIds(provider)
                if (ids.isEmpty()) return
                manager.updateAppWidget(ids, buildViews(context, active = active, hideWidget = hideWhileAgentRunning))
            } catch (_: RuntimeException) {
                // Launcher issues must never interrupt starting or stopping the assistant.
            }
        }

        private fun isAgentRunning(): Boolean = try {
            AgentOrchestrator.state.value.isRunning
        } catch (_: Throwable) {
            false
        }

        private fun isOverlayOrAgentActive(): Boolean = FloatingOverlayService.isRunning || isAgentRunning()

        private fun buildViews(
            context: Context,
            active: Boolean,
            hideWidget: Boolean
        ): RemoteViews {
            val tap = if (hideWidget) null else togglePendingIntent(context)
            return RemoteViews(context.packageName, R.layout.widget_skydive).apply {
                setViewVisibility(R.id.widgetRoot, if (hideWidget) View.INVISIBLE else View.VISIBLE)
                setInt(
                    R.id.widgetRoot,
                    "setBackgroundResource",
                    if (active) R.drawable.bg_btn_danger else R.drawable.bg_pill_dark
                )
                setFloat(R.id.widgetRoot, "setAlpha", if (active) 0.94f else 1.0f)
                setContentDescription(
                    R.id.widgetRoot,
                    when {
                        hideWidget -> null
                        active -> "Stop LocalSkydive"
                        else -> "Start LocalSkydive"
                    }
                )
                setOnClickPendingIntent(R.id.widgetRoot, tap)
            }
        }

        private fun togglePendingIntent(context: Context): PendingIntent {
            val toggleIntent = Intent(context, SkydiveWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_OVERLAY
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
