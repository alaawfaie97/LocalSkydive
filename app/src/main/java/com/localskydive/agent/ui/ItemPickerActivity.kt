package com.localskydive.agent.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.localskydive.agent.R

class ItemPickerActivity : AppCompatActivity() {

    private var allItems: List<String> = emptyList()
    private var multiSelect: Boolean = true
    private var confirmLabel: String = "Confirm Selection"

    private val selectedIndices = LinkedHashSet<Int>()
    private val filteredIndices = mutableListOf<Int>()
    private var searchQuery: String = ""
    private var showSelectedOnly: Boolean = false
    private var resultDelivered: Boolean = false

    private lateinit var txtTitle: TextView
    private lateinit var txtSubtitle: TextView
    private lateinit var btnClose: TextView
    private lateinit var edtSearch: EditText
    private lateinit var layoutMultiActions: LinearLayout
    private lateinit var btnSelectVisible: Button
    private lateinit var btnClearSelection: Button
    private lateinit var btnToggleSelectedOnly: Button
    private lateinit var listItems: ListView
    private lateinit var btnCancel: Button
    private lateinit var btnConfirm: Button
    private lateinit var adapter: PickerListAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val request = ItemPickerBridge.currentRequest
        if (request == null || request.items.isEmpty()) {
            ItemPickerBridge.complete(PickerResult(cancelled = true, selectedItems = emptyList()))
            finish()
            return
        }

        ItemPickerBridge.registerActivity(this)
        setContentView(R.layout.activity_item_picker)

        allItems = request.items
        multiSelect = request.multiSelect
        confirmLabel = request.confirmLabel.ifBlank { "Confirm Selection" }

        txtTitle = findViewById(R.id.txtPickerTitle)
        txtSubtitle = findViewById(R.id.txtPickerSubtitle)
        btnClose = findViewById(R.id.btnPickerClose)
        edtSearch = findViewById(R.id.edtPickerSearch)
        layoutMultiActions = findViewById(R.id.layoutMultiActions)
        btnSelectVisible = findViewById(R.id.btnSelectVisible)
        btnClearSelection = findViewById(R.id.btnClearSelection)
        btnToggleSelectedOnly = findViewById(R.id.btnToggleSelectedOnly)
        listItems = findViewById(R.id.listPickerItems)
        btnCancel = findViewById(R.id.btnPickerCancel)
        btnConfirm = findViewById(R.id.btnPickerConfirm)

        txtTitle.text = request.title.ifBlank { "Select from list" }
        layoutMultiActions.visibility = if (multiSelect) View.VISIBLE else View.GONE

        adapter = PickerListAdapter()
        listItems.adapter = adapter

        listItems.setOnItemClickListener { _, _, position, _ ->
            val originalIdx = filteredIndices.getOrNull(position) ?: return@setOnItemClickListener
            if (multiSelect) {
                if (!selectedIndices.add(originalIdx)) {
                    selectedIndices.remove(originalIdx)
                }
            } else {
                selectedIndices.clear()
                selectedIndices.add(originalIdx)
            }
            if (showSelectedOnly && !selectedIndices.contains(originalIdx)) {
                applyFilter()
            } else {
                adapter.notifyDataSetChanged()
                updateSelectionSummary()
            }
        }

        edtSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        btnSelectVisible.setOnClickListener {
            selectedIndices.addAll(filteredIndices)
            adapter.notifyDataSetChanged()
            updateSelectionSummary()
        }

        btnClearSelection.setOnClickListener {
            selectedIndices.clear()
            if (showSelectedOnly) {
                applyFilter()
            } else {
                adapter.notifyDataSetChanged()
                updateSelectionSummary()
            }
        }

        btnToggleSelectedOnly.setOnClickListener {
            showSelectedOnly = !showSelectedOnly
            val tintColor = if (showSelectedOnly) R.color.accent_blue else R.color.bg_input
            btnToggleSelectedOnly.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, tintColor))
            applyFilter()
        }

        btnConfirm.setOnClickListener {
            confirmAndFinish()
        }

        btnCancel.setOnClickListener {
            cancelAndFinish()
        }

        btnClose.setOnClickListener {
            cancelAndFinish()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                cancelAndFinish()
            }
        })

        applyFilter()
    }

    private fun applyFilter() {
        filteredIndices.clear()
        val query = normalizeSearchText(searchQuery)
        for (i in allItems.indices) {
            if (showSelectedOnly && !selectedIndices.contains(i)) continue
            if (query.isNotEmpty() && !normalizeSearchText(allItems[i]).contains(query)) continue
            filteredIndices.add(i)
        }
        adapter.notifyDataSetChanged()
        updateSelectionSummary()
    }

    private fun updateSelectionSummary() {
        val total = allItems.size
        val visible = filteredIndices.size
        val chosen = selectedIndices.size
        txtSubtitle.text = if (visible != total) {
            "Showing $visible of $total items · Selected: $chosen"
        } else {
            "$total items · Selected: $chosen"
        }

        val hasSelection = chosen > 0
        btnConfirm.isEnabled = hasSelection
        btnConfirm.alpha = if (hasSelection) 1.0f else 0.45f
        btnConfirm.text = "$confirmLabel ($chosen)"
    }

    private fun confirmAndFinish() {
        if (resultDelivered) return
        resultDelivered = true
        val chosen = selectedIndices.mapNotNull { allItems.getOrNull(it) }
        finishAndRemoveTask()
        ItemPickerBridge.complete(PickerResult(cancelled = false, selectedItems = chosen))
    }

    private fun cancelAndFinish() {
        if (resultDelivered) return
        resultDelivered = true
        finishAndRemoveTask()
        ItemPickerBridge.complete(PickerResult(cancelled = true, selectedItems = emptyList()))
    }

    override fun onDestroy() {
        ItemPickerBridge.unregisterActivity(this)
        if (!isChangingConfigurations && !resultDelivered) {
            resultDelivered = true
            ItemPickerBridge.complete(PickerResult(cancelled = true, selectedItems = emptyList()))
        }
        super.onDestroy()
    }

    private class RowHolder(view: View) {
        val checkbox: CheckBox = view.findViewById(R.id.chkPickerItem)
        val indexText: TextView = view.findViewById(R.id.txtPickerIndex)
        val labelText: TextView = view.findViewById(R.id.txtPickerItemText)
    }

    private inner class PickerListAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredIndices.size

        override fun getItem(position: Int): String = allItems[filteredIndices[position]]

        override fun getItemId(position: Int): Long = filteredIndices[position].toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View
            val holder: RowHolder
            if (convertView == null) {
                view = LayoutInflater.from(this@ItemPickerActivity)
                    .inflate(R.layout.item_picker_row, parent, false)
                holder = RowHolder(view)
                view.tag = holder
            } else {
                view = convertView
                holder = view.tag as RowHolder
            }

            val originalIndex = filteredIndices[position]
            holder.checkbox.isChecked = selectedIndices.contains(originalIndex)
            holder.indexText.text = "#${originalIndex + 1}"
            holder.labelText.text = allItems[originalIndex]
            return view
        }
    }

    companion object {
        private val ARABIC_DIACRITICS_REGEX = Regex("""[\u064B-\u065F\u0670\u0640\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF]""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        /** Lightweight local Arabic/Latin search normalization (hamza, alef-maqsura, taa-marbuta, diacritics). */
        internal fun normalizeSearchText(raw: String): String {
            if (raw.isBlank()) return ""
            return raw
                .replace(ARABIC_DIACRITICS_REGEX, "")
                .lowercase(java.util.Locale.ROOT)
                .replace('أ', 'ا')
                .replace('إ', 'ا')
                .replace('آ', 'ا')
                .replace('ٱ', 'ا')
                .replace('ة', 'ه')
                .replace('ى', 'ي')
                .replace('ؤ', 'و')
                .replace('ئ', 'ي')
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }
    }
}
