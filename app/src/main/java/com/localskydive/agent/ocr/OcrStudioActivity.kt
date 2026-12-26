package com.localskydive.agent.ocr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.accessibility.OnDeviceOcrRegistry
import com.localskydive.agent.config.AgentPreferences
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * «مركز القراءة والـ OCR الثوري» —
 * إدارة وتحميل محركات OCR العربية والإنجليزية المحلية (Nuqta-Arabic-OCR-0.8B GGUF + PP-OCRv5 Arabic ONNX)،
 * وتفعيل إذن قراءة مجلد Downloads، وتجربة قراءة آخر PDF أو أي صورة/مستند مباشرة.
 */
class OcrStudioActivity : AppCompatActivity() {

    private lateinit var docTool: DeviceDocumentTool
    private lateinit var prefs: AgentPreferences

    private lateinit var tvStorageStatus: TextView
    private lateinit var btnGrantStorage: Button

    private lateinit var tvNuqtaStatus: TextView
    private lateinit var btnNuqtaAction: Button
    private lateinit var btnNuqtaDelete: Button

    private lateinit var tvOnnxStatus: TextView
    private lateinit var btnOnnxAction: Button
    private lateinit var btnOnnxDelete: Button

    private lateinit var tvDownloadStage: TextView
    private lateinit var pbDownload: ProgressBar
    private lateinit var tvDownloadDetail: TextView
    private lateinit var btnCancelDownload: Button

    private lateinit var spinnerEngine: Spinner
    private lateinit var tvResultStatus: TextView
    private lateinit var tvResultBody: TextView

    private val engineIds = listOf("auto", "nuqta", "onnx", "deepseek")
    private val engineLabels = listOf(
        "تلقائي (PDF رقمي → Nuqta → ONNX)",
        "Nuqta-Arabic-OCR 0.8B (أوفلاين · #1 عربي+جداول)",
        "PP-OCRv5 Arabic ONNX (أوفلاين · فائق السرعة)",
        "DeepSeek Files API (يتطلب api.deepseek.com)"
    )

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runExtractionOnUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        docTool = DeviceDocumentTool(this)
        prefs = AgentPreferences(this)
        setContentView(buildUi())
        refreshStatuses()
        observeDownloads()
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

        // Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = pillBtn("رجوع", "#1E2636") { finish() }
        val tvTitle = TextView(this).apply {
            text = "👁️ مركز القراءة والـ OCR الثوري"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), 0, 0, 0)
        }
        headerRow.addView(btnBack)
        headerRow.addView(tvTitle)
        col.addView(headerRow)

        col.addView(TextView(this).apply {
            text = "قراءة فورية للـ PDF والـ DOCX والصور والشاشات عربي + إنجليزي أوفلاين (Nuqta 0.8B · PP-OCRv5 ONNX · DeepSeek Files API)"
            setTextColor(Color.parseColor("#9BA7BE"))
            textSize = 12f
            setPadding(0, dp(6), 0, dp(14))
        })

        // Card 1: Storage Permission for Downloads
        val storageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        storageCard.addView(TextView(this).apply {
            text = "📂 الوصول المباشر لمجلد Downloads"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        tvStorageStatus = TextView(this).apply {
            setTextColor(Color.parseColor("#A9B5CC"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        }
        btnGrantStorage = pillBtn("تفعيل إذن قراءة ملفات Downloads", "#2563EB") {
            openAllFilesPermissionSettings()
        }
        storageCard.addView(tvStorageStatus)
        storageCard.addView(btnGrantStorage)
        col.addView(storageCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // Card 2: Nuqta-Arabic-OCR-0.8B
        val nuqtaCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.parseColor("#2E5BFF"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        nuqtaCard.addView(TextView(this).apply {
            text = "🇸🇦 ${OcrEngineCatalog.NUQTA_0_8B.displayName} (${OcrEngineCatalog.NUQTA_0_8B.approxSizeLabel})"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        nuqtaCard.addView(TextView(this).apply {
            text = OcrEngineCatalog.NUQTA_0_8B.subtitleAr
            setTextColor(Color.parseColor("#A9B5CC"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(6))
        })
        tvNuqtaStatus = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val nuqtaBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnNuqtaAction = pillBtn("تحميل Nuqta 0.8B", "#16A34A") {
            OcrModelDownloadManager.startDownload(this, OcrEngineCatalog.NUQTA_0_8B) {
                runOnUiThread { refreshStatuses() }
            }
        }
        btnNuqtaDelete = pillBtn("حذف", "#7F1D1D") {
            NuqtaOcrServer.stop()
            OcrModelDownloadManager.deletePack(this, OcrEngineCatalog.NUQTA_0_8B)
            refreshStatuses()
        }
        nuqtaBtns.addView(btnNuqtaAction, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        nuqtaBtns.addView(btnNuqtaDelete)
        nuqtaCard.addView(tvNuqtaStatus)
        nuqtaCard.addView(nuqtaBtns)
        col.addView(nuqtaCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // Card 3: PP-OCRv5 Arabic+English ONNX
        val onnxCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.parseColor("#0EA5E9"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        onnxCard.addView(TextView(this).apply {
            text = "⚡ ${OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.displayName} (${OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.approxSizeLabel})"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        onnxCard.addView(TextView(this).apply {
            text = OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX.subtitleAr
            setTextColor(Color.parseColor("#A9B5CC"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(6))
        })
        tvOnnxStatus = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val onnxBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnOnnxAction = pillBtn("تحميل PP-OCRv5 ONNX (~12MB)", "#0284C7") {
            OcrModelDownloadManager.startDownload(this, OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX) {
                OnDeviceOcrRegistry.registerBackend(PpOcrV5OnnxBackend(applicationContext))
                runOnUiThread { refreshStatuses() }
            }
        }
        btnOnnxDelete = pillBtn("حذف", "#7F1D1D") {
            OcrModelDownloadManager.deletePack(this, OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX)
            refreshStatuses()
        }
        onnxBtns.addView(btnOnnxAction, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        onnxBtns.addView(btnOnnxDelete)
        onnxCard.addView(tvOnnxStatus)
        onnxCard.addView(onnxBtns)
        col.addView(onnxCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // Download progress strip
        val dlBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        tvDownloadStage = TextView(this).apply {
            text = "جاهز للتحميل"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
        }
        pbDownload = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        tvDownloadDetail = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
        }
        btnCancelDownload = pillBtn("إيقاف التحميل مؤقتاً", "#B45309") {
            OcrModelDownloadManager.cancelDownload()
        }.apply { visibility = View.GONE }
        dlBox.addView(tvDownloadStage)
        dlBox.addView(pbDownload)
        dlBox.addView(tvDownloadDetail)
        dlBox.addView(btnCancelDownload)
        col.addView(dlBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) })

        // Card 4: Live Test & Instant Extraction
        val testCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        testCard.addView(TextView(this).apply {
            text = "🧪 تجربة فورية على ملفاتك"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        })
        spinnerEngine = Spinner(this).apply {
            adapter = ArrayAdapter(this@OcrStudioActivity, android.R.layout.simple_spinner_dropdown_item, engineLabels)
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        testCard.addView(spinnerEngine, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        val testBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnLatestPdf = pillBtn("📄 قراءة آخر PDF", "#7C3AED") { runLatestPdfTest() }
        val btnPickFile = pillBtn("🖼️ اختر صورة / PDF", "#0F766E") {
            filePicker.launch(arrayOf("application/pdf", "image/*", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "text/*"))
        }
        testBtns.addView(btnLatestPdf, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        testBtns.addView(btnPickFile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        testCard.addView(testBtns)

        tvResultStatus = TextView(this).apply {
            text = "اختر ملفاً أو اضغط «قراءة آخر PDF» للتجربة."
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(6))
        }
        tvResultBody = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12.5f
            setTextIsSelectable(true)
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minLines = 6
        }
        val btnCopy = pillBtn("📋 نسخ النص المستخرج", "#334155") {
            val txt = tvResultBody.text?.toString().orEmpty()
            if (txt.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("OCR Result", txt))
                Toast.makeText(this, "تم نسخ النص ✅", Toast.LENGTH_SHORT).show()
            }
        }
        testCard.addView(tvResultStatus)
        testCard.addView(tvResultBody, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
        testCard.addView(btnCopy)
        col.addView(testCard)

        return root
    }

    private fun refreshStatuses() {
        val hasFiles = docTool.hasAllFilesAccess()
        tvStorageStatus.text = if (hasFiles) {
            "🟢 مفعّل — الوكيل يقرأ آخر PDF/Word/صور في Downloads خلال أقل من ثانية!"
        } else {
            "🟡 غير مفعّل — فعّله مرة واحدة ليصل الوكيل لكل ملفات Downloads مباشرة بدون فتح My Files."
        }
        btnGrantStorage.visibility = if (hasFiles) View.GONE else View.VISIBLE

        val nuqtaOk = OcrModelDownloadManager.isPackDownloaded(this, OcrEngineCatalog.NUQTA_0_8B)
        tvNuqtaStatus.text = if (nuqtaOk) "🟢 محمّل وجاهز أوفلاين (بورت 8082)" else "⚪ غير محمّل بعد"
        tvNuqtaStatus.setTextColor(if (nuqtaOk) Color.parseColor("#4ADE80") else Color.parseColor("#94A3B8"))
        btnNuqtaAction.text = if (nuqtaOk) "✅ مثبّت (Nuqta 0.8B)" else "⬇️ تحميل Nuqta 0.8B (~730MB)"
        btnNuqtaAction.isEnabled = !nuqtaOk
        btnNuqtaDelete.visibility = if (nuqtaOk) View.VISIBLE else View.GONE

        val onnxOk = OcrModelDownloadManager.isPackDownloaded(this, OcrEngineCatalog.PP_OCRV5_ARABIC_ONNX)
        tvOnnxStatus.text = if (onnxOk) "🟢 محمّل وجاهز (مربوط بتسمية الأزرار و ocr_screen)" else "⚪ غير محمّل بعد"
        tvOnnxStatus.setTextColor(if (onnxOk) Color.parseColor("#38BDF8") else Color.parseColor("#94A3B8"))
        btnOnnxAction.text = if (onnxOk) "✅ مثبّت (PP-OCRv5 ONNX)" else "⬇️ تحميل PP-OCRv5 ONNX (~12MB)"
        btnOnnxAction.isEnabled = !onnxOk
        btnOnnxDelete.visibility = if (onnxOk) View.VISIBLE else View.GONE
    }

    private fun observeDownloads() {
        lifecycleScope.launch {
            OcrModelDownloadManager.state.collectLatest { st ->
                tvDownloadStage.text = st.errorText.ifBlank { st.stageText.ifBlank { "جاهز للتحميل" } }
                tvDownloadStage.setTextColor(
                    if (st.errorText.isNotBlank()) Color.parseColor("#F87171") else Color.parseColor("#CBD5E1")
                )
                pbDownload.visibility = if (st.isDownloading) View.VISIBLE else View.GONE
                pbDownload.progress = st.progressPercent
                tvDownloadDetail.text = st.detailText
                btnCancelDownload.visibility = if (st.isDownloading) View.VISIBLE else View.GONE
                if (!st.isDownloading) refreshStatuses()
            }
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

    private fun selectedEngineId(): String = engineIds.getOrElse(spinnerEngine.selectedItemPosition) { "auto" }

    private fun runLatestPdfTest() {
        val eng = selectedEngineId()
        tvResultStatus.text = "⏳ جاري قراءة آخر PDF في Downloads ($eng)..."
        tvResultBody.text = ""
        lifecycleScope.launch {
            val res = docTool.readDocument(
                fileQuery = "latest pdf",
                question = "استخرج النص كاملاً بدقة",
                maxPages = 5,
                enginePref = eng,
                baseUrl = prefs.externalBaseUrl,
                apiKey = prefs.externalApiKey,
                modelName = prefs.externalModelName
            )
            tvResultStatus.text = if (res.ok) "✅ تم الاستخراج بنجاح" else "❌ فشل الاستخراج"
            tvResultBody.text = res.output
        }
    }

    private fun runExtractionOnUri(uri: Uri) {
        val eng = selectedEngineId()
        val displayName = resolveDisplayName(uri)
        tvResultStatus.text = "⏳ جاري تحليل «$displayName» ($eng)..."
        tvResultBody.text = ""
        lifecycleScope.launch {
            val res = docTool.readUriDocument(
                uri = uri,
                displayName = displayName,
                question = "استخرج النص كاملاً بدقة",
                maxPages = 5,
                enginePref = eng,
                baseUrl = prefs.externalBaseUrl,
                apiKey = prefs.externalApiKey,
                modelName = prefs.externalModelName
            )
            tvResultStatus.text = if (res.ok) "✅ تم الاستخراج من «$displayName»" else "❌ فشل الاستخراج"
            tvResultBody.text = res.output
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx) ?: "document"
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document"
    }
}
