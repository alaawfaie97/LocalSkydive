package com.localskydive.agent.widget

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

sealed class WidgetStored {
    data class Spec(val spec: AgentWidgetSpec) : WidgetStored()

    data class Error(val message: String) : WidgetStored()

    object Missing : WidgetStored()
}

object WidgetStoreCodec {
    const val FORMAT_VERSION = 1
    const val KIND_SPEC = "spec"
    const val KIND_ERROR = "error"
    const val MAX_ERROR_CHARS = 200

    const val MSG_UNSET =
        "This widget has no design yet — describe one in the app: Settings → “🧩 Describe-a-Widget”"
    const val MSG_DEFAULT_INVALID = "The widget design is invalid — create it again in “🧩 Describe-a-Widget”"
    const val MSG_CORRUPT = "The widget file is damaged — create it again in “🧩 Describe-a-Widget”"
    const val MSG_BAD_VERSION = "Unsupported widget file version — create it again in “🧩 Describe-a-Widget”"
    const val MSG_BAD_KIND = "The widget file is invalid — create it again"
    const val MSG_MISSING_SPEC = "The widget file has no design — create it again"

    fun cleanError(raw: String?): String {
        val clean = AgentWidgetFormat.collapse(raw)
        if (clean.isEmpty()) return MSG_DEFAULT_INVALID
        if (clean.length <= MAX_ERROR_CHARS) return clean
        return clean.take(MAX_ERROR_CHARS - 1).trimEnd() + "…"
    }

    fun encodeSpec(spec: AgentWidgetSpec): String =
        JSONObject()
            .put("v", FORMAT_VERSION)
            .put("kind", KIND_SPEC)
            .put("spec", AgentWidgetSchema.toJson(spec))
            .toString()

    fun encodeError(message: String?): String =
        JSONObject()
            .put("v", FORMAT_VERSION)
            .put("kind", KIND_ERROR)
            .put("error", cleanError(message))
            .toString()

    fun decode(text: String?): WidgetStored {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return WidgetStored.Missing
        return try {
            val root = JSONObject(raw)
            if (root.optInt("v", 0) != FORMAT_VERSION) return WidgetStored.Error(MSG_BAD_VERSION)
            when (root.optString("kind", "")) {
                KIND_SPEC -> {
                    val specObj = root.optJSONObject("spec")
                    if (specObj == null) {
                        WidgetStored.Error(MSG_MISSING_SPEC)
                    } else {
                        when (val parsed = AgentWidgetSchema.parse(specObj.toString())) {
                            is WidgetSpecResult.Ok -> WidgetStored.Spec(parsed.spec)
                            is WidgetSpecResult.Invalid -> WidgetStored.Error(cleanError(parsed.message))
                        }
                    }
                }
                KIND_ERROR -> WidgetStored.Error(cleanError(root.optString("error", "")))
                else -> WidgetStored.Error(MSG_BAD_KIND)
            }
        } catch (_: Throwable) {
            WidgetStored.Error(MSG_CORRUPT)
        }
    }
}

class WidgetSpecStoreCore(val file: File) {
    private val lock = Any()

    fun load(): WidgetStored = synchronized(lock) {
        val text = try {
            if (file.exists() && file.isFile) file.readText(Charsets.UTF_8) else ""
        } catch (_: Throwable) {
            return WidgetStored.Error("Could not read the widget file — create it again in “🧩 Describe-a-Widget”")
        }
        WidgetStoreCodec.decode(text)
    }

    fun saveSpec(spec: AgentWidgetSpec): Boolean = synchronized(lock) {
        val encoded = try {
            WidgetStoreCodec.encodeSpec(spec)
        } catch (_: Throwable) {
            return false
        }
        writeAtomic(encoded)
    }

    fun saveError(message: String?): Boolean = synchronized(lock) {
        writeAtomic(WidgetStoreCodec.encodeError(message))
    }

    private fun writeAtomic(text: String): Boolean = try {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
        true
    } catch (_: Throwable) {
        false
    }
}

object WidgetSpecStore {
    const val DIR_NAME = "widgets"
    const val FILE_NAME = "agent_widget.json"

    private val lock = Any()
    private val ioExec: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "skydive-widget-spec").apply { isDaemon = true }
    }
    private var coreRef: WidgetSpecStoreCore? = null

    fun file(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)

    fun file(context: Context): File =
        file(context.applicationContext?.filesDir ?: context.filesDir)

    fun core(context: Context): WidgetSpecStoreCore = synchronized(lock) {
        coreRef ?: WidgetSpecStoreCore(file(context)).also { coreRef = it }
    }

    fun loadNow(context: Context): WidgetStored = try {
        core(context).load()
    } catch (_: Throwable) {
        WidgetStored.Error(WidgetStoreCodec.MSG_CORRUPT)
    }

    fun saveSpecNow(context: Context, spec: AgentWidgetSpec): Boolean = try {
        core(context).saveSpec(spec)
    } catch (_: Throwable) {
        false
    }

    fun saveErrorNow(context: Context, message: String?): Boolean = try {
        core(context).saveError(message)
    } catch (_: Throwable) {
        false
    }

    fun loadAsync(context: Context, onDone: (WidgetStored) -> Unit) {
        val appCtx = context.applicationContext ?: context
        ioExec.execute {
            val stored = loadNow(appCtx)
            onDone(stored)
        }
    }
}
