package com.localskydive.agent.ui

import com.localskydive.agent.R

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.localskydive.agent.safety.HandoffReason
import kotlinx.coroutines.CompletableDeferred

class HandoffActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
            HandoffBridge.ACTION_HANDOFF_RESUME -> HandoffBridge.resolve(true)
            HandoffBridge.ACTION_HANDOFF_CANCEL -> HandoffBridge.resolve(false)
        }
    }
}

/**
 * Coordinates smart manual handoff when the agent reaches an OTP, password, or CAPTCHA screen:
 * pauses execution, keeps the underlying app unobstructed, and shows both a notification and a
 * non-focus-stealing floating pill so the user can finish the sensitive step and tap "تابع".
 */
object HandoffBridge {
    const val ACTION_HANDOFF_RESUME = "com.localskydive.agent.ACTION_HANDOFF_RESUME"
    const val ACTION_HANDOFF_CANCEL = "com.localskydive.agent.ACTION_HANDOFF_CANCEL"
    private const val CHANNEL_ID = "local_skydive_handoff"
    private const val NOTIF_ID = 2002

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingDeferred: CompletableDeferred<Boolean>? = null
    private var overlayBanner: View? = null
    private var overlayWm: WindowManager? = null

    suspend fun requestHandoff(
        context: Context,
        reason: HandoffReason,
        detail: String = ""
    ): Boolean {
        val appCtx = context.applicationContext
        val deferred = CompletableDeferred<Boolean>()
        val previous: CompletableDeferred<Boolean>?
        synchronized(lock) {
            previous = pendingDeferred
            pendingDeferred = deferred
        }
        previous?.complete(false)

        val message = buildString {
            append("🔐 Paused: ${reason.name}")
            if (detail.isNotBlank()) append(" — ${detail.take(80)}")
            append("\nComplete this step manually, then tap \"✅ Done — Resume\".")
        }

        showNotification(appCtx, message)
        showOverlayBanner(appCtx, message)

        return try {
            deferred.await()
        } finally {
            synchronized(lock) {
                if (pendingDeferred === deferred) {
                    pendingDeferred = null
                }
            }
            dismissNotification(appCtx)
            removeOverlayBanner()
        }
    }

    fun resolve(resume: Boolean) {
        val deferred: CompletableDeferred<Boolean>?
        synchronized(lock) {
            deferred = pendingDeferred
            pendingDeferred = null
        }
        deferred?.complete(resume)
        removeOverlayBanner()
    }

    fun cancelActive() {
        resolve(false)
    }

    private fun showNotification(context: Context, message: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "LocalSkydive Manual Handoff",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val resumePi = PendingIntent.getBroadcast(
                context,
                3001,
                Intent(context, HandoffActionReceiver::class.java).apply {
                    action = ACTION_HANDOFF_RESUME
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getBroadcast(
                context,
                3002,
                Intent(context, HandoffActionReceiver::class.java).apply {
                    action = ACTION_HANDOFF_CANCEL
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_skydive)
                .setContentTitle("🔐 Waiting for Manual Action")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_play, "✅ Done — Resume", resumePi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "🛑 Stop", cancelPi)
                .build()
            nm.notify(NOTIF_ID, notif)
        } catch (_: Exception) {
        }
    }

    private fun dismissNotification(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    private fun showOverlayBanner(context: Context, message: String) {
        if (!Settings.canDrawOverlays(context)) return
        mainHandler.post {
            removeOverlayBannerImmediate()
            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = context.resources.displayMetrics.density
                val pad = (12 * density).toInt()

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, pad)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#EE141B29"))
                        cornerRadius = 16 * density
                        setStroke((1.5f * density).toInt(), Color.parseColor("#F59E0B"))
                    }
                    elevation = 12 * density
                }

                val txt = TextView(context).apply {
                    text = message
                    setTextColor(Color.parseColor("#F8FAFC"))
                    textSize = 13f
                }
                root.addView(txt)

                val btnRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (8 * density).toInt(), 0, 0)
                }

                val btnResume = TextView(context).apply {
                    text = "✅ Done — Resume"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#10B981"))
                        cornerRadius = 10 * density
                    }
                    setOnClickListener { resolve(true) }
                }

                val btnStop = TextView(context).apply {
                    text = "🛑 Stop"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#EF4444"))
                        cornerRadius = 10 * density
                    }
                    setOnClickListener { resolve(false) }
                }

                val lpResume = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * density).toInt()
                }
                val lpStop = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                btnRow.addView(btnResume, lpResume)
                btnRow.addView(btnStop, lpStop)
                root.addView(btnRow)

                val params = WindowManager.LayoutParams(
                    (context.resources.displayMetrics.widthPixels * 0.90).toInt(),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = (42 * density).toInt()
                }

                wm.addView(root, params)
                overlayWm = wm
                overlayBanner = root
            } catch (_: Exception) {
            }
        }
    }

    private fun removeOverlayBanner() {
        mainHandler.post { removeOverlayBannerImmediate() }
    }

    private fun removeOverlayBannerImmediate() {
        val view = overlayBanner
        val wm = overlayWm
        overlayBanner = null
        overlayWm = null
        if (view != null && wm != null) {
            try {
                wm.removeView(view)
            } catch (_: Exception) {
            }
        }
    }
}
