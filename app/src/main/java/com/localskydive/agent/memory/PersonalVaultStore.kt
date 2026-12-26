package com.localskydive.agent.memory

import android.content.Context
import android.content.SharedPreferences
import com.localskydive.agent.config.SecurePrefs
import com.localskydive.agent.safety.TraceRedactor
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** تصنيف عنصر الخزنة (4.5). */
enum class VaultCategory(val id: String, val labelAr: String) {
    PROFILE("profile", "ملف شخصي"),
    ADDRESS("address", "عنوان"),
    DOCUMENT_REF("document_ref", "مرجع مستند"),
    PREFERENCE("preference", "تفضيل");

    companion object {
        fun fromId(raw: String?): VaultCategory =
            values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: PROFILE
    }
}

/**
 * حساسية العنصر (4.5):
 *  - `AUTO_READ`: يُعاد فوراً في نتيجة `vault_lookup` (الوكيل يقرأه بلا سؤال).
 *  - `CONFIRM_BEFORE_USE`: يُعاد **الاسم/التصنيف فقط** وتُطلب موافقة المستخدم عبر `ask_user` قبل الاستخدام.
 * الافتراضي عند أي قيمة غير معروفة = `CONFIRM_BEFORE_USE` (اتجاه آمن).
 */
enum class VaultSensitivity(val id: String, val labelAr: String) {
    AUTO_READ("auto_read", "قراءة تلقائية"),
    CONFIRM_BEFORE_USE("confirm_before_use", "تأكيد قبل الاستخدام");

    companion object {
        fun fromId(raw: String?): VaultSensitivity =
            values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: CONFIRM_BEFORE_USE
    }
}

data class VaultItem(
    val id: String = UUID.randomUUID().toString(),
    val key: String,
    val label: String,
    val value: String,
    val category: VaultCategory = VaultCategory.PROFILE,
    val sensitivity: VaultSensitivity = VaultSensitivity.CONFIRM_BEFORE_USE,
    val updatedAt: Long = System.currentTimeMillis()
)

/** واجهة تخزين نصية صغيرة — SecurePrefs على أندرويد · ذاكرة في الاختبارات. */
interface VaultStorage {
    fun read(key: String): String
    fun write(key: String, value: String)
}

/** تشفير/فك ترميز قائمة العناصر (JSON) — نقي وقابل للاختبار. */
object PersonalVaultCodec {
    const val MAX_KEY_CHARS = 48
    const val MAX_LABEL_CHARS = 80
    const val MAX_VALUE_CHARS = 2000

    private val SPACES = Regex("""\s+""")

    fun normalizeKey(raw: String): String {
        val clean = raw.trim().lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9\u0600-\u06FF_]+"""), "_")
            .trim('_')
            .take(MAX_KEY_CHARS)
        return clean
    }

    fun cleanLabel(raw: String): String =
        raw.replace(SPACES, " ").trim().take(MAX_LABEL_CHARS)

    fun cleanValue(raw: String): String =
        raw.replace("\r\n", "\n").trim().take(MAX_VALUE_CHARS)

    fun encode(items: List<VaultItem>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("key", item.key)
                    .put("label", item.label)
                    .put("value", item.value)
                    .put("category", item.category.id)
                    .put("sensitivity", item.sensitivity.id)
                    .put("updated_at", item.updatedAt)
            )
        }
        return arr.toString()
    }

    fun decode(raw: String): MutableList<VaultItem> {
        val out = ArrayList<VaultItem>()
        if (raw.isBlank()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = normalizeKey(o.optString("key", ""))
                if (key.isEmpty()) continue
                out.add(
                    VaultItem(
                        id = o.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                        key = key,
                        label = cleanLabel(o.optString("label", "")).ifBlank { key },
                        value = cleanValue(o.optString("value", "")),
                        category = VaultCategory.fromId(o.optString("category", "")),
                        sensitivity = VaultSensitivity.fromId(o.optString("sensitivity", "")),
                        updatedAt = o.optLong("updated_at", 0L)
                    )
                )
            }
        } catch (_: Throwable) {
            // نص تالف/غير قابل للقراءة → قائمة فارغة (لا نُسقط التطبيق ولا نطبع أي محتوى).
        }
        return out
    }
}

/** مطابقة واحدة من vault_lookup — [revealValue] true فقط لعناصر AUTO_READ. */
data class VaultMatch(
    val item: VaultItem,
    val revealValue: Boolean
)

data class VaultLookupResult(
    val query: String,
    val matches: List<VaultMatch> = emptyList()
) {
    val hasConfirmOnly: Boolean get() = matches.any { !it.revealValue }

    /**
     * نص نتيجة `vault_lookup`:
     *  - AUTO_READ → القيمة صريحة.
     *  - CONFIRM_BEFORE_USE → العنوان/التصنيف فقط (بلا القيمة نهائياً) + توجيه صريح لسؤال المستخدم عبر ask_user.
     */
    fun formatForVlm(): String {
        val q = query.trim()
        if (matches.isEmpty()) {
            return "Vault lookup \"$q\": no matching items. (The vault is managed by the user in «الخزنة الشخصية».)"
        }
        val sb = StringBuilder()
        sb.append("Vault lookup \"").append(q).append("\": ").append(matches.size).append(" match(es)")
        if (hasConfirmOnly) {
            sb.append(" — CONFIRM_BEFORE_USE values are withheld on purpose; ask the user with ask_user before using them.")
        }
        for (m in matches) {
            val it = m.item
            sb.append("\n- ").append(it.key).append(": ").append(it.label)
                .append(" [").append(it.category.id).append(" · ").append(it.sensitivity.id).append("]")
            if (m.revealValue) {
                sb.append(": ").append(it.value)
            } else {
                sb.append(": (value hidden — call ask_user {\"question\":\"أاستخدم ").append(it.label)
                    .append(" المحفوظ في الخزنة الشخصية؟\",\"options\":[\"نعم استخدمه\",\"لا\"]} ")
                    .append("and use the value only after the user confirms; never guess it.)")
            }
        }
        return sb.toString()
    }
}

/**
 * نواة الخزنة الشخصية المشفّرة (4.5) — منطق نقي فوق [VaultStorage].
 * يُستخدم على الجوال فوق SecurePrefs (AES-256-GCM عبر Android Keystore) وفي الاختبارات بتخزين ذاكرة.
 */
class PersonalVaultCore(
    private val storage: VaultStorage,
    private val storageKey: String = STORAGE_KEY,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val STORAGE_KEY = "vault_items_v1"
        const val MAX_ITEMS = 200
        const val MAX_LOOKUP_MATCHES = 8
        const val MASK = "••••••"

        private val SPLIT = Regex("""[\s,،;؛/\\|_\-]+""")
    }

    @Synchronized
    fun items(): List<VaultItem> = loadAll()

    /**
     * إضافة/تحديث عنصر: المطابقة بـ[key] المُطبَّع (يُستبدل الموجود ويبقى id). القيمة الفارغة مرفوضة.
     * يعيد العنصر المحفوظ (أو null إن كانت البيانات غير صالحة).
     */
    @Synchronized
    fun upsert(
        id: String = "",
        key: String,
        label: String,
        value: String,
        category: VaultCategory = VaultCategory.PROFILE,
        sensitivity: VaultSensitivity = VaultSensitivity.CONFIRM_BEFORE_USE
    ): VaultItem? {
        val normKey = PersonalVaultCodec.normalizeKey(key)
        val cleanLabel = PersonalVaultCodec.cleanLabel(label).ifBlank { normKey }
        val cleanValue = PersonalVaultCodec.cleanValue(value)
        if (normKey.isEmpty() || cleanValue.isEmpty()) return null
        val all = loadAll().toMutableList()
        val existingIdx = all.indexOfFirst { it.key == normKey }
        val item = if (existingIdx >= 0) {
            val existing = all[existingIdx]
            all.removeAt(existingIdx)
            VaultItem(
                id = id.ifBlank { existing.id },
                key = normKey,
                label = cleanLabel,
                value = cleanValue,
                category = category,
                sensitivity = sensitivity,
                updatedAt = now()
            )
        } else {
            VaultItem(
                id = id.ifBlank { UUID.randomUUID().toString() },
                key = normKey,
                label = cleanLabel,
                value = cleanValue,
                category = category,
                sensitivity = sensitivity,
                updatedAt = now()
            )
        }
        all.add(item)
        while (all.size > MAX_ITEMS) all.removeAt(0)
        saveAll(all)
        return item
    }

    @Synchronized
    fun delete(idOrKey: String): Boolean {
        val raw = idOrKey.trim()
        if (raw.isEmpty()) return false
        val all = loadAll().toMutableList()
        val removed = all.removeAll { it.id == raw || it.key == PersonalVaultCodec.normalizeKey(raw) }
        if (removed) saveAll(all)
        return removed
    }

    @Synchronized
    fun clear() {
        storage.write(storageKey, "")
    }

    /**
     * البحث: تطابق على المفتاح/العنوان/التصنيف لكل العناصر، وعلى القيمة أيضاً لعناصر AUTO_READ فقط
     * (قيم CONFIRM_BEFORE_USE لا تُستخدم للبحث حتى لا يتسرّب منها شيء).
     */
    @Synchronized
    fun lookup(queryRaw: String): VaultLookupResult {
        val query = queryRaw.replace(Regex("""\s+"""), " ").trim()
        val all = loadAll()
        if (all.isEmpty()) return VaultLookupResult(query, emptyList())
        val tokens = query.lowercase(Locale.US).split(SPLIT).map { it.trim() }.filter { it.length >= 2 }
        val scored = ArrayList<Pair<Int, VaultItem>>()
        for (item in all) {
            val base = "${item.key} ${item.label} ${item.category.id} ${item.category.labelAr}".lowercase(Locale.US)
            val haystack = if (item.sensitivity == VaultSensitivity.AUTO_READ) {
                base + " " + item.value.lowercase(Locale.US)
            } else base
            var score = 0
            if (query.isEmpty()) {
                score = 1
            } else {
                if (item.key == PersonalVaultCodec.normalizeKey(query)) score += 100
                if (query.length >= 2 && haystack.contains(query.lowercase(Locale.US))) score += 50
                for (t in tokens) {
                    if (base.contains(t)) score += 10
                }
                if (score == 0 && tokens.isNotEmpty() && tokens.all { haystack.contains(it) }) score = 5
            }
            if (score > 0) scored.add(score to item)
        }
        val matches = scored
            .sortedWith(compareByDescending<Pair<Int, VaultItem>> { it.first }.thenByDescending { it.second.updatedAt })
            .take(MAX_LOOKUP_MATCHES)
            .map { (_, item) ->
                VaultMatch(item = item, revealValue = item.sensitivity == VaultSensitivity.AUTO_READ)
            }
        return VaultLookupResult(query, matches)
    }

    /** يسجّل كل القيم في خطاف تنقية [TraceRedactor] حتى لا تظهر في الأثر/اللوق الخام. */
    fun registerRedactionHook() {
        try {
            TraceRedactor.registerVaultValues(items().map { it.value })
        } catch (_: Throwable) {
        }
    }

    private fun loadAll(): MutableList<VaultItem> {
        val raw = try {
            storage.read(storageKey)
        } catch (_: Throwable) {
            ""
        }
        return PersonalVaultCodec.decode(raw)
    }

    private fun saveAll(items: List<VaultItem>) {
        try {
            storage.write(storageKey, PersonalVaultCodec.encode(items))
        } catch (_: Throwable) {
        }
    }
}

/**
 * الخزنة الشخصية على أندرويد (4.5): التخزين مشفّر عبر [SecurePrefs] (Android Keystore AES-256-GCM)
 * في ملف تفضيلات خاص `skydive_personal_vault`.
 */
class PersonalVaultStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val securePrefs = SecurePrefs(prefs)
    private val core = PersonalVaultCore(
        storage = object : VaultStorage {
            override fun read(key: String): String = securePrefs.getSecret(key, "")
            override fun write(key: String, value: String) = securePrefs.putSecret(key, value)
        }
    )

    fun isKeystoreEncryptionActive(): Boolean = securePrefs.isKeystoreEncryptionActive()

    fun items(): List<VaultItem> = core.items()

    fun upsert(
        id: String = "",
        key: String,
        label: String,
        value: String,
        category: VaultCategory = VaultCategory.PROFILE,
        sensitivity: VaultSensitivity = VaultSensitivity.CONFIRM_BEFORE_USE
    ): VaultItem? {
        val saved = core.upsert(id, key, label, value, category, sensitivity)
        core.registerRedactionHook()
        return saved
    }

    fun delete(idOrKey: String): Boolean {
        val ok = core.delete(idOrKey)
        if (ok) core.registerRedactionHook()
        return ok
    }

    fun lookup(query: String): VaultLookupResult = core.lookup(query)

    /** النتيجة الجاهزة لـ`VlmAction.VaultLookup` — CONFIRM_BEFORE_USE بلا قيمة نهائياً. */
    fun vlmLookup(query: String): String = core.lookup(query).formatForVlm()

    /** يُسجّل القيم الحالية في خطاف التنقية (يُستدعى عند بداية التشغيل). */
    fun registerRedactionHook() = core.registerRedactionHook()

    companion object {
        const val PREFS_NAME = "skydive_personal_vault"
    }
}
