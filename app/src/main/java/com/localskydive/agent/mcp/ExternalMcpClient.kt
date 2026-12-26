package com.localskydive.agent.mcp

import android.content.Context
import com.localskydive.agent.safety.PromptInjectionSanitizer
import com.localskydive.agent.tools.ToolExecutionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ExternalMcpServer(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val authToken: String = "",
    val enabled: Boolean = true
)

data class ExternalMcpTool(
    val serverId: String,
    val serverName: String,
    val name: String,
    val description: String,
    val inputSchemaJson: String = "{}"
)

/** نتيجة فحص صحة خادم MCP (4.4): زمن الاستجابة · عدد الأدوات · إصدار البروتوكول · آخر خطأ. */
data class McpProbeResult(
    val ok: Boolean,
    val latencyMs: Long,
    val toolCount: Int,
    val protocolVersion: String = "",
    val error: String = ""
)

/**
 * Lightweight Streamable-HTTP MCP client so LocalSkydive's AI agent can discover and invoke tools
 * exposed by external MCP servers (Operit / Mobilerun / OpenMinis style).
 */
object ExternalMcpClient {
    private const val SERVERS_FILE = "external_mcp_servers.json"
    private const val TOOLS_CACHE_FILE = "external_mcp_tools_cache.json"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun serversFile(context: Context): File = File(context.filesDir, SERVERS_FILE)
    private fun cacheFile(context: Context): File = File(context.filesDir, TOOLS_CACHE_FILE)

    @Synchronized
    fun loadServers(context: Context): MutableList<ExternalMcpServer> {
        val f = serversFile(context)
        if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText())
            val out = mutableListOf<ExternalMcpServer>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                val url = o.optString("url", "").trim()
                if (name.isBlank() || url.isBlank()) continue
                out.add(
                    ExternalMcpServer(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        name = name,
                        url = url,
                        authToken = o.optString("auth_token", ""),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
            out
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun saveServers(context: Context, servers: List<ExternalMcpServer>) {
        val arr = JSONArray()
        for (s in servers) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("url", s.url)
                    .put("auth_token", s.authToken)
                    .put("enabled", s.enabled)
            )
        }
        serversFile(context).writeText(arr.toString())
    }

    @Synchronized
    fun loadCachedTools(context: Context): List<ExternalMcpTool> {
        val f = cacheFile(context)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            val out = mutableListOf<ExternalMcpTool>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    ExternalMcpTool(
                        serverId = o.optString("server_id", ""),
                        serverName = o.optString("server_name", ""),
                        name = o.optString("name", ""),
                        description = o.optString("description", ""),
                        inputSchemaJson = o.optString("schema", "{}")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun saveCachedTools(context: Context, tools: List<ExternalMcpTool>) {
        val arr = JSONArray()
        for (t in tools) {
            arr.put(
                JSONObject()
                    .put("server_id", t.serverId)
                    .put("server_name", t.serverName)
                    .put("name", t.name)
                    .put("description", t.description)
                    .put("schema", t.inputSchemaJson)
            )
        }
        cacheFile(context).writeText(arr.toString())
    }

    suspend fun discoverTools(server: ExternalMcpServer): Result<List<ExternalMcpTool>> = withContext(Dispatchers.IO) {
        try {
            val initPayload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "initialize")
                .put(
                    "params",
                    JSONObject()
                        .put("protocolVersion", LocalMcpServer.PROTOCOL_VERSION)
                        .put("capabilities", JSONObject())
                        .put("clientInfo", JSONObject().put("name", "LocalSkydive").put("version", "2.0.0"))
                )
            val (_, sessionId) = postJsonRpc(server, initPayload, null)

            val listPayload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "tools/list")
                .put("params", JSONObject())
            val (respJson, _) = postJsonRpc(server, listPayload, sessionId)

            val toolsArr = respJson.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
            val out = mutableListOf<ExternalMcpTool>()
            for (i in 0 until toolsArr.length()) {
                val t = toolsArr.optJSONObject(i) ?: continue
                val tName = t.optString("name", "").trim()
                if (tName.isBlank()) continue
                out.add(
                    ExternalMcpTool(
                        serverId = server.id,
                        serverName = server.name,
                        name = tName,
                        description = t.optString("description", "").take(140),
                        inputSchemaJson = t.optJSONObject("inputSchema")?.toString() ?: "{}"
                    )
                )
            }
            Result.success(out)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshAllTools(context: Context): List<ExternalMcpTool> {
        val servers = loadServers(context).filter { it.enabled }
        val allTools = mutableListOf<ExternalMcpTool>()
        for (srv in servers) {
            discoverTools(srv).onSuccess { allTools.addAll(it) }
        }
        saveCachedTools(context, allTools)
        return allTools
    }

    /**
     * Thinking Brain v3 — Level 2 (4.4): فحص صحة خادم MCP — initialize + tools/list مع قياس الزمن،
     * عدد الأدوات، إصدار البروتوكول، وآخر خطأ. لا يرمي استثناءً أبداً (النتيجة تحمل الخطأ).
     */
    suspend fun probeServer(server: ExternalMcpServer): McpProbeResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        try {
            val initPayload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "initialize")
                .put(
                    "params",
                    JSONObject()
                        .put("protocolVersion", LocalMcpServer.PROTOCOL_VERSION)
                        .put("capabilities", JSONObject())
                        .put("clientInfo", JSONObject().put("name", "LocalSkydive").put("version", "2.1.0"))
                )
            val (initResp, sessionId) = postJsonRpc(server, initPayload, null)
            val initError = initResp.optJSONObject("error")?.optString("message", "JSON-RPC error").orEmpty()
            if (initError.isNotBlank()) {
                return@withContext McpProbeResult(
                    ok = false,
                    latencyMs = System.currentTimeMillis() - started,
                    toolCount = 0,
                    protocolVersion = "",
                    error = initError.take(200)
                )
            }
            val protocol = initResp.optJSONObject("result")?.optString("protocolVersion", "").orEmpty()
            val listPayload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "tools/list")
                .put("params", JSONObject())
            val (listResp, _) = postJsonRpc(server, listPayload, sessionId)
            val listError = listResp.optJSONObject("error")?.optString("message", "JSON-RPC error").orEmpty()
            val toolsArr = listResp.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
            McpProbeResult(
                ok = listError.isBlank(),
                latencyMs = System.currentTimeMillis() - started,
                toolCount = toolsArr.length(),
                protocolVersion = protocol,
                error = listError.take(200)
            )
        } catch (e: Exception) {
            McpProbeResult(
                ok = false,
                latencyMs = System.currentTimeMillis() - started,
                toolCount = 0,
                protocolVersion = "",
                error = e.message?.take(200) ?: e.javaClass.simpleName
            )
        }
    }

    suspend fun callTool(
        context: Context,
        serverName: String,
        toolName: String,
        arguments: JSONObject
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        val servers = loadServers(context).filter { it.enabled }
        if (servers.isEmpty()) {
            return@withContext ToolExecutionResult(false, "لا توجد خوادم MCP خارجية مفعّلة.")
        }
        val targetServer = if (serverName.isNotBlank()) {
            servers.firstOrNull { it.name.equals(serverName, ignoreCase = true) }
        } else {
            val cached = loadCachedTools(context)
            val owner = cached.firstOrNull { it.name.equals(toolName, ignoreCase = true) }
            servers.firstOrNull { it.id == owner?.serverId } ?: servers.firstOrNull()
        } ?: return@withContext ToolExecutionResult(false, "لم يتم العثور على خادم MCP '$serverName'.")

        // 4.4 — بوابة allow/deny لكل أداة من مركز MCP (التعطيل صريح فقط؛ الافتراضي مسموح).
        try {
            if (!ManagedMcpRegistry.isToolAllowed(context, targetServer.id, toolName)) {
                return@withContext ToolExecutionResult(
                    false,
                    "🔌 أداة MCP «$toolName» معطّلة من مركز MCP (تطبيق ← الأدوات ← مركز MCP)."
                )
            }
        } catch (_: Throwable) {
        }

        return@withContext try {
            val callPayload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", System.currentTimeMillis() and 0xFFFFFF)
                .put("method", "tools/call")
                .put(
                    "params",
                    JSONObject()
                        .put("name", toolName)
                        .put("arguments", arguments)
                )
            val (respJson, _) = postJsonRpc(targetServer, callPayload, null)
            if (respJson.has("error")) {
                val errObj = respJson.optJSONObject("error")
                val errMsg = errObj?.optString("message", errObj.toString()) ?: "MCP error"
                return@withContext ToolExecutionResult(false, "MCP error: $errMsg")
            }
            val result = respJson.optJSONObject("result")
            val isErr = result?.optBoolean("isError", false) == true
            val contentArr = result?.optJSONArray("content")
            val textOut = buildString {
                if (contentArr != null) {
                    for (i in 0 until contentArr.length()) {
                        val c = contentArr.optJSONObject(i) ?: continue
                        if (c.optString("type") == "text") {
                            if (isNotEmpty()) append('\n')
                            append(c.optString("text", ""))
                        }
                    }
                }
            }.ifBlank { result?.toString().orEmpty() }

            val sanitized = PromptInjectionSanitizer.sanitizeScreenText(textOut, enabled = true).text
            ToolExecutionResult(!isErr, sanitized.take(2800))
        } catch (e: Exception) {
            ToolExecutionResult(false, "فشل استدعاء MCP (${targetServer.name}/$toolName): ${e.message}")
        }
    }

    fun buildPromptToolLines(context: Context?): String {
        if (context == null) return ""
        val enabledIds = loadServers(context).filter { it.enabled }.map { it.id }.toSet()
        if (enabledIds.isEmpty()) return ""
        val tools = loadCachedTools(context).filter { it.serverId in enabledIds }.take(20)
        if (tools.isEmpty()) return ""
        return tools.joinToString("\n") { t ->
            "  * server=\"${t.serverName}\" tool=\"${t.name}\": ${t.description.take(80)}"
        }
    }

    private fun postJsonRpc(
        server: ExternalMcpServer,
        payload: JSONObject,
        sessionId: String?
    ): Pair<JSONObject, String?> {
        val builder = Request.Builder()
            .url(server.url)
            .header("Accept", "application/json, text/event-stream")
            .post(payload.toString().toRequestBody(jsonMedia))
        if (server.authToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${server.authToken}")
        }
        if (!sessionId.isNullOrBlank()) {
            builder.header("Mcp-Session-Id", sessionId)
        }
        client.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${raw.take(200)}")
            }
            val nextSession = resp.header("Mcp-Session-Id") ?: sessionId
            val jsonStr = if (raw.trimStart().startsWith("{")) {
                raw
            } else {
                // Extract JSON payload from SSE "data: {...}" line
                raw.lines()
                    .lastOrNull { it.trimStart().startsWith("data:") }
                    ?.substringAfter("data:")
                    ?.trim()
                    ?: "{}"
            }
            return JSONObject(jsonStr) to nextSession
        }
    }
}
