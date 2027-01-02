package com.localskydive.agent.ui

import android.app.DatePickerDialog
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.R
import com.localskydive.agent.widget.AgentWidgetFormat
import com.localskydive.agent.widget.AgentWidgetPolicy
import com.localskydive.agent.widget.AgentWidgetProvider
import com.localskydive.agent.widget.AgentWidgetSpec
import com.localskydive.agent.widget.WidgetField
import com.localskydive.agent.widget.WidgetFieldEntry
import com.localskydive.agent.widget.WidgetLibrary
import com.localskydive.agent.widget.WidgetLibraryStore
import com.localskydive.agent.widget.WidgetStateStore
import com.localskydive.agent.widget.WidgetStored
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * Input screen for editing a widget's manual fields (`fields`).
 * Supports opening all fields or a single quick-entry field (e.g. a "+ Odometer" button).
 * Values are stored locally on the device only.
 */
class WidgetInputActivity : AppCompatActivity() {

    private var widgetId: Int = 0
    private var designId: String = ""
    private var focusFieldId: String = ""
    private var currentSpec: AgentWidgetSpec? = null

    private val valueGetters = LinkedHashMap<String, () -> String>()
    private val prevGetters = LinkedHashMap<String, () -> Pair<String, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(EXTRA_WIDGET_ID, 0) ?: 0
        focusFieldId = intent?.getStringExtra(EXTRA_FIELD_ID).orEmpty().trim()
        val explicitDesignId = intent?.getStringExtra(EXTRA_DESIGN_ID).orEmpty().trim()

        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val library = WidgetLibraryStore.get(applicationContext)
                val resolvedId = explicitDesignId.ifEmpty { library.designOf(widgetId).orEmpty() }
                if (resolvedId.isEmpty()) return@withContext null
                val spec = (library.load(resolvedId) as? WidgetStored.Spec)?.spec ?: return@withContext null
                if (spec.fields.isEmpty()) return@withContext null
                val today = LocalDate.now()
                val (entries, _) = WidgetStateStore.loadFields(applicationContext, resolvedId, spec.fields, today)
                Triple(resolvedId, spec, entries to today)
            }
            if (isFinishing || isDestroyed) return@launch
            if (loaded == null) {
                finish()
                return@launch
            }
            designId = loaded.first
            currentSpec = loaded.second
            val (entries, today) = loaded.third
            val shown = if (focusFieldId.isNotEmpty()) {
                loaded.second.fields.filter { it.id == focusFieldId }.ifEmpty { loaded.second.fields }
            } else {
                loaded.second.fields
            }
            buildUi(loaded.second, shown, entries, today)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(
        spec: AgentWidgetSpec,
        shown: List<WidgetField>,
        entries: Map<String, WidgetFieldEntry>,
        today: LocalDate
    ) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_dark)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val titleText = if (shown.size == 1 && focusFieldId.isNotEmpty()) {
            "✏️ ${shown[0].label}"
        } else {
            "✏️ ${AgentWidgetPolicy.titleOf(spec)}"
        }
        root.addView(TextView(this).apply {
            text = titleText
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Values are stored on your phone only and the widget updates immediately after saving."
            textSize = 11f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(2), 0, dp(10))
        })

        val scroll = ScrollView(this).apply {
            isFillViewport = false
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(list)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = dp(12)
            }
        )

        for (field in shown) {
            val entry = entries[field.id] ?: WidgetFieldEntry(field.defaultValue(today), today.toString())
            addFieldRow(list, field, entry, today)
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val saveBtn = Button(this).apply {
            text = "💾 Save"
            textSize = 13f
            setTextColor(getColor(R.color.text_primary))
            setBackgroundColor(getColor(R.color.accent_blue_deep))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setOnClickListener { saveAndClose(shown, today) }
        }
        val cancelBtn = TextView(this).apply {
            text = "Cancel"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.text_secondary))
            setBackgroundResource(R.drawable.bg_pill_dark)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener { finish() }
        }
        actions.addView(
            saveBtn,
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }
        )
        actions.addView(cancelBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        root.addView(actions)

        setContentView(root)
    }

    private fun addFieldRow(
        parent: LinearLayout,
        field: WidgetField,
        entry: WidgetFieldEntry,
        today: LocalDate
    ) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val labelSuffix = if (field.unit.isNotEmpty()) " (${field.unit})" else ""
        card.addView(TextView(this).apply {
            text = field.label + labelSuffix
            textSize = 13f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        })

        when (field.type) {
            WidgetField.TYPE_DATE -> {
                var chosen = AgentWidgetFormat.parseDate(entry.value)?.toString() ?: today.toString()
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val datePill = TextView(this).apply {
                    text = "📅 $chosen"
                    textSize = 13f
                    setTextColor(getColor(R.color.text_primary))
                    setBackgroundResource(R.drawable.bg_input_box)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                datePill.setOnClickListener {
                    openDatePicker(chosen, today) { picked ->
                        chosen = picked
                        datePill.text = "📅 $chosen"
                    }
                }
                val todayBtn = TextView(this).apply {
                    text = "Today"
                    textSize = 11f
                    setTextColor(getColor(R.color.text_primary))
                    setBackgroundResource(R.drawable.bg_pill_dark)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setOnClickListener {
                        chosen = today.toString()
                        datePill.text = "📅 $chosen"
                    }
                }
                row.addView(datePill, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                row.addView(todayBtn)
                card.addView(row)
                valueGetters[field.id] = { chosen }
            }
            WidgetField.TYPE_NUMBER -> {
                val input = EditText(this).apply {
                    setText(entry.value)
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                    textSize = 14f
                    setTextColor(getColor(R.color.text_primary))
                    setHintTextColor(getColor(R.color.text_muted))
                    setBackgroundResource(R.drawable.bg_input_box)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setSingleLine(true)
                }
                card.addView(input)
                valueGetters[field.id] = { input.text?.toString().orEmpty().trim() }

                if (field.history) {
                    if (entry.prevValue.isNotBlank()) {
                        card.addView(TextView(this).apply {
                            val dText = if (entry.prevDate.isNotBlank()) " (${entry.prevDate})" else ""
                            text = "Saved previous: ${entry.prevValue}${if (field.unit.isNotEmpty()) " ${field.unit}" else ""}$dText"
                            textSize = 10f
                            setTextColor(getColor(R.color.text_secondary))
                            setPadding(0, dp(4), 0, 0)
                        })
                    }
                    val toggle = TextView(this).apply {
                        text = "▾ Previous reading (optional, for daily rate)"
                        textSize = 11f
                        setTextColor(getColor(R.color.accent_blue))
                        setPadding(0, dp(6), 0, dp(2))
                    }
                    var prevDate = AgentWidgetFormat.parseDate(entry.prevDate)?.toString() ?: today.minusDays(7).toString()
                    val prevRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        visibility = View.GONE
                    }
                    val prevInput = EditText(this).apply {
                        hint = "Previous value"
                        setText(entry.prevValue)
                        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                        textSize = 12f
                        setTextColor(getColor(R.color.text_primary))
                        setHintTextColor(getColor(R.color.text_muted))
                        setBackgroundResource(R.drawable.bg_input_box)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        setSingleLine(true)
                    }
                    val prevDateBtn = TextView(this).apply {
                        text = "📅 $prevDate"
                        textSize = 11f
                        setTextColor(getColor(R.color.text_primary))
                        setBackgroundResource(R.drawable.bg_pill_dark)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                    }
                    prevDateBtn.setOnClickListener {
                        openDatePicker(prevDate, today) { picked ->
                            prevDate = picked
                            prevDateBtn.text = "📅 $prevDate"
                        }
                    }
                    prevRow.addView(prevInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                    prevRow.addView(prevDateBtn)
                    toggle.setOnClickListener {
                        val open = prevRow.visibility == View.VISIBLE
                        prevRow.visibility = if (open) View.GONE else View.VISIBLE
                        toggle.text = if (open) "▾ Previous reading (optional, for daily rate)" else "▴ Hide previous reading"
                    }
                    card.addView(toggle)
                    card.addView(prevRow)
                    prevGetters[field.id] = {
                        val pv = prevInput.text?.toString().orEmpty().trim()
                        if (prevRow.visibility == View.VISIBLE && pv.isNotEmpty()) pv to prevDate else "" to ""
                    }
                }
            }
            else -> {
                val input = EditText(this).apply {
                    setText(entry.value)
                    inputType = InputType.TYPE_CLASS_TEXT
                    textSize = 14f
                    setTextColor(getColor(R.color.text_primary))
                    setHintTextColor(getColor(R.color.text_muted))
                    setBackgroundResource(R.drawable.bg_input_box)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setSingleLine(true)
                }
                card.addView(input)
                valueGetters[field.id] = { input.text?.toString().orEmpty().trim() }
            }
        }
        parent.addView(card)
    }

    private fun openDatePicker(initial: String, fallback: LocalDate, onPicked: (String) -> Unit) {
        val d = AgentWidgetFormat.parseDate(initial) ?: fallback
        DatePickerDialog(
            this,
            { _, y, m, day -> onPicked(LocalDate.of(y, m + 1, day).toString()) },
            d.year,
            d.monthValue - 1,
            d.dayOfMonth
        ).show()
    }

    private fun saveAndClose(shown: List<WidgetField>, today: LocalDate) {
        val spec = currentSpec ?: return
        val updates = LinkedHashMap<String, String>()
        val prevOverrides = LinkedHashMap<String, Pair<String, String>>()
        for (f in shown) {
            val raw = valueGetters[f.id]?.invoke().orEmpty()
            if (f.type == WidgetField.TYPE_NUMBER && raw.isNotEmpty() &&
                AgentWidgetFormat.latinDigits(raw).toDoubleOrNull()?.isFinite() != true
            ) {
                Toast.makeText(this, "⚠️ Value for “${f.label}” must be a valid number", Toast.LENGTH_SHORT).show()
                return
            }
            updates[f.id] = raw
            prevGetters[f.id]?.invoke()?.takeIf { it.first.isNotEmpty() }?.let { prevOverrides[f.id] = it }
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val saved = WidgetStateStore.saveFields(
                    applicationContext,
                    designId.ifEmpty { WidgetLibrary.MAIN },
                    spec.fields,
                    updates,
                    today,
                    prevOverrides
                )
                if (saved) {
                    val library = WidgetLibraryStore.get(applicationContext)
                    val sameIds = AgentWidgetProvider.ids(applicationContext)
                        .filter { library.designOf(it) == designId }
                        .toIntArray()
                    if (sameIds.isNotEmpty()) {
                        AgentWidgetProvider.refresh(applicationContext, sameIds, cachedOnly = true)
                    }
                }
                saved
            }
            if (ok) {
                setResult(RESULT_OK)
                Toast.makeText(this@WidgetInputActivity, "✅ Values saved and widget updated", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                Toast.makeText(this@WidgetInputActivity, "⚠️ Could not save values", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val EXTRA_WIDGET_ID = "widget_id"
        const val EXTRA_DESIGN_ID = "design_id"
        const val EXTRA_FIELD_ID = "field_id"
    }
}
