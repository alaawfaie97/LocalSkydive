package com.localskydive.agent.ui

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.R
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.mcp.ExternalMcpClient
import com.localskydive.agent.mcp.ExternalMcpServer
import com.localskydive.agent.mcp.ExternalMcpTool
import com.localskydive.agent.mcp.ManagedMcpRegistry
import com.localskydive.agent.mcp.McpApprovalMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * Thinking Brain v3 — Level 2 (4.4): «🔌 مركز MCP» — إدارة خوادم MCP الخارجية فوق [ExternalMcpClient]:
 *  - إضافة/حذف خادم (رابط + رمز Bearer اختياري) وقوالب جاهزة (HTTP/SSE مخصّص · Localhost/Tailscale Bridge ·
 *    GitHub · Notion · Google Sheets).
 *  - فحص صحة (زمن ms · عدد الأدوات · إصدار البروتوكول · آخر خطأ).
 *  - تبديل allow/deny لكل أداة ووضع الموافقة (AUTO للقراءة فقط ↔ ASK_USER للكتابة/الأفعال الخارجية).
 * لا يُطبع الرمز في أي لوج.
 */
class McpHubActivity : AppCompatActivity() {

    private lateinit var btnBack: TextView
    private lateinit var edtName: EditText
    private lateinit var edtUrl: EditText
    private lateinit var edtToken: EditText
    private lateinit var btnAdd: Button
    private lateinit var txtStatus: TextView
    private lateinit var txtEmpty: TextView
    private lateinit var layoutTemplates: LinearLayout
    private lateinit var layoutServers: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mcp_hub)
        btnBack = findViewById(R.id.btnMcpHubBack)
        edtName = findViewById(R.id.edtMcpName)
        edtUrl = findViewById(R.id.edtMcpUrl)
        edtToken = findViewById(R.id.edtMcpToken)
        btnAdd = findViewById(R.id.btnMcpAdd)
        txtStatus = findViewById(R.id.txtMcpStatus)
        txtEmpty = findViewById(R.id.txtMcpEmpty)
        layoutTemplates = findViewById(R.id.layoutMcpTemplates)
        layoutServers = findViewById(R.id.layoutMcpServers)
        btnBack.setOnClickListener { finish() }
        btnAdd.setOnClickListener { saveServerFromEditor() }
        renderTemplates()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun renderTemplates() {
        layoutTemplates.removeAllViews()
        for (t in ManagedMcpRegistry.templates()) {
            val btn = Button(this).apply {
                text = "📎 ${t.titleAr}"
                textSize = 11f
                isAllCaps = false
                setTextColor(COLOR_TEXT_PRIMARY)
                setBackgroundColor(COLOR_ACCENT_BLUE_DEEP)
                gravity = Gravity.CENTER
                setOnClickListener { applyTemplate(t) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(4) }
            layoutTemplates.addView(btn, lp)
        }
    }

    private fun applyTemplate(t: com.localskydive.agent.mcp.McpTemplate) {
        edtName.setText(t.titleAr)
        if (t.url.isNotBlank()) {
            edtUrl.setText(t.url)
        } else {
            edtUrl.setText("")
            edtUrl.requestFocus()
        }
        txtStatus.text = buildString {
            append("📎 القالب: ${t.descriptionAr}")
            if (t.requiresToken) append("\nأدخل رمز المصادقة إن كان الخادم يتطلبه.")
        }
    }

    private fun saveServerFromEditor() {
        val name = edtName.text?.toString()?.trim().orEmpty()
        val url = edtUrl.text?.toString()?.trim().orEmpty()
        val token = edtToken.text?.toString()?.trim().orEmpty()
        if (name.isEmpty() || url.isEmpty()) {
            toast("⚠️ الاسم والرابط مطلوبان")
            return
        }
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            toast("⚠️ الرابط يجب أن يبدأ بـ http:// أو https://")
            return
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val servers = ExternalMcpClient.loadServers(applicationContext).toMutableList()
                    if (servers.any { it.name.equals(name, ignoreCase = true) && it.url == url }) return@withContext false
                    servers.add(
                        ExternalMcpServer(
                            id = UUID.randomUUID().toString(),
                            name = name,
                            url = url,
                            authToken = token,
                            enabled = true
                        )
                    )
                    ExternalMcpClient.saveServers(applicationContext, servers)
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                edtName.setText("")
                edtUrl.setText("")
                edtToken.setText("")
                txtStatus.text = "✅ حُفظ الخادم «$name» — اضغط «فحص صحة» للتحقق."
                safeLog("🔌 [مركز MCP] أُضيف خادم «$name» (${domainOf(url)})")
                reload()
            } else {
                toast("⚠️ تعذّر الحفظ (خادم مكرر أو خطأ كتابة)")
            }
        }
    }

    private fun reload() {
        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                try {
                    val servers = ExternalMcpClient.loadServers(applicationContext)
                    val tools = ExternalMcpClient.loadCachedTools(applicationContext)
                    val state = ManagedMcpRegistry.load(applicationContext)
                    Triple(servers, tools, state.health)
                } catch (_: Throwable) {
                    Triple(mutableListOf<ExternalMcpServer>(), emptyList<ExternalMcpTool>(), emptyMap<String, com.localskydive.agent.mcp.McpServerHealth>())
                }
            }
            if (isFinishing || isDestroyed) return@launch
            renderServers(data.first, data.second, data.third)
        }
    }

    private fun renderServers(
        servers: List<ExternalMcpServer>,
        tools: List<ExternalMcpTool>,
        health: Map<String, com.localskydive.agent.mcp.McpServerHealth>
    ) {
        layoutServers.removeAllViews()
        txtEmpty.visibility = if (servers.isEmpty()) View.VISIBLE else View.GONE
        for (server in servers) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(COLOR_BG_SUBCARD)
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            val lpCard = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            layoutServers.addView(card, lpCard)

            card.addView(TextView(this).apply {
                text = "🔌 ${server.name}"
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = server.url
                setTextColor(COLOR_TEXT_MUTED)
                textSize = 10f
            })

            val h = health[server.id]
            val healthText = if (h == null) {
                "الحالة: لم يُفحص بعد"
            } else {
                buildString {
                    append(if (h.reachable) "✅ متصل" else "⚠️ غير متصل")
                    append(" · ${h.latencyMs}ms · ${h.toolCount} أداة")
                    append(" · بروتوكول: ${h.protocolVersion.ifBlank { "—" }}")
                    if (h.lastError.isNotBlank()) append(" · آخر خطأ: ${h.lastError.take(90)}")
                }
            }
            card.addView(TextView(this).apply {
                text = healthText
                setTextColor(if (h?.reachable == true) COLOR_ACCENT_GREEN else COLOR_TEXT_SECONDARY)
                textSize = 11f
                setPadding(0, dp(4), 0, dp(4))
            })

            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val btnProbe = actionButton("🔍 فحص صحة") { probeServer(server) }
            val btnRefresh = actionButton("🔄 تحديث الأدوات") { refreshTools() }
            val btnDelete = actionButton("🗑 حذف", danger = true) { confirmDelete(server) }
            btnRow.addView(btnProbe, weightParams(1f))
            btnRow.addView(btnRefresh, weightParams(1f, startDp = 4))
            btnRow.addView(btnDelete, weightParams(1f, startDp = 4))
            card.addView(btnRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) })

            val serverTools = tools.filter { it.serverId == server.id }
            if (serverTools.isEmpty()) {
                card.addView(TextView(this).apply {
                    text = "لا أدوات مخزّنة لهذا الخادم — اضغط «تحديث الأدوات»."
                    setTextColor(COLOR_TEXT_MUTED)
                    textSize = 10f
                    setPadding(0, dp(6), 0, 0)
                })
            } else {
                card.addView(TextView(this).apply {
                    text = "الأدوات (${serverTools.size}) — تبديل السماح لكل أداة ووضع الموافقة:"
                    setTextColor(COLOR_TEXT_SECONDARY)
                    textSize = 10f
                    setPadding(0, dp(6), 0, dp(2))
                })
                for (tool in serverTools) {
                    card.addView(buildToolRow(server, tool))
                }
            }
        }
    }

    private fun buildToolRow(server: ExternalMcpServer, tool: ExternalMcpTool): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameView = TextView(this).apply {
            text = tool.name + (if (tool.description.isNotBlank()) " — ${tool.description.take(60)}" else "")
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 11f
        }
        top.addView(nameView, weightParams(1f))
        val allowed = try {
            ManagedMcpRegistry.isToolAllowed(applicationContext, server.id, tool.name)
        } catch (_: Throwable) {
            true
        }
        val sw = Switch(this).apply {
            text = "مسموح"
            textSize = 10f
            setTextColor(COLOR_TEXT_SECONDARY)
            isChecked = allowed
            setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        ManagedMcpRegistry.setToolPermission(applicationContext, server.id, tool.name, allowed = checked)
                    }
                    if (isFinishing || isDestroyed) return@launch
                    safeLog("🔌 [مركز MCP] ${if (checked) "سماح" else "منع"} أداة ${server.name}/${tool.name}")
                }
            }
        }
        top.addView(sw)
        row.addView(top)

        val mode = try {
            ManagedMcpRegistry.approvalModeFor(applicationContext, server.id, tool.name, tool.description)
        } catch (_: Throwable) {
            McpApprovalMode.ASK_USER
        }
        val btnMode = actionButton(
            "الموافقة: ${if (mode == McpApprovalMode.AUTO) "تلقائي" else "اسأل المستخدم"}"
        ) {
            val next = if (mode == McpApprovalMode.AUTO) McpApprovalMode.ASK_USER else McpApprovalMode.AUTO
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    ManagedMcpRegistry.setToolPermission(
                        applicationContext, server.id, tool.name, approvalOverride = next
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                safeLog("🔌 [مركز MCP] وضع موافقة ${server.name}/${tool.name} → ${next.id}")
                reload()
            }
        }
        row.addView(btnMode, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)
        ).apply { topMargin = dp(2) })
        return row
    }

    private fun probeServer(server: ExternalMcpServer) {
        txtStatus.text = "⏳ جاري فحص صحة «${server.name}»..."
        lifecycleScope.launch {
            val health = withContext(Dispatchers.IO) {
                try {
                    ManagedMcpRegistry.probeAndRecord(applicationContext, server)
                } catch (_: Throwable) {
                    null
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (health == null) {
                txtStatus.text = "⚠️ تعذّر الفحص"
            } else {
                txtStatus.text = if (health.reachable) {
                    "✅ «${server.name}» متصل · ${health.latencyMs}ms · ${health.toolCount} أداة · بروتوكول ${health.protocolVersion.ifBlank { "—" }}"
                } else {
                    "⚠️ «${server.name}» غير متصل: ${health.lastError.take(100)}"
                }
                safeLog("🔌 [مركز MCP] فحص صحة «${server.name}»: ${if (health.reachable) "متصل" else "غير متصل"} (${health.latencyMs}ms · ${health.toolCount} أداة)")
            }
            reload()
        }
    }

    private fun refreshTools() {
        txtStatus.text = "⏳ جاري تحديث قوائم أدوات الخوادم المفعّلة..."
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                try {
                    ExternalMcpClient.refreshAllTools(applicationContext).size
                } catch (_: Throwable) {
                    0
                }
            }
            if (isFinishing || isDestroyed) return@launch
            txtStatus.text = "✅ حُدّثت الأدوات: $count أداة مخزّنة."
            safeLog("🔌 [مركز MCP] تحديث الأدوات: $count أداة")
            reload()
        }
    }

    private fun confirmDelete(server: ExternalMcpServer) {
        AlertDialog.Builder(this)
            .setTitle("🗑 حذف خادم «${server.name}»؟")
            .setMessage("سيُحذف الخادم وصلاحيات أدواته المخزّنة من هذا الجهاز.")
            .setPositiveButton("حذف") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        try {
                            val rest = ExternalMcpClient.loadServers(applicationContext)
                                .filterNot { it.id == server.id }
                            ExternalMcpClient.saveServers(applicationContext, rest)
                            ManagedMcpRegistry.removeServer(applicationContext, server.id)
                        } catch (_: Throwable) {
                        }
                    }
                    if (isFinishing || isDestroyed) return@launch
                    safeLog("🔌 [مركز MCP] حُذف خادم «${server.name}»")
                    toast("🗑 حُذف «${server.name}»")
                    reload()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun actionButton(label: String, danger: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            setTextColor(COLOR_TEXT_PRIMARY)
            setBackgroundColor(if (danger) COLOR_ACCENT_RED_DEEP else COLOR_ACCENT_BLUE_DEEP)
            setOnClickListener { onClick() }
        }

    private fun weightParams(weight: Float, startDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, dp(38), weight).apply { marginStart = dp(startDp) }

    private fun domainOf(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').take(80)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }

    private fun safeLog(line: String) {
        try {
            AgentOrchestrator.logEvent(line)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val COLOR_TEXT_PRIMARY = 0xFFDEE3E8.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF9BA7B2.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF74808A.toInt()
        private const val COLOR_BG_SUBCARD = 0xFF171C20.toInt()
        private const val COLOR_ACCENT_BLUE_DEEP = 0xFF0284C7.toInt()
        private const val COLOR_ACCENT_RED_DEEP = 0xFFDC2626.toInt()
        private const val COLOR_ACCENT_GREEN = 0xFF10B981.toInt()
    }
}
