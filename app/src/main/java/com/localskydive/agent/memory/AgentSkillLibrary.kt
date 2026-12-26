package com.localskydive.agent.memory

import android.content.Context
import com.localskydive.agent.safety.PromptInjectionSanitizer
import java.io.File
import java.util.Locale

/**
 * Thinking Brain v3 — Level 1 (3.3): مكتبة مهارات `SKILL.md` الديناميكية + الكشف التدريجي (Progressive Disclosure).
 *
 *  - المهارات ملفات Markdown في `filesDir/skills/<name>.md` مع frontmatter نصّي بسيط
 *    (`name`, `description`, `triggers`, `apps`, `source`, `enabled`) — **بلا مكتبة YAML ثقيلة**.
 *  - 6 مهارات بذرة في `assets/skills/` (ملفات .md) تُنسَخ إلى `filesDir/skills/` عند أول تشغيل (علامة `.seed_v1`
 *    فلا تُعاد بعد حذف المستخدم لها).
 *  - **الفهرس المختصر فقط** (≤ [MAX_INDEX_SKILLS] مهارة مرتّبة بصلتها بالهدف + `packageName`، سطر لكل واحدة)
 *    يُحقن في system prompt؛ الجسم الكامل يُقرأ عند الطلب بفعل `read_skill` (≤ [MAX_READ_CHARS] حرفاً).
 *  - أفعال VLM: `list_skills` · `read_skill` · `save_skill` (source: learned).
 *  - كل نص خارجي (مستورد/مُتعلَّم) يمرّ عبر [PromptInjectionSanitizer] قبل الحفظ/الحقن.
 *  - **تنقية الأسماء** ([AgentSkillCodec.sanitizeName]): ترفض أي شرطة مائلة/`..`/محارف تحكم وتمنع الخروج
 *    عن مجلد المهارات (بالإضافة إلى فحص canonical path عند القراءة/الكتابة).
 *
 * [AgentSkillLibraryCore] نقي (JVM بلا أندرويد) ويُختبر في ThinkingBrainLevel1Test؛ [AgentSkillLibrary]
 * غلاف أندرويد رفيع مع ذاكرة مؤقّتة وبذر أول تشغيل.
 */
data class AgentSkill(
    val name: String,
    val description: String = "",
    val triggers: List<String> = emptyList(),
    val apps: List<String> = emptyList(),
    val source: String = "builtin",
    val enabled: Boolean = true,
    val body: String = ""
) {
    companion object {
        const val SOURCE_BUILTIN = "builtin"
        const val SOURCE_LEARNED = "learned"
        const val SOURCE_IMPORTED = "imported"
        const val SOURCE_USER = "user"
    }
}

object AgentSkillCodec {
    const val MAX_NAME_CHARS = 64
    const val MAX_DESCRIPTION_CHARS = 200
    const val MAX_BODY_CHARS = 8_000
    const val MAX_READ_CHARS = 4_500
    const val MAX_LIST_ITEMS = 12

    private val LIST_SPLIT = Regex("""\s*[,،|;\n]\s*""")
    private val SPACES = Regex("""\s+""")
    private val UNSAFE_NAME_CHARS = Regex("""[^\p{L}\p{N}._-]+""")

    /**
     * تنقية اسم المهارة (يُستخدم كاسم ملف `<name>.md`):
     *  - يرفض صراحةً أي محاولة مسار: `/` · `\` · `..` · محرف NUL ⇒ "" (خطأ).
     *  - أحرف صغيرة · مسافات ⇒ `-` · إزالة أي محرف غير حرف/رقم/`.`/`_`/`-` · لا يبدأ بنقطة · ≤ 64 حرفاً.
     * يعيد "" لأي اسم غير صالح — لا يُبنى مسار ملف من اسم فارغ أبداً.
     */
    fun sanitizeName(raw: String?): String {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty()) return ""
        if (s.contains('/') || s.contains('\\') || s.contains("..") || s.contains('\u0000')) return ""
        if (s.startsWith(".")) return ""
        s = s.lowercase(Locale.ROOT)
        s = s.replace(Regex("""[\u200B-\u200F\uFEFF]"""), "")
        s = SPACES.replace(s, "-")
        s = UNSAFE_NAME_CHARS.replace(s, "-")
        s = s.trim('-', '.', '_')
        if (s.isEmpty() || s.length > MAX_NAME_CHARS) return ""
        if (s.contains("..")) return ""
        return s
    }

    /** تنظيف وصف مختصر (سطر واحد ≤ [MAX_DESCRIPTION_CHARS]). */
    fun cleanDescription(raw: String?): String {
        val s = SPACES.replace(raw?.replace(Regex("""[\r\n\t]+"""), " ")?.trim().orEmpty(), " ")
        return if (s.length > MAX_DESCRIPTION_CHARS) s.take(MAX_DESCRIPTION_CHARS).trimEnd() else s
    }

    /** وصف معقّم من الحقن (نص خارجي محتمل: استيراد/تعلّم/`save_skill`) — لا يدخل system prompt خاماً أبداً. */
    fun sanitizeDescription(raw: String?): String =
        cleanDescription(sanitizeBody(raw?.replace(Regex("""[\r\n\t]+"""), " ").orEmpty()))

    /** قائمة نصوص من قيمة frontmatter («a, b, c» أو «[a, b]»). */
    fun splitList(raw: String?): List<String> {
        val s = raw?.trim().orEmpty().removeSurrounding("[").removeSurrounding("]")
        if (s.isBlank()) return emptyList()
        return s.split(LIST_SPLIT)
            .map { it.trim().removeSurrounding("\"").removeSurrounding("'").trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_LIST_ITEMS)
    }

    /**
     * تحليل مستند SKILL.md: frontmatter بين `---` ... `---` بمفاتيح `key: value`، والجسم بعده.
     * يعيد null إن كان المستند فارغاً أو الاسم غير صالح بعد التنقية.
     */
    fun parse(markdown: String, fallbackName: String = ""): AgentSkill? {
        val raw = markdown.trim()
        if (raw.isBlank()) return null
        val meta = LinkedHashMap<String, String>()
        var body = raw
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.startsWith("---")) {
            val endIdx = normalized.indexOf("\n---", startIndex = 3)
            if (endIdx > 3) {
                val fmBlock = normalized.substring(3, endIdx).trim()
                body = normalized.substring(endIdx + 4).trim()
                for (line in fmBlock.lines()) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                        .removeSurrounding("\"")
                        .removeSurrounding("'")
                        .trim()
                    if (key.isNotBlank()) meta[key] = value
                }
            }
        }
        val name = sanitizeName(meta["name"].orEmpty().ifBlank { fallbackName })
        if (name.isEmpty()) return null
        val enabledRaw = meta["enabled"]?.trim()?.lowercase(Locale.ROOT)
        val enabled = when (enabledRaw) {
            "false", "0", "no", "off", "disabled" -> false
            else -> true
        }
        val source = meta["source"]?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
            ?: AgentSkill.SOURCE_USER
        return AgentSkill(
            name = name,
            description = cleanDescription(meta["description"]),
            triggers = splitList(meta["triggers"]),
            apps = splitList(meta["apps"]),
            source = source,
            enabled = enabled,
            body = body.take(MAX_BODY_CHARS)
        )
    }

    /** إعادة بناء نص SKILL.md من [skill] (frontmatter قياسي + الجسم). */
    fun serialize(skill: AgentSkill): String {
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("name: ${skill.name}\n")
        sb.append("description: ${cleanDescription(skill.description).replace("\"", "'")}\n")
        sb.append("triggers: ${skill.triggers.joinToString(", ")}\n")
        sb.append("apps: ${skill.apps.joinToString(", ")}\n")
        sb.append("source: ${skill.source}\n")
        sb.append("enabled: ${skill.enabled}\n")
        sb.append("---\n\n")
        sb.append(skill.body.trim()).append('\n')
        return sb.toString()
    }

    /**
     * تعقيم جسم مهارة قادمة من الخارج (استيراد/تعلّم): كل سطر يمرّ عبر [PromptInjectionSanitizer]؛
     * السطر المرصود يُستبدل بعلامة معقّمة (بيانات لا أوامر).
     */
    fun sanitizeBody(content: String): String {
        val cleaned = content.replace("\r\n", "\n").replace('\r', '\n')
        return cleaned.lines().joinToString("\n") { line ->
            if (line.isBlank()) line
            else {
                val res = PromptInjectionSanitizer.sanitizeScreenText(line, enabled = true)
                if (res.flagged) "[⚠️ سطر معقّم: ${res.reason}]" else res.text
            }
        }.trim().take(MAX_BODY_CHARS)
    }

    /**
     * ترتيب المهارات المفعّلة بصلتها بالهدف + حزمة التطبيق الأمامية:
     *  - تطابق الحزمة مع `apps` ⇒ +6 (تطابق تام أو الحزمة تحتوي اسم التطبيق/العكس لاسم قصير).
     *  - كلمة من `triggers` أو `name` موجودة في الهدف ⇒ +3 لكل كلمة.
     *  - كلمة من `description` موجودة في الهدف ⇒ +1.
     * ثم اسم تصاعدياً؛ تُعاد المهارات المفعّلة كلها مرتّبة (المستدعي يقصّ لأول [max]).
     */
    fun rank(skills: List<AgentSkill>, goal: String, packageName: String): List<AgentSkill> {
        val goalTokens = tokens(goal)
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        fun appScore(skill: AgentSkill): Int {
            if (pkg.isBlank()) return 0
            for (app in skill.apps) {
                val a = app.trim().lowercase(Locale.ROOT)
                if (a.isBlank()) continue
                if (a == pkg) return 6
                if (a.length >= 4 && (pkg.contains(a) || a.contains(pkg))) return 6
            }
            return 0
        }
        fun score(skill: AgentSkill): Int {
            var s = appScore(skill)
            val keys = (skill.triggers + skill.name.replace('-', ' ')).map { it.lowercase(Locale.ROOT) }
            for (k in keys) {
                val kt = tokens(k)
                if (kt.isNotEmpty() && kt.any { it in goalTokens }) s += 3
            }
            val descTokens = tokens(skill.description)
            if (descTokens.isNotEmpty()) s += descTokens.count { it in goalTokens }.coerceAtMost(3)
            return s
        }
        return skills.filter { it.enabled }
            .map { it to score(it) }
            .sortedWith(compareByDescending<Pair<AgentSkill, Int>> { it.second }.thenBy { it.first.name })
            .map { it.first }
    }

    private fun tokens(raw: String): Set<String> {
        if (raw.isBlank()) return emptySet()
        val lite = SkillMemoryStore.normalizeArabicLite(raw.lowercase(Locale.ROOT))
        return lite.split(Regex("""[^\p{L}\p{N}]+"""))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .toSet()
    }
}

/**
 * النواة النقية لمكتبة المهارات — كل القراءة/الكتابة داخل [dir] فقط، وعمليات الكتابة ذرّية `.tmp` → rename.
 */
class AgentSkillLibraryCore(val dir: File) {
    private val lock = Any()

    fun fileFor(name: String): File? {
        val safe = AgentSkillCodec.sanitizeName(name)
        if (safe.isEmpty()) return null
        val file = File(dir, "$safe.md")
        return try {
            val base = dir.canonicalFile
            val target = file.canonicalFile
            if (target.path == base.path || !target.path.startsWith(base.path + File.separator)) null else target
        } catch (_: Throwable) {
            null
        }
    }

    /** كل المهارات (مرتّبة بالاسم) — يتجاهل `.tmp` والمجلدات الفرعية. */
    fun list(): List<AgentSkill> = synchronized(lock) {
        val files = try {
            dir.listFiles()
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        files.asSequence()
            .filter { it.isFile && it.name.endsWith(".md") && !it.name.startsWith(".") && !it.name.endsWith(".tmp") }
            .sortedBy { it.name }
            .mapNotNull { f ->
                try {
                    AgentSkillCodec.parse(f.readText(Charsets.UTF_8), fallbackName = f.name.removeSuffix(".md"))
                } catch (_: Throwable) {
                    null
                }
            }
            .toList()
    }

    fun load(name: String): AgentSkill? = synchronized(lock) {
        val file = fileFor(name) ?: return null
        if (!file.isFile) return null
        try {
            AgentSkillCodec.parse(file.readText(Charsets.UTF_8), fallbackName = file.name.removeSuffix(".md"))
        } catch (_: Throwable) {
            null
        }
    }

    fun save(skill: AgentSkill): Boolean = synchronized(lock) {
        val safe = AgentSkillCodec.sanitizeName(skill.name)
        if (safe.isEmpty()) return false
        val file = fileFor(safe) ?: return false
        val normalized = skill.copy(name = safe).let {
            if (it.body.length > AgentSkillCodec.MAX_BODY_CHARS) it.copy(body = it.body.take(AgentSkillCodec.MAX_BODY_CHARS)) else it
        }
        writeAtomic(file, AgentSkillCodec.serialize(normalized))
    }

    /**
     * حفظ مهارة جديدة متعلَّمة من النموذج (`save_skill`): `source = learned`، جسم معقّم عبر
     * [AgentSkillCodec.sanitizeBody]، اسم منقّى ضد path traversal. يعيد الاسم المحفوظ أو "" عند الفشل.
     */
    fun saveLearned(
        name: String,
        description: String,
        content: String,
        apps: List<String>,
        triggers: List<String> = emptyList()
    ): String = synchronized(lock) {
        val safe = AgentSkillCodec.sanitizeName(name)
        if (safe.isEmpty()) return ""
        val body = AgentSkillCodec.sanitizeBody(content)
        if (body.isBlank()) return ""
        val skill = AgentSkill(
            name = safe,
            description = AgentSkillCodec.sanitizeDescription(description).ifBlank { SkillTextHelper.firstLine(body) },
            triggers = triggers.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(12),
            apps = apps.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(8),
            source = AgentSkill.SOURCE_LEARNED,
            enabled = true,
            body = body
        )
        if (!save(skill)) "" else safe
    }

    /** استيراد ملف SKILL.md خام (محتوى المستخدم): يُحلَّل، يُعقَّم جسمه، ويُحفظ بـ`source: imported`. */
    fun importMarkdown(markdown: String, fallbackName: String = ""): AgentSkill? = synchronized(lock) {
        val parsed = AgentSkillCodec.parse(markdown, fallbackName) ?: return null
        val imported = parsed.copy(
            description = AgentSkillCodec.sanitizeDescription(parsed.description),
            source = AgentSkill.SOURCE_IMPORTED,
            enabled = true,
            body = AgentSkillCodec.sanitizeBody(parsed.body)
        )
        if (imported.body.isBlank() && imported.description.isBlank()) return null
        if (!save(imported)) null else imported
    }

    fun setEnabled(name: String, enabled: Boolean): Boolean = synchronized(lock) {
        val cur = load(name) ?: return false
        if (cur.enabled == enabled) return true
        save(cur.copy(enabled = enabled))
    }

    fun delete(name: String): Boolean = synchronized(lock) {
        val file = fileFor(name) ?: return false
        try {
            if (file.exists()) file.delete() else false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * جسم مهارة جاهز للحقن في البرومبت (`read_skill`): رأس مختصر + الجسم، **مقصوص ≤ [maxChars] حرفاً**.
     * المهارات غير المبنية (مستوردة/متعلمة) يمرّ جسمها عبر [PromptInjectionSanitizer] كل مرة.
     */
    fun readBodyForPrompt(name: String, maxChars: Int = AgentSkillCodec.MAX_READ_CHARS): String = synchronized(lock) {
        val skill = load(name) ?: return ""
        val builtin = skill.source == AgentSkill.SOURCE_BUILTIN
        val body = if (builtin) skill.body else AgentSkillCodec.sanitizeBody(skill.body)
        val desc = if (builtin) skill.description else AgentSkillCodec.sanitizeDescription(skill.description)
        val header = buildString {
            append("Skill: ${skill.name}")
            if (desc.isNotBlank()) append(" — $desc")
            if (skill.apps.isNotEmpty()) append(" · apps: ${skill.apps.joinToString(", ")}")
            append("\n---\n")
        }
        val out = header + body
        if (out.length <= maxChars) out
        else out.take((maxChars - 1).coerceAtLeast(0)).trimEnd() + "…"
    }

    /**
     * دمج نقاط درس (من PostRunReflector) في `learned_<app>.md`:
     * ينشئ/يحدّث ملف مهارة متعلمة مربوطة بحزمة التطبيق، بلا تكرار، وبسقف جسم
     * [AgentSkillCodec.MAX_BODY_CHARS] (تُحذف النقاط الأقدم عند الامتلاء).
     */
    fun appendLesson(appPackage: String, bullets: List<String>): Boolean = synchronized(lock) {
        val pkg = appPackage.trim().lowercase(Locale.ROOT)
        if (pkg.isBlank() || pkg.length > 120) return false
        val cleanBullets = bullets.map { b ->
            AgentSkillCodec.sanitizeBody(b).replace(Regex("""\s+"""), " ").trim()
        }.filter { it.isNotBlank() }.take(3)
        if (cleanBullets.isEmpty()) return false
        val fileName = AgentSkillCodec.sanitizeName("learned_$pkg")
        if (fileName.isEmpty()) return false
        val existing = load(fileName)
        val lines = ArrayList<String>()
        lines.add("# دروس متعلَّمة من التشغيل — $pkg")
        lines.add("")
        if (existing != null && existing.body.isNotBlank()) {
            existing.body.lines()
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith("# دروس متعلَّمة") }
                .forEach { lines.add(it) }
        }
        for (b in cleanBullets) {
            val bullet = if (b.startsWith("- ") || b.startsWith("* ")) b else "- $b"
            if (lines.none { it.trim() == bullet.trim() }) lines.add(bullet)
        }
        var body = lines.joinToString("\n").trim()
        while (body.length > AgentSkillCodec.MAX_BODY_CHARS && lines.size > 3) {
            // احذف أقدم نقطة (أول سطر نقطة) للحفاظ على الأحدث.
            val idx = lines.indexOfFirst { it.startsWith("- ") || it.startsWith("* ") }
            if (idx < 0) break
            lines.removeAt(idx)
            body = lines.joinToString("\n").trim()
        }
        val skill = AgentSkill(
            name = fileName,
            description = "دروس متعلَّمة تلقائياً من تشغيلات هذا التطبيق ($pkg)",
            triggers = listOf(pkg),
            apps = listOf(pkg),
            source = AgentSkill.SOURCE_LEARNED,
            enabled = true,
            body = body
        )
        save(skill)
    }

    private fun writeAtomic(file: File, text: String): Boolean {
        return try {
            val parent = file.parentFile ?: return false
            if (!parent.exists()) parent.mkdirs()
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/** مساعد صغير (أول سطر غير فارغ) لوصف احتياطي للمهارات المتعلمة. */
internal object SkillTextHelper {
    fun firstLine(body: String, max: Int = 80): String =
        body.lines().map { it.trim() }.firstOrNull { it.isNotBlank() }?.take(max).orEmpty()
}

/**
 * غلاف أندرويد رفيع حول [AgentSkillLibraryCore]:
 *  - بذر المهارات الست من `assets/skills/` إلى `filesDir/skills/` أول تشغيل (علامة `.seed_v1`).
 *  - ذاكرة مؤقّتة للقراءة على خيط الوكل (تُبطَل عند أي حفظ/حذف/تفعيل/استيراد).
 *  - الفهرس المختصر للـsystem prompt (≤ [MAX_INDEX_SKILLS] مهارة × سطر واحد) + قوائم/أجسام لأفعال VLM.
 */
object AgentSkillLibrary {
    const val DIR_NAME = "skills"
    const val SEED_MARKER = ".seed_v1"
    const val MAX_INDEX_SKILLS = 10
    const val MAX_INDEX_DESCRIPTION_CHARS = 110
    const val MAX_LIST_LINE_CHARS = 160
    const val MAX_READ_CHARS = AgentSkillCodec.MAX_READ_CHARS

    private val lock = Any()
    @Volatile
    private var cache: List<AgentSkill>? = null
    @Volatile
    private var seeded = false

    fun dir(context: Context): File =
        File(context.applicationContext?.filesDir ?: context.filesDir, DIR_NAME)

    fun core(context: Context): AgentSkillLibraryCore = AgentSkillLibraryCore(dir(context))

    /** ينسخ مهارات البذرة من `assets/skills/` مرة واحدة (لا يستبدل ملفات موجودة عند المستخدم). */
    fun seedBuiltinsIfNeeded(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            if (seeded) return
            seeded = true
        }
        try {
            val target = dir(app)
            if (!target.exists()) target.mkdirs()
            val marker = File(target, SEED_MARKER)
            if (marker.exists()) return
            val assets = try {
                app.assets.list("skills") ?: emptyArray()
            } catch (_: Throwable) {
                emptyArray()
            }
            var copied = 0
            for (name in assets) {
                if (!name.endsWith(".md", ignoreCase = true)) continue
                val dest = File(target, name)
                if (dest.exists()) continue
                try {
                    app.assets.open("skills/$name").use { input ->
                        dest.writeBytes(input.readBytes())
                    }
                    copied++
                } catch (_: Throwable) {
                }
            }
            try {
                marker.writeText("seeded ${System.currentTimeMillis()}", Charsets.UTF_8)
            } catch (_: Throwable) {
            }
            if (copied > 0) invalidate()
        } catch (_: Throwable) {
        }
    }

    /** كل المهارات (مع بذر أول تشغيل وذاكرة مؤقّتة). */
    fun skills(context: Context): List<AgentSkill> {
        seedBuiltinsIfNeeded(context)
        cache?.let { return it }
        val loaded = try {
            core(context).list()
        } catch (_: Throwable) {
            emptyList()
        }
        cache = loaded
        return loaded
    }

    fun invalidate() {
        cache = null
    }

    /**
     * الفهرس المختصر للـsystem prompt: ≤ [MAX_INDEX_SKILLS] مهارة مفعّلة مرتّبة بصلتها بالهدف +
     * `packageName`، سطر واحد لكل مهارة (`- name: description`). فارغ إن لم توجد مهارات.
     */
    fun indexForPrompt(context: Context, goal: String, packageName: String): String {
        val all = skills(context)
        if (all.isEmpty()) return ""
        val ranked = AgentSkillCodec.rank(all, goal, packageName).take(MAX_INDEX_SKILLS)
        if (ranked.isEmpty()) return ""
        return ranked.joinToString("\n") { skill ->
            val rawDesc = if (skill.source == AgentSkill.SOURCE_BUILTIN) skill.description
            else AgentSkillCodec.sanitizeDescription(skill.description)
            val desc = AgentSkillCodec.cleanDescription(rawDesc)
                .let { if (it.length > MAX_INDEX_DESCRIPTION_CHARS) it.take(MAX_INDEX_DESCRIPTION_CHARS - 1).trimEnd() + "…" else it }
            if (desc.isBlank()) "- ${skill.name}" else "- ${skill.name}: $desc"
        }
    }

    /** نتيجة فعل `list_skills` (نص مختصر: اسم + وصف + تطبيقات + حالة). */
    fun listForVlm(context: Context, query: String): String {
        val all = skills(context)
        if (all.isEmpty()) return "No skills available yet."
        val q = query.trim().lowercase(Locale.ROOT)
        val filtered = if (q.isBlank()) all else {
            val tokens = q.split(Regex("""\s+""")).filter { it.isNotBlank() }
            all.filter { skill ->
                val hay = (skill.name + " " + skill.description + " " + skill.triggers.joinToString(" ") + " " +
                    skill.apps.joinToString(" ")).lowercase(Locale.ROOT)
                tokens.any { hay.contains(it) }
            }
        }
        if (filtered.isEmpty()) return "No skills matched \"$query\"."
        val sb = StringBuilder()
        sb.append("Skills (${filtered.size} of ${all.size}):")
        for (skill in filtered) {
            sb.append("\n- ${skill.name} [${skill.source}${if (skill.enabled) "" else " · disabled"}] :: ")
            val rawDesc = if (skill.source == AgentSkill.SOURCE_BUILTIN) skill.description
            else AgentSkillCodec.sanitizeDescription(skill.description)
            val desc = AgentSkillCodec.cleanDescription(rawDesc)
            sb.append(desc.take(MAX_LIST_LINE_CHARS))
            if (skill.apps.isNotEmpty()) sb.append(" (apps: ${skill.apps.joinToString(", ")})")
            if (skill.triggers.isNotEmpty()) sb.append(" (triggers: ${skill.triggers.take(4).joinToString(", ")})")
        }
        sb.append("\nUse {\"action\":\"read_skill\",\"name\":\"<name>\"} to load a full skill body.")
        return sb.toString()
    }

    /** نتيجة فعل `read_skill`: جسم المهارة ≤ 4500 حرف (معقّم لغير المبنية). "" إن لم توجد. */
    fun readForVlm(context: Context, name: String, maxChars: Int = MAX_READ_CHARS): String {
        val safe = AgentSkillCodec.sanitizeName(name)
        if (safe.isEmpty()) return ""
        return try {
            core(context).readBodyForPrompt(safe, maxChars)
        } catch (_: Throwable) {
            ""
        }
    }

    /** نتيجة فعل `save_skill`: يحفظ مهارة متعلمة (اسم منقّى، جسم معقّم) ويعيد الاسم أو رسالة خطأ. */
    fun saveLearned(context: Context, name: String, description: String, content: String, apps: List<String>): String {
        val safe = AgentSkillCodec.sanitizeName(name)
        if (safe.isEmpty()) return "Error: invalid skill name (use a lowercase slug without slashes or '..')."
        val saved = try {
            core(context).saveLearned(safe, description, content, apps)
        } catch (_: Throwable) {
            ""
        }
        invalidate()
        return if (saved.isNotBlank()) "Saved skill '$saved' (source: learned)." else "Error: skill content was empty/invalid."
    }

    fun setEnabled(context: Context, name: String, enabled: Boolean): Boolean {
        val ok = try {
            core(context).setEnabled(name, enabled)
        } catch (_: Throwable) {
            false
        }
        invalidate()
        return ok
    }

    fun delete(context: Context, name: String): Boolean {
        val ok = try {
            core(context).delete(name)
        } catch (_: Throwable) {
            false
        }
        invalidate()
        return ok
    }

    fun importMarkdown(context: Context, markdown: String, fallbackName: String = ""): AgentSkill? {
        val skill = try {
            core(context).importMarkdown(markdown, fallbackName)
        } catch (_: Throwable) {
            null
        }
        invalidate()
        return skill
    }

    fun appendLesson(context: Context, appPackage: String, bullets: List<String>): Boolean {
        val ok = try {
            core(context).appendLesson(appPackage, bullets)
        } catch (_: Throwable) {
            false
        }
        invalidate()
        return ok
    }
}
