package com.localskydive.agent.widget

import android.content.Context
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.LocalDate
import java.util.concurrent.TimeUnit

data class WidgetWebResult(
    val values: Map<String, Any> = emptyMap(),
    val atMs: Long = 0L,
    val stale: Boolean = false,
    val errors: Map<String, String> = emptyMap()
)

object WidgetWebData {
    private const val CACHE_FILE = "web_cache.json"
    private const val KEEP_MS = 7 * 24 * 3_600_000L
    private const val MAX_BODY_BYTES = 256 * 1024L

    private const val MIN_FORCE_INTERVAL_MS = 20_000L

    private val lock = Any()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .callTimeout(8, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val all = Dns.SYSTEM.lookup(hostname)
                    if (all.isEmpty() || all.any { !WidgetUrlPolicy.isPublicAddress(it) }) {
                        throw UnknownHostException("not a public address")
                    }
                    return all
                }
            })
            .addNetworkInterceptor { chain ->
                if (!WidgetUrlPolicy.isAllowed(chain.request().url)) throw IOException("redirect to an address that is not allowed")
                chain.proceed(chain.request())
            }
            .build()
    }

    fun probe(sources: List<WidgetDataSource>): WidgetWebResult {
        val values = HashMap<String, Any>()
        val errors = HashMap<String, String>()
        for (s in sources.filter { it.calendar == null }) {
            try {
                values[s.id] = parse(download(WidgetUrlPolicy.resolve(s.url, LocalDate.now())))
            } catch (t: Throwable) {
                errors[s.id] = describe(t)
            }
        }
        return WidgetWebResult(values, System.currentTimeMillis(), errors.isNotEmpty(), errors)
    }

    fun load(appCtx: Context, all: List<WidgetDataSource>, force: Boolean, cachedOnly: Boolean = false): WidgetWebResult {
        val sources = all.filter { it.calendar == null }
        if (sources.isEmpty()) return WidgetWebResult()
        synchronized(lock) {
            val file = File(WidgetSpecStore.file(appCtx).parentFile, CACHE_FILE)
            val old = try {
                JSONObject(file.readText(Charsets.UTF_8))
            } catch (_: Throwable) {
                JSONObject()
            }
            val next = JSONObject()
            for (k in old.keys()) {
                old.optJSONObject(k)?.takeIf { System.currentTimeMillis() - it.optLong("at") < KEEP_MS }?.let { next.put(k, it) }
            }
            val values = HashMap<String, Any>()
            val errors = HashMap<String, String>()
            var oldest = Long.MAX_VALUE
            var changed = false
            for (s in sources) {
                val url = WidgetUrlPolicy.resolve(s.url, LocalDate.now())
                var entry = old.optJSONObject(s.url)
                val age = System.currentTimeMillis() - (entry?.optLong("at") ?: 0L)
                val maxAge = if (force) MIN_FORCE_INTERVAL_MS else s.refreshMinutes * 60_000L - 30_000L
                if (!cachedOnly && (entry == null || entry.optString("url") != url || age !in 0 until maxAge)) {
                    try {
                        val body = download(url)
                        parse(body)
                        entry = JSONObject().put("url", url).put("at", System.currentTimeMillis()).put("body", body)
                        changed = true
                    } catch (t: Throwable) {
                        errors[s.id] = describe(t)
                    }
                }
                if (entry == null) continue
                next.put(s.url, entry)
                WidgetJsonPath.parse(entry.optString("body"))?.let {
                    values[s.id] = it
                    oldest = minOf(oldest, entry.optLong("at"))
                }
            }
            if (changed) save(file, next)
            return WidgetWebResult(values, if (oldest == Long.MAX_VALUE) 0L else oldest, errors.isNotEmpty(), errors)
        }
    }

    private fun parse(body: String): Any = WidgetJsonPath.parse(body) ?: throw IOException("the response is not JSON")

    private fun download(url: String): String {
        val request = Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", "AndroidWidget/1.0").build()
        client.newCall(request).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
            val source = res.body?.source() ?: throw IOException("empty response")
            if (source.request(MAX_BODY_BYTES + 1)) throw IOException("the response is larger than ${MAX_BODY_BYTES / 1024}KB")
            return source.buffer.readUtf8()
        }
    }

    private fun describe(t: Throwable): String = when (t) {
        is UnknownHostException -> "could not reach the site"
        is IOException -> AgentWidgetFormat.clip(t.message ?: t.javaClass.simpleName, 80)
        else -> t.javaClass.simpleName
    }

    private fun save(file: File, json: JSONObject) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (_: Throwable) {
        }
    }
}
