package com.localskydive.agent.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AgentWidgetButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = try {
            intent?.action
        } catch (_: Throwable) {
            null
        }
        if (action == AgentWidgetProvider.ACTION_REFRESH || action == AgentWidgetProvider.ACTION_TICK) {
            val tapped = action == AgentWidgetProvider.ACTION_REFRESH
            val refresh = try {
                goAsync()
            } catch (_: Throwable) {
                null
            }
            val widgetId = intent?.getIntExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, 0) ?: 0
            val ids = if (tapped && widgetId != 0) intArrayOf(widgetId) else AgentWidgetProvider.ids(appCtx)
            AgentWidgetProvider.refresh(appCtx, ids, force = tapped, showBusy = tapped) {
                try {
                    refresh?.finish()
                } catch (_: Throwable) {
                }
            }
            return
        }
        if (action == AgentWidgetProvider.ACTION_PINNED) {
            val widgetId = intent?.getIntExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, 0) ?: 0
            val designId = intent?.getStringExtra(AgentWidgetProvider.EXTRA_DESIGN_ID)
            if (widgetId == 0 || designId == null) return
            val pinned = try {
                goAsync()
            } catch (_: Throwable) {
                null
            }
            AgentWidgetRuntime.refreshIds(appCtx, intArrayOf(widgetId), bindTo = designId) {
                try {
                    pinned?.finish()
                } catch (_: Throwable) {
                }
            }
            return
        }
        if (action == AgentWidgetProvider.ACTION_TAP) {
            val index = intent?.getIntExtra(AgentWidgetProvider.EXTRA_INDEX, -1) ?: -1
            val tapLabel = intent?.getStringExtra(AgentWidgetProvider.EXTRA_BUTTON_LABEL)
            val tap = try {
                goAsync()
            } catch (_: Throwable) {
                null
            }
            AgentWidgetRuntime.handleTap(appCtx, intent?.getIntExtra(AgentWidgetProvider.EXTRA_WIDGET_ID, 0) ?: 0, index, tapLabel) {
                try {
                    tap?.finish()
                } catch (_: Throwable) {
                }
            }
            return
        }
    }
}
