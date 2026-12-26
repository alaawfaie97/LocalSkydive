package com.localskydive.agent.safety

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * T03 — حماية البيانات في الأثر والنسخ الاحتياطي (منطق نقي · JVM بلا أندرويد).
 *
 * يُستدعى عند تصدير **النسخة الآمنة للمشاركة** من أثر التشغيلة (`runs/<runId>/`):
 *  - النصوص: تُخفى الإيميلات · الهواتف · الأرقام من 4 خانات فأكثر (بما فيها الأرقام العربية/الفارسية) ·
 *    مسارات الروابط ومعاملاتها مع إبقاء النطاق · ونص الحقول القابلة للتحرير (`editable`).
 *  - الأرقام التقنية (الإحداثيات/الأوقات/الأحجام/الترويسات الزمنية) تبقى: في JSON تُعالَج **مفاتيح النص**
 *    فقط ولا يُمسّ الملف كنص خام، وفي النصوص الحرة تُحمى الأنماط التقنية قبل الإخفاء.
 *  - الصور: تُحسب مستطيلات العناصر النصية من `ui/step_XXXX.json` مع تحجيمها لأبعاد الصورة الفعلية
 *    (بما فيها `_sent` الأصغر)، وإن غابت الشجرة أو قلّت العناصر النصية عن 3 تُغطّى الصورة كلها.
 *  - الفيديو (`screen.mp4`) يُستثنى من النسخة الآمنة.
 *
 * القرارات (الإخفاء/القص/التغطية) هنا نقية وقابلة للاختبار على JVM؛ قراءة/تغطية البكسل في `RunTrace`.
 */
object TraceRedactor {

    const val EMAIL_PLACEHOLDER = "[بريد]"
    const val PHONE_PLACEHOLDER = "[هاتف]"
    const val NUMBER_PLACEHOLDER = "[رقم]"
    const val URL_PATH_PLACEHOLDER = "[مسار محجوب]"
    const val EDITABLE_PLACEHOLDER = "[نص محرر]"
    /** Thinking Brain v3 — Level 2 (4.5): بديل قيم الخزنة الشخصية الخاصة عند تنقية الأثر/اللوق. */
    const val VAULT_PLACEHOLDER = "[قيمة خاصة]"
    const val UNREADABLE_JSON_NOTE = "unreadable"

    /** أقل طول لقيمة خزنة تُستبدل في النصوص (قيمة من حرف واحد لا تُخفى حتى لا تدمّر اللوق). */
    const val MIN_VAULT_MASK_LEN = 2

    /** أقل عدد خانات لرقم يُعدّ بيانات تُخفى (4 فأكثر). */
    const val MIN_HIDDEN_DIGITS = 4

    /** أقل عدد عناصر نصية في الشجرة كي تُغطّى مستطيلاتها بدل تغطية الصورة كلها. */
    const val MIN_TEXT_ELEMENTS_FOR_RECTS = 3

    const val TIMELINE_NAME = "timeline.jsonl"
    const val RUN_META_NAME = "run_meta.json"
    const val LOG_NAME = "log.txt"

    /** أرقام لاتينية + عربية-هندية + فارسية-هندية. */
    private const val DIGITS = "0-9\u0660-\u0669\u06F0-\u06F9"

    private const val TOKEN_START = '\uE000'
    private const val TOKEN_END = '\uE001'

    data class RedactRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /**
     * خطة تغطية صورة واحدة: إمّا تغطية كاملة (`wholeImage=true`) أو مستطيلات محجوبة
     * بإحداثيات بكسل الصورة نفسها. `rects` فارغة عند التغطية الكاملة.
     */
    data class ImageRedactionPlan(val wholeImage: Boolean, val rects: List<RedactRect>)

    // ==================== 1) أنماط النصوص ====================

    /**
     * أنماط تقنية تبقى كما هي: التواريخ/الأوقات، معرّف التشغيلة، المدد والأحجام والوحدات،
     * الإحداثيات `(x, y)` و`x=..`/`y=..`، مسار السحب `x,y→x,y`، وأرقام الإصدارات `2.1.0`.
     */
    private val PROTECT_PATTERNS: List<Regex> = listOf(
        Regex("\\b\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(?::\\d{2})?(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?\\b"),
        Regex("\\b\\d{8}-\\d{6}(?:-\\d+)?\\b"),
        Regex("\\b\\d{4}-\\d{2}-\\d{2}\\b"),
        Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"),
        Regex("\\b\\d+(?:\\.\\d+)?(?:ms|s|fps|dpi|px)\\b"),
        Regex("\\b\\d+(?:\\.\\d+)?\\s?(?:MB|KB|GB|B)\\b"),
        Regex("\\b\\d+\\s?(?:\\u062A\\u0648\\u0643\\u0646|tokens?|\\u062E\\u0637\\u0648\\u0629|steps?)"),
        Regex("\\(\\s*-?\\d+\\s*,\\s*-?\\d+\\s*\\)"),
        Regex("\\b[xy]=-?\\d+\\b"),
        Regex("\\b\\d+\\s*[,\\u060C]\\s*-?\\d+\\s*\\u2192\\s*\\d+\\s*[,\\u060C]\\s*-?\\d+\\b"),
        Regex("\\bv?\\d+\\.\\d+\\.\\d+(?:[-.][\\w.]+)?\\b")
    )

    private val URL_WITH_SCHEME = Regex("(?i)\\b(?:https?://|www\\.)[^\\s<>\"'()\\[\\]{}]+")
    private val BARE_URL_WITH_PATH =
        Regex("(?i)\\b(?:[a-z0-9-]+\\.)+[a-z]{2,10}(?::\\d{1,5})?/[^\\s<>\"'()\\[\\]{}]+")
    private val EMAIL =
        Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")

    private val PHONE_INTL = Regex("\\+[${DIGITS}][${DIGITS}\\s\\-()]{5,}[${DIGITS}]")
    private val PHONE_00_INTL = Regex("(?<![${DIGITS}])00[${DIGITS}][${DIGITS}\\s\\-()]{5,}[${DIGITS}](?![${DIGITS}])")
    private val PHONE_966 = Regex("(?<![${DIGITS}])(?:966|\u0669\u0666\u0666)[${DIGITS}]{7,10}(?![${DIGITS}])")
    private val PHONE_LOCAL_0 = Regex("(?<![${DIGITS}])[0\u0660\u06F0][${DIGITS}]{8,10}(?![${DIGITS}])")
    private val PHONE_MOBILE_5 = Regex("(?<![${DIGITS}])[5\u0665\u06F5][${DIGITS}]{8}(?![${DIGITS}])")
    private val GROUPED_DIGITS = Regex("(?<![${DIGITS}])[${DIGITS}]{2,4}(?:[ \\-][${DIGITS}]{2,4}){1,5}(?![${DIGITS}])")
    private val LONG_NUMBER = Regex("[${DIGITS}]{${MIN_HIDDEN_DIGITS},}")

    private val TYPED_CALL_REGEX = Regex("(\\btype\\(\\s*\")[^\"]*(\")")

    private val IMAGE_PATH_REGEX =
        Regex("^(?:frames|taps)/step_(\\d{1,7})(?:_sent)?\\.[A-Za-z0-9]+$")
    private val VIDEO_EXTENSIONS = listOf(".mp4", ".webm", ".mkv", ".mov", ".3gp")
    private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp")

    // ==================== 2) إخفاء النصوص ====================

    /**
     * يُخفي من نص واحد: قيم الخزنة الشخصية المُسجّلة (خطاف [registerVaultValues])، ثم
     * [hideTexts] (نص الحقول القابلة للتحرير)، ثم الإيميلات، مسارات الروابط ومعاملاتها (يبقى النطاق)،
     * الهواتف، والأرقام من 4 خانات فأكثر (بالأرقام العربية أيضاً).
     * الأنماط التقنية (وقت/تاريخ/إحداثيات/مدة/حجم/إصدار/runId) تبقى كما هي.
     */
    fun redactText(text: String, hideTexts: Collection<String> = emptyList(), vaultValues: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        var s = text
        val vaultToMask = LinkedHashSet<String>()
        vaultToMask.addAll(registeredVaultValuesSnapshot())
        vaultToMask.addAll(vaultValues)
        if (vaultToMask.isNotEmpty()) s = replaceVaultValues(s, vaultToMask)
        s = replaceHideTexts(s, hideTexts)
        val saved = ArrayList<String>()
        for (rx in PROTECT_PATTERNS) {
            s = rx.replace(s) { m ->
                val idx = saved.size
                saved.add(m.value)
                tokenFor(idx)
            }
        }
        s = URL_WITH_SCHEME.replace(s) { stripUrl(it.value) }
        s = BARE_URL_WITH_PATH.replace(s) { stripUrl(it.value) }
        s = EMAIL.replace(s, EMAIL_PLACEHOLDER)
        s = PHONE_INTL.replace(s, PHONE_PLACEHOLDER)
        s = PHONE_00_INTL.replace(s, PHONE_PLACEHOLDER)
        s = PHONE_966.replace(s, PHONE_PLACEHOLDER)
        s = PHONE_LOCAL_0.replace(s, PHONE_PLACEHOLDER)
        s = PHONE_MOBILE_5.replace(s, PHONE_PLACEHOLDER)
        s = GROUPED_DIGITS.replace(s) { m ->
            if (countDigits(m.value) >= 7) PHONE_PLACEHOLDER else m.value
        }
        s = LONG_NUMBER.replace(s, NUMBER_PLACEHOLDER)
        for (i in saved.indices) {
            s = s.replace(tokenFor(i), saved[i])
        }
        return s
    }

    private fun replaceHideTexts(text: String, hideTexts: Collection<String>): String {
        if (hideTexts.isEmpty()) return text
        val candidates = LinkedHashSet<String>()
        for (h in hideTexts) {
            if (h.length >= 2) candidates.add(h)
            val t = h.trim()
            if (t.length >= 2) candidates.add(t)
        }
        if (candidates.isEmpty()) return text
        var s = text
        for (h in candidates.sortedByDescending { it.length }) {
            if (s.contains(h)) s = s.replace(h, EDITABLE_PLACEHOLDER)
        }
        return s
    }

    // ==================== 2.b) خطاف قيم الخزنة الشخصية (4.5) ====================

    private val vaultLock = Any()
    private val registeredVaultValues = LinkedHashSet<String>()

    /**
     * يسجّل قيم الخزنة الشخصية الحالية (يُستدعى من PersonalVaultStore عند الحفظ/التحميل) —
     * فتستبدل تلقائياً في كل `redactText`/`redactLog` مهما كان المستدعي.
     */
    fun registerVaultValues(values: Collection<String>) {
        synchronized(vaultLock) {
            registeredVaultValues.clear()
            for (v in values) {
                val t = v.trim()
                if (t.length >= MIN_VAULT_MASK_LEN) registeredVaultValues.add(t)
                // سطر أول من القيمة متعددة الأسطر يُسجَّل أيضاً
                val firstLine = t.lineSequence().firstOrNull()?.trim().orEmpty()
                if (firstLine.length >= MIN_VAULT_MASK_LEN) registeredVaultValues.add(firstLine)
            }
        }
    }

    fun clearVaultValues() {
        synchronized(vaultLock) { registeredVaultValues.clear() }
    }

    fun registeredVaultValuesSnapshot(): List<String> =
        synchronized(vaultLock) { registeredVaultValues.toList() }

    /** يستبدل أي ظهور لقيمة خزنة (بلا حساسية لحالة الأحرف للاتينية) بـ[VAULT_PLACEHOLDER]. */
    fun redactVaultValues(text: String, vaultValues: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        val values = LinkedHashSet<String>()
        values.addAll(registeredVaultValuesSnapshot())
        values.addAll(vaultValues)
        return replaceVaultValues(text, values)
    }

    private fun replaceVaultValues(text: String, values: Collection<String>): String {
        val candidates = values
            .map { it.trim() }
            .filter { it.length >= MIN_VAULT_MASK_LEN }
            .distinct()
            .sortedByDescending { it.length }
        if (candidates.isEmpty()) return text
        var s = text
        for (v in candidates) {
            if (s.contains(v)) {
                s = s.replace(v, VAULT_PLACEHOLDER)
            } else {
                // مطابقة بلا حساسية لحالة الأحرف للنصوص اللاتينية (بريد/رابط/معرّف)
                val regex = Regex(Regex.escape(v), RegexOption.IGNORE_CASE)
                if (regex.containsMatchIn(s)) s = regex.replace(s, VAULT_PLACEHOLDER)
            }
        }
        return s
    }

    /** يُبقي المخطّط (scheme) والنطاق والمنفذ ويحذف المسار/الاستعلام/الجزء. */
    private fun stripUrl(raw: String): String {
        val schemeEnd = raw.indexOf("://")
        val scheme = if (schemeEnd >= 0) raw.substring(0, schemeEnd + 3) else ""
        val rest = raw.substring(scheme.length)
        val cut = rest.indexOfAny(charArrayOf('/', '?', '#'))
        if (cut < 0) return raw
        val hostPort = rest.substring(0, cut)
        if (hostPort.isBlank()) return raw
        return scheme + hostPort + "/" + URL_PATH_PLACEHOLDER
    }

    private fun countDigits(s: String): Int = s.count { c ->
        c in '0'..'9' || c in '\u0660'..'\u0669' || c in '\u06F0'..'\u06F9'
    }

    private fun tokenFor(index: Int): String {
        var n = index
        val sb = StringBuilder().append(TOKEN_START)
        do {
            sb.append(('A'.code + (n % 26)).toChar())
            n /= 26
        } while (n > 0)
        sb.append(TOKEN_END)
        return sb.toString()
    }

    // ==================== 3) إخفاء JSON بمفاتيح النص فقط ====================

    private val TEXT_KEYS: Set<String> = setOf(
        "command", "answer", "badge", "window",
        "label", "text", "desc", "reason", "note", "block_reason",
        "diff_summary", "visible_text", "appeared_labels", "removed_labels",
        "detail", "content_head", "content_tail"
    )
    private val TEXT_ARRAY_KEYS: Set<String> = setOf(
        "visible_text", "appeared_labels", "removed_labels"
    )

    /**
     * يمشي على شجرة JSON ويُخفي **قيم مفاتيح النص** فقط (والأرقام/الإحداثيات/الأوقات/الأحجام
     * والمسارات التقنية تبقى كما هي بلا مساس). في كائنات الإجراء: `kind=\"type\"` نصّها المكتوب
     * يُستبدل بالكامل لأنه نص حقل قابل للتحرير.
     */
    private fun redactJsonNode(node: Any?, hideTexts: Collection<String>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys().asSequence().toList()
                val kind = node.optString("kind", "")
                for (k in keys) {
                    val v = node.opt(k)
                    when {
                        v is String && k in TEXT_KEYS -> {
                            if (k == "text" && kind == "type") node.put(k, EDITABLE_PLACEHOLDER)
                            else node.put(k, redactText(v, hideTexts))
                        }
                        v is JSONArray -> {
                            if (k in TEXT_ARRAY_KEYS) {
                                for (i in 0 until v.length()) {
                                    val e = v.opt(i)
                                    if (e is String) v.put(i, redactText(e, hideTexts))
                                    else redactJsonNode(e, hideTexts)
                                }
                            } else {
                                for (i in 0 until v.length()) redactJsonNode(v.opt(i), hideTexts)
                            }
                        }
                        v is JSONObject -> redactJsonNode(v, hideTexts)
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) redactJsonNode(node.opt(i), hideTexts)
        }
    }

    /** سطر `timeline.jsonl` واحد: يُعالَج كمفاتيح نص فقط؛ السطر التالف يُخفى كنص خام بدل تمريره. */
    fun redactTimelineLine(line: String, hideTexts: Collection<String> = emptyList()): String {
        if (line.isBlank()) return line
        return try {
            val o = JSONObject(line)
            redactJsonNode(o, hideTexts)
            o.toString()
        } catch (_: Throwable) {
            redactText(line, hideTexts)
        }
    }

    /** `run_meta.json`: يُخفى `command` وبقية مفاتيح النص؛ البناء/الموديل/الحالة/الأرقام تبقى. */
    fun redactRunMeta(json: String, hideTexts: Collection<String> = emptyList()): String {
        if (json.isBlank()) return json
        return try {
            val o = JSONObject(json)
            redactJsonNode(o, hideTexts)
            o.toString()
        } catch (_: Throwable) {
            redactText(json, hideTexts)
        }
    }

    /**
     * `ui/step_XXXX.json`: كل عنصر `editable=true` يُستبدل نصه/تسميته/وصفه بالكامل بـ[EDITABLE_PLACEHOLDER]،
     * وبقية الحقول النصية تمرّ على [redactText] (الإيميل/الرقم/الرابط)؛ الإحداثيات والحقول التقنية تبقى.
     * شجرة غير قابلة للقراءة لا تُمرَّر كما هي (تُستبدل بكائن علامة).
     */
    fun redactUiTree(jsonText: String): String {
        if (jsonText.isBlank()) return jsonText
        val root = try {
            JSONObject(jsonText)
        } catch (_: Throwable) {
            return JSONObject()
                .put("redacted", true)
                .put("note", UNREADABLE_JSON_NOTE)
                .toString()
        }
        if (root.has("window")) {
            root.put("window", redactText(root.optString("window", "")))
        }
        val els = root.optJSONArray("elements")
        if (els != null) {
            for (i in 0 until els.length()) {
                val el = els.optJSONObject(i) ?: continue
                if (el.optBoolean("editable", false)) {
                    for (k in listOf("label", "text", "desc")) {
                        if (el.has(k)) el.put(k, EDITABLE_PLACEHOLDER)
                    }
                } else if (el.optBoolean("password", false)) {
                    if (el.has("label")) el.put("label", "\u2022\u2022\u2022\u2022")
                    if (el.has("text")) el.put("text", "")
                    if (el.has("desc")) el.put("desc", "")
                } else {
                    for (k in listOf("label", "text", "desc")) {
                        val v = el.optString(k, "")
                        if (v.isNotEmpty()) el.put(k, redactText(v))
                    }
                }
            }
        }
        return root.toString()
    }

    /**
     * `log.txt`: سطور اللوق نص خام — يُخفى نوع `type("…", …)` بالكامل (نص مكتوب في حقل قابل للتحرير)
     * ثم يمر كل سطر على [redactText] مع حماية الأوقات/المدد/الإحداثيات/معرّفات التشغيل.
     */
    fun redactLog(text: String, hideTexts: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        val lines = text.split("\n")
        for ((i, line) in lines.withIndex()) {
            if (i > 0) out.append('\n')
            val typedHidden = TYPED_CALL_REGEX.replace(line) { m ->
                m.groupValues[1] + EDITABLE_PLACEHOLDER + m.groupValues[2]
            }
            out.append(redactText(typedHidden, hideTexts))
        }
        return out.toString()
    }

    // ==================== 4) استخراج نصوص الحقول القابلة للتحرير + الكتابة بالمسار ====================

    /** نصوص الحقول القابلة للتحرير في شجرة خطوة (قيم `text`/`label`/`desc` للعناصر `editable=true`). */
    fun editableTexts(uiTreeJson: String?): List<String> {
        if (uiTreeJson.isNullOrBlank()) return emptyList()
        val root = try {
            JSONObject(uiTreeJson)
        } catch (_: Throwable) {
            return emptyList()
        }
        val els = root.optJSONArray("elements") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            if (!el.optBoolean("editable", false)) continue
            val text = el.optString("text", "")
            val label = el.optString("label", "")
            val desc = el.optString("desc", "")
            addCandidate(out, text)
            addCandidate(out, label)
            if (text.isBlank()) addCandidate(out, desc)
        }
        return out.toList()
    }

    private fun addCandidate(out: MutableSet<String>, raw: String) {
        val v = raw.trim()
        if (v.length < 2) return
        if (v.all { it == '\u2022' || it == '.' }) return
        out.add(v)
    }

    /** نصوص الإجراءات `kind=\"type\"` في `timeline.jsonl` (ما كُتب فعلاً في الحقول القابلة للتحرير). */
    fun typedActionTexts(timelineText: String): List<String> {
        if (timelineText.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        for (line in timelineText.split("\n")) {
            if (line.isBlank()) continue
            val o = try {
                JSONObject(line)
            } catch (_: Throwable) {
                continue
            }
            o.optJSONObject("action")?.let { addTypedAction(out, it) }
            o.optJSONArray("actions")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { addTypedAction(out, it) }
            }
        }
        return out.toList()
    }

    private fun addTypedAction(out: MutableSet<String>, action: JSONObject) {
        if (action.optString("kind", "") != "type") return
        addCandidate(out, action.optString("text", ""))
    }

    fun normalizeRelPath(relPath: String): String =
        relPath.replace('\\', '/').trimStart('/')

    fun isVideoFile(relPath: String): Boolean {
        val n = normalizeRelPath(relPath).lowercase(Locale.US)
        return VIDEO_EXTENSIONS.any { n.endsWith(it) }
    }

    fun isImageFile(relPath: String): Boolean {
        val n = normalizeRelPath(relPath).lowercase(Locale.US)
        return IMAGE_EXTENSIONS.any { n.endsWith(it) }
    }

    fun isTextTraceFile(relPath: String): Boolean {
        val n = normalizeRelPath(relPath)
        return n == TIMELINE_NAME || n == RUN_META_NAME || n == LOG_NAME ||
            (n.startsWith("ui/") && n.endsWith(".json", ignoreCase = true))
    }

    /** رقم الخطوة من اسم صورة (`frames/step_0002.jpg` · `frames/step_0002_sent.jpg` · `taps/step_0007.jpg`). */
    fun stepNumberOfImage(relPath: String): Int? =
        IMAGE_PATH_REGEX.find(normalizeRelPath(relPath))?.groupValues?.get(1)?.toIntOrNull()

    /** مسار شجرة العناصر المقابلة للصورة: `ui/step_XXXX.json` (أو null إن لم يكن اسم صورة خطوة). */
    fun uiRelPathForImage(relPath: String): String? {
        val step = stepNumberOfImage(relPath) ?: return null
        return String.format(Locale.US, "ui/step_%04d.json", step)
    }

    /** يوزّع محتوى ملف نصي في الأثر على المعالج المناسب حسب مساره النسبي. */
    fun redactTraceFile(
        relPath: String,
        content: String,
        hideTexts: Collection<String> = emptyList()
    ): String {
        val n = normalizeRelPath(relPath)
        return when {
            n == TIMELINE_NAME -> content.split("\n").joinToString("\n") { line ->
                if (line.isBlank()) line else redactTimelineLine(line, hideTexts)
            }
            n == RUN_META_NAME -> redactRunMeta(content, hideTexts)
            n == LOG_NAME -> redactLog(content, hideTexts)
            n.startsWith("ui/") && n.endsWith(".json", ignoreCase = true) -> redactUiTree(content)
            else -> content
        }
    }

    // ==================== 5) تغطية الصور ====================

    /**
     * خطة تغطية صورة بأبعاد [imageWidth]×[imageHeight]:
     *  - شجرة غائبة/فارغة/تالفة أو أبعاد شاشة غير صالحة → تغطية كاملة.
     *  - أقل من [MIN_TEXT_ELEMENTS_FOR_RECTS] عناصر نصية (لها label/text/desc وحدود صالحة) → تغطية كاملة.
     *  - وإلا: مستطيلات العناصر النصية محجّمة بأبعاد الصورة (`_sent` أصغر من الشاشة) ومعصورة داخل حدودها.
     */
    fun planImageRedaction(
        uiTreeJson: String?,
        imageWidth: Int,
        imageHeight: Int
    ): ImageRedactionPlan {
        if (imageWidth <= 0 || imageHeight <= 0) return ImageRedactionPlan(true, emptyList())
        if (uiTreeJson.isNullOrBlank()) return ImageRedactionPlan(true, emptyList())
        val root = try {
            JSONObject(uiTreeJson)
        } catch (_: Throwable) {
            return ImageRedactionPlan(true, emptyList())
        }
        val screenW = root.optInt("screen_width", 0)
        val screenH = root.optInt("screen_height", 0)
        if (screenW <= 0 || screenH <= 0) return ImageRedactionPlan(true, emptyList())
        val els = root.optJSONArray("elements") ?: return ImageRedactionPlan(true, emptyList())
        val sx = imageWidth.toDouble() / screenW.toDouble()
        val sy = imageHeight.toDouble() / screenH.toDouble()
        val rects = ArrayList<RedactRect>()
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            val hasText = listOf("label", "text", "desc").any { el.optString(it, "").isNotBlank() }
            if (!hasText) continue
            val b = el.optJSONArray("bounds") ?: continue
            if (b.length() < 4) continue
            val l = b.optInt(0)
            val t = b.optInt(1)
            val r = b.optInt(2)
            val bm = b.optInt(3)
            if (r <= l || bm <= t) continue
            val left = floor(l * sx).toInt().coerceIn(0, imageWidth)
            val top = floor(t * sy).toInt().coerceIn(0, imageHeight)
            val right = ceil(r * sx).toInt().coerceIn(0, imageWidth)
            val bottom = ceil(bm * sy).toInt().coerceIn(0, imageHeight)
            if (right - left < 1 || bottom - top < 1) continue
            rects.add(RedactRect(left, top, right, bottom))
        }
        if (rects.size < MIN_TEXT_ELEMENTS_FOR_RECTS) return ImageRedactionPlan(true, emptyList())
        return ImageRedactionPlan(false, rects)
    }
}
