package com.localskydive.agent.ui

import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.R
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.memory.PersonalVaultStore
import com.localskydive.agent.memory.VaultCategory
import com.localskydive.agent.memory.VaultItem
import com.localskydive.agent.memory.VaultSensitivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Thinking Brain v3 — Level 2 (4.5): «🔐 الخزنة الشخصية» — إدارة عناصر [PersonalVaultStore]
 * (مشفّرة AES-256-GCM عبر Android Keystore): إضافة/تعديل/حذف · تصنيف · حساسية AUTO_READ/CONFIRM_BEFORE_USE.
 * قيم CONFIRM_BEFORE_USE لا تظهر في القائمة حتى لا تتسرّب بالنظر — تُحمَّل للمحرر عند طلب التعديل فقط.
 */
class PersonalVaultActivity : AppCompatActivity() {

    private lateinit var btnBack: TextView
    private lateinit var edtKey: EditText
    private lateinit var edtLabel: EditText
    private lateinit var edtValue: EditText
    private lateinit var btnCatProfile: Button
    private lateinit var btnCatAddress: Button
    private lateinit var btnCatDocument: Button
    private lateinit var btnCatPreference: Button
    private lateinit var btnSensitivity: Button
    private lateinit var btnSave: Button
    private lateinit var btnNew: Button
    private lateinit var btnDelete: Button
    private lateinit var txtCount: TextView
    private lateinit var txtEmpty: TextView
    private lateinit var layoutItems: LinearLayout

    private val store by lazy { PersonalVaultStore(applicationContext) }
    private var selectedCategory: VaultCategory = VaultCategory.PROFILE
    private var selectedSensitivity: VaultSensitivity = VaultSensitivity.CONFIRM_BEFORE_USE
    private var editingKey: String = ""
    private var items: List<VaultItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_personal_vault)
        btnBack = findViewById(R.id.btnVaultBack)
        edtKey = findViewById(R.id.edtVaultKey)
        edtLabel = findViewById(R.id.edtVaultLabel)
        edtValue = findViewById(R.id.edtVaultValue)
        btnCatProfile = findViewById(R.id.btnVaultCatProfile)
        btnCatAddress = findViewById(R.id.btnVaultCatAddress)
        btnCatDocument = findViewById(R.id.btnVaultCatDocument)
        btnCatPreference = findViewById(R.id.btnVaultCatPreference)
        btnSensitivity = findViewById(R.id.btnVaultSensitivity)
        btnSave = findViewById(R.id.btnVaultSave)
        btnNew = findViewById(R.id.btnVaultNew)
        btnDelete = findViewById(R.id.btnVaultDelete)
        txtCount = findViewById(R.id.txtVaultCount)
        txtEmpty = findViewById(R.id.txtVaultEmpty)
        layoutItems = findViewById(R.id.layoutVaultItems)

        btnBack.setOnClickListener { finish() }
        btnCatProfile.setOnClickListener { selectCategory(VaultCategory.PROFILE) }
        btnCatAddress.setOnClickListener { selectCategory(VaultCategory.ADDRESS) }
        btnCatDocument.setOnClickListener { selectCategory(VaultCategory.DOCUMENT_REF) }
        btnCatPreference.setOnClickListener { selectCategory(VaultCategory.PREFERENCE) }
        btnSensitivity.setOnClickListener {
            selectedSensitivity = if (selectedSensitivity == VaultSensitivity.AUTO_READ) {
                VaultSensitivity.CONFIRM_BEFORE_USE
            } else {
                VaultSensitivity.AUTO_READ
            }
            renderCategoryAndSensitivity()
        }
        btnSave.setOnClickListener { saveFromEditor() }
        btnNew.setOnClickListener { clearEditor() }
        btnDelete.setOnClickListener { confirmDelete(editingKey.ifBlank { edtKey.text?.toString().orEmpty() }) }
        renderCategoryAndSensitivity()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun selectCategory(category: VaultCategory) {
        selectedCategory = category
        renderCategoryAndSensitivity()
    }

    private fun renderCategoryAndSensitivity() {
        setChipActive(btnCatProfile, selectedCategory == VaultCategory.PROFILE)
        setChipActive(btnCatAddress, selectedCategory == VaultCategory.ADDRESS)
        setChipActive(btnCatDocument, selectedCategory == VaultCategory.DOCUMENT_REF)
        setChipActive(btnCatPreference, selectedCategory == VaultCategory.PREFERENCE)
        val auto = selectedSensitivity == VaultSensitivity.AUTO_READ
        btnSensitivity.text = if (auto) "🔓 الحساسية: قراءة تلقائية (AUTO_READ)" else "🔐 الحساسية: تأكيد قبل الاستخدام"
        btnSensitivity.setBackgroundColor(if (auto) COLOR_ACCENT_BLUE_DEEP else COLOR_ACCENT_AMBER_DEEP)
    }

    private fun setChipActive(btn: Button, active: Boolean) {
        btn.alpha = if (active) 1f else 0.55f
        btn.setBackgroundColor(if (active) COLOR_ACCENT_BLUE_DEEP else COLOR_BG_SUBCARD)
    }

    private fun clearEditor() {
        editingKey = ""
        edtKey.setText("")
        edtLabel.setText("")
        edtValue.setText("")
        selectedCategory = VaultCategory.PROFILE
        selectedSensitivity = VaultSensitivity.CONFIRM_BEFORE_USE
        renderCategoryAndSensitivity()
    }

    private fun reload() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                try {
                    store.registerRedactionHook()
                    store.items()
                } catch (_: Throwable) {
                    emptyList()
                }
            }
            if (isFinishing || isDestroyed) return@launch
            items = list
            renderItems()
        }
    }

    private fun renderItems() {
        layoutItems.removeAllViews()
        txtCount.text = "${items.size} عنصر · " + if (store.isKeystoreEncryptionActive()) "تشفير Android Keystore نشط" else "تحذير: تشفير Keystore غير متاح"
        txtCount.setTextColor(if (store.isKeystoreEncryptionActive()) COLOR_TEXT_SECONDARY else COLOR_ACCENT_AMBER)
        txtEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = "🔑 ${item.label}  (${item.key})"
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
            })
            val valueShown = if (item.sensitivity == VaultSensitivity.AUTO_READ) item.value else "•••••• (مخفي — CONFIRM_BEFORE_USE)"
            info.addView(TextView(this).apply {
                text = "${item.category.labelAr} · ${item.sensitivity.labelAr}\n$valueShown"
                setTextColor(COLOR_TEXT_SECONDARY)
                textSize = 10f
            })
            val lpInfo = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(info, lpInfo)

            val btnEdit = smallButton("✏️") { loadItemIntoEditor(item) }
            val btnDel = smallButton("🗑", danger = true) { confirmDelete(item.key) }
            row.addView(btnEdit, LinearLayout.LayoutParams(dp(38), dp(34)).apply { marginStart = dp(4) })
            row.addView(btnDel, LinearLayout.LayoutParams(dp(38), dp(34)).apply { marginStart = dp(4) })
            layoutItems.addView(row)
        }
    }

    private fun loadItemIntoEditor(item: VaultItem) {
        editingKey = item.key
        edtKey.setText(item.key)
        edtLabel.setText(item.label)
        edtValue.setText(item.value)
        selectedCategory = item.category
        selectedSensitivity = item.sensitivity
        renderCategoryAndSensitivity()
        toast("✏️ حُمّل «${item.label}» للتحرير")
    }

    private fun saveFromEditor() {
        val rawKey = edtKey.text?.toString().orEmpty()
        val label = edtLabel.text?.toString().orEmpty()
        val value = edtValue.text?.toString().orEmpty()
        if (value.isBlank()) {
            toast("⚠️ القيمة مطلوبة")
            return
        }
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                try {
                    store.upsert(
                        id = "",
                        key = rawKey,
                        label = label,
                        value = value,
                        category = selectedCategory,
                        sensitivity = selectedSensitivity
                    )
                } catch (_: Throwable) {
                    null
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (saved == null) {
                toast("⚠️ مفتاح غير صالح (استخدم أحرفاً/أرقاماً بدون رموز غريبة)")
            } else {
                editingKey = saved.key
                edtKey.setText(saved.key)
                toast("✅ حُفظ «${saved.label}» مشفّراً (${saved.sensitivity.id})")
                // لا يُسجَّل أي جزء من القيمة في اللوج — التصنيف/المفتاح فقط.
                safeLog("🔐 [الخزنة الشخصية] حُفظ العنصر «${saved.key}» [${saved.category.id} · ${saved.sensitivity.id}]")
                reload()
            }
        }
    }

    private fun confirmDelete(rawKey: String) {
        val key = com.localskydive.agent.memory.PersonalVaultCodec.normalizeKey(rawKey)
        if (key.isEmpty()) {
            toast("⚠️ اختر عنصراً أولاً")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("🗑 حذف «$key» من الخزنة؟")
            .setMessage("سيُحذف العنصر نهائياً من التخزين المشفّر.")
            .setPositiveButton("حذف") { _, _ -> deleteItem(key) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun deleteItem(key: String) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    store.delete(key)
                } catch (_: Throwable) {
                    false
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                toast("🗑 حُذف «$key»")
                safeLog("🔐 [الخزنة الشخصية] حُذف العنصر «$key»")
                if (editingKey == key || edtKey.text?.toString()?.trim() == key) clearEditor()
                reload()
            } else {
                toast("⚠️ لم يُعثر على العنصر")
            }
        }
    }

    private fun smallButton(label: String, danger: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            setTextColor(COLOR_TEXT_PRIMARY)
            setBackgroundColor(if (danger) COLOR_ACCENT_RED_DEEP else COLOR_ACCENT_BLUE_DEEP)
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
        }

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
        private const val COLOR_BG_SUBCARD = 0xFF171C20.toInt()
        private const val COLOR_ACCENT_BLUE_DEEP = 0xFF0284C7.toInt()
        private const val COLOR_ACCENT_RED_DEEP = 0xFFDC2626.toInt()
        private const val COLOR_ACCENT_AMBER = 0xFFF59E0B.toInt()
        private const val COLOR_ACCENT_AMBER_DEEP = 0xFFB45309.toInt()
    }
}
