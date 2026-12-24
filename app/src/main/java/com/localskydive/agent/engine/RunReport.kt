package com.localskydive.agent.engine

import android.content.Context
import android.os.Build
import com.localskydive.agent.BuildConfig
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.memory.TaskLedger
import com.localskydive.agent.memory.TaskLedgerStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * تقرير التشغيلة القابل للنسخ (زر «نسخ كل اللوقات») — بطاقة t_47d89ce3.
 *
 * المشكلة التي تحلها هذه الملفات:
 *  1) اللوق في `AgentState.logs` كان مقصوصاً على آخر 120 سطراً (`take(120)`) فتضيع بداية التشغيلة.
 *  2) سبب النقرة (`action.reason`) لم يكن يُطبع بأسطر tap_element/tap(raw)/long_press/type/scroll/open_uri.
 *  3) الاستثناءات/الأخطاء (zoom region invalid، أخطاء API، ...) كانت تظهر عابرة بلا قسم ولا عدّاد.
 *  4) لا رأس ملخّص للتشغيلة (البناء/الموديل/الوضع/الأهداف/الخطوات/المدة/الأخطاء).
 *  5) اللوق يسرد كلام الوكيل بلا تمييز عن نتائج التحقق، وبلا «حقائق» لكل هدف (قبل → إجراء → بعد → نتيجة + دليل).
 *
 * كل دوال البناء هنا **نقية** (تُختبر بالوحدة)؛ [RunJournal] مجرّد دفتر حيّ للتشغيلة الحالية يستدعيه
 * `AgentOrchestrator.pushState` و`usernameRemovalTick`. لا تغيير في أي حارس/برومبت/سلوك.
 */
object RunReport {
    /** أقصى عدد أسطر لوق تُنسخ بالتقرير (إن زاد: آخر N + سطر «مقتطع»). */
    const val FULL_LOG_MAX_LINES = 4000
    /** اقتطاع سبب النقرة (~120 حرفاً) كما في البطاقة. */
    const val REASON_MAX_CHARS = 120
    /** اقتطاع الدليل النصي الحرفي من الشاشة. */
    const val EVIDENCE_MAX_CHARS = 120

    const val TAG_AGENT = "[وكيل]"
    const val TAG_VERIFY = "[تحقق]"

    const val RESULT_REMOVED = "انحذف"
    const val RESULT_NOT_REMOVED = "ما انحذف"
    const val RESULT_NO_RELATION = "ما في علاقة"
    const val RESULT_FAILED = "فشل"

    const val VERIFY_CONFIRMED = "مؤكد"
    const val VERIFY_FAILED = "فشل التحقق"
    const val VERIFY_INCONCLUSIVE = "غير حاسم"

    const val MODE_GENERAL = "General command"

    private val wsRegex = Regex("""\s+""")
    private val stepRegex = Regex("""^📸 خطوة (\d+)""")
    private val handleRegex = Regex("""@([A-Za-z0-9._-]{3,30})""")
    private val tagPrefixRegex = Regex("""^\[(وكيل|تحقق)]\s*""")

    /** اقتطاع سطر واحد (~max حرفاً) مع «…» إذا طال، وطيّ الفراغات المتعددة. */
    fun truncateFlat(text: String?, max: Int): String {
        val clean = text.orEmpty().replace(wsRegex, " ").trim()
        if (max <= 0 || clean.length <= max) return clean
        return clean.take(max).trimEnd() + "…"
    }

    /** ذيل سطر الإجراء: « — السبب: «…»» (~[maxChars] حرفاً). فارغ إذا لا يوجد سبب. */
    fun reasonSuffix(reason: String?, maxChars: Int = REASON_MAX_CHARS): String {
        val r = truncateFlat(reason, maxChars)
        return if (r.isBlank()) "" else " — السبب: «$r»"
    }

    /** وسْم سطر كنتيجة تحقق (يمنع التكرار لو كان موسوماً أصلاً). */
    fun verified(text: String): String =
        if (text.trimStart().startsWith(TAG_VERIFY)) text else "$TAG_VERIFY $text"

    /** إزالة وسم `[وكيل]`/`[تحقق]` من بداية السطر (للفحص/التصنيف). */
    fun stripTag(line: String): String = line.trimStart().replace(tagPrefixRegex, "")

    /**
     * أسطر يكتبها التطبيق كنتيجة تحقق/احصاء حقيقية (لا كلام الوكيل): تُوسم [تحقق].
     * ملاحظة: لا تُعدّل نصوص الأسطر الأصلية — الوسم يُضاف وقت الكتابة فقط.
     */
    fun isVerificationLogLine(line: String): Boolean {
        val l = stripTag(line)
        if (line.trimStart().startsWith(TAG_VERIFY)) return true
        return l.startsWith("✅ دليل نجاح الإزالة") ||
            l.startsWith("✅ بحثت عن ") ||
            l.startsWith("📄 حُذف ") ||
            l.startsWith("📒 Task Ledger: أُنجز") ||
            l.startsWith("✅ اكتمل Task Ledger") ||
            l.startsWith("🏁 انتهى مسار إزالة اليوزرنيمات") ||
            l.startsWith("📊 ملخص المهمة") ||
            (l.startsWith("❌ ") && l.contains("بقي في قائمة اليوزرنيمات")) ||
            (l.startsWith("⏭️ ") && l.contains("غير متصل"))
    }

    /** وسم السطر: [تحقق] لنتيجة التطبيق، و[وكيل] لكل ما تبقّى (رؤية/قرار/إجراء الوكيل). */
    fun tagLogLine(line: String): String {
        val trimmed = line.trimStart()
        if (trimmed.startsWith(TAG_AGENT) || trimmed.startsWith(TAG_VERIFY)) return line
        return if (isVerificationLogLine(line)) "$TAG_VERIFY $line" else "$TAG_AGENT $line"
    }

    private val errorPrefixes = listOf(
        "🔁 [إعادة محاولة", "❌ [", "⛔", "🔒 حظر أمني"
    )

    /**
     * هل السطر خطأ/استثناء/رفض يستحق قسم ERRORS؟ (أخطاء النموذج/API، zoom region invalid،
     * فشل بعد 3 محاولات... — ليست ملاحظات العمل العادية مثل «لم تتغيّر الشاشة»).
     */
    fun isErrorLogLine(line: String): Boolean {
        val l = stripTag(line)
        if (errorPrefixes.any { l.startsWith(it) }) return true
        if (l.startsWith("⚠️ [") &&
            (l.contains("متابعة عبر النموذج الرئيسي") || l.contains("HTTP ") || l.contains("HTTP:"))
        ) return true
        val low = l.lowercase()
        return low.contains("exception") || low.contains("خطأ api") || low.contains("error:")
    }

    /** سطر الخطوة يكتسب سياق الهدف: «📸 خطوة N ... · 🎯 الهدف i/K @user». */
    fun applyStepContext(line: String, stepContext: String): String {
        if (stepContext.isBlank()) return line
        return if (stripTag(line).startsWith("📸 خطوة ")) "$line · $stepContext" else line
    }

    /** رقم الخطوة من سطر «📸 خطوة N ...» (null لغيره). */
    fun extractStepNumber(rawLine: String): Int? =
        stepRegex.find(stripTag(rawLine))?.groupValues?.getOrNull(1)?.toIntOrNull()

    /** يوزرنيم مُتخطّى من سطر «⏭️ @user — ...» (null لغيره). */
    fun extractSkippedTarget(rawLine: String): String? {
        val l = stripTag(rawLine)
        if (!l.startsWith("⏭️")) return null
        return handleRegex.find(l)?.groupValues?.getOrNull(1)?.lowercase()
    }

    private val notFoundRegex = Regex("""^⏭️\s*@([A-Za-z0-9._-]{3,30}).*NOT FOUND""", RegexOption.IGNORE_CASE)

    /**
     * يوزرنيم من سطر «⏭️ @user — ... NOT FOUND في البحث العام ...» (سطر onTargetSearchExhausted في
     * وضع إزالة اليوزرنيمات) — يُستخدم لتسجيل حقيقة «فشل/غير موجود» تلقائياً وقت الكتابة.
     */
    fun notFoundSkipTarget(rawLine: String): String? =
        notFoundRegex.find(stripTag(rawLine))?.groupValues?.getOrNull(1)?.lowercase()

    /** Display label for the run mode based on the command. */
    fun modeLabelFor(command: String, ledgerTaskType: String? = null): String {
        val c = command.trim()
        return if (!ledgerTaskType.isNullOrBlank()) "$MODE_GENERAL ($ledgerTaskType)" else if (c.isBlank()) MODE_GENERAL else MODE_GENERAL
    }

    // ==================== الرأس والقسم (دوال نقية) ====================

    fun buildRunReportSummary(meta: RunSummaryMeta): String = buildString {
        appendLine("=== RUN SUMMARY ===")
        appendLine(
            "البناء: v${meta.versionName.ifBlank { "?" }} (${meta.versionCode}) · وقت البناء: ${meta.buildTime.ifBlank { "?" }} · بداية التشغيلة: ${meta.startedAt.ifBlank { "?" }}"
        )
        appendLine("الموديل: ${meta.model.ifBlank { "?" }} | الوضع: ${meta.mode.ifBlank { "?" }}")
        appendLine(
            "الأهداف: ${meta.targets} · المنجز: ${meta.done} · المتبقي: ${meta.remaining} · skip: ${meta.skipped}"
        )
        appendLine(
            "الهدف النشط: ${meta.activeTarget.ifBlank { "—" }} · الخطوات: ${meta.steps} · المدة: ${
                String.format(Locale.US, "%.1f", meta.durationSec)
            }s · الأخطاء: ${meta.errors}"
        )
    }

    fun factCountsLine(facts: List<RunFactEntry>): String {
        val confirmed = facts.count { it.verify == VERIFY_CONFIRMED }
        val failed = facts.count { it.verify == VERIFY_FAILED }
        val inconclusive = facts.count { it.verify == VERIFY_INCONCLUSIVE }
        return "تحقق فعلي: $confirmed · فشل التحقق: $failed · غير حاسم: $inconclusive"
    }

    fun factLogLine(fact: RunFactEntry): String {
        val verify = if (fact.verify.isBlank()) "" else " | تحقق لاحق: ${fact.verify}"
        val ev = if (fact.evidence.isBlank()) "" else " | دليل: «${fact.evidence}»"
        return "${fact.time} ${fact.target} | قبل: ${fact.before} → إجراء: ${fact.action} → بعد: ${fact.after} → النتيجة: ${fact.result}$verify$ev"
    }

    fun buildFactsSection(facts: List<RunFactEntry>): String = buildString {
        appendLine("=== FACTS === (${factCountsLine(facts)})")
        if (facts.isEmpty()) {
            appendLine("لا حقائق مسجّلة بعد.")
        } else {
            facts.forEach { appendLine(factLogLine(it)) }
        }
    }

    fun buildErrorsSection(errors: List<RunErrorEntry>): String = buildString {
        appendLine("=== ERRORS (${errors.size}) ===")
        if (errors.isEmpty()) {
            appendLine("لا أخطاء.")
        } else {
            errors.forEach { appendLine("${it.time} ${it.message}") }
        }
    }

    /**
     * اللوق الكامل (بلا سقف 120). إذا تجاوز [maxLines]: آخر N سطر + سطر «مقتطع» في البداية.
     */
    fun formatFullLog(logLines: List<String>, maxLines: Int = FULL_LOG_MAX_LINES): String {
        val cap = maxLines.coerceAtLeast(1)
        if (logLines.size <= cap) return logLines.joinToString("\n")
        val omitted = logLines.size - cap
        return "… مقتطع: $omitted سطر أقدم غير معروض (الإجمالي ${logLines.size} · المعروض $cap) …\n" +
            logLines.takeLast(cap).joinToString("\n")
    }

    const val FULL_LOG_HEADER_PREFIX = "=== AGENT & SPEED LOG FULL"

    /**
     * t_39b27dbf: إلحاق سطر بدفتر محدود — إذا بلغ [lines] الحد [max] يُحذف الأقدم أولاً
     * (يحتفظ بآخر max سطر). يعيد true إذا أُسقط سطر قديم.
     */
    fun appendBoundedLine(lines: MutableList<String>, line: String, max: Int): Boolean {
        val cap = max.coerceAtLeast(1)
        var dropped = false
        while (lines.size >= cap) {
            lines.removeAt(0)
            dropped = true
        }
        lines.add(line)
        return dropped
    }

    /**
     * t_39b27dbf: تطبيق نتيجة التحقق اللاحق على حقيقة الهدف (نقية — تُختبر بالوحدة).
     * مطابقة أدق: اليوزرنيم يساوي الهدف أو يظهر كتوكن مستقل بحدود [^a-z0-9._-] — لا `contains` خاماً
     * يخلط `@john_doe` مع `@john_doe_2`. تعدّل آخر حقيقة مطابقة في [facts]؛ تعيد true إن وُجدت.
     */
    fun applyFactVerify(
        facts: MutableList<RunFactEntry>,
        target: String,
        verify: String,
        result: String? = null,
        extraEvidence: String = ""
    ): Boolean {
        val needle = target.trim().removePrefix("@").lowercase()
        if (needle.isBlank()) return false
        val boundary = Regex("""(^|[^a-z0-9._-])${Regex.escape(needle)}([^a-z0-9._-]|$)""")
        val idx = facts.indexOfLast { f ->
            val t = f.target.trim().removePrefix("@").lowercase()
            t == needle || boundary.containsMatchIn(t)
        }
        if (idx < 0) return false
        val f = facts[idx]
        var ev = f.evidence
        val extra = truncateFlat(extraEvidence, 60)
        if (extra.isNotBlank() && !ev.contains(extra)) {
            ev = if (ev.isBlank()) extra else "$ev · $extra"
        }
        facts[idx] = f.copy(
            verify = verify,
            result = result ?: f.result,
            evidence = truncateFlat(ev, EVIDENCE_MAX_CHARS)
        )
        return true
    }

    /** التقرير الكامل: RUN SUMMARY ثم FACTS ثم ERRORS ثم اللوق الكامل. */
    fun buildFullLogReport(snapshot: RunReportSnapshot, maxLogLines: Int = FULL_LOG_MAX_LINES): String = buildString {
        append(buildRunReportSummary(snapshot.meta))
        appendLine()
        append(buildFactsSection(snapshot.facts))
        appendLine()
        append(buildErrorsSection(snapshot.errors))
        appendLine()
        appendLine("$FULL_LOG_HEADER_PREFIX (${snapshot.logLines.size} سطر · حد المعروض $maxLogLines) ===")
        if (snapshot.droppedOldLines > 0) {
            appendLine("… أُسقط ${snapshot.droppedOldLines} سطراً أقدم من ذاكرة التشغيلة (يُحتفظ بآخر ${RunJournal.MAX_KEPT_LINES}) …")
        }
        appendLine(formatFullLog(snapshot.logLines, maxLogLines))
    }
}

/** بيانات رأس التشغيلة (تُطبع في `=== RUN SUMMARY ===`). */
data class RunSummaryMeta(
    val versionName: String = "",
    val versionCode: Long = 0L,
    val buildTime: String = "",
    val startedAt: String = "",
    val durationSec: Double = 0.0,
    val model: String = "",
    val mode: String = "",
    val targets: Int = 0,
    val done: Int = 0,
    val remaining: Int = 0,
    val skipped: Int = 0,
    val activeTarget: String = "",
    val steps: Int = 0,
    val errors: Int = 0
)

/** حقيقة هدف واحدة: قبل (الحالة الفعلية) → إجراء → بعد → نتيجة + وقت + دليل نصي حرفي. */
data class RunFactEntry(
    val time: String,
    val target: String,
    val before: String,
    val action: String,
    val after: String,
    val result: String,
    val evidence: String,
    val verify: String = ""
)

data class RunErrorEntry(val time: String, val message: String)

data class RunReportSnapshot(
    val meta: RunSummaryMeta,
    val facts: List<RunFactEntry>,
    val errors: List<RunErrorEntry>,
    val logLines: List<String>,
    /** عدد الأسطر الأقدم التي أُسقطت من ذاكرة الدفتر (يُحتفظ بآخر MAX_KEPT_LINES). */
    val droppedOldLines: Int = 0
)

/**
 * دفتر التشغيلة الحيّ: يتراكم بلا سقف 120 (حتى [MAX_KEPT_LINES] للأمان)، ويعيده التقرير المنسوخ.
 * كل الدوال متزامنة (تُستدعى من حلقة الوكيل سیاقياً ومن زر النسخ).
 */
object RunJournal {
    /** أقصى سطر يُحتفظ به بالذاكرة للتشغيلة (أكثر من حد التقرير 4000). */
    const val MAX_KEPT_LINES = 6000

    private val lock = Any()
    private val clockFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val dateTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private var startedAtMs = 0L
    private var startedAtText = ""
    private var endedAtMs = 0L
    private var running = false
    private var versionName = "?"
    private var versionCode = 0L
    private var buildTime = ""
    private var model = ""
    private var mode = ""
    private var activeTarget = ""
    private var stepContext = ""
    private var steps = 0
    private var ledgerTargets = 0
    private var ledgerDone = 0
    private var ledgerRemaining = 0
    private var hasLedger = false
    private val skipped = LinkedHashSet<String>()
    private val logLines = ArrayList<String>()
    private val facts = ArrayList<RunFactEntry>()
    private val errors = ArrayList<RunErrorEntry>()
    private var droppedOldLines = 0

    /** تنسيق وقت HH:mm:ss (للحقائق/الأخطاء). */
    fun clockNow(nowMs: Long = System.currentTimeMillis()): String = clockFmt.format(Date(nowMs))

    /** بداية تشغيلة جديدة بأمر جديد: تصفير كل شيء + لقطة بيانات الرأس (البناء/الموديل/الوضع). */
    @Suppress("DEPRECATION")
    fun begin(context: Context, command: String, prefs: AgentPreferences) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            startedAtMs = now
            startedAtText = dateTimeFmt.format(Date(now))
            endedAtMs = 0L
            running = true
            val (code, name) = try {
                val pi = context.packageManager.getPackageInfo(context.packageName, 0)
                val c = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
                c to (pi.versionName ?: "?")
            } catch (_: Throwable) {
                0L to "?"
            }
            versionCode = code
            versionName = name
            buildTime = try {
                BuildConfig.BUILD_TIME
            } catch (_: Throwable) {
                ""
            }
            model = (if (prefs.useExternalApi) "🌐 " else "🧠 ") + prefs.activeModelName().ifBlank { "?" }
            val ledger = try {
                TaskLedgerStore.load(context)
            } catch (_: Throwable) {
                null
            }
            mode = RunReport.modeLabelFor(command, ledger?.taskType)
            activeTarget = ""
            stepContext = ""
            steps = 0
            skipped.clear()
            logLines.clear()
            facts.clear()
            errors.clear()
            droppedOldLines = 0
            hasLedger = false
            ledgerTargets = 0
            ledgerDone = 0
            ledgerRemaining = 0
            applyLedgerLocked(ledger)
        }
    }

    /**
     * يضيف سطر لوق للتشغيلة الحالية ويوسمه ([وكيل]/[تحقق]) ويضيف سياق الهدف لسطر الخطوة،
     * ويستخرج الأخطاء/الخطوات/المتخطّى. يعيد السطر النهائي للعرض في `AgentState.logs`.
     */
    fun appendLog(ts: String, rawLogEntry: String): String {
        synchronized(lock) {
            if (startedAtMs == 0L) {
                // سطر قبل أي `begin` (مثلًا اختبار ذاتي): ابدأ دفتراً كسولاً حتى لا يضيع السطر.
                startedAtMs = System.currentTimeMillis()
                startedAtText = dateTimeFmt.format(Date(startedAtMs))
                running = true
            }
            val tagged = RunReport.tagLogLine(rawLogEntry)
            val withContext = RunReport.applyStepContext(tagged, stepContext)
            val line = "[$ts] $withContext"
            // t_39b27dbf: يحتفظ بآخر MAX_KEPT_LINES سطر (الأقدم يُسقط) بدل التجمد عند الحد.
            if (RunReport.appendBoundedLine(logLines, line, MAX_KEPT_LINES)) droppedOldLines++
            RunReport.extractStepNumber(rawLogEntry)?.let { if (it > steps) steps = it }
            RunReport.extractSkippedTarget(rawLogEntry)?.let { skipped.add(it) }
            RunReport.notFoundSkipTarget(rawLogEntry)?.let { u ->
                if (facts.none { it.target.equals("@$u", ignoreCase = true) }) {
                    facts.add(
                        RunFactEntry(
                            time = ts,
                            target = "@$u",
                            before = "غير معروف",
                            action = "—",
                            after = "—",
                            result = RunReport.RESULT_FAILED,
                            evidence = RunReport.truncateFlat(rawLogEntry, RunReport.EVIDENCE_MAX_CHARS),
                            verify = ""
                        )
                    )
                }
            }
            if (RunReport.isErrorLogLine(rawLogEntry)) {
                errors.add(RunErrorEntry(ts, RunReport.truncateFlat(rawLogEntry, 400)))
            }
            return line
        }
    }

    /** إضافة خطأ صريح (مثل استثناء ملتقط في الكود). */
    fun addError(ts: String, message: String) {
        synchronized(lock) {
            errors.add(RunErrorEntry(ts, RunReport.truncateFlat(message, 400)))
        }
    }

    fun addFact(fact: RunFactEntry) {
        synchronized(lock) { facts.add(fact) }
    }

    /** تحديث حقيقة الهدف الأخير بعد التحقق اللاحق (مؤكد/فشل/غير حاسم + دليل إضافي). */
    fun updateFactVerify(
        target: String,
        verify: String,
        result: String? = null,
        extraEvidence: String = ""
    ) {
        synchronized(lock) {
            // t_39b27dbf: مطابقة أدق (يساوي/حدود التوكن) بدل contains الخام.
            RunReport.applyFactVerify(facts, target, verify, result, extraEvidence)
        }
    }

    /** تحديث عدّادات الـTask Ledger (الأهداف/المنجز/المتبقي) من حلقة الوكيل. */
    fun updateLedger(ledger: TaskLedger?) {
        synchronized(lock) { applyLedgerLocked(ledger) }
    }

    private fun applyLedgerLocked(ledger: TaskLedger?) {
        if (ledger == null) return
        hasLedger = true
        ledgerTargets = ledger.targets.size
        ledgerDone = ledger.done.size
        ledgerRemaining = ledger.remaining.size
    }

    fun markSkipped(target: String) {
        synchronized(lock) {
            val t = target.trim().removePrefix("@").lowercase()
            if (t.isNotBlank()) skipped.add(t)
        }
    }

    /**
     * سياق الخطوة الحالية: `📸 خطوة N ... · 🎯 الهدف i/K @user` + الهدف النشط للرأس.
     * [step] رقم خطوة الحلقة الحالية، [target] تسمية الهدف الظاهرة.
     */
    fun setStepContext(step: Int, targetIndex: Int, targetTotal: Int, target: String, activeTarget: String) {
        synchronized(lock) {
            if (step > steps) steps = step
            this.activeTarget = activeTarget
            stepContext = if (target.isBlank()) "" else {
                val idx = if (targetIndex <= 0) 1 else targetIndex
                val total = if (targetTotal <= 0) idx else targetTotal
                "🎯 الهدف $idx/$total ${RunReport.truncateFlat(target, 44)}"
            }
        }
    }

    fun clearStepContext() {
        synchronized(lock) {
            stepContext = ""
            activeTarget = ""
        }
    }

    /** حالة التشغيل (لتوقيف عدّاد المدة عند الإنهاء). */
    fun onRunningChanged(isRunning: Boolean) {
        synchronized(lock) {
            if (startedAtMs == 0L) return
            if (running && !isRunning) endedAtMs = System.currentTimeMillis()
            if (isRunning) endedAtMs = 0L
            running = isRunning
        }
    }

    /**
     * لقطة كاملة للتقرير. لو لم يُسجَّل ليدجر بعد (أو كان التشغيل بلا حلقة إزالة) نقرأ آخر ليدجر من
     * القرص كاحتياط حتى لا تظهر الأهداف أصفاراً بعد انتهاء التشغيلة.
     */
    fun snapshot(context: Context, nowMs: Long = System.currentTimeMillis()): RunReportSnapshot {
        synchronized(lock) {
            val diskLedger = if (!hasLedger) {
                try {
                    TaskLedgerStore.load(context)
                } catch (_: Throwable) {
                    null
                }
            } else null
            val t = if (hasLedger) ledgerTargets else diskLedger?.targets?.size ?: 0
            val d = if (hasLedger) ledgerDone else diskLedger?.done?.size ?: 0
            val r = if (hasLedger) ledgerRemaining else diskLedger?.remaining?.size ?: 0
            val endAt = if (endedAtMs > 0L) endedAtMs else nowMs
            val durationSec = if (startedAtMs > 0L) (endAt - startedAtMs).coerceAtLeast(0L) / 1000.0 else 0.0
            val meta = RunSummaryMeta(
                versionName = versionName,
                versionCode = versionCode,
                buildTime = buildTime,
                startedAt = startedAtText,
                durationSec = durationSec,
                model = model,
                mode = mode,
                targets = t,
                done = d,
                remaining = r,
                skipped = skipped.size,
                activeTarget = activeTarget,
                steps = steps,
                errors = errors.size
            )
            return RunReportSnapshot(
                meta = meta,
                facts = facts.toList(),
                errors = errors.toList(),
                logLines = logLines.toList(),
                droppedOldLines = droppedOldLines
            )
        }
    }

    /** للاختبارات فقط: تصفير الدفتر بالكامل. */
    fun resetForTest() {
        synchronized(lock) {
            startedAtMs = 0L
            startedAtText = ""
            endedAtMs = 0L
            running = false
            versionName = "?"
            versionCode = 0L
            buildTime = ""
            model = ""
            mode = ""
            activeTarget = ""
            stepContext = ""
            steps = 0
            ledgerTargets = 0
            ledgerDone = 0
            ledgerRemaining = 0
            hasLedger = false
            skipped.clear()
            logLines.clear()
            facts.clear()
            errors.clear()
            droppedOldLines = 0
        }
    }
}
