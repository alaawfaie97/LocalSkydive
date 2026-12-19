package com.localskydive.agent.tools

import android.app.Notification
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.localskydive.agent.memory.SkillMemoryStore
import com.localskydive.agent.safety.PromptInjectionSanitizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CachedNotification(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val timestamp: Long
)

/**
 * Captures recent device notifications for personal-context awareness (OmniBot / Sanna / DroidPod style)
 * while sanitizing untrusted notification text against indirect prompt injection and masking OTP codes.
 */
class SkydiveNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName?.trim().orEmpty()
        if (pkg.isBlank() || pkg == packageName) return

        val extras = sbn.notification?.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawBody = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()

        if (rawTitle.isBlank() && rawBody.isBlank()) return

        val appLabel = try {
            val pm = applicationContext.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }

        val cleanTitle = PromptInjectionSanitizer.sanitizeScreenText(rawTitle, true).text.take(80)
        val sanitizedBody = PromptInjectionSanitizer.sanitizeScreenText(rawBody, true).text.take(220)
        val finalBody = maskOtpIfSensitive("$cleanTitle $sanitizedBody", sanitizedBody)

        val item = CachedNotification(
            packageName = pkg,
            appLabel = appLabel,
            title = cleanTitle,
            text = finalBody,
            timestamp = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
        synchronized(bufferLock) {
            buffer.removeAll {
                it.packageName == item.packageName && it.title == item.title && it.text == item.text
            }
            buffer.add(0, item)
            while (buffer.size > MAX_CACHED) {
                buffer.removeAt(buffer.size - 1)
            }
        }
    }

    companion object {
        private const val MAX_CACHED = 30
        private val bufferLock = Any()
        private val buffer = mutableListOf<CachedNotification>()

        @Volatile
        private var listenerConnected: Boolean = false

        private val otpNotifHints = listOf(
            "otp", "verification code", "verify code", "passcode", "one-time", "2fa",
            "رمز التحقق", "كود التفعيل", "رمز التاكيد", "كود التحقق", "الرقم السري"
        ).map { SkillMemoryStore.normalizeArabicLite(it) }

        fun isConnected(): Boolean = listenerConnected

        fun isEnabledInSettings(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ).orEmpty()
                enabled.contains(context.packageName)
            } catch (_: Exception) {
                false
            }
        }

        fun getRecentNotifications(limit: Int = 15, filterPkg: String = ""): List<CachedNotification> {
            val q = filterPkg.trim().lowercase()
            return synchronized(bufferLock) {
                buffer.filter { item ->
                    q.isBlank() ||
                        item.packageName.lowercase().contains(q) ||
                        item.appLabel.lowercase().contains(q)
                }.take(limit.coerceIn(1, MAX_CACHED))
            }
        }

        fun formatForAgent(limit: Int = 12, filterPkg: String = ""): String {
            val items = getRecentNotifications(limit, filterPkg)
            if (items.isEmpty()) return "لا توجد إشعارات حديثة مخزّنة بعد."
            val fmt = SimpleDateFormat("HH:mm", Locale.US)
            return items.joinToString("\n") { n ->
                val ts = fmt.format(Date(n.timestamp))
                "- [$ts] ${n.appLabel} (${n.packageName}): ${n.title} — ${n.text}"
            }
        }

        private fun maskOtpIfSensitive(combined: String, body: String): String {
            val lite = SkillMemoryStore.normalizeArabicLite(combined.lowercase())
            return if (otpNotifHints.any { lite.contains(it) }) {
                body.replace(Regex("""\b\d{4,8}\b"""), "[OTP محمي]")
            } else {
                body
            }
        }
    }
}
