package com.localskydive.agent.auth

import com.localskydive.agent.R

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Freedive Phase 6 — تسجيل الدخول عبر المتصفح (OAuth Loopback على 127.0.0.1).
 *
 * مستوحى من `BrowserSignIn.kt` (SignInService + BrowserSignIn) في LarryWg/freedive (MIT) وأُعيد تكييفه
 * داخل `com.localskydive.agent.auth`: مستمع مؤقت على `127.0.0.1` بمنفذ عشوائي يستقبل callback واحداً
 * مرتبطاً بـ`state` (PKCE S256)، مع إلغاء فوري وإيقاف تلقائي عبر shortService. لا يُطبع أي توكن/مفتاح
 * ولا يُعاد أي عنوان URL أو رمز داخل صفحة الاستجابة.
 */
internal const val CALLBACK_PATH = "/auth/callback"
internal const val OAUTH_DEFAULT_TIMEOUT_MS = 140_000L
private const val MAX_REQUEST_LINE = 8192
private const val DENIED_PAGE_MESSAGE = "Sign-in was not completed — you can return to LocalSkydive and close this page."

/** رمز التفويض المستلم من المتصفح (+ client_id الصادر من المزود إن وُجد). */
internal data class OAuthCode(val code: String, val client: String?)

/** نتيجة تحليل طلب الـcallback القادم من المتصفح. */
internal sealed class OAuthCallbackOutcome {
    data class Code(val code: String, val client: String?) : OAuthCallbackOutcome()
    data class Denied(val error: String = "", val description: String = "") : OAuthCallbackOutcome()
    object Invalid : OAuthCallbackOutcome()
}

/**
 * Kotlin نقي — يحلل سطر طلب HTTP الأول من المتصفح:
 * `GET <route>?state=…&code=…[&client_id=…][&error=…] HTTP/1.1`.
 * - `state` يجب أن يطابق الحالة المتوقعة؛
 * - منفذ OpenRouter ذو المسار الفريد يسمح برفض `access_denied` بلا `state` (تكتبه OpenRouter)؛
 * - أي طلب غير صالح → [OAuthCallbackOutcome.Invalid] (يُتجاهل ويستمر الاستماع).
 */
internal fun parseLoginCallback(
    requestLine: String,
    state: String,
    route: String = CALLBACK_PATH
): OAuthCallbackOutcome {
    try {
        if (!requestLine.startsWith("GET ")) return OAuthCallbackOutcome.Invalid
        val path = requestLine.removePrefix("GET ").substringBefore(' ')
        if (requestLine != "GET $path HTTP/1.1") return OAuthCallbackOutcome.Invalid
        if (path.isEmpty() || '#' in path) return OAuthCallbackOutcome.Invalid
        if (path.substringBefore('?') != route) return OAuthCallbackOutcome.Invalid
        if (route != CALLBACK_PATH && path == route) return OAuthCallbackOutcome.Invalid
        if ('?' !in path) return OAuthCallbackOutcome.Invalid
        val params = mutableMapOf<String, String>()
        for (pair in path.substringAfter('?').split('&')) {
            val name = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            if (params.put(name, value) != null) return OAuthCallbackOutcome.Invalid
        }
        // OpenRouter omits state on denial. Only its one-time URL may cancel without state.
        if (route != CALLBACK_PATH && "state" !in params && "code" !in params && params["error"] == "access_denied") {
            return OAuthCallbackOutcome.Denied(
                error = "access_denied",
                description = params["error_description"].orEmpty().trim().take(160)
            )
        }
        if (params["state"] != state) return OAuthCallbackOutcome.Invalid
        if ("error" in params) {
            return OAuthCallbackOutcome.Denied(
                error = params["error"].orEmpty().trim().take(64),
                description = params["error_description"].orEmpty().trim().take(160)
            )
        }
        val code = params["code"] ?: return OAuthCallbackOutcome.Invalid
        if (code.length !in 1..4096 || code.any { it !in '!'..'~' }) return OAuthCallbackOutcome.Invalid
        val client = params["client_id"]
        if (client != null && !Regex("[A-Za-z0-9_-]{1,256}").matches(client)) return OAuthCallbackOutcome.Invalid
        return OAuthCallbackOutcome.Code(code, client)
    } catch (_: Exception) {
        return OAuthCallbackOutcome.Invalid
    }
}

/** أدوات PKCE/تشفير مشتركة بين ChatGPT OAuth و OpenRouter OAuth (Kotlin نقي). */
internal object OAuthPkce {
    private val random = SecureRandom()

    fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun randomToken(bytes: Int = 32): String = base64Url(ByteArray(bytes).also { random.nextBytes(it) })

    /** S256: base64url(SHA-256(verifier)) */
    fun challenge(verifier: String): String =
        base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun form(params: List<Pair<String, String>>): String =
        params.joinToString("&") { (name, value) -> "$name=" + URLEncoder.encode(value, "UTF-8") }

    fun isVisibleSecret(value: String?, maxLen: Int = 4096): Boolean =
        value != null && value.length in 1..maxLen && value.all { it in '!'..'~' }
}

internal enum class OAuthLoopbackOutcome { CODE, DENIED, TIMEOUT, CANCELLED, ERROR }

internal data class OAuthLoopbackResult(
    val outcome: OAuthLoopbackOutcome,
    val code: OAuthCode? = null,
    val error: String = ""
)

/**
 * مستمع loopback خفيف على `127.0.0.1` يستقبل callback واحداً فقط ثم يغلق.
 * الإلغاء الفوري (`close()`) يحرّر `accept()` فوراً ويُرجع [OAuthLoopbackOutcome.CANCELLED].
 */
internal class OAuthLoopbackListener(val route: String = CALLBACK_PATH) : Closeable {
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))

    @Volatile
    private var closed = false

    val callbackUrl: String = "http://127.0.0.1:${socket.localPort}$route"
    val isClosed: Boolean get() = closed

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    fun await(state: String, message: String, timeoutMs: Long = OAUTH_DEFAULT_TIMEOUT_MS): OAuthLoopbackResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        while (!closed) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) return OAuthLoopbackResult(OAuthLoopbackOutcome.TIMEOUT)
            try {
                socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } catch (_: Exception) {
                return OAuthLoopbackResult(if (closed) OAuthLoopbackOutcome.CANCELLED else OAuthLoopbackOutcome.ERROR)
            }
            val peer = try {
                socket.accept()
            } catch (_: SocketTimeoutException) {
                return OAuthLoopbackResult(OAuthLoopbackOutcome.TIMEOUT)
            } catch (_: IOException) {
                return OAuthLoopbackResult(if (closed) OAuthLoopbackOutcome.CANCELLED else OAuthLoopbackOutcome.ERROR)
            }
            val result: OAuthLoopbackResult? = try {
                peer.use { conn ->
                    try {
                        conn.soTimeout = 1500
                    } catch (_: IOException) {
                    }
                    val input = conn.getInputStream().buffered()
                    val line = StringBuilder()
                    var invalid = false
                    while (line.length < MAX_REQUEST_LINE) {
                        if (closed) return OAuthLoopbackResult(OAuthLoopbackOutcome.CANCELLED)
                        val value = input.read()
                        if (value == -1 || value == 13) break
                        if (value !in 32..126) {
                            invalid = true
                            break
                        }
                        line.append(value.toChar())
                    }
                    if (invalid || line.length >= MAX_REQUEST_LINE) {
                        writeHttp(conn, 400, "Invalid request")
                        null
                    } else {
                        when (val parsed = parseLoginCallback(line.toString(), state, route)) {
                            is OAuthCallbackOutcome.Code -> {
                                writeHttp(conn, 200, message)
                                OAuthLoopbackResult(OAuthLoopbackOutcome.CODE, OAuthCode(parsed.code, parsed.client))
                            }
                            is OAuthCallbackOutcome.Denied -> {
                                writeHttp(conn, 200, DENIED_PAGE_MESSAGE)
                                val detail = listOf(parsed.error, parsed.description)
                                    .filter { it.isNotBlank() }
                                    .joinToString(": ")
                                OAuthLoopbackResult(OAuthLoopbackOutcome.DENIED, error = detail)
                            }
                            OAuthCallbackOutcome.Invalid -> {
                                writeHttp(conn, 400, "Invalid request")
                                null
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                null
            }
            if (result != null) return result
        }
        return OAuthLoopbackResult(OAuthLoopbackOutcome.CANCELLED)
    }

    private fun writeHttp(peer: java.net.Socket, code: Int, message: String) {
        try {
            val body = message.toByteArray(Charsets.UTF_8)
            val status = if (code == 200) "200 OK" else "$code Bad Request"
            val headers = "HTTP/1.1 $status\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Cache-Control: no-store\r\n" +
                "Referrer-Policy: no-referrer\r\n" +
                "Connection: close\r\n" +
                "Content-Length: ${body.size}\r\n\r\n"
            val out = peer.getOutputStream()
            out.write(headers.toByteArray(Charsets.UTF_8) + body)
            out.flush()
        } catch (_: IOException) {
            // The browser may close as soon as the user returns.
        } catch (_: Exception) {
        }
    }
}

/**
 * خدمة أمامية قصيرة (`foregroundServiceType="shortService"`, API 34+) تحمي الاستماع المؤقت على
 * `127.0.0.1` أثناء وجود المتصفح في المقدمة (قد يجمّد أندرويد التطبيق الخلفي). تحمل المستمع
 * الحالي ثابتاً واحداً (جلسة تسجيل دخول واحدة في كل مرة) وتُلغى فوراً عبر [cancel].
 */
class OAuthLoopbackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureListener(intent?.getStringExtra(EXTRA_ROUTE) ?: CALLBACK_PATH)
        val notification = buildNotification()
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notification)
            } catch (_: Exception) {
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        cancel()
        stopSelf()
    }

    override fun onDestroy() {
        synchronized(lock) {
            listener?.close()
            listener = null
        }
        super.onDestroy()
    }

    private fun ensureListener(route: String) {
        synchronized(lock) {
            if (listener == null) {
                listener = try {
                    OAuthLoopbackListener(route)
                } catch (_: Exception) {
                    null
                }
            }
            readyLatch?.countDown()
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Browser Sign-In", NotificationManager.IMPORTANCE_LOW)
            nm?.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LocalSkydive — Browser Sign-In")
            .setContentText("Finish signing in in your browser, then return to the app (tap Cancel to abort).")
            .setSmallIcon(R.drawable.ic_stat_skydive)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 1037
        private const val CHANNEL_ID = "model_login"
        private const val EXTRA_ROUTE = "route"
        private val lock = Any()

        @Volatile
        private var listener: OAuthLoopbackListener? = null
        private var readyLatch: CountDownLatch? = null

        /** يشغّل الخدمة الأمامية ويبدأ الاستماع على 127.0.0.1 بمسار [route] (جلسة واحدة). */
        fun start(context: Context, route: String = CALLBACK_PATH): Boolean {
            synchronized(lock) {
                try {
                    listener?.close()
                } catch (_: Exception) {
                }
                listener = null
                readyLatch = CountDownLatch(1)
            }
            return try {
                val app = context.applicationContext
                val intent = Intent(app, OAuthLoopbackService::class.java).putExtra(EXTRA_ROUTE, route)
                ContextCompat.startForegroundService(app, intent)
                true
            } catch (_: Exception) {
                synchronized(lock) {
                    readyLatch?.countDown()
                    readyLatch = null
                }
                false
            }
        }

        /** ينتظر جاهزية المستمع ويعيد رابط الـcallback (أو null عند التعذّر). */
        suspend fun awaitCallbackUrl(timeoutMs: Long = 4000L): String? = withContext(Dispatchers.IO) {
            val latch = synchronized(lock) { readyLatch } ?: return@withContext null
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return@withContext null
            }
            synchronized(lock) { listener?.callbackUrl }
        }

        internal suspend fun awaitCallback(
            state: String,
            message: String,
            timeoutMs: Long = OAUTH_DEFAULT_TIMEOUT_MS
        ): OAuthLoopbackResult = withContext(Dispatchers.IO) {
            val active = synchronized(lock) { listener }
                ?: return@withContext OAuthLoopbackResult(OAuthLoopbackOutcome.ERROR, error = "Sign-in listener is not ready")
            active.await(state, message, timeoutMs)
        }

        /** إلغاء فوري: يغلق المقبس ويحرّر أي انتظار حالاً. */
        fun cancel() {
            val active = synchronized(lock) { listener }
            active?.close()
        }

        fun isListening(): Boolean = synchronized(lock) { listener?.isClosed == false }

        fun stop(context: Context) {
            cancel()
            try {
                context.applicationContext.stopService(Intent(context.applicationContext, OAuthLoopbackService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
