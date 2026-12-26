package com.localskydive.agent.sandbox

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.config.AgentPreferences
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Thinking Brain v3 — Level 3 (5.6): «🐧 مختبر Linux و Python (بدون روت)» — Sandbox Studio.
 *
 * نفس تصميم OcrStudioActivity الداكن RTL:
 *  - شارات حالة: فحص PRoot 16KB native · حالة Python 3.12 · Pack الاختياري · المساحة.
 *  - تنزيل / إلغاء / إصلاح / حذف لكل باك مع شريط تقدّم MB حيّ.
 *  - مفاتيح: mount /downloads (read-only) · سماح إنترنت الساندبوكس · موافقة تلقائية لأوامر الشل · مسح /workspace.
 *  - زر Self-Test: سكربت Python يبني Excel عربي+إنجليزي ثم يصدّره عبر sandbox_export مع الزمن والمخرجات.
 *  - صندوق أوامر مصغّر (run_linux) مع فحص السياسة وتأكيد المستخدم.
 */
class SandboxStudioActivity : AppCompatActivity() {

    private lateinit var runner: ProotSandboxRunner
    private lateinit var prefs: AgentPreferences

    private lateinit var tvBadges: TextView
    private lateinit var tvPyStatus: TextView
    private lateinit var btnPyAction: Button
    private lateinit var btnPyDelete: Button
    private lateinit var tvDevStatus: TextView
    private lateinit var btnDevAction: Button
    private lateinit var btnDevDelete: Button
    private lateinit var tvStage: TextView
    private lateinit var pbProgress: ProgressBar
    private lateinit var tvDetail: TextView
    private lateinit var btnCancel: Button
    private lateinit var swDownloads: Switch
    private lateinit var swNetwork: Switch
    private lateinit var swAutoApprove: Switch
    private lateinit var tvSelfTestStatus: TextView
    private lateinit var tvSelfTestOut: TextView
    private lateinit var edtCommand: EditText
    private lateinit var tvShellOut: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runner = ProotSandboxRunner(this)
        prefs = AgentPreferences(this)
        setContentView(buildUi())
        refreshStatuses()
        observeInstaller()
        observeHealthProbe()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(strokeColor: Int = Color.parseColor("#2A3244")): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor("#141925"))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), strokeColor)
        }

    private fun pillBtn(label: String, bgHex: String, textHex: String = "#FFFFFF", onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(textHex))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
        }

    private fun buildUi(): View {
        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F17"))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(28))
        }
        root.addView(col)

        // ===== Header =====
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = pillBtn("رجوع", "#1E2636") { finish() }
        val tvTitle = TextView(this).apply {
            text = "🐧 مختبر Linux و Python (بدون روت)"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), 0, 0, 0)
        }
        headerRow.addView(btnBack)
        headerRow.addView(tvTitle)
        col.addView(headerRow)

        col.addView(TextView(this).apply {
            text = "بيئة Alpine Linux + Python 3.12 معزولة داخل PRoot ARM64 (بلا روت) — تنزيل عند الطلب · " +
                "بلا أي rootfs داخل الـAPK · كل النواتج تُكتب في /workspace ثم تُصدَّر عبر sandbox_export."
            setTextColor(Color.parseColor("#9BA7BE"))
            textSize = 12f
            setPadding(0, dp(6), 0, dp(14))
        })

        // ===== Status badges =====
        val badgesCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        tvBadges = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val btnRefreshHealth = pillBtn("🔄 فحص الصحة (python3 --version)", "#0F766E") { probeHealth() }
        badgesCard.addView(tvBadges)
        badgesCard.addView(btnRefreshHealth, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        col.addView(badgesCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== Pack 1: python-data-pack =====
        val pyPack = SandboxCatalog.PYTHON_PACK
        val pyCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.parseColor("#2E5BFF"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        pyCard.addView(TextView(this).apply {
            text = "🐍 ${pyPack.displayNameAr} (${pyPack.approxSizeLabel})"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        pyCard.addView(TextView(this).apply {
            text = pyPack.descriptionAr
            setTextColor(Color.parseColor("#A9B5CC"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(6))
        })
        tvPyStatus = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val pyBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnPyAction = pillBtn("⬇️ تنزيل Python 3.12 + الحِزم", "#16A34A") {
            if (SandboxInstaller.isPackInstalled(this, pyPack.id)) {
                SandboxInstaller.repair(this, pyPack.id)
            } else {
                SandboxInstaller.startInstall(this, pyPack.id) { runOnUiThread { refreshStatuses() } }
            }
        }
        btnPyDelete = pillBtn("حذف", "#7F1D1D") {
            confirmDeletePack(pyPack)
        }
        pyBtns.addView(btnPyAction, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        pyBtns.addView(btnPyDelete)
        pyCard.addView(tvPyStatus)
        pyCard.addView(pyBtns)
        col.addView(pyCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== Pack 2: dev-harness-pack =====
        val devPack = SandboxCatalog.DEV_HARNESS_PACK
        val devCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.parseColor("#7C3AED"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        devCard.addView(TextView(this).apply {
            text = "🛠️ ${devPack.displayNameAr} (${devPack.approxSizeLabel}) — اختياري"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        devCard.addView(TextView(this).apply {
            text = devPack.descriptionAr
            setTextColor(Color.parseColor("#A9B5CC"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(6))
        })
        tvDevStatus = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val devBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnDevAction = pillBtn("⬇️ تنزيل Node + npm + Git", "#6D28D9") {
            if (SandboxInstaller.isPackInstalled(this, devPack.id)) {
                SandboxInstaller.repair(this, devPack.id)
            } else {
                SandboxInstaller.startInstall(this, devPack.id) { runOnUiThread { refreshStatuses() } }
            }
        }
        btnDevDelete = pillBtn("حذف", "#7F1D1D") { confirmDeletePack(devPack) }
        devBtns.addView(btnDevAction, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        devBtns.addView(btnDevDelete)
        devCard.addView(tvDevStatus)
        devCard.addView(devBtns)
        col.addView(devCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== Download progress strip =====
        val dlBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        tvStage = TextView(this).apply {
            text = "جاهز"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
        }
        pbProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        tvDetail = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
        }
        btnCancel = pillBtn("إيقاف التنزيل مؤقتاً", "#B45309") { SandboxInstaller.cancel() }.apply { visibility = View.GONE }
        dlBox.addView(tvStage)
        dlBox.addView(pbProgress)
        dlBox.addView(tvDetail)
        dlBox.addView(btnCancel)
        col.addView(dlBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== Toggles =====
        val toggles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        swDownloads = Switch(this).apply {
            text = "ربط /downloads (قراءة فقط — يتطلب إذن الملفات)"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            isChecked = prefs.sandboxMountDownloads
            setOnCheckedChangeListener { _, checked -> prefs.sandboxMountDownloads = checked }
        }
        swNetwork = Switch(this).apply {
            text = "سماح إنترنت الساندبوكس (pip/curl داخل PRoot)"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            isChecked = prefs.sandboxNetworkEnabled
            setOnCheckedChangeListener { _, checked -> prefs.sandboxNetworkEnabled = checked }
        }
        swAutoApprove = Switch(this).apply {
            text = "موافقة تلقائية لأوامر الشل (بدون سؤال ask_user)"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            isChecked = prefs.sandboxAutoApprove
            setOnCheckedChangeListener { _, checked -> prefs.sandboxAutoApprove = checked }
        }
        toggles.addView(swDownloads)
        toggles.addView(swNetwork)
        toggles.addView(swAutoApprove)

        val togglesBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnGrantFiles = pillBtn("إذن ملفات Downloads", "#2563EB") { openAllFilesPermissionSettings() }
        val btnClearWs = pillBtn("🗑 مسح /workspace", "#B91C1C") {
            SandboxInstaller.clearWorkspace(this)
            toast("🧹 مُسح /workspace")
        }
        togglesBtnRow.addView(btnGrantFiles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        togglesBtnRow.addView(btnClearWs, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        toggles.addView(togglesBtnRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        col.addView(toggles, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== Self-test =====
        val testCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        testCard.addView(TextView(this).apply {
            text = "🧪 اختبار ذاتي (Excel عربي + إنجليزي ثم sandbox_export)"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        testCard.addView(TextView(this).apply {
            text = "يشغّل سكربت Python داخل PRoot: يبني /workspace/sandbox_selftest.xlsx بمحتوى عربي وإنجليزي، ثم " +
                "يصدّره إلى Downloads/LocalSkydive/ ويعرض الزمن والمخرجات."
            setTextColor(Color.parseColor("#A9B5CC"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        })
        val btnSelfTest = pillBtn("▶️ تشغيل الاختبار الذاتي", "#0284C7") { runSelfTest() }
        testCard.addView(btnSelfTest)
        tvSelfTestStatus = TextView(this).apply {
            text = "لم يُشغَّل بعد."
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        }
        tvSelfTestOut = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
            setTextIsSelectable(true)
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minLines = 4
        }
        testCard.addView(tvSelfTestStatus)
        testCard.addView(tvSelfTestOut, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        col.addView(testCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== Mini shell =====
        val shellCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        shellCard.addView(TextView(this).apply {
            text = "🖥️ صندوق أوامر مصغّر (run_linux داخل PRoot · cwd=/workspace)"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        edtCommand = EditText(this).apply {
            hint = "python3 --version  |  ls -la /workspace  |  cat /etc/os-release"
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setSingleLine(true)
        }
        shellCard.addView(edtCommand, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        val btnRunShell = pillBtn("تشغيل الأمر", "#0F766E") { runMiniShell() }
        shellCard.addView(btnRunShell, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        tvShellOut = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
            setTextIsSelectable(true)
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minLines = 3
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        shellCard.addView(tvShellOut, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        col.addView(shellCard)

        return root
    }

    // ==================== الحالة ====================

    private fun refreshStatuses() {
        val health = SandboxHealth(
            prootBinaryPresent = runner.prootBinariesPresent(),
            prootLoaderPresent = runner.prootLoader().isFile,
            pocketSpawnNative = PocketSpawn.isNativeAvailable(),
            rootfsInstalled = runner.isRootfsInstalled(),
            pythonDataPackInstalled = runner.isPythonPackInstalled(),
            devHarnessPackInstalled = runner.isDevPackInstalled(),
            diskUsageBytes = runner.diskUsageBytes()
        )
        val mb = String.format(Locale.US, "%.1f MB", health.diskUsageBytes / (1024.0 * 1024.0))
        val nativeBadge = when {
            health.prootBinaryPresent && health.pocketSpawnNative -> "🟢 PRoot 16KB native + pocket_spawn جاهزان"
            health.prootBinaryPresent -> "🟡 PRoot موجود · pocket_spawn غير محمّل"
            else -> "🔴 PRoot 16KB native غير مبني (NDK/CMake — انظر README_SANDBOX_NATIVE.md)"
        }
        val pyBadge = if (health.pythonDataPackInstalled) "🟢 Python 3.12 + الحِزم مثبّتة" else "⚪ Python 3.12 غير مثبّت"
        val devBadge = if (health.devHarnessPackInstalled) "🟢 Pack المطوّر/الحارنس مثبّت" else "⚪ Pack المطوّر غير مثبّت (اختياري)"
        tvBadges.text = listOf(
            nativeBadge,
            pyBadge,
            devBadge,
            "💾 المساحة المستخدمة: $mb · rootfs: ${if (health.rootfsInstalled) "✅" else "—"}"
        ).joinToString("\n")

        val pyInstalled = health.pythonDataPackInstalled
        tvPyStatus.text = if (pyInstalled) {
            if (health.rootfsInstalled) "🟢 منصّب وجاهز" else "🟡 علامة التثبيت موجودة لكن rootfs ناقص — اضغط «إصلاح»"
        } else "⚪ غير منصّب بعد (${SandboxCatalog.ROOTFS_TARBALL.approxSizeLabel} + ${SandboxCatalog.PYTHON_PACK.approxSizeLabel})"
        tvPyStatus.setTextColor(if (pyInstalled) Color.parseColor("#4ADE80") else Color.parseColor("#94A3B8"))
        btnPyAction.text = if (pyInstalled) "🔧 إصلاح / إعادة تحقق" else "⬇️ تنزيل Python 3.12 + الحِزم"
        btnPyDelete.visibility = if (pyInstalled || health.rootfsInstalled) View.VISIBLE else View.GONE

        val devInstalled = health.devHarnessPackInstalled
        tvDevStatus.text = if (devInstalled) "🟢 منصّب" else "⚪ غير منصّب"
        tvDevStatus.setTextColor(if (devInstalled) Color.parseColor("#4ADE80") else Color.parseColor("#94A3B8"))
        btnDevAction.text = if (devInstalled) "🔧 إصلاح" else "⬇️ تنزيل Node + npm + Git"
        btnDevAction.isEnabled = !health.devHarnessPackInstalled || true
        btnDevDelete.visibility = if (devInstalled) View.VISIBLE else View.GONE
    }

    private fun observeHealthProbe() {
        lifecycleScope.launch {
            val h = runner.healthCheck(runProbe = runner.isPythonPackInstalled())
            if (isFinishing || isDestroyed) return@launch
            if (h.pythonVersion.isNotBlank()) {
                tvBadges.append("\n🐍 ${h.pythonVersion}")
            }
        }
    }

    private fun observeInstaller() {
        lifecycleScope.launch {
            SandboxInstaller.state.collectLatest { st ->
                tvStage.text = st.errorText.ifBlank { st.stageText.ifBlank { "جاهز" } }
                tvStage.setTextColor(
                    if (st.errorText.isNotBlank()) Color.parseColor("#F87171") else Color.parseColor("#CBD5E1")
                )
                pbProgress.visibility = if (st.isBusy) View.VISIBLE else View.GONE
                pbProgress.progress = st.progressPercent
                tvDetail.text = st.detailText
                btnCancel.visibility = if (st.isBusy) View.VISIBLE else View.GONE
                if (!st.isBusy) refreshStatuses()
            }
        }
    }

    // ==================== أفعال ====================

    private fun confirmDeletePack(pack: SandboxPack) {
        AlertDialog.Builder(this)
            .setTitle("🗑 حذف «${pack.displayNameAr}»؟")
            .setMessage(
                if (pack.id == SandboxCatalog.PACK_PYTHON_DATA)
                    "سيُحذف الـrootfs كاملاً مع Python وكل الملفات داخله (بما فيها علامة Pack المطوّر). /workspace لا يُمس."
                else "ستُحذف علامة تثبيت Pack المطوّر (تبقى ملفاته داخل الـrootfs)."
            )
            .setPositiveButton("حذف") { _, _ ->
                SandboxInstaller.deletePack(applicationContext, pack.id)
                refreshStatuses()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun probeHealth() {
        tvBadges.text = "⏳ جاري فحص الصحة (python3 --version)…"
        lifecycleScope.launch {
            val h = runner.healthCheck(runProbe = true)
            if (isFinishing || isDestroyed) return@launch
            refreshStatuses()
            tvBadges.append("\n📋 ${h.detailAr}" + if (h.pythonVersion.isNotBlank()) " · ${h.pythonVersion}" else "")
        }
    }

    private fun runSelfTest() {
        if (!runner.isBaseInstalled() || !runner.isPythonPackInstalled()) {
            tvSelfTestStatus.text = "⚠️ ثبّت «حزمة Python للبيانات» أولاً ثم أعد الاختبار."
            return
        }
        tvSelfTestStatus.text = "⏳ جاري تشغيل الاختبار الذاتي داخل PRoot…"
        tvSelfTestOut.text = ""
        lifecycleScope.launch {
            val started = System.currentTimeMillis()
            val res = runner.runPython(SELF_TEST_SCRIPT, stepIndex = 1, timeoutSec = 60, networkEnabled = false)
            val elapsed = System.currentTimeMillis() - started
            if (isFinishing || isDestroyed) return@launch
            if (!res.ok) {
                tvSelfTestStatus.text = "❌ فشل الاختبار الذاتي خلال ${elapsed}ms"
                tvSelfTestOut.text = res.formatForModel(6000)
                return@launch
            }
            val resolved = runner.resolveWorkspacePath("/workspace/sandbox_selftest.xlsx")
            if (!resolved.ok || resolved.file == null) {
                tvSelfTestStatus.text = "⚠️ اشتغل السكربت لكن الملف الناتج غير موجود: ${resolved.reason}"
                tvSelfTestOut.text = res.formatForModel(6000)
                return@launch
            }
            val exported = SandboxExporter(applicationContext).export(resolved.file, "sandbox_selftest.xlsx")
            val exportLine = if (exported.ok) "📤 ${exported.publicPath}" else "⚠️ ${exported.message}"
            tvSelfTestStatus.text = "✅ اكتمل الاختبار في ${elapsed}ms\n$exportLine"
            tvSelfTestOut.text = res.formatForModel(6000)
            safeLog("🐧 [مختبر Linux] اختبار ذاتي: OK خلال ${elapsed}ms · ${exported.publicPath}")
        }
    }

    private fun runMiniShell() {
        val cmd = edtCommand.text?.toString()?.trim().orEmpty()
        if (cmd.isEmpty()) {
            toast("اكتب أمراً أولاً")
            return
        }
        val verdict = SandboxCommandPolicy.checkShellCommand(cmd, prefs.sandboxNetworkEnabled)
        if (!verdict.allowed) {
            tvShellOut.text = "⛔ ${verdict.reason}"
            return
        }
        val decision = SandboxCommandPolicy.decideForRun("run_linux", prefs.sandboxAutoApprove, isAutomatic = false)
        if (decision.approved) {
            executeShell(cmd)
        } else {
            AlertDialog.Builder(this)
                .setTitle("تشغيل أمر داخل الساندبوكس؟")
                .setMessage("$cmd\n\nسيُنفَّذ داخل PRoot المعزول (cwd=/workspace، بلا مفاتيح API).")
                .setPositiveButton("تشغيل") { _, _ -> executeShell(cmd) }
                .setNegativeButton("إلغاء", null)
                .show()
        }
    }

    private fun executeShell(cmd: String) {
        tvShellOut.text = "⏳ جاري التنفيذ…"
        lifecycleScope.launch {
            val res = runner.runShell(cmd, timeoutSec = SandboxCommandPolicy.DEFAULT_TIMEOUT_SEC)
            if (isFinishing || isDestroyed) return@launch
            tvShellOut.text = res.formatForModel(6_000)
        }
    }

    private fun openAllFilesPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    private fun toast(msg: String) {
        try {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun safeLog(line: String) {
        try {
            com.localskydive.agent.engine.AgentOrchestrator.logEvent(line)
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** سكربت الاختبار الذاتي: Excel عربي/إنجليزي (RTL) عبر openpyxl. */
        val SELF_TEST_SCRIPT: String = """
import time
t0 = time.time()
from openpyxl import Workbook
from openpyxl.styles import Font, Alignment, PatternFill

wb = Workbook()
ws = wb.active
ws.title = "تقرير التقرير"
ws.sheet_view.rightToLeft = True

header_fill = PatternFill("solid", fgColor="1F4E79")
ws["A1"] = "تقرير الاختبار الذاتي — Sandbox Self-Test"
ws["A1"].font = Font(bold=True, size=14)
ws.merge_cells("A1:D1")
ws["A1"].alignment = Alignment(horizontal="center")

heads = ["#", "البيان (Arabic)", "English item", "Value"]
for i, h in enumerate(heads, start=1):
    c = ws.cell(row=3, column=i, value=h)
    c.font = Font(bold=True, color="FFFFFF")
    c.fill = header_fill

rows = [
    ("1", "مبيعات الفرع الرئيسي", "Main branch sales", 12450.5),
    ("2", "ضريبة القيمة المضافة", "VAT 15%", 1867.58),
    ("3", "صافي الربح", "Net profit", 10582.92),
    ("4", "مختلط mixed نص", "Mixed text row", 42),
]
for r, (n, ar, en, val) in enumerate(rows, start=4):
    ws.cell(row=r, column=1, value=n)
    ws.cell(row=r, column=2, value=ar)
    ws.cell(row=r, column=3, value=en)
    ws.cell(row=r, column=4, value=val)

ws.column_dimensions["A"].width = 6
ws.column_dimensions["B"].width = 30
ws.column_dimensions["C"].width = 30
ws.column_dimensions["D"].width = 14

out = "/workspace/sandbox_selftest.xlsx"
wb.save(out)
print("SELFTEST_OK " + out)
print("rows=%d elapsed=%.2fs" % (len(rows) + 1, time.time() - t0))
""".trimIndent()
    }
}
