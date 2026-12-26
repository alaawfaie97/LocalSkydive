package com.localskydive.agent.mcp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** وضع موافقة أداة MCP (4.4): AUTO للأدوات القرائية فقط · ASK_USER للكتابة/الأفعال الخارجية. */
enum class McpApprovalMode(val id: String, val labelAr: String) {
    AUTO("auto", "تلقائي (قراءة فقط)"),
    ASK_USER("ask_user", "اسأل المستخدم");

    companion object {
        fun fromId(raw: String?): McpApprovalMode? =
            values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
    }
}

data class McpServerHealth(
    val reachable: Boolean = false,
    val latencyMs: Long = 0L,
    val toolCount: Int = 0,
    val protocolVersion: String = "",
    val lastError: String = "",
    val checkedAtMs: Long = 0L
)

/** صلاحية أداة واحدة + تجاوز اختياري لوضع الموافقة (null = المشتق من اسم/وصف الأداة). */
data class McpToolPermission(
    val serverId: String,
    val toolName: String,
    val allowed: Boolean = true,
    val approvalOverride: McpApprovalMode? = null
)

/** قالب خادم جاهز في مركز MCP. */
data class McpTemplate(
    val id: String,
    val titleAr: String,
    val url: String,
    val descriptionAr: String,
    val requiresToken: Boolean = false,
    val requiresUrlEdit: Boolean = false
)

/**
 * تصنيف الأدوات القرائية/الكتابية (نقي · JVM-testable):
 *  - أي فعل كتابة/أثر خارجي (create/add/update/delete/send/execute/…) ⇒ ASK_USER (وإن ظهر فعل قراءة أيضاً).
 *  - فعل قراءة صريح فقط (get/list/search/find/read/query/…) ⇒ AUTO.
 *  - غير معروف/اسم بلا فعل واضح ⇒ ASK_USER (الاتجاه الآمن: لا تنفيذ صامت).
 */
object McpApprovalPolicy {

    val WRITE_VERBS: Set<String> = setOf(
        "create", "add", "insert", "update", "edit", "modify", "delete", "remove", "destroy", "drop",
        "send", "post", "put", "patch", "write", "upload", "execute", "exec", "run", "invoke", "call",
        "set", "toggle", "enable", "disable", "start", "stop", "restart", "move", "rename", "archive",
        "merge", "close", "open", "comment", "reply", "publish", "share", "submit", "schedule", "trigger",
        "cancel", "pay", "transfer", "purge", "clear", "reset", "import", "export", "append", "commit",
        "push", "apply", "save", "copy", "clone", "install", "uninstall", "assign", "label", "lock"
    )

    val READ_VERBS: Set<String> = setOf(
        "get", "list", "search", "find", "fetch", "query", "read", "lookup", "describe", "view", "show",
        "browse", "download", "retrieve", "select", "count", "status", "health", "ping", "inspect",
        "preview", "check", "resolve", "explain", "summarize", "stats", "info", "enumerate", "scan",
        "dump", "load", "watch", "monitor", "compare", "diff", "validate", "verify"
    )

    private val SPLIT = Regex("""[^A-Za-z0-9]+""")
    private val CAMEL = Regex("""(?<=[a-z0-9])(?=[A-Z])""")

    /** كلمات اسم الأداة: يفصل snake/kebab/camel ويحوّلها لحروف صغيرة. */
    fun tokens(raw: String): List<String> =
        raw.replace(CAMEL, "_").lowercase(Locale.US)
            .split(SPLIT)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun hasVerb(tokens: List<String>, verbs: Set<String>): Boolean {
        for (t in tokens) {
            if (t in verbs) return true
            // مطابقة بادئة للأفعال المركّبة مثل creates/updated/listing
            val stem = t.removeSuffix("s").removeSuffix("es").removeSuffix("ed").removeSuffix("ing")
            if (stem.length >= 3 && stem in verbs) return true
        }
        return false
    }

    fun approvalModeFor(toolName: String, description: String = ""): McpApprovalMode {
        val nameTokens = tokens(toolName)
        if (hasVerb(nameTokens, WRITE_VERBS)) return McpApprovalMode.ASK_USER
        if (hasVerb(nameTokens, READ_VERBS)) return McpApprovalMode.AUTO
        if (description.isNotBlank()) {
            val descTokens = tokens(description).take(48)
            if (hasVerb(descTokens, WRITE_VERBS)) return McpApprovalMode.ASK_USER
            if (hasVerb(descTokens, READ_VERBS)) return McpApprovalMode.AUTO
        }
        return McpApprovalMode.ASK_USER
    }

    fun isReadOnlyToolName(toolName: String, description: String = ""): Boolean =
        approvalModeFor(toolName, description) == McpApprovalMode.AUTO
}

/**
 * Thinking Brain v3 — Level 2 (4.4): سجل MCP المُدار فوق [ExternalMcpClient].
 *
 * يخزّن في `filesDir/managed_mcp_registry.json`:
 *  - صلاحية allow/deny لكل أداة لكل خادم (+ تجاوز اختياري لوضع الموافقة AUTO/ASK_USER).
 *  - آخر نتيجة فحص صحة لكل خادم (زمن ms · عدد الأدوات · إصدار البروتوكول · آخر خطأ).
 * ويوفّر فحص صحة `probeAndRecord` وقوالب جاهزة (`templates`).
 */
object ManagedMcpRegistry {
    private const val REGISTRY_FILE = "managed_mcp_registry.json"
    private val lock = Any()

    class State(
        val permissions: MutableMap<String, McpToolPermission> = LinkedHashMap(),
        val health: MutableMap<String, McpServerHealth> = LinkedHashMap()
    )

    fun permissionKey(serverId: String, toolName: String): String =
        serverId.trim() + "::" + toolName.trim().lowercase(Locale.US)

    private fun registryFile(context: Context): File = File(context.applicationContext.filesDir, REGISTRY_FILE)

    @Synchronized
    fun load(context: Context): State {
        val state = State()
        val f = registryFile(context)
        if (!f.isFile) return state
        try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            root.optJSONArray("permissions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val serverId = o.optString("server_id", "").trim()
                    val tool = o.optString("tool", "").trim()
                    if (serverId.isEmpty() || tool.isEmpty()) continue
                    val perm = McpToolPermission(
                        serverId = serverId,
                        toolName = tool,
                        allowed = o.optBoolean("allowed", true),
                        approvalOverride = McpApprovalMode.fromId(o.optString("approval", ""))
                    )
                    state.permissions[permissionKey(serverId, tool)] = perm
                }
            }
            root.optJSONObject("health")?.let { h ->
                val keys = h.keys()
                while (keys.hasNext()) {
                    val serverId = keys.next()
                    val o = h.optJSONObject(serverId) ?: continue
                    state.health[serverId] = McpServerHealth(
                        reachable = o.optBoolean("reachable", false),
                        latencyMs = o.optLong("latency_ms", 0L),
                        toolCount = o.optInt("tool_count", 0),
                        protocolVersion = o.optString("protocol", ""),
                        lastError = o.optString("last_error", ""),
                        checkedAtMs = o.optLong("checked_at_ms", 0L)
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return state
    }

    @Synchronized
    fun save(context: Context, state: State) {
        try {
            val root = JSONObject()
            val perms = JSONArray()
            for (p in state.permissions.values) {
                perms.put(
                    JSONObject()
                        .put("server_id", p.serverId)
                        .put("tool", p.toolName)
                        .put("allowed", p.allowed)
                        .put("approval", p.approvalOverride?.id ?: "")
                )
            }
            root.put("permissions", perms)
            val healthObj = JSONObject()
            for ((serverId, h) in state.health) {
                healthObj.put(
                    serverId,
                    JSONObject()
                        .put("reachable", h.reachable)
                        .put("latency_ms", h.latencyMs)
                        .put("tool_count", h.toolCount)
                        .put("protocol", h.protocolVersion)
                        .put("last_error", h.lastError)
                        .put("checked_at_ms", h.checkedAtMs)
                )
            }
            root.put("health", healthObj)
            registryFile(context).writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    /** يحوّل اسم الخادم أو معرّفه إلى معرّف ثابت (id) المطابق في قائمة الخوادم. */
    fun resolveServerId(context: Context, serverNameOrId: String): String {
        val raw = serverNameOrId.trim()
        if (raw.isEmpty()) return raw
        val servers = try {
            ExternalMcpClient.loadServers(context)
        } catch (_: Throwable) {
            emptyList()
        }
        val exact = servers.firstOrNull { it.id == raw }
        if (exact != null) return exact.id
        val byName = servers.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        return byName?.id ?: raw
    }

    fun permissionFor(context: Context, serverNameOrId: String, toolName: String): McpToolPermission? {
        val serverId = resolveServerId(context, serverNameOrId)
        return load(context).permissions[permissionKey(serverId, toolName)]
    }

    /** هل الأداة مفعّلة؟ (افتراضياً نعم — التعطيل صريح من مركز MCP). */
    fun isToolAllowed(context: Context, serverNameOrId: String, toolName: String): Boolean {
        val perm = permissionFor(context, serverNameOrId, toolName) ?: return true
        return perm.allowed
    }

    /** وضع الموافقة الفعّال: تجاوز المستخدم إن وُجد، وإلا التصنيف القرائي/الكتابي التلقائي. */
    fun approvalModeFor(
        context: Context,
        serverNameOrId: String,
        toolName: String,
        description: String = ""
    ): McpApprovalMode {
        val perm = permissionFor(context, serverNameOrId, toolName)
        perm?.approvalOverride?.let { return it }
        val cachedDesc = try {
            ExternalMcpClient.loadCachedTools(context)
                .firstOrNull { it.name.equals(toolName, ignoreCase = true) && (it.serverId == resolveServerId(context, serverNameOrId) || it.serverName.equals(serverNameOrId, ignoreCase = true)) }
                ?.description.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return McpApprovalPolicy.approvalModeFor(toolName, description.ifBlank { cachedDesc })
    }

    fun requiresUserConfirmation(context: Context, serverNameOrId: String, toolName: String, description: String = ""): Boolean =
        approvalModeFor(context, serverNameOrId, toolName, description) == McpApprovalMode.ASK_USER

    fun setToolPermission(
        context: Context,
        serverId: String,
        toolName: String,
        allowed: Boolean? = null,
        approvalOverride: McpApprovalMode? = null,
        clearApprovalOverride: Boolean = false
    ): McpToolPermission {
        val id = resolveServerId(context, serverId)
        val key = permissionKey(id, toolName)
        synchronized(lock) {
            val state = load(context)
            val existing = state.permissions[key]
            val updated = McpToolPermission(
                serverId = id,
                toolName = toolName,
                allowed = allowed ?: existing?.allowed ?: true,
                approvalOverride = if (clearApprovalOverride) null else (approvalOverride ?: existing?.approvalOverride)
            )
            state.permissions[key] = updated
            save(context, state)
            return updated
        }
    }

    /** يزيل كل صلاحيات/صحة خادم محذوف. */
    fun removeServer(context: Context, serverId: String) {
        synchronized(lock) {
            val state = load(context)
            state.permissions.entries.removeAll { it.value.serverId == serverId }
            state.health.remove(serverId)
            save(context, state)
        }
    }

    fun healthFor(context: Context, serverId: String): McpServerHealth? = load(context).health[serverId]

    fun recordHealth(context: Context, serverId: String, health: McpServerHealth) {
        synchronized(lock) {
            val state = load(context)
            state.health[serverId] = health
            save(context, state)
        }
    }

    /** فحص صحة خادم (initialize + tools/list) وتسجيل النتيجة (زمن ms · عدد الأدوات · إصدار البروتوكول · آخر خطأ). */
    suspend fun probeAndRecord(context: Context, server: ExternalMcpServer): McpServerHealth {
        val result = ExternalMcpClient.probeServer(server)
        val health = McpServerHealth(
            reachable = result.ok,
            latencyMs = result.latencyMs,
            toolCount = result.toolCount,
            protocolVersion = result.protocolVersion,
            lastError = result.error,
            checkedAtMs = System.currentTimeMillis()
        )
        recordHealth(context, server.id, health)
        return health
    }

    /** قوالب جاهزة بلصقة واحدة في مركز MCP. */
    fun templates(): List<McpTemplate> = listOf(
        McpTemplate(
            id = "custom_http",
            titleAr = "HTTP/SSE مخصّص",
            url = "",
            descriptionAr = "أي خادم MCP يدعم Streamable HTTP أو SSE — الصق الرابط الكامل مع مساره (مثال: https://host/mcp).",
            requiresToken = true,
            requiresUrlEdit = true
        ),
        McpTemplate(
            id = "localhost_bridge",
            titleAr = "جسر Localhost / Tailscale",
            url = "http://127.0.0.1:8765/mcp",
            descriptionAr = "جسر محلي على الجهاز/الحاسوب (Localhost) أو عبر Tailscale (استبدل 127.0.0.1 بعنوان 100.x.y.z من tailscale ip).",
            requiresToken = true,
            requiresUrlEdit = true
        ),
        McpTemplate(
            id = "github",
            titleAr = "GitHub MCP",
            url = "https://api.githubcopilot.com/mcp/",
            descriptionAr = "خادم GitHub الرسمي (Streamable HTTP) — يحتاج Personal Access Token بصلاحيات القراءة/الكتابة المطلوبة.",
            requiresToken = true
        ),
        McpTemplate(
            id = "notion",
            titleAr = "Notion MCP",
            url = "https://mcp.notion.com/mcp",
            descriptionAr = "خادم Notion MCP (Streamable HTTP) — يحتاج Integration Token/تفويض OAuth.",
            requiresToken = true
        ),
        McpTemplate(
            id = "google_sheets",
            titleAr = "Google Sheets MCP",
            url = "",
            descriptionAr = "Google Sheets لا يوفّر خادم MCP بعيداً رسمياً واحداً — الصق رابط خادم Sheets MCP الذي تستضيفه (مثال: gcloud-mcp أو وسيط Composio) مع مفتاحه.",
            requiresToken = true,
            requiresUrlEdit = true
        )
    )
}
