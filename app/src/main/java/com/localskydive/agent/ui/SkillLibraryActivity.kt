package com.localskydive.agent.ui

import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.R
import com.localskydive.agent.engine.AgentOrchestrator
import com.localskydive.agent.memory.AgentSkill
import com.localskydive.agent.memory.AgentSkillCodec
import com.localskydive.agent.memory.AgentSkillLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Thinking Brain v3 — Level 1 (3.3): «📚 مكتبة المهارات (Skills)» — شاشة إدارة للمهارات المبنية والمستوردة
 * والمتعلَّمة (ملفات .md داخل filesDir/skills/):
 *  - عرض القائمة (الاسم · المصدر/الحالة · الوصف).
 *  - تفعيل/تعطيل (enabled) · تحرير (الاسم/الوصف/التطبيقات/النص) · استيراد ملف `.md` من الجهاز · حذف.
 * كل القرص/الكتابة على Dispatchers.IO؛ لا قرص على الخيط الرئيسي.
 */
class SkillLibraryActivity : AppCompatActivity() {

    private lateinit var btnBack: TextView
    private lateinit var edtName: EditText
    private lateinit var edtDescription: EditText
    private lateinit var edtApps: EditText
    private lateinit var edtBody: EditText
    private lateinit var txtCount: TextView
    private lateinit var btnSave: Button
    private lateinit var btnNew: Button
    private lateinit var btnImport: Button
    private lateinit var btnDelete: Button
    private lateinit var txtEmpty: TextView
    private lateinit var layoutSkills: LinearLayout

    private var skills: List<AgentSkill> = emptyList()
    private var editingName: String = ""

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) handleImportedFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_skill_library)
        bindViews()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        reloadSkills()
    }

    private fun bindViews() {
        btnBack = findViewById(R.id.btnSkillsBack)
        edtName = findViewById(R.id.edtSkillName)
        edtDescription = findViewById(R.id.edtSkillDescription)
        edtApps = findViewById(R.id.edtSkillApps)
        edtBody = findViewById(R.id.edtSkillBody)
        txtCount = findViewById(R.id.txtSkillCount)
        btnSave = findViewById(R.id.btnSkillSave)
        btnNew = findViewById(R.id.btnSkillNew)
        btnImport = findViewById(R.id.btnSkillImport)
        btnDelete = findViewById(R.id.btnSkillDelete)
        txtEmpty = findViewById(R.id.txtSkillsEmpty)
        layoutSkills = findViewById(R.id.layoutSkills)
    }

    private fun setupListeners() {
        btnBack.setOnClickListener { finish() }
        edtBody.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                refreshCount()
            }
        })
        btnSave.setOnClickListener { saveFromEditor() }
        btnNew.setOnClickListener { clearEditor() }
        btnImport.setOnClickListener {
            try {
                importLauncher.launch(arrayOf("text/*", "text/markdown", "*/*"))
            } catch (_: Throwable) {
                toast("⚠️ تعذّر فتح منتقي الملفات")
            }
        }
        btnDelete.setOnClickListener { confirmDelete(editingName.ifBlank { edtName.text?.toString().orEmpty() }) }
        refreshCount()
    }

    private fun refreshCount() {
        val n = edtBody.text?.length ?: 0
        txtCount.text = "$n / ${AgentSkillCodec.MAX_BODY_CHARS}"
        txtCount.setTextColor(
            if (n >= AgentSkillCodec.MAX_BODY_CHARS) 0xFFF59E0B.toInt() else 0xFFB8C2CE.toInt()
        )
    }

    private fun clearEditor() {
        editingName = ""
        edtName.setText("")
        edtDescription.setText("")
        edtApps.setText("")
        edtBody.setText("")
        refreshCount()
    }

    private fun reloadSkills() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                try {
                    AgentSkillLibrary.invalidate()
                    AgentSkillLibrary.skills(applicationContext)
                } catch (_: Throwable) {
                    emptyList()
                }
            }
            if (isFinishing || isDestroyed) return@launch
            skills = list
            renderSkills()
        }
    }

    private fun renderSkills() {
        layoutSkills.removeAllViews()
        txtEmpty.visibility = if (skills.isEmpty()) View.VISIBLE else View.GONE
        txtEmpty.text = "لا مهارات بعد — استورد ملف .md أو أضف مهارة جديدة في الأعلى."
        val inflater = LayoutInflater.from(this)
        for (skill in skills) {
            val row = inflater.inflate(R.layout.item_skill_row, layoutSkills, false)
            val nameView = row.findViewById<TextView>(R.id.txtSkillItemName)
            val metaView = row.findViewById<TextView>(R.id.txtSkillItemMeta)
            val previewView = row.findViewById<TextView>(R.id.txtSkillItemPreview)
            val btnToggle = row.findViewById<Button>(R.id.btnSkillItemToggle)
            val btnEdit = row.findViewById<Button>(R.id.btnSkillItemEdit)
            val btnDeleteItem = row.findViewById<Button>(R.id.btnSkillItemDelete)

            nameView.text = skill.name
            val meta = buildString {
                append("[${skill.source}${if (skill.enabled) "" else " · معطّلة"}]")
                if (skill.apps.isNotEmpty()) append(" · apps: ${skill.apps.joinToString(", ")}")
                if (skill.triggers.isNotEmpty()) append(" · triggers: ${skill.triggers.take(4).joinToString(", ")}")
            }
            metaView.text = meta
            previewView.text = skill.description.ifBlank { skill.body.replace('\n', ' ').take(200) }
            btnToggle.text = if (skill.enabled) "تعطيل" else "تفعيل"
            btnToggle.setOnClickListener { toggleSkill(skill) }
            btnEdit.setOnClickListener {
                editingName = skill.name
                edtName.setText(skill.name)
                edtDescription.setText(skill.description)
                edtApps.setText(skill.apps.joinToString(", "))
                edtBody.setText(skill.body)
                edtBody.setSelection(edtBody.text.length)
                refreshCount()
                toast("✏️ حُمّلت المهارة «${skill.name}» للتحرير")
            }
            btnDeleteItem.setOnClickListener { confirmDelete(skill.name) }
            layoutSkills.addView(row)
        }
    }

    private fun toggleSkill(skill: AgentSkill) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                AgentSkillLibrary.setEnabled(applicationContext, skill.name, !skill.enabled)
            }
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                toast(if (skill.enabled) "⏸️ عُطّلت «${skill.name}»" else "▶️ فُعّلت «${skill.name}»")
                safeLog("📚 [مكتبة المهارات] ${if (skill.enabled) "تعطيل" else "تفعيل"} «${skill.name}»")
                reloadSkills()
            } else {
                toast("⚠️ تعذّر تحديث حالة المهارة")
            }
        }
    }

    private fun saveFromEditor() {
        val rawName = edtName.text?.toString().orEmpty()
        val name = AgentSkillCodec.sanitizeName(rawName)
        if (name.isEmpty()) {
            toast("⚠️ اسم غير صالح — استخدم أحرفاً/أرقاماً وشرطات فقط (بلا / أو ..)")
            return
        }
        val description = AgentSkillCodec.cleanDescription(edtDescription.text?.toString().orEmpty())
        val apps = AgentSkillCodec.splitList(edtApps.text?.toString().orEmpty())
        val body = edtBody.text?.toString().orEmpty().replace("\r\n", "\n").trim()
        if (body.isBlank() && description.isBlank()) {
            toast("⚠️ اكتب وصفاً أو نص المهارة أولاً")
            return
        }
        lifecycleScope.launch {
            val existing = withContext(Dispatchers.IO) {
                try {
                    AgentSkillLibrary.core(applicationContext).load(name)
                } catch (_: Throwable) {
                    null
                }
            }
            val skill = AgentSkill(
                name = name,
                description = description,
                triggers = existing?.triggers ?: emptyList(),
                apps = apps,
                source = existing?.source ?: if (editingName.isBlank()) AgentSkill.SOURCE_USER else existing?.source ?: AgentSkill.SOURCE_USER,
                enabled = existing?.enabled ?: true,
                body = body.take(AgentSkillCodec.MAX_BODY_CHARS)
            )
            val ok = withContext(Dispatchers.IO) {
                try {
                    AgentSkillLibrary.core(applicationContext).save(skill).also { AgentSkillLibrary.invalidate() }
                } catch (_: Throwable) {
                    false
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                editingName = name
                edtName.setText(name)
                toast("✅ حُفظت المهارة «$name» (${body.length} حرف)")
                safeLog("📚 [مكتبة المهارات] حُفظت المهارة «$name» (${body.length} حرف)")
                reloadSkills()
            } else {
                toast("❌ تعذّر حفظ المهارة")
            }
        }
    }

    private fun handleImportedFile(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val fallback = uri.lastPathSegment.orEmpty().substringAfterLast('/').removeSuffix(".md")
                    AgentSkillLibrary.importMarkdown(applicationContext, text, fallback)
                } catch (_: Throwable) {
                    null
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (result == null) {
                toast("⚠️ تعذّر قراءة الملف — تأكد أنه SKILL.md نصي بترميز UTF-8")
            } else {
                editingName = result.name
                edtName.setText(result.name)
                edtDescription.setText(result.description)
                edtApps.setText(result.apps.joinToString(", "))
                edtBody.setText(result.body)
                refreshCount()
                toast("✅ استُوردت المهارة «${result.name}»")
                safeLog("📚 [مكتبة المهارات] استيراد «${result.name}» (${result.body.length} حرف)")
                reloadSkills()
            }
        }
    }

    private fun confirmDelete(rawName: String) {
        val name = AgentSkillCodec.sanitizeName(rawName)
        if (name.isEmpty()) {
            toast("⚠️ اختر مهارة أو اكتب اسمها أولاً")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("🗑 حذف مهارة «$name»؟")
            .setMessage("سيُحذف ملف $name.md نهائياً من الجهاز.")
            .setPositiveButton("حذف") { _, _ -> deleteSkill(name) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun deleteSkill(name: String) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                AgentSkillLibrary.delete(applicationContext, name)
            }
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                toast("🗑 حُذفت المهارة «$name»")
                safeLog("📚 [مكتبة المهارات] حذف «$name»")
                if (editingName == name || edtName.text?.toString()?.trim() == name) clearEditor()
                reloadSkills()
            } else {
                toast("⚠️ تعذّر حذف المهارة «$name»")
            }
        }
    }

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
}
