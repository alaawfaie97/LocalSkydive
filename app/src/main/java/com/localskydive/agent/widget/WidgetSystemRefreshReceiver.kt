package com.localskydive.agent.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Refreshes Describe-a-Widget instances and re-arms their next tick alarm after reboot,
 * app updates, time/timezone changes, and midnight date changes.
 */
class WidgetSystemRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return
        val appCtx = context?.applicationContext ?: return
        val pending = try {
            goAsync()
        } catch (_: Throwable) {
            null
        }
        val done = AtomicBoolean(false)
        fun finishOnce() {
            if (done.compareAndSet(false, true)) {
                try {
                    pending?.finish()
                } catch (_: Throwable) {
                }
            }
        }
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED
        val timeoutSeconds = if (isBoot) 4L else 6L
        val cachedOnly = action != Intent.ACTION_DATE_CHANGED
        Thread({
            try {
                val latch = CountDownLatch(1)
                AgentWidgetProvider.refreshAll(
                    appCtx,
                    cachedOnly = cachedOnly,
                    onDone = { latch.countDown() }
                )
                latch.await(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: Throwable) {
            } finally {
                finishOnce()
            }
        }, "skydive-widget-sys-refresh").apply { isDaemon = true }.start()
    }

    companion object {
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_DATE_CHANGED
        )
    }
}
