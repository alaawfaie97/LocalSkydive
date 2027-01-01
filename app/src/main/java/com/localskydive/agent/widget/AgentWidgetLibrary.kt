package com.localskydive.agent.widget

import android.content.Context
import org.json.JSONObject
import java.io.File

data class WidgetDesign(val id: String, val spec: AgentWidgetSpec)

class WidgetLibrary(private val dir: File) {
    private val lock = Any()
    private val legacy = WidgetSpecStoreCore(File(dir, WidgetSpecStore.FILE_NAME))
    private val bindingsFile = File(dir, "bindings.json")

    private fun core(id: String): WidgetSpecStoreCore =
        if (id == MAIN) legacy else WidgetSpecStoreCore(File(File(dir, "designs"), "$id.json"))

    private fun ids(): List<String> {
        val saved = File(dir, "designs").listFiles().orEmpty()
            .map { it.name }.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }
            .filter { ID_REGEX.matches(it) }.sortedByDescending { it.drop(1).toLong() }
        return if (legacy.file.exists()) saved + MAIN else saved
    }

    fun list(): List<WidgetDesign> = synchronized(lock) {
        ids().mapNotNull { id -> (core(id).load() as? WidgetStored.Spec)?.let { WidgetDesign(id, it.spec) } }
    }

    fun add(spec: AgentWidgetSpec, nowMs: Long): String? = synchronized(lock) {
        var n = nowMs
        while (core("d$n").file.exists()) n++
        "d$n".takeIf { core(it).saveSpec(spec) }
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        (id == MAIN || ID_REGEX.matches(id)) && core(id).file.delete()
    }

    private fun bindings(): JSONObject = try {
        JSONObject(bindingsFile.readText(Charsets.UTF_8))
    } catch (_: Throwable) {
        JSONObject()
    }

    private fun save(o: JSONObject) {
        dir.mkdirs()
        val tmp = File(dir, "bindings.json.tmp")
        tmp.writeText(o.toString(), Charsets.UTF_8)
        bindingsFile.delete()
        tmp.renameTo(bindingsFile)
    }

    fun bind(widgetId: Int, designId: String) = synchronized(lock) { save(bindings().put("$widgetId", designId)) }

    fun unbind(widgetIds: IntArray) = synchronized(lock) {
        val o = bindings()
        widgetIds.forEach { o.remove("$it") }
        save(o)
    }

    fun adopt(widgetIds: IntArray) = synchronized(lock) {
        val o = bindings()
        val free = widgetIds.filter { !o.has("$it") }
        if (free.isNotEmpty()) list().firstOrNull()?.let { newest ->
            free.forEach { o.put("$it", newest.id) }
            save(o)
        }
    }

    fun designOf(widgetId: Int): String? = synchronized(lock) { bindings().optString("$widgetId").ifEmpty { null } }

    fun load(designId: String?): WidgetStored = synchronized(lock) {
        if (designId == null) return WidgetStored.Missing
        core(designId).load().let { if (it == WidgetStored.Missing) WidgetStored.Error(MSG_DELETED) else it }
    }

    companion object {
        const val MAIN = "main"
        const val MSG_DELETED = "This widget's design was deleted. Long-press it → Settings to pick another design, or remove it"
        private val ID_REGEX = Regex("""^d\d{1,18}$""")
    }
}

object WidgetLibraryStore {
    @Volatile
    private var ref: WidgetLibrary? = null

    fun get(context: Context): WidgetLibrary = ref ?: synchronized(this) {
        ref ?: WidgetLibrary(WidgetSpecStore.file(context).parentFile!!).also { ref = it }
    }
}
