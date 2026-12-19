package com.localskydive.agent.mcp

import android.accessibilityservice.AccessibilityService
import android.content.Context
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.memory.SkillMemoryStore
import com.localskydive.agent.safety.PromptInjectionSanitizer
import com.localskydive.agent.safety.SafetyGuard
import com.localskydive.agent.tools.AndroidToolBox
import com.localskydive.agent.tools.ShizukuBridge
import com.localskydive.agent.tools.SkydiveNotificationListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections

data class McpServerState(
    val isRunning: Boolean = false,
    val port: Int = 8765,
    val bindAddress: String = "127.0.0.1",
    val endpointUrl: String = "http://127.0.0.1:8765/mcp",
    val requestCount: Int = 0,
    val lastClientLog: String = "خادم MCP متوقف"
)

data class McpToolResponse(
    val content: JSONArray,
    val isError: Boolean = false
)

fun interface McpToolExecutor {
    suspend fun execute(name: String, args: JSONObject): McpToolResponse
}

/**
 * Embedded HTTP/1.1 MCP JSON-RPC 2.0 server (inspired by DroidPod, Mobilerun, Phone MCP, DroidBridge).
 * Allows external MCP clients (Claude Desktop, Hermes, OpenClaw, Cursor) to inspect and safely
 * drive the phone over localhost or authenticated LAN with Bearer token protection.
 */
object LocalMcpServer {
    const val PROTOCOL_VERSION = "2025-03-26"
    const val SERVER_NAME = "localskydive-android-mcp"
    const val SERVER_VERSION = "2.0.0"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var appContextRef: Context? = null

    private val _state = MutableStateFlow(McpServerState())
    val state: StateFlow<McpServerState> = _state.asStateFlow()

    fun start(context: Context, port: Int, bindLan: Boolean, authToken: String): Result<String> {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        stop()

        val safePort = port.coerceIn(1024, 65535)
        val bindIp = if (bindLan) "0.0.0.0" else "127.0.0.1"
        val displayHost = if (bindLan) {
            getLocalWifiIpAddress() ?: "127.0.0.1"
        } else {
            "127.0.0.1"
        }
        val endpoint = "http://$displayHost:$safePort/mcp"

        return try {
            val socket = ServerSocket(safePort, 16, InetAddress.getByName(bindIp))
            serverSocket = socket
            _state.value = McpServerState(
                isRunning = true,
                port = safePort,
                bindAddress = bindIp,
                endpointUrl = endpoint,
                requestCount = 0,
                lastClientLog = "🔌 يعمل على $endpoint"
            )

            acceptJob = scope.launch {
                while (isActive && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    launch {
                        handleSocketClient(client, appCtx, authToken)
                    }
                }
            }
            Result.success(endpoint)
        } catch (e: Exception) {
            stop()
            val msg = "فشل تشغيل خادم MCP على المنفذ $safePort: ${e.message}"
            _state.value = _state.value.copy(isRunning = false, lastClientLog = msg)
            Result.failure(e)
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        _state.value = _state.value.copy(
            isRunning = false,
            lastClientLog = "خادم MCP متوقف"
        )
    }

    fun getLocalWifiIpAddress(): String? {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            val preferred = interfaces.sortedByDescending {
                when {
                    it.name.startsWith("wlan", ignoreCase = true) -> 2
                    it.name.startsWith("eth", ignoreCase = true) -> 1
                    else -> 0
                }
            }
            for (intf in preferred) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun handleSocketClient(socket: Socket, context: Context, expectedToken: String) {
        socket.use { sock ->
            sock.soTimeout = 15_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val headerBytes = readUntilHeaderEnd(input) ?: return
            val headerText = headerBytes.toString(Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestParts = lines[0].split(" ")
            if (requestParts.size < 2) {
                writeHttpResponse(output, 400, "Bad Request", "application/json", """{"error":"Bad Request"}""")
                return
            }
            val method = requestParts[0].uppercase()
            val path = requestParts[1].substringBefore('?')

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
                }
            }

            if (method == "GET" && path == "/health") {
                val healthJson = JSONObject()
                    .put("status", "ok")
                    .put("server", SERVER_NAME)
                    .put("version", SERVER_VERSION)
                    .toString()
                writeHttpResponse(output, 200, "OK", "application/json; charset=utf-8", healthJson)
                return
            }

            if (method == "OPTIONS") {
                writeHttpResponse(output, 204, "No Content", "text/plain", "")
                return
            }

            val authHeader = headers["authorization"].orEmpty()
            val providedToken = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                authHeader.substring(7).trim()
            } else {
                ""
            }
            if (!isTokenValid(providedToken, expectedToken)) {
                val err = JSONObject().put("error", "Unauthorized: invalid or missing Bearer token").toString()
                writeHttpResponse(output, 401, "Unauthorized", "application/json; charset=utf-8", err)
                return
            }

            if (method != "POST" || (path != "/mcp" && path != "/")) {
                writeHttpResponse(output, 404, "Not Found", "application/json", """{"error":"Not Found"}""")
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 2_000_000) ?: 0
            val bodyBytes = readExactBytes(input, contentLength)
            val bodyStr = bodyBytes.toString(Charsets.UTF_8)

            val responseJson = handleJsonRpcMessage(bodyStr, context)
            val cur = _state.value
            _state.value = cur.copy(
                requestCount = cur.requestCount + 1,
                lastClientLog = "🔌 طلب MCP #${cur.requestCount + 1} (${sock.inetAddress.hostAddress})"
            )

            if (responseJson.isBlank()) {
                writeHttpResponse(output, 202, "Accepted", "application/json; charset=utf-8", "")
            } else {
                writeHttpResponse(output, 200, "OK", "application/json; charset=utf-8", responseJson)
            }
        }
    }

    private fun isTokenValid(provided: String, expected: String): Boolean {
        if (provided.isBlank() || expected.isBlank()) return false
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Pure JSON-RPC 2.0 dispatcher — also usable directly in JVM unit tests.
     */
    suspend fun handleJsonRpcMessage(
        body: String,
        context: Context? = null,
        executor: McpToolExecutor? = null
    ): String {
        val req = try {
            JSONObject(body)
        } catch (e: Exception) {
            return jsonRpcError(JSONObject.NULL, -32700, "Parse error: ${e.message}")
        }

        val id = req.opt("id") ?: JSONObject.NULL
        val hasId = req.has("id") && !req.isNull("id")
        val method = req.optString("method", "")
        val params = req.optJSONObject("params") ?: JSONObject()

        if (method == "notifications/initialized" || !hasId) {
            return ""
        }

        return when (method) {
            "initialize" -> {
                val result = JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put(
                        "capabilities",
                        JSONObject().put("tools", JSONObject().put("listChanged", false))
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", SERVER_NAME)
                            .put("version", SERVER_VERSION)
                    )
                jsonRpcResult(id, result)
            }
            "ping" -> jsonRpcResult(id, JSONObject())
            "tools/list" -> {
                jsonRpcResult(id, JSONObject().put("tools", buildToolDefinitions()))
            }
            "tools/call" -> {
                val toolName = params.optString("name", "").trim()
                val args = params.optJSONObject("arguments") ?: JSONObject()
                if (toolName.isBlank()) {
                    return jsonRpcError(id, -32602, "Missing tool name")
                }
                val resp = if (executor != null) {
                    executor.execute(toolName, args)
                } else if (context != null) {
                    executeToolOnAndroid(context, toolName, args)
                } else {
                    McpToolResponse(textContent("Android Context unavailable in standalone mode"), isError = true)
                }
                jsonRpcResult(
                    id,
                    JSONObject()
                        .put("content", resp.content)
                        .put("isError", resp.isError)
                )
            }
            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }
    }

    fun buildToolDefinitions(): JSONArray {
        val arr = JSONArray()
        fun addTool(name: String, desc: String, props: JSONObject = JSONObject(), required: List<String> = emptyList()) {
            val schema = JSONObject()
                .put("type", "object")
                .put("properties", props)
            if (required.isNotEmpty()) {
                schema.put("required", JSONArray(required))
            }
            arr.put(
                JSONObject()
                    .put("name", name)
                    .put("description", desc)
                    .put("inputSchema", schema)
            )
        }

        fun strProp(desc: String) = JSONObject().put("type", "string").put("description", desc)
        fun intProp(desc: String) = JSONObject().put("type", "integer").put("description", desc)

        addTool("get_screen_tree", "Returns the current sanitized Accessibility UI tree with element indices and 0..1000 coords.")
        addTool("capture_screenshot", "Captures the current screen as a JPEG image with Set-of-Mark red badges.")
        addTool(
            "tap_element",
            "Taps an element by its SoM index from get_screen_tree.",
            JSONObject().put("index", intProp("Element index")),
            listOf("index")
        )
        addTool(
            "tap_coords",
            "Taps normalized 0..1000 screen coordinates.",
            JSONObject().put("x", intProp("0..1000 X")).put("y", intProp("0..1000 Y")),
            listOf("x", "y")
        )
        addTool(
            "type_text",
            "Types text into the currently focused input field.",
            JSONObject().put("text", strProp("Text to enter")),
            listOf("text")
        )
        addTool(
            "scroll_screen",
            "Scrolls the current screen.",
            JSONObject().put("direction", strProp("down | up | left | right")),
            listOf("direction")
        )
        addTool(
            "press_key",
            "Executes global navigation key: back | home | recents.",
            JSONObject().put("key", strProp("back | home | recents")),
            listOf("key")
        )
        addTool(
            "list_apps",
            "Lists installed launcher apps filtered by optional query.",
            JSONObject().put("query", strProp("Optional filter"))
        )
        addTool(
            "open_app",
            "Launches an installed Android app by name or package.",
            JSONObject().put("app", strProp("App name or package")),
            listOf("app")
        )
        addTool(
            "get_app_info",
            "Gets version and package info for an installed app.",
            JSONObject().put("app", strProp("App name or package")),
            listOf("app")
        )
        addTool("get_device_info", "Returns device model, Android version, battery, storage, and Shizuku status.")
        addTool(
            "clipboard",
            "Reads or writes the Android clipboard.",
            JSONObject().put("op", strProp("read | write")).put("text", strProp("Text when op=write"))
        )
        addTool(
            "media_control",
            "Controls media playback or volume.",
            JSONObject().put("command", strProp("play_pause | next | previous | volume_up | volume_down | mute")),
            listOf("command")
        )
        addTool(
            "get_notifications",
            "Reads recent sanitized device notifications (with OTP masking).",
            JSONObject().put("filter_pkg", strProp("Optional package/app filter")).put("limit", intProp("Max count"))
        )
        addTool("list_skills", "Lists all learned Instant Skills & Playbooks with success rates.")
        addTool(
            "run_agent_task",
            "Runs a natural-language task autonomously using LocalSkydive's full ReAct agent.",
            JSONObject().put("command", strProp("Task command in Arabic or English")),
            listOf("command")
        )
        addTool(
            "shizuku_shell",
            "Runs a safe non-destructive ADB-level shell command via Shizuku (blocked: rm, uiautomator, etc.).",
            JSONObject().put("command", strProp("Safe shell command")),
            listOf("command")
        )
        return arr
    }

    private suspend fun executeToolOnAndroid(
        context: Context,
        name: String,
        args: JSONObject
    ): McpToolResponse {
        val prefs = AgentPreferences(context)
        val toolBox = AndroidToolBox(context)
        val acc = SkydiveAccessibilityService.instance

        return when (name) {
            "get_screen_tree" -> {
                if (acc == null) {
                    McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                } else {
                    val snap = acc.captureScreenSnapshot()
                    if (SafetyGuard.isBlockedPackage(snap.packageName, prefs.safetyGuardEnabled)) {
                        McpToolResponse(textContent("Blocked by SafetyGuard: ${snap.packageName}"), isError = true)
                    } else {
                        val txt = snap.toCompactPromptText(sanitizePromptInjection = prefs.antiPromptInjectionEnabled)
                        McpToolResponse(textContent(txt))
                    }
                }
            }
            "capture_screenshot" -> {
                if (acc == null) {
                    McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                } else {
                    val snap = acc.captureScreenSnapshot()
                    if (SafetyGuard.isBlockedPackage(snap.packageName, prefs.safetyGuardEnabled)) {
                        McpToolResponse(textContent("Blocked by SafetyGuard: ${snap.packageName}"), isError = true)
                    } else {
                        val b64 = acc.captureScreenshotBase64(somSnapshot = snap)
                        if (b64.isNullOrBlank()) {
                            McpToolResponse(textContent("Failed to capture screenshot."), isError = true)
                        } else {
                            val content = JSONArray().put(
                                JSONObject()
                                    .put("type", "image")
                                    .put("data", b64)
                                    .put("mimeType", "image/jpeg")
                            )
                            McpToolResponse(content)
                        }
                    }
                }
            }
            "tap_element" -> {
                if (acc == null) return McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                val idx = args.optInt("index", -1)
                val snap = acc.captureScreenSnapshot()
                if (SafetyGuard.isBlockedPackage(snap.packageName, prefs.safetyGuardEnabled)) {
                    return McpToolResponse(textContent("Blocked by SafetyGuard."), isError = true)
                }
                val el = snap.elements.firstOrNull { it.index == idx }
                    ?: return McpToolResponse(textContent("Element index $idx not found."), isError = true)
                if (SafetyGuard.isDangerousTarget(el.displayLabel, prefs.safetyGuardEnabled)) {
                    return McpToolResponse(textContent("Blocked dangerous target: ${el.bestLogLabel}"), isError = true)
                }
                val ok = acc.tapAt(el.centerX.toFloat(), el.centerY.toFloat())
                McpToolResponse(textContent("Tapped [${el.index}] ${el.bestLogLabel} -> ok=$ok"), isError = !ok)
            }
            "tap_coords" -> {
                if (acc == null) return McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                val snap = acc.captureScreenSnapshot()
                if (SafetyGuard.isBlockedPackage(snap.packageName, prefs.safetyGuardEnabled)) {
                    return McpToolResponse(textContent("Blocked by SafetyGuard."), isError = true)
                }
                val nx = args.optInt("x", -1).coerceIn(0, 1000)
                val ny = args.optInt("y", -1).coerceIn(0, 1000)
                val px = (nx / 1000f) * snap.screenWidth
                val py = (ny / 1000f) * snap.screenHeight
                val ok = acc.tapAt(px, py)
                McpToolResponse(textContent("Tapped ($nx,$ny) -> px=${px.toInt()},${py.toInt()} ok=$ok"), isError = !ok)
            }
            "type_text" -> {
                if (acc == null) return McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                val snap = acc.captureScreenSnapshot()
                if (SafetyGuard.isBlockedPackage(snap.packageName, prefs.safetyGuardEnabled)) {
                    return McpToolResponse(textContent("Blocked by SafetyGuard."), isError = true)
                }
                val ok = acc.typeText(args.optString("text", ""))
                McpToolResponse(textContent("typeText ok=$ok"), isError = !ok)
            }
            "scroll_screen" -> {
                if (acc == null) return McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                val ok = acc.scroll(args.optString("direction", "down"))
                McpToolResponse(textContent("scroll ok=$ok"), isError = !ok)
            }
            "press_key" -> {
                if (acc == null) return McpToolResponse(textContent("AccessibilityService is not active."), isError = true)
                val key = args.optString("key", "back").lowercase()
                val actionId = when (key) {
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> AccessibilityService.GLOBAL_ACTION_BACK
                }
                val ok = acc.performGlobalAction(actionId)
                McpToolResponse(textContent("press_key($key) ok=$ok"), isError = !ok)
            }
            "list_apps" -> {
                val res = toolBox.listInstalledApps(args.optString("query", ""))
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "open_app" -> {
                val res = toolBox.openApp(args.optString("app", ""))
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "get_app_info" -> {
                val res = toolBox.getAppInfo(args.optString("app", ""))
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "get_device_info" -> {
                val res = toolBox.getDeviceInfo()
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "clipboard" -> {
                val res = toolBox.clipboard(args.optString("op", "read"), args.optString("text", ""))
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "media_control" -> {
                val res = toolBox.mediaControl(args.optString("command", "play_pause"))
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "get_notifications" -> {
                val limit = args.optInt("limit", 12)
                val filter = args.optString("filter_pkg", "")
                val res = toolBox.getNotifications(limit, filter)
                McpToolResponse(textContent(res.output), isError = !res.ok)
            }
            "list_skills" -> {
                val skills = SkillMemoryStore.loadAll(context)
                val summary = if (skills.isEmpty()) {
                    "No learned skills yet."
                } else {
                    skills.joinToString("\n") { s ->
                        val pct = (s.successRate * 100).toInt()
                        "- [${s.kind}] \"${s.originalPhrase}\" (uses=${s.usesCount}, rate=$pct%, rev=${s.revision}, disabled=${s.disabled})"
                    }
                }
                McpToolResponse(textContent(summary))
            }
            "run_agent_task" -> {
                val cmd = args.optString("command", "").trim()
                if (cmd.isBlank()) {
                    McpToolResponse(textContent("Missing command"), isError = true)
                } else {
                    val answer = AgentOrchestrator.executeCommandAndWait(context, cmd)
                    McpToolResponse(textContent(PromptInjectionSanitizer.sanitizeScreenText(answer, true).text))
                }
            }
            "shizuku_shell" -> {
                if (!prefs.shizukuToolsEnabled) {
                    McpToolResponse(textContent("Shizuku tools disabled in LocalSkydive settings."), isError = true)
                } else {
                    val out = ShizukuBridge.runSafeShell(args.optString("command", ""))
                    val err = out.startsWith("Blocked") || out.startsWith("Error")
                    McpToolResponse(textContent(out), isError = err)
                }
            }
            else -> McpToolResponse(textContent("Unknown tool: $name"), isError = true)
        }
    }

    private fun textContent(text: String): JSONArray =
        JSONArray().put(JSONObject().put("type", "text").put("text", text))

    private fun jsonRpcResult(id: Any, result: JSONObject): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)
            .toString()

    private fun jsonRpcError(id: Any, code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (baos.size() < 32_768) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toByteArray()
            baos.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return baos.toByteArray()
        }
        return baos.toByteArray()
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(out, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == length) out else out.copyOf(offset)
    }

    private fun writeHttpResponse(
        output: java.io.OutputStream,
        statusCode: Int,
        statusMessage: String,
        contentType: String,
        body: String
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $statusCode $statusMessage\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, Mcp-Session-Id\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (bodyBytes.isNotEmpty()) {
            output.write(bodyBytes)
        }
        output.flush()
    }
}
