package com.localskydive.agent.ui

import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.R
import com.localskydive.agent.widget.AgentWidgetData
import com.localskydive.agent.widget.AgentWidgetFormat
import com.localskydive.agent.widget.AgentWidgetPolicy
import com.localskydive.agent.widget.AgentWidgetPrompt
import com.localskydive.agent.widget.AgentWidgetProvider
import com.localskydive.agent.widget.AgentWidgetDesigner
import com.localskydive.agent.widget.AgentWidgetSpec
import com.localskydive.agent.widget.AgentWidgetViews
import com.localskydive.agent.widget.WidgetDataSnapshot
import com.localskydive.agent.widget.WidgetDesign
import com.localskydive.agent.widget.WidgetInventedFacts
import com.localskydive.agent.widget.WidgetLibraryStore
import com.localskydive.agent.widget.WidgetStored
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

class WidgetDesignerActivity : AppCompatActivity() {

    private lateinit var btnBack: TextView
    private lateinit var edtDescription: EditText
    private lateinit var txtDescriptionCount: TextView
    private lateinit var btnGenerate: Button
    private lateinit var txtStatus: TextView
    private lateinit var previewContainer: LinearLayout
    private lateinit var txtPreviewButtons: TextView
    private lateinit var btnAddHome: Button
    private lateinit var btnEditFields: Button
    private lateinit var btnRefresh: Button
    private lateinit var txtHomeStatus: TextView

    private var calendarAnswer: CompletableDeferred<Boolean>? = null
    private val calendarPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        calendarAnswer?.complete(granted)
    }
    private val editFieldsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) loadStoredAndSnapshot()
    }
    private var generating: Boolean = false
    private var designs: List<WidgetDesign> = emptyList()
    private var selectedId: String? = null
    private lateinit var designList: LinearLayout
    private var generationJob: Job? = null
    private var snapshot: WidgetDataSnapshot = WidgetDataSnapshot(today = LocalDate.now())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_widget_designer)
        bindViews()
        setupListeners()
        loadStoredAndSnapshot()
    }

    override fun onDestroy() {
        try {
            generationJob?.cancel()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun bindViews() {
        btnBack = findViewById(R.id.btnWidgetBack)
        edtDescription = findViewById(R.id.edtWidgetDescription)
        txtDescriptionCount = findViewById(R.id.txtWidgetDescriptionCount)
        btnGenerate = findViewById(R.id.btnWidgetGenerate)
        txtStatus = findViewById(R.id.txtWidgetStatus)
        designList = findViewById(R.id.widgetDesignList)
        previewContainer = findViewById(R.id.widgetPreviewContainer)
        txtPreviewButtons = findViewById(R.id.txtWidgetPreviewButtons)
        btnAddHome = findViewById(R.id.btnWidgetAddHome)
        btnEditFields = findViewById(R.id.btnWidgetEditFields)
        btnRefresh = findViewById(R.id.btnWidgetRefresh)
        txtHomeStatus = findViewById(R.id.txtWidgetHomeStatus)
    }

    private fun setupListeners() {
        btnBack.setOnClickListener { finish() }
        edtDescription.filters = arrayOf(InputFilter.LengthFilter(AgentWidgetPrompt.MAX_DESCRIPTION_CHARS))
        edtDescription.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshDescriptionCount()
            }
        })
        btnGenerate.setOnClickListener { startGenerate() }
        btnRefresh.setOnClickListener { refreshAll() }
        btnAddHome.setOnClickListener { addToHome() }
        btnEditFields.setOnClickListener { openFieldEditor() }
        refreshDescriptionCount()
    }

    private fun refreshDescriptionCount() {
        val n = edtDescription.text?.length ?: 0
        txtDescriptionCount.text = "$n / ${AgentWidgetPrompt.MAX_DESCRIPTION_CHARS}"
        txtDescriptionCount.setTextColor(
            if (n >= AgentWidgetPrompt.MAX_DESCRIPTION_CHARS) 0xFFF59E0B.toInt() else 0xFFB8C2CE.toInt()
        )
    }

    private fun loadStoredAndSnapshot(force: Boolean = false) {
        lifecycleScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    val library = WidgetLibraryStore.get(applicationContext)
                    library.adopt(AgentWidgetProvider.ids(applicationContext))
                    designs = library.list()
                    val design = designs.firstOrNull { it.id == selectedId } ?: designs.firstOrNull()
                    selectedId = design?.id
                    val stored: WidgetStored = design?.let { WidgetStored.Spec(it.spec) } ?: WidgetStored.Missing
                    val snap = try {
                        AgentWidgetData.loadSnapshot(applicationContext, design?.spec, force, designId = design?.id.orEmpty())
                    } catch (_: Throwable) {
                        WidgetDataSnapshot(today = LocalDate.now())
                    }
                    stored to snap
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (isFinishing || isDestroyed) return@launch
            if (loaded == null) {
                txtStatus.text = "⚠️ Could not read the widget data"
                return@launch
            }
            val (stored, snap) = loaded
            snapshot = snap
            renderStored(stored)
            renderDesigns()
        }
    }

    private fun renderDesigns() {
        designList.removeAllViews()
        val density = resources.displayMetrics.density
        fun label(value: String, size: Float, color: Int) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            val p = (10 * density).toInt()
            setPadding(p, p, p, p)
        }
        if (designs.isEmpty()) designList.addView(label("No saved design yet.", 11f, getColor(R.color.text_secondary)))
        for (d in designs) {
            val title = AgentWidgetPolicy.titleOf(d.spec)
            val row = LinearLayout(this)
            val open = label((if (d.id == selectedId) "✅ " else "🧩 ") + title, 13f, getColor(R.color.text_primary))
            open.setOnClickListener {
                if (generating) return@setOnClickListener
                selectedId = d.id
                loadStoredAndSnapshot()
            }
            row.addView(open, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val delete = label("🗑️", 15f, getColor(R.color.text_primary)).apply { contentDescription = "Delete $title" }
            delete.setOnClickListener { confirmDelete(d, title) }
            row.addView(delete)
            designList.addView(row)
        }
    }

    private fun confirmDelete(design: WidgetDesign, title: String) {
        if (generating) return
        AlertDialog.Builder(this)
            .setTitle("Delete “$title”?")
            .setMessage("If it is on your home screen it will stop working. This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { WidgetLibraryStore.get(applicationContext).delete(design.id) }
                    loadStoredAndSnapshot()
                    AgentWidgetProvider.refreshAll(applicationContext)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderStored(stored: WidgetStored) {
        when (stored) {
            is WidgetStored.Spec -> {
                renderSpec(stored.spec)
                txtStatus.text = "📋 Saved design: ${AgentWidgetPolicy.summaryLine(stored.spec)}" + sourcesLine(stored.spec)
            }
            is WidgetStored.Error -> {
                renderError(stored.message)
                txtStatus.text = "⚠️ ${stored.message}"
            }
            WidgetStored.Missing -> {
                renderError("🧩 No widget yet")
                txtStatus.text = "Describe the widget above, then tap “✨ Create widget”."
            }
        }
    }

    private fun addPreview(parent: LinearLayout, w: Float, h: Float, build: () -> RemoteViews) {
        val density = resources.displayMetrics.density
        val frame = FrameLayout(this)
        parent.addView(
            frame,
            LinearLayout.LayoutParams((w * density).toInt(), (h * density).toInt()).apply {
                topMargin = (8 * density).toInt()
                marginEnd = (8 * density).toInt()
            }
        )
        try {
            frame.addView(build().apply(applicationContext, frame))
        } catch (t: Throwable) {
            frame.addView(TextView(this).apply { text = "⚠️ Preview failed: ${t.javaClass.simpleName}" })
        }
    }

    private fun renderSpec(spec: AgentWidgetSpec) {
        btnEditFields.visibility = if (spec.fields.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        previewContainer.removeAllViews()
        val metrics = resources.displayMetrics
        val full = (metrics.widthPixels / metrics.density - 56f).coerceIn(220f, 420f)
        fun views(w: Float, h: Float) = AgentWidgetViews.buildDesign(applicationContext, spec, snapshot, 0, w, h, interactive = false)
        addPreview(previewContainer, full, 180f) { views(full, 180f) }
        val small = LinearLayout(this)
        previewContainer.addView(small)
        val half = (full - 16f) / 2
        addPreview(small, half, half) { views(half, half) }
        addPreview(small, half, 75f) { views(half, 75f) }
        txtPreviewButtons.text = if (spec.buttons.isEmpty()) {
            "Buttons: —"
        } else {
            "Buttons:\n" + spec.buttons.joinToString("\n") { "🔘 ${it.label} — ${it.describe()}" }
        }
    }

    private fun renderError(message: String) {
        btnEditFields.visibility = android.view.View.GONE
        previewContainer.removeAllViews()
        addPreview(previewContainer, 300f, 130f) { AgentWidgetViews.buildError(applicationContext, message, interactive = false) }
        txtPreviewButtons.text = "Buttons: —"
    }

    private fun sourcesLine(spec: AgentWidgetSpec): String {
        val hosts = spec.data.filter { it.calendar == null }.mapNotNull { android.net.Uri.parse(it.url).host }.distinct()
        val calendar = spec.data.firstOrNull { it.calendar != null }?.let { s ->
            "\n📅 Reads your phone's calendar" + (if (s.calendar.isNullOrBlank()) "" else " for events matching “${s.calendar}”") + " (on the phone only)" +
                "\n" + matchedEvents(s.id)
        }.orEmpty()
        return calendar + if (hosts.isEmpty()) "" else "\n📡 Gets its data from: ${hosts.joinToString(", ")}"
    }

    private fun matchedEvents(sourceId: String): String {
        val events = (snapshot.web[sourceId] as? org.json.JSONObject)?.optJSONArray("events")
        if (events == null || events.length() == 0) return "⚠️ No matching upcoming event in the calendar"
        return "✔️ Found: " + (0 until minOf(events.length(), 3)).joinToString(", ") { i ->
            val e = events.getJSONObject(i)
            "“${e.optString("title")}” ${e.optString("day_month")}"
        }
    }

    private suspend fun requestCalendar(): Boolean = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        calendarAnswer = answer
        calendarPermission.launch(android.Manifest.permission.READ_CALENDAR)
        answer.await()
    }

    private fun startGenerate() {
        if (generating) return
        val desc = edtDescription.text?.toString().orEmpty().trim()
        if (desc.isEmpty()) {
            toast("⚠️ Describe the widget first")
            return
        }
        if (desc.length > AgentWidgetPrompt.MAX_DESCRIPTION_CHARS) {
            toast("⚠️ The description is longer than ${AgentWidgetPrompt.MAX_DESCRIPTION_CHARS} characters")
            return
        }
        generating = true
        btnGenerate.isEnabled = false
        btnGenerate.text = "⏳ Designing…"
        txtStatus.text = "🧠 Designing the widget and testing its data sources… (up to ${AgentWidgetDesigner.MAX_ATTEMPTS} attempts)"
        generationJob?.cancel()
        generationJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    AgentWidgetDesigner.generate(applicationContext, desc, onProgress = { line ->
                        runOnUiThread { if (generating) txtStatus.text = line }
                    }, requestCalendar = ::requestCalendar)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                null
            }
            try {
                if (isFinishing || isDestroyed) return@launch
                if (result == null) {
                    txtStatus.text = "❌ Could not create the design — try again"
                    return@launch
                }
                val spec = result.spec
                if (spec != null) {
                    val saved = try {
                        withContext(Dispatchers.IO) {
                            val library = WidgetLibraryStore.get(applicationContext)
                            library.adopt(AgentWidgetProvider.ids(applicationContext))
                            val id = library.add(spec, System.currentTimeMillis())
                            if (id != null) {
                                selectedId = id
                                designs = library.list()
                            }
                            id != null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    snapshot = try {
                        withContext(Dispatchers.IO) { AgentWidgetData.loadSnapshot(applicationContext, spec, designId = selectedId.orEmpty()) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        snapshot
                    }
                    if (isFinishing || isDestroyed) return@launch
                    renderSpec(spec)
                    renderDesigns()
                    txtStatus.text = if (saved) {
                        "✅ Design saved (${result.elapsedMs}ms) — ${AgentWidgetPolicy.summaryLine(spec)}${sourcesLine(spec)}\n" +
                            "📌 Tap “Add the selected widget to the home screen”, then “Add”. Widgets you already have do not change." +
                            WidgetInventedFacts.guessedDates(spec, desc).let {
                                if (it.isEmpty()) "" else "\n⚠️ The model chose the date ${it.joinToString(", ")}; you did not write it. Please check it."
                            }
                    } else {
                        "⚠️ The design was created but could not be saved"
                    }
                    AgentWidgetProvider.refreshAll(applicationContext)
                } else {
                    val msg = result.error.ifBlank { "Could not create the design" }
                    if (result.invalidSchema) {
                        renderError(msg)
                        txtStatus.text = "⚠️ $msg\nNothing was saved — adjust the description and try again."
                    } else {
                        txtStatus.text = "❌ $msg"
                    }
                }
            } finally {
                generating = false
                if (!isFinishing && !isDestroyed) {
                    btnGenerate.isEnabled = true
                    btnGenerate.text = "✨ Create widget"
                }
            }
        }
    }

    private fun openFieldEditor() {
        val design = designs.firstOrNull { it.id == selectedId } ?: return
        if (design.spec.fields.isEmpty()) return
        val intent = android.content.Intent(this, WidgetInputActivity::class.java)
            .putExtra(WidgetInputActivity.EXTRA_DESIGN_ID, design.id)
        editFieldsLauncher.launch(intent)
    }

    private fun refreshAll() {
        if (generating) {
            toast("⏳ Wait until the design is ready")
            return
        }
        txtStatus.text = "🔄 Refreshing data…"
        loadStoredAndSnapshot(force = true)
        AgentWidgetProvider.refreshAll(applicationContext, force = true)
    }

    private fun addToHome() {
        if (!AgentWidgetProvider.isPinSupported(this)) {
            txtHomeStatus.text =
                "⚠️ Your launcher does not support adding widgets from apps — add “🧩 Describe-a-Widget” from the home screen's widget list."
            toast("⚠️ Add the widget from the home screen's widget list")
            return
        }
        val design = designs.firstOrNull { it.id == selectedId }
        if (design == null) {
            toast("⚠️ Create a design first")
            return
        }
        if (AgentWidgetProvider.requestPin(this, design.id)) {
            txtHomeStatus.text =
                "📌 Asked to add “${AgentWidgetPolicy.titleOf(design.spec)}” — tap “Add” in the launcher's dialog. To change the design of an existing widget: long-press it → Settings."
        } else {
            txtHomeStatus.text = "⚠️ Could not request the widget — add it from the home screen's widget list."
        }
    }

    private fun toast(message: String) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }
}
