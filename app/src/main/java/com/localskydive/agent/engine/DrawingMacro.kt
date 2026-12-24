package com.localskydive.agent.engine

import com.localskydive.agent.ink.InkDrawing
import com.localskydive.agent.ink.InkStyle
import com.localskydive.agent.memory.SkillMemoryStore
import java.util.Locale

/**
 * v2.1.3 — مسار الرسم المختار لأمر رسم:
 *  - [INK_OVERLAY]: صفحة الرسم العائمة `draw_ink` في LocalSkydive — **الافتراضي لأي أمر رسم** لم يذكر
 *    المستخدم تطبيق رسم صراحةً (لا فتح Notes/PENUP ولا draw_shape/draw_path تلقائيًا لمجرد «ارسم …»).
 *  - [CANVAS_PENUP] / [CANVAS_NOTES]: كانفس تطبيق رسم خارجي — فقط عندما يذكر المستخدم PENUP/Notes صراحةً
 *    (يُجرَّب مرة واحدة ثم يتحول إلى draw_ink عند أول «رسم بلا أثر/بلا فائدة»).
 */
enum class DrawingRoute { INK_OVERLAY, CANVAS_PENUP, CANVAS_NOTES }

/**
 * v2.1.0 — معرفة وحُرّاس الرسم (Samsung Notes · PENUP · وdraw_ink الافتراضي منذ v2.1.3).
 *
 * - [knowledgeBlock]: خطوات الرسم الصحيحة (Pen mode مرة واحدة → لون/قلم → Close pen settings مرة واحدة →
 *   ارسم على الكانفس) + قاعدة «الرسم لا يغيّر الشجرة، الدليل بكسل» + إحداثيات الكانفس الآمنة.
 * - حارس [penSettingsToggleGuardMessage]: يمنع الدوران بين «Pen mode» و«Close pen settings» — يُسمح
 *   بدورتين فتح/إغلاق (4 نقرات) ثم تُمنع النقرة التالية برسالة توجيه للرسم فوراً.
 * - حارس [destructiveGuardMessage]: يمنع Undo / Reset canvas / Clear (مسح/تراجع) أثناء مهمة رسم
 *   إلا إذا طلب المستخدم المسح صراحةً — لأنها تمسح الرسم.
 *
 * ليست ماكرو UI: الـAI هو المنفّذ، وأدوات الرسم (`draw_path` / `draw_paths` / `draw_shape`) إيماءات
 * كانفس يشغّلها النموذج بإرادته.
 */
object DrawingMacro {

    const val SAMSUNG_NOTES_PACKAGE = "com.samsung.android.app.notes"
    const val PENUP_PACKAGE = "com.sec.penup"

    /** أقصى عدد نقرات مسموح بها على أدوات إعدادات القلم (فتح/إغلاق) قبل الرسم = دورتان (4 نقرات). */
    const val PEN_SETTINGS_MAX_TOGGLES = 4

    const val PEN_SETTINGS_COUNTER_KEY = "pen_settings_toggles"

    const val PEN_SETTINGS_GUARD_MESSAGE =
        "🛡️ منع تكرار فتح/إغلاق إعدادات القلم (Pen mode / Close pen settings) — لا تكرر الدوران. " +
            "أغلق اللوحة مرة (Close pen settings أو نقرة على الكانفس خارجها) ثم ارسم الآن على الكانفس " +
            "بـ draw_path / draw_paths / draw_shape — الرسم لا يغيّر الشجرة والتحقق بالبكسل (🖌️) هو الدليل."

    const val DESTRUCTIVE_CANVAS_GUARD_MESSAGE =
        "🛡️ منع Undo / Reset canvas / Clear أثناء الرسم — هذه الأفعال تمسح الرسم الموجود. " +
            "لا تمسح أو ترجع عن الرسم إلا إذا طلب المستخدم المسح صراحةً؛ أكمل الرسم بـ draw_path / draw_shape."

    private val drawingGoalHints = listOf(
        "ارسم", "رسم", "حوت", "نجوم", "نجمه", "نجمة", "قلب", "شخبط", "خربش", "دودل", "لوّن", "لون", "الوان", "ألوان",
        "draw", "sketch", "doodle", "paint", "whale", "star", "stars", "heart", "canvas"
    )

    // v2.1.3 — ذكر تطبيق الرسم صراحةً (PENUP / Samsung Notes) يحوّل المسار إلى كانفس التطبيق؛ غيره draw_ink افتراضيًا.
    private val penupAppHints = listOf("penup", "pen up", "pen-up", "بيناب", "بين اب", "com.sec.penup")
    private val notesAppHints = listOf(
        "samsung notes", "samsung note", "samsungnotes", "s note", "snote", "notes", "note app",
        "com.samsung.android.app.note", "com.samsung.android.app.notes",
        "الملاحظات", "ملاحظات", "ملاحظه", "نوتس", "تطبيق الملاحظات", "برنامج الملاحظات"
    )

    // v2.1.3 — كلمات أمر رسم قوية (تسبق أي استثناء)، وسياقات واجهة ليست رسمًا رغم ورود «لون/قلب/نجمة/رسم» فيها.
    private val drawingRequestStrongHints = listOf("ارسم", "شخبط", "خربش", "دودل", "draw", "sketch", "doodle", "paint")
    private val nonDrawingIntentHints = listOf(
        "الخلفيه", "الشاشه", "الواجهه", "الوضع الداكن", "الثيم", "الاشعارات", "شريط الحاله", "لون التطبيق",
        "رسمي", "رسميه", "رسوم", "انستقرام", "انستجرام", "سناب", "واتساب", "تويتر", "تيك توك", "تلجرام", "فيسبوك", "لايك"
    )

    private val eraseHints = listOf(
        "امسح", "مسح", "المسح", "شيل الرسم", "احذف الرسم", "إزالة الرسم", "ازالة الرسم", "فرغ اللوحه", "فرغ اللوحة",
        "clear", "erase", "wipe", "undo", "تراجع", "reset", "اعاده ضبط", "إعادة ضبط", "اعاده تعيين", "إعادة تعيين"
    )

    private val penSettingsLabels = listOf(
        "pen mode", "close pen settings", "pen settings",
        "وضع القلم", "اعدادات القلم", "إعدادات القلم", "اغلاق اعدادات القلم", "إغلاق إعدادات القلم",
        "إغلاق إعدادات", "اغلاق اعدادات"
    )

    private val destructiveEnglishRegex = Regex("""\b(undo|reset|clear|erase|wipe|delete\s+all|clear\s+all|reset\s+canvas|clear\s+canvas)\b""")

    private val destructiveArabicHints = listOf(
        "تراجع", "اعداه ضبط", "اعاده ضبط", "اعداه تعيين", "اعاده تعيين", "مسح اللوحه", "مسح الكانفس",
        "مسح الكل", "حذف الكل", "حذف الرسم", "مسح الرسم", "محو", "الغاء الرسم"
    )

    private val destructiveIdHints = listOf(
        "undo", "reset_canvas", "resetcanvas", "clear_canvas", "clearcanvas", "erase_all", "eraseall",
        "clear_all", "canvas_clear", "btn_clear", "ic_undo", "menu_undo", "btn_reset"
    )

    fun isDrawingAppPackage(pkg: String): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty()) return false
        return p == SAMSUNG_NOTES_PACKAGE || p == PENUP_PACKAGE ||
            p.contains("samsung.android.app.note") || p.contains("sec.penup")
    }

    /** هل الحزمة هي PENUP تحديدًا؟ (لتشخيص رفض اللمس الاصطناعي). */
    fun isPenupPackage(pkg: String): Boolean {
        val p = pkg.trim().lowercase()
        return p == PENUP_PACKAGE || p.contains("sec.penup")
    }

    // ===== v2.1.2 — فحص ما قبل الرسم + حظر الرسم الآلي في PENUP بعد إثبات عدم وصوله =====

    /** عنصر واجهة مبسّط للفحص (بلا تبعية android.graphics في المنطق النقي). */
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val area: Long get() = width.toLong() * height.toLong()
    }

    data class PreDrawElement(
        val label: String,
        val viewId: String = "",
        val box: Box,
        val selected: Boolean = false,
        val clickable: Boolean = false
    )

    data class PreDrawIssue(val kind: String, val label: String, val message: String)

    /**
     * v2.1.6 — الرسالة الواضحة عند أول «رسم بلا أثر/بلا فائدة» داخل Notes/PENUP رغم إرسال الضربات
     * بإيماءات **stylus** عبر Shizuku (الاكتشاف الميداني 20/12: Notes/PENUP يرسم بإيماءات stylus فقط،
     * لا باللمس الاصطناعي العادي). تبقى كرسالة تحويل واحدة إلى draw_ink بلا تكرار محاولات.
     */
    const val CANVAS_TOUCH_FAILED_MESSAGE = "إيماءات stylus عبر Shizuku ما رسمت داخل Notes/PENUP — ارسم بصفحة LocalSkydive؟"

    /**
     * v2.1.6 — رسالة واضحة عند طلب رسم على كانفس Notes/PENUP (أو إعداد «الرسم على كانفس» مفعّل)
     * بينما Shizuku غير شغّال/غير مصرَّح: لا كانفس بلا قلم → draw_ink على صفحة LocalSkydive.
     */
    const val STYLUS_CANVAS_UNAVAILABLE_MESSAGE =
        "⚠️ Shizuku غير شغّال أو صلاحية Shell غير ممنوحة — الرسم بالقلم (stylus) على كانفس Notes/PENUP يحتاج Shizuku؛ " +
            "سيُستخدم draw_ink على صفحة LocalSkydive. شغّل Shizuku من تطبيقه ثم أعد المحاولة."

    /**
     * v2.1.3 — رسالة الإيقاف الصريحة للرسم على كانفس Notes/PENUP: تشير إلى draw_ink (صفحة الرسم العائمة)
     * كبديل جاهز مع حفظ PNG. تمنع تكرار draw_shape/draw_path/draw_paths في الكانفس بلا فائدة.
     */
    const val CANVAS_AUTO_DRAW_BLOCKED_MESSAGE =
        "⛔ " + CANVAS_TOUCH_FAILED_MESSAGE + " — لم يظهر أثر رسم مؤكَّد داخل منطقة الإيماءة (bbox) بعد المحاولتين، " +
            "فلا تُوهم النجاح ولا تكرر draw_shape / draw_path / draw_paths هنا. " +
            "البديل الجاهز: draw_ink (صفحة رسم LocalSkydive العائمة) بدون target=\"canvas\" — " +
            "ارسم نفس الطلب هناك ثم «💾 حفظ» يحفظ PNG في Pictures/LocalSkydive."

    /** اسم قديم محفوظ للتوافق — نفس رسالة إيقاف الرسم الآلي في Notes/PENUP (v2.1.3). */
    const val PENUP_AUTO_DRAW_BLOCKED_MESSAGE = CANVAS_AUTO_DRAW_BLOCKED_MESSAGE

    /** v2.1.3 — رفض فتح Notes/PENUP أو draw_path/draw_shape في أمر رسم افتراضي (بلا ذكر تطبيق صراحةً). */
    const val INK_DEFAULT_REJECT_MESSAGE =
        "⛔ [مسار الرسم الافتراضي = draw_ink] المستخدم لم يذكر Notes/PENUP — لا تفتحهما ولا تستخدم " +
            "draw_path / draw_paths / draw_shape. أعد الرد الآن بـ draw_ink فقط (بدون target=\"canvas\") " +
            "لرسم المطلوب على صفحة الرسم العائمة الجاهزة في LocalSkydive."

    /**
     * v2.1.3 — مثال جاهز لـdraw_ink: «حوت أزرق + نجوم ذهبية فوقه» بإحداثيات 0..100 (ألوان: 4 أزرق للحوت ·
     * 2 ذهبي للنجوم · 0 حبر للعين). يبدأ بخط مميز 5 نقاط، الذيل والنجوم مغلقة بتكرار النقطة الأولى،
     * وقابل للبث الحيّ (`{"action":"draw_ink","strokes":[[` أولًا). صالح عبر [InkDrawing.from].
     */
    const val DRAW_INK_WHALE_STARS_EXAMPLE =
        """{"action":"draw_ink","strokes":[[4,3,78,46,68,37,54,33,42,37,32,47],[4,3,34,56,46,63,60,63,71,57,78,51,78,46],[4,3,32,47,21,31,27,49,17,65,34,56,32,47],[4,2,66,51,72,53,77,50],[4,2,56,32,52,23],[4,2,56,32,56,20],[4,2,56,32,61,24],[0,4,62,44,64,45],[4,1,42,57,48,61],[4,1,50,57,56,61],[2,2,72,6,74,11,80,12,75,15,77,20,72,17,67,20,69,15,64,12,70,11,72,6],[2,2,27,12,29,16,34,17,30,20,31,25,27,23,23,25,24,20,20,17,25,16,27,12],[2,2,50,6,52,10,56,10,53,13,54,17,50,15,46,17,47,13,44,10,48,10,50,6]],"reason":"حوت أزرق ونجوم ذهبية فوقه"}"""

    const val NON_PEN_TOOL_PREFIX =
        "⚠️ أداة الرسم النشطة ليست القلم («%s» محدَّدة) — اختر «Pen mode»/القلم أولاً ثم أعد الرسم. لم تُرسل أي خطوط."

    const val PANEL_OVER_CANVAS_MESSAGE_TEMPLATE =
        "⚠️ لوحة أدوات/ألوان الرسم مفتوحة وتغطي منطقة الرسم («%s») — أغلقها أولاً " +
            "(Hide tools / Hide brush options / Close pen settings أو Back) ثم أعد الرسم. لم تُرسل أي خطوط (مُنع الرسم تحت اللوحة)."

    /** عناوين/معرّفات لوحات الأدوات والألوان التي قد تغطي الكانفس (PENUP/Samsung Notes). */
    private val panelCoverHints = listOf(
        "hide tools", "show tools", "hide brush options", "show brush options",
        "show colour sets", "show color sets", "hide colour sets", "hide color sets",
        "colour sets", "color sets", "brush options", "close pen settings",
        "pen settings", "custom colour", "custom color", "current colour", "current color",
        "colour palette", "color palette", "brush size", "stroke width"
    )

    /** كلمات تدل أن أداة القلم/الفرشاة نفسها هي المحدَّدة (تُبطل فحص «أداة ليست القلم» — لا إنذار كاذب). */
    private val penToolWords = listOf(
        "pen", "brush", "pencil", "marker", "fountain pen", "قلم", "فرشاه", "فرشاة", "رصاص"
    )

    /** أسماء أدوات الرسم التي ليست القلم الحر (تطابق تام على التسمية المطبَّعة + عنصر محدَّد قابل للنقر). */
    private val nonPenToolLabels = setOf(
        "eraser", "eraser mode", "text", "text mode", "selection", "selection mode",
        "lasso", "lasso mode", "transform", "transform mode", "fill", "fill mode",
        "bucket", "add text", "text box",
        "ممحاه", "وضع الممحاه", "نص", "وضع النص", "تحديد", "وضع التحديد", "لاسو", "قص"
    )

    private fun looksLikePenTool(lite: String): Boolean {
        if (lite.isEmpty()) return false
        for (w in penToolWords) {
            if (lite == w || lite.startsWith("$w ") || lite.endsWith(" $w") ||
                lite.contains(" $w ") || lite.contains("$w mode") || lite.contains("$w/")
            ) return true
        }
        return false
    }

    /** bbox إيماءة الرسم (أصغر/أكبر x/y لبكسل الشاشة) — أو null إن لم توجد نقاط صالحة. */
    fun bboxOfPaths(paths: List<List<Pair<Float, Float>>>): Box? {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var any = false
        for (path in paths) {
            for ((x, y) in path) {
                if (!x.isFinite() || !y.isFinite()) continue
                any = true
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (!any) return null
        val l = kotlin.math.floor(minX).toInt()
        val t = kotlin.math.floor(minY).toInt()
        val r = kotlin.math.ceil(maxX).toInt()
        val b = kotlin.math.ceil(maxY).toInt()
        return Box(l, t, r.coerceAtLeast(l), b.coerceAtLeast(t))
    }

    private fun liteLabel(raw: String): String =
        SkillMemoryStore.normalizeArabicLite(raw).replace(Regex("""\s+"""), " ").trim()

    private fun intersectionArea(a: Box, b: Box): Long {
        val l = maxOf(a.left, b.left)
        val t = maxOf(a.top, b.top)
        val r = minOf(a.right, b.right)
        val bt = minOf(a.bottom, b.bottom)
        val w = (r - l).coerceAtLeast(0).toLong()
        val h = (bt - t).coerceAtLeast(0).toLong()
        return w * h
    }

    private fun matchesPanel(element: PreDrawElement): Boolean {
        val lite = liteLabel(element.label)
        if (lite.isNotBlank() && lite.length <= 40) {
            for (h in panelCoverHints) {
                if (lite == h || lite.startsWith("$h ") || lite.startsWith("$h:") || lite.startsWith("$h ·")) return true
            }
        }
        val id = element.viewId.trim().lowercase().replace('_', ' ')
        if (id.isNotBlank()) {
            for (h in panelCoverHints) {
                val key = h.replace(' ', '_')
                if (id.contains(h) || element.viewId.trim().lowercase().contains(key)) return true
            }
        }
        return false
    }

    /**
     * فحص قبل إرسال خطوط الرسم (v2.1.2) — يمنع الرسم الأعمى:
     *  1) أداة غير القلم محدَّدة (Eraser/Text/Selection…): «non_pen_tool».
     *  2) لوحة أدوات/ألوان مفتوحة تغطي منطقة الإيماءة (تقاطع ≥ [panelOverlapFraction] من مساحة bbox):
     *     «panel_over_canvas» — أُغلقت اللوحة/فتحت كانت تُبتلع أول ضربة وتُحدث 12% تغيّر بكسلي كاذب.
     * تُتجاهل الحاويات العملاقة (مساحتها > نصف الشاشة — غالبًا جذر الشجرة بتسمية مجمّعة).
     */
    fun preDrawIssue(
        packageName: String,
        elements: List<PreDrawElement>,
        bbox: Box,
        screenWidth: Int,
        screenHeight: Int,
        panelOverlapFraction: Float = 0.15f
    ): PreDrawIssue? {
        if (!isDrawingAppPackage(packageName)) return null
        if (bbox.area <= 0L) return null
        val screenArea = screenWidth.toLong().coerceAtLeast(1) * screenHeight.toLong().coerceAtLeast(1)

        // 1) أداة غير القلم محدَّدة (Eraser/Text/Selection/Lasso…) على عنصر نقر قابل — إلا إذا كان
        //    القلم نفسه محدَّدًا أيضًا (عنصر «Pen mode»/«Brush» محدَّد) فلا إنذار كاذب.
        val selectedElements = elements.filter { it.selected }
        val penSelected = selectedElements.any { looksLikePenTool(liteLabel(it.label)) || looksLikePenTool(liteLabel(it.viewId.replace('_', ' '))) }
        if (!penSelected) {
            for (el in selectedElements) {
                if (!el.clickable && el.viewId.isBlank()) continue
                val lite = liteLabel(el.label)
                if (lite.isEmpty() || lite.length > 32) continue
                val id = liteLabel(el.viewId.replace('_', ' '))
                if (lite in nonPenToolLabels || id in nonPenToolLabels) {
                    return PreDrawIssue(
                        kind = "non_pen_tool",
                        label = el.label.ifBlank { el.viewId },
                        message = String.format(Locale.US, NON_PEN_TOOL_PREFIX, el.label.ifBlank { el.viewId })
                    )
                }
            }
        }

        // 2) لوحة أدوات/ألوان مفتوحة تغطي منطقة الرسم.
        val neededOverlap = maxOf(1L, (bbox.area * panelOverlapFraction.coerceIn(0.01f, 1f)).toLong())
        for (el in elements) {
            if (el.box.area <= 0L) continue
            if (el.box.area > screenArea / 2L) continue // حاوية/جذر عملاق — ليست لوحة
            if (!matchesPanel(el)) continue
            if (intersectionArea(el.box, bbox) >= neededOverlap) {
                return PreDrawIssue(
                    kind = "panel_over_canvas",
                    label = el.label.ifBlank { el.viewId },
                    message = String.format(Locale.US, PANEL_OVER_CANVAS_MESSAGE_TEMPLATE, el.label.ifBlank { el.viewId })
                )
            }
        }
        return null
    }

    private fun matchesHints(lower: String, lite: String, hints: List<String>): Boolean =
        hints.any { hint ->
            val hLower = hint.lowercase()
            val hLite = SkillMemoryStore.normalizeArabicLite(hLower)
            lower.contains(hLower) || lite.contains(hLite)
        }

    /** هل الأمر مهمة رسم؟ (عربي/إنجليزي) */
    fun isDrawingGoal(goal: String): Boolean {
        if (goal.isBlank()) return false
        val lower = goal.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(lower)
        return matchesHints(lower, lite, drawingGoalHints)
    }

    // ===== v2.1.3 — مسار الرسم الافتراضي: draw_ink (صفحة LocalSkydive) ما لم يُذكر Notes/PENUP صراحةً =====

    /**
     * v2.1.3 — هل هذا «طلب رسم» فعلي؟ يضبط [isDrawingGoal] بكلمات أمر قوية (ارسم/draw/sketch…) قبل
     * استثناء سياقات الواجهة التي تحوي «لون/قلب/نجمة/رسم» بلا رسم: «غيّر لون الخلفية» · «زر القلب في انستقرام»
     * · «الحساب الرسمي» · «الرسوم الدراسية» — حتى لا تُوجَّه لأداة draw_ink بالخطأ.
     */
    fun isDrawingIntent(goal: String): Boolean {
        if (!isDrawingGoal(goal)) return false
        val lower = goal.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(lower)
        if (lower.contains("لوّن")) return true
        if (matchesHints(lower, lite, drawingRequestStrongHints)) return true
        if (nonDrawingIntentHints.any { lite.contains(SkillMemoryStore.normalizeArabicLite(it)) }) return false
        if (lite.contains("لون") && (lite.contains("غير") || lite.contains("بدل") || lite.contains("تغيير"))) return false
        return true
    }

    /**
     * تطبيق كانفس الرسم المذكور **صراحةً** في نص الأمر: PENUP أو Samsung Notes.
     * يعيد null إذا لم يُذكر أيٌّ منهما (أي «ارسم حوت وفوقه نجوم» → المسار الافتراضي draw_ink).
     */
    fun explicitDrawingApp(goal: String): DrawingRoute? {
        if (goal.isBlank()) return null
        val lower = goal.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(lower)
        if (matchesHints(lower, lite, penupAppHints)) return DrawingRoute.CANVAS_PENUP
        if (matchesHints(lower, lite, notesAppHints)) return DrawingRoute.CANVAS_NOTES
        return null
    }

    /**
     * المسار الفعّال لهذا الأمر: draw_ink افتراضيًا لأي أمر رسم ما لم يذكر المستخدم Notes/PENUP صراحةً.
     * [inkOnly] = تحويل قسري إلى صفحة LocalSkydive العائمة (بعد فشل الكانفس مرة واحدة — بلا تكرار محاولات).
     */
    fun drawingRoute(goal: String, inkOnly: Boolean = false): DrawingRoute {
        if (inkOnly || !isDrawingIntent(goal)) return DrawingRoute.INK_OVERLAY
        return explicitDrawingApp(goal) ?: DrawingRoute.INK_OVERLAY
    }

    /** أمر رسم بلا ذكر تطبيق رسم صراحةً → يجب أن يُرسم فقط بـdraw_ink على صفحة LocalSkydive. */
    fun isInkDefaultDrawingGoal(goal: String): Boolean =
        isDrawingIntent(goal) && explicitDrawingApp(goal) == null

    // ===== v2.1.6 — الرسم على كانفس Notes/PENUP بإيماءات stylus عبر Shizuku =====

    /**
     * v2.1.6 — المسار **الفعّال** لأمر الرسم بعد الاكتشاف الميداني (stylus عبر Shizuku):
     *  - [inkOnly] أو أمر غير رسم → [DrawingRoute.INK_OVERLAY] (لا تغيير للسلوك القديم).
     *  - ذكر Notes/PENUP صراحةً → كانفس التطبيق إذا كان Shizuku جاهزاً ([stylusReady] = Shizuku حيّ
     *    + صلاحية Shell + خيار Shizuku مفعّل)؛ وإلا [DrawingRoute.INK_OVERLAY] (رسالة واضحة + draw_ink).
     *  - بلا ذكر تطبيق + إعداد «الرسم على كانفس» مفعّل ([canvasSettingEnabled]) → كانفس (Samsung Notes
     *    افتراضياً) إذا Shizuku جاهز؛ وإلا draw_ink.
     *  - غير ذلك → [DrawingRoute.INK_OVERLAY] (**الافتراضي العام يبقى draw_ink**).
     */
    fun effectiveDrawingRoute(
        goal: String,
        inkOnly: Boolean = false,
        canvasSettingEnabled: Boolean = false,
        stylusReady: Boolean = false
    ): DrawingRoute {
        if (inkOnly || !isDrawingIntent(goal)) return DrawingRoute.INK_OVERLAY
        val explicit = drawingRoute(goal, inkOnly = false)
        if (explicit != DrawingRoute.INK_OVERLAY) {
            return if (stylusReady) explicit else DrawingRoute.INK_OVERLAY
        }
        return if (canvasSettingEnabled && stylusReady) DrawingRoute.CANVAS_NOTES else DrawingRoute.INK_OVERLAY
    }

    /**
     * v2.1.6 — أمر رسم طلب كانفس Notes/PENUP (بذكر التطبيق صراحةً أو بإعداد «الرسم على كانفس»)
     * لكن Shizuku غير جاهز: تُعرض رسالة [STYLUS_CANVAS_UNAVAILABLE_MESSAGE] واضحة ويُستخدم draw_ink.
     */
    fun stylusCanvasUnavailable(
        goal: String,
        inkOnly: Boolean = false,
        canvasSettingEnabled: Boolean = false,
        stylusReady: Boolean = false
    ): Boolean {
        if (stylusReady || inkOnly || !isDrawingIntent(goal)) return false
        return explicitDrawingApp(goal) != null || canvasSettingEnabled
    }

    /**
     * v2.1.6 — هل هذا الأمر رسم كله على draw_ink (صفحة LocalSkydive) بلا كانفس؟ (الموازي الواعي
     * بإعداد «الرسم على كانفس»/Shizuku لـ[isInkDefaultDrawingGoal] — يُستخدم للإلزام الفعلي في الحلقة).
     */
    fun isInkOnlyDrawingGoal(
        goal: String,
        canvasSettingEnabled: Boolean = false,
        stylusReady: Boolean = false
    ): Boolean = isDrawingIntent(goal) &&
        effectiveDrawingRoute(
            goal, inkOnly = false,
            canvasSettingEnabled = canvasSettingEnabled, stylusReady = stylusReady
        ) == DrawingRoute.INK_OVERLAY

    /** v2.1.6 — أعلام مسار الرسم لأمر واحد (تُحسب مرة واحدة في حلقة الوكيل وتُمرَّر لـGuiLoopState). */
    data class DrawingRouteFlags(
        val inkOnlyRoute: Boolean,
        val canvasRequested: Boolean,
        val stylusUnavailable: Boolean
    )

    /** v2.1.6 — يحسب أعلام مسار الرسم الثلاثة معاً (توفير بايت-كود داخل invokeSuspend). */
    fun drawingRouteFlags(
        goal: String,
        inkOnly: Boolean = false,
        canvasSettingEnabled: Boolean = false,
        stylusReady: Boolean = false
    ): DrawingRouteFlags {
        val route = effectiveDrawingRoute(goal, inkOnly, canvasSettingEnabled, stylusReady)
        return DrawingRouteFlags(
            inkOnlyRoute = isDrawingIntent(goal) && route == DrawingRoute.INK_OVERLAY,
            canvasRequested = route != DrawingRoute.INK_OVERLAY,
            stylusUnavailable = stylusCanvasUnavailable(goal, inkOnly, canvasSettingEnabled, stylusReady)
        )
    }

    /** هل اسم/حزمة التطبيق في open_app هو Notes/PENUP؟ (يُمنع فتحهما في مسار draw_ink الافتراضي) */
    fun isDrawingAppTarget(app: String): Boolean {
        if (app.isBlank()) return false
        val lower = app.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(lower)
        if (isDrawingAppPackage(lower)) return true
        return matchesHints(lower, lite, penupAppHints) || matchesHints(lower, lite, notesAppHints)
    }

    /**
     * v2.1.3 — أول «رسم بلا أثر/بلا فائدة» (تغيّر بكسل غير مؤكَّد داخل bbox) داخل Notes/PENUP في طلب كانفس
     * صريح ⇒ رسالة واضحة + تحويل مرة واحدة إلى draw_ink (بلا تكرار محاولات على الكانفس).
     */
    fun shouldSwitchToInkAfterCanvasFailure(
        packageName: String,
        drawingConfirmed: Boolean,
        canvasRouteRequested: Boolean
    ): Boolean = canvasRouteRequested && !drawingConfirmed && isDrawingAppPackage(packageName)

    /** هل طلب المستخدم المسح/التراجع صراحةً؟ (حينها يُسمح بـ Undo/Reset/Clear) */
    fun userExplicitlyAskedErase(goal: String): Boolean {
        if (goal.isBlank()) return false
        val lower = goal.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(lower)
        return matchesHints(lower, lite, eraseHints)
    }

    /** هل هذا العنصر هو «Pen mode» أو «Close pen settings» (أو ما يعادلهما بالعربية)؟ */
    fun isPenSettingsControl(label: String, viewId: String = ""): Boolean {
        val l = label.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(l)
        if (lite.contains("favourite") || lite.contains("مفضل") || lite.contains("المفضله")) return false
        val labelHit = penSettingsLabels.any { hint ->
            val h = SkillMemoryStore.normalizeArabicLite(hint.lowercase())
            when (h) {
                "pen mode" -> lite == "pen mode" || lite.startsWith("pen mode ") || lite.endsWith(" pen mode")
                else -> lite.contains(h)
            }
        }
        if (labelHit) return true
        val id = viewId.trim().lowercase()
        if (id.isBlank()) return false
        return id.contains("pen_mode") || id.contains("penmode") || id.contains("close_pen") || id.contains("pen_settings")
    }

    /** هل هذا العنصر فعلًا مدمّرًا للرسم (Undo / Reset canvas / Clear / مسح / تراجع)؟ */
    fun isDestructiveCanvasControl(label: String, viewId: String = ""): Boolean {
        val l = label.trim().lowercase()
        val lite = SkillMemoryStore.normalizeArabicLite(l)
        if (destructiveEnglishRegex.containsMatchIn(l)) return true
        if (destructiveArabicHints.any { lite.contains(it) }) return true
        val id = viewId.trim().lowercase()
        if (id.isBlank()) return false
        return destructiveIdHints.any { id.contains(it) }
    }

    // --- حارس دوران إعدادات القلم (فتح/إغلاق) ---

    fun registerPenSettingsToggle(counts: MutableMap<String, Int>): Int {
        val next = (counts[PEN_SETTINGS_COUNTER_KEY] ?: 0) + 1
        counts[PEN_SETTINGS_COUNTER_KEY] = next
        return next
    }

    fun penSettingsToggleCount(counts: Map<String, Int>): Int = counts[PEN_SETTINGS_COUNTER_KEY] ?: 0

    fun isPenSettingsToggleBlocked(counts: Map<String, Int>): Boolean =
        penSettingsToggleCount(counts) >= PEN_SETTINGS_MAX_TOGGLES

    fun clearPenSettingsToggles(counts: MutableMap<String, Int>) {
        counts.remove(PEN_SETTINGS_COUNTER_KEY)
    }

    /**
     * حارس ناعم: يُستدعى قبل تنفيذ النقر. يرجع نص المنع (ويُضاف للتاريخ) إذا تجاوز الهدف 2 دورات،
     * وإلا يسجّل النقرة ويعيد null. يُصفَّر العدّاد عند أي إيماءة رسم (draw_path/draw_shape/drag).
     */
    fun penSettingsToggleGuardMessage(
        counts: MutableMap<String, Int>,
        drawingContext: Boolean,
        label: String,
        viewId: String = ""
    ): String? {
        if (!drawingContext) return null
        if (!isPenSettingsControl(label, viewId)) return null
        if (isPenSettingsToggleBlocked(counts)) return PEN_SETTINGS_GUARD_MESSAGE
        registerPenSettingsToggle(counts)
        return null
    }

    // --- حارس الأفعال المدمّرة للرسم (Undo / Reset canvas / Clear) ---

    fun destructiveGuardMessage(
        drawingGoal: Boolean,
        userAskedErase: Boolean,
        packageName: String,
        label: String,
        viewId: String = ""
    ): String? {
        if (!drawingGoal) return null
        if (userAskedErase) return null
        if (!isDrawingAppPackage(packageName)) return null
        if (!isDestructiveCanvasControl(label, viewId)) return null
        return DESTRUCTIVE_CANVAS_GUARD_MESSAGE
    }

    /** نسخة مريحة تقرأ الهدف/الحزمة مباشرة (قابلة للاختبار). */
    fun drawingDestructiveGuardMessage(
        goal: String,
        packageName: String,
        label: String,
        viewId: String = ""
    ): String? = destructiveGuardMessage(
        drawingGoal = isDrawingGoal(goal),
        userAskedErase = userExplicitlyAskedErase(goal),
        packageName = packageName,
        label = label,
        viewId = viewId
    )

    /**
     * معرفة الرسم المحقونة في برومبت الأوامر (knowledge only — النموذج ينفّذ الرسم بنفسه).
     * v2.1.3: هذه المعرفة للكانفس (Samsung Notes/PENUP) تُحقن فقط عند ذكر التطبيق صراحةً (أو داخل تطبيق رسم
     * لطلب غير رسم)؛ أي أمر رسم عادي مساره الافتراضي draw_ink عبر [drawInkRouteBlock].
     */
    fun knowledgeBlock(): String = """
=== Samsung Notes (com.samsung.android.app.notes) — خطوات الرسم الصحيحة ===
- ملاحظة v2.1.6 (اكتشاف ميداني 20/12): Notes/PENUP يرسم **بإيماءات stylus عبر Shizuku** — المضيف ينفّذ كل ضربة كأمر شل واحد `input stylus motionevent DOWN x y; input stylus motionevent MOVE … (كل ~8–12px); input stylus motionevent UP x y` (أو `input stylus swipe` للخط المستقيم القصير) ويرسم القلم فعلياً داخل الكانفس. استخدم draw_path / draw_paths / draw_shape (أو draw_ink مع target="canvas") كالمعتاد — لا تنفّذ أوامر input بنفسك.
- متى الكانفس؟ عندما يذكر المستخدم Notes/PENUP صراحةً، أو عند تفعيل إعداد «الرسم على كانفس» مع Shizuku شغّال. أي أمر «ارسم …» بلا ذكر تطبيق والإعداد مطفأ → draw_ink على صفحة LocalSkydive العائمة (الافتراضي العام).
- افتح/أنشئ ملاحظة حتى تظهر مساحة الرسم (الكانفس). زر القلم أسفل الشاشة قد يكون باسم «Handwriting mode» أو «Pen mode» — انقره مرة واحدة فتظهر أوضاع [Text mode, Pen mode, Highlighter mode, Eraser mode].
- انقر «Pen mode» مرة واحدة → تظهر لوحة إعدادات القلم [Favourite pen mode, Add favourite pen, Close pen settings, Fountain pen…].
- اختر نوع القلم (Fountain pen/قلم) واللون أثناء فتح اللوحة: انقر سواچ اللون (مثل #col6 أو Blue/أزرق). إن لم يفتح السواچ بالنقر العادي جرّب long_press عليه أو زر اللون — لا تكرر نفس النقر. الأزرق للون الحوت، والأحمر/اللون الحالي للنجوم.
- أغلق اللوحة مرة واحدة: «Close pen settings» (أو انقر على الكانفس خارج اللوحة). أنت الآن في وضع القلم على الكانفس.
- ارسم الآن على الكانفس بـ draw_path / draw_paths / draw_shape. ممنوع إعادة فتح «Pen mode» أو «Close pen settings» مراراً — افتح مرة، أغلق مرة، ثم ارسم (المضيف يمنع بعد دورتين فتح/إغلاق ويوجّهك للرسم).
- الرسم لا يغيّر شجرة إمكانية الوصول أبداً (ΔS=0.00) — المضيف يتحقق من الخط بالبكسل (🖌️ «Pixel change X% — drawing stroke applied»). لا تفسّر ΔS=0 كفشل ولا تعد ضبط القلم.
- سواچات اللون قد لا تغيّر الشجرة أيضاً (ΔS≈0) — المضيف يتحقق من تغيّر اللون/الواجهة بالبكسل (🖌️ «Pixel change X% — colour/drawing UI updated»)؛ لا تعد النقر على نفس السواچ إن ظهر التحقق بالبكسل.
- إحداثيات الكانفس: ابقَ في الوسط — y بين ~200 و~800 وx بين ~120 و~880 (0..1000). لا تبدأ خطاً في شريط الحالة/التولبار أعلى الشاشة (y<130) ولا على اللوحة/شريط الأدوات أسفلها (y>850).
- أزرار «Decrease»/«Increase»/الإعدادات/الأرقام ليست جزءاً من الرسم — أغلقها أو Back إن ظهرت ولا تنقرها.
- بعد الرسم تحقق من اللقطة الجديدة وأبلغ بما رُسم فعلاً.

=== PENUP (com.sec.penup) — خطوات الرسم ===
- افتح التطبيق ← «New canvas» ← «Select your canvas» [Portrait / Landscape / Standard · 1080 x 1620 px] ← «Start drawing».
- شاشة الرسم تعرض [Size · Opacity, Size, Opacity, Current colour, Blue 41…]؛ سواچات اللون [Custom colour 11, Blue 41] قد لا تغيّر الشجرة (ΔS≈0) — اعتمد على البكسل/اللقطة وليس على ΔS.
- ارسم على الكانفس بـ draw_path / draw_paths / draw_shape في وسط الشاشة (y ~200..800). إن افتُتحت قائمة «More options» [New canvas, Drafts, Import picture, Save] أغلقها بـ Back ثم أكمل الرسم.
- «Reset canvas» و«Undo» و«Clear» تمسح الرسم — ممنوعة أثناء الرسم (المضيف يحظرها) إلا إذا طلب المستخدم المسح صراحةً. «New canvas» مرة واحدة للحصول على لوحة فارغة أمر مقبول.
- ⚠️ إن لم يكن Shizuku شغّالاً/مصرَّحاً (صلاحية Shell) فلا كانفس: تظهر للمستخدم رسالة واضحة «$STYLUS_CANVAS_UNAVAILABLE_MESSAGE» ولا تفتح Notes/PENUP ولا ترسل draw_path/draw_paths/draw_shape — ارسم بـdraw_ink على صفحة LocalSkydive العائمة (بدون target="canvas"). وإن أُرسلت إيماءات stylus وبلا أثر مؤكَّد داخل bbox الإيماءة (صفر أثر أو أثر ضئيل تحت العتبة 2%) لا تُعِد المحاولة ولا تكرر draw_path/draw_paths/draw_shape هنا: اطبع للمستخدم «$CANVAS_TOUCH_FAILED_MESSAGE» وانتقل مرة واحدة إلى draw_ink (صفحة الرسم العائمة، بدون target="canvas") لرسم نفس الطلب. عندها لا تكرر المحاولة في Notes/PENUP أبداً.

=== قواعد الرسم (التطبيان) ===
- الضربات تُنفَّذ بالقلم (stylus) عبر Shizuku (أوامر شل `input stylus …`) — المضيف يتحقق من الأثر بالبكسل (🖌️) داخل bbox الإيماءة؛ لا تعِد فتح إعدادات القلم لأن الشجرة لا تتغير (ΔS≈0).
- بعد كل draw_path / draw_paths / draw_shape / drag: إن ظهر «🖌️ Pixel change X% — drawing stroke applied» فالخط نُفِّذ؛ إن ظهر «رسم بلا أثر» فالخط لم يصل الكانفس — لا تكرر المحاولة في Notes/PENUP: انتقل لـdraw_ink (صفحة LocalSkydive العائمة).
- الدليل البكسلي يُحسب **داخل bbox الإيماءة فقط**؛ تغيّر البكسل خارج bbox (لوحة ألوان/أدوات/شريط) يُتجاهل ولا يُعتبر رسمًا. لوحة الأدوات/الألوان المفتوحة التي تغطي منطقة الرسم تمنع الرسم (المضيف يرفضه ويطلب إغلاق اللوحة أولاً) وأداة Selection/Text/Eraser المحدَّدة تمنعه أيضًا.
- لون واحد لكل مرحلة: اختر لون القلم أولاً (أزرق للحوت) ثم ارسم الحوت، ثم النجوم فوقه (بلون القلم الحالي أو غيّر اللون ثم ارسم النجوم).
- أشكال جاهزة: draw_shape(name="whale"|"star"|"heart", cx, cy, scale) ترسم الشكل كاملاً بعدة خطوط داخل مربع مركزه (cx,cy) وعرضه ≈ scale×1000 (إحداثيات 0..1000). لطلب «حوت أزرق + نجوم فوقه»: اختر الأزرق ← draw_shape(name="whale", cx=500, cy=580, scale=0.42) ← draw_shape(name="star", cx=350, cy=270, scale=0.16) ← draw_shape(name="star", cx=650, cy=270, scale=0.16). أو ارسم يدوياً بـ draw_path.
""".trimIndent()

    // ===== v2.1.5 — أنماط الرسم (Drawing Styles) لـdraw_ink: «الحالي» (افتراضي) · «دقيق/تفصيلي» · «عريض/كرتوني» =====

    /**
     * v2.1.5 — مثال مصغّر لنمط «دقيق/تفصيلي» (fine): عين بتفاصيل دقيقة + تظليل هاتش بألوان إضافية
     * (8 بشرة · 9 بني · 10 رمادي · 11 سماوي) وإحداثيات عشرية بخانة واحدة (0.0..100.0). 21 ضربة/إجمالي ≤2048 نقطة،
     * قابل للبث الحيّ (`{"action":"draw_ink","strokes":[[` أولاً) وصالح عبر `parseActionJson(..., inkStyle = FINE)`.
     */
    const val DRAW_INK_FINE_EXAMPLE =
        """{"action":"draw_ink","strokes":[[9,2,22.0,50.0,27.5,44.8,34.5,40.6,42.0,38.2,50.0,37.4,58.0,38.2,65.5,40.6,72.5,44.8,78.0,50.0],[9,2,78.0,50.0,72.5,55.2,65.5,59.4,58.0,61.8,50.0,62.6,42.0,61.8,34.5,59.4,27.5,55.2,22.0,50.0],[9,2,59.5,49.0,57.4,55.7,51.9,59.4,44.8,59.1,39.3,54.6,38.3,47.6,42.6,42.3,49.7,40.7,55.9,43.9,59.5,49.0],[0,3,54.2,49.0,53.0,53.0,49.3,55.2,45.6,53.5,44.0,49.5,45.7,45.6,49.5,43.7,53.1,45.7,54.2,49.0],[11,2,46.6,45.6,48.9,44.6,50.6,46.2,48.4,47.5,46.6,45.6],[8,1,26.0,40.5,30.0,35.0],[8,1,30.5,37.5,34.5,32.0],[8,1,35.0,35.0,39.0,30.0],[8,1,56.0,35.5,60.0,31.0],[8,1,61.5,37.5,65.5,33.0],[8,1,67.0,40.5,71.0,36.0],[10,1,30.0,63.0,34.0,68.5],[10,1,36.0,64.5,40.0,70.0],[10,1,42.0,65.5,46.0,71.0],[10,1,48.0,66.0,52.0,71.5],[10,1,54.0,65.5,58.0,71.0],[10,1,60.0,64.5,64.0,70.0],[10,1,66.0,63.0,70.0,68.5],[9,3,24.0,49.0,18.5,45.0],[9,3,27.0,44.5,23.0,39.5],[9,3,32.0,40.5,29.5,35.0]],"reason":"عين بتفاصيل وتظليل هاتش (مثال مصغّر لنمط دقيق/تفصيلي)"}"""

    /**
     * v2.1.5 — مثال جاهز لنمط «عريض/كرتوني» (bold): قطة كرتونية بخطوط عريضة 5..8 و13 ضربة فقط
     * (≤32) وإحداثيات صحيحة 0..100 وألوان 0..7. صالح عبر `parseActionJson(..., inkStyle = BOLD)`.
     */
    const val DRAW_INK_BOLD_EXAMPLE =
        """{"action":"draw_ink","strokes":[[0,6,50,22,68,26,74,42,68,58,50,62,32,58,26,42,32,26,50,22],[0,6,28,26,24,8,42,18,28,26],[0,6,72,26,76,8,58,18,72,26],[4,8,38,40,44,40],[4,8,56,40,62,40],[6,5,47,48,50,51,53,48,47,48],[0,5,50,51,50,55],[0,5,50,55,44,58],[0,5,50,55,56,58],[0,5,24,46,12,44],[0,5,24,50,12,52],[0,5,76,46,88,44],[0,5,76,50,88,52]],"reason":"قطة كرتونية عريضة (مثال نمط عريض/كرتوني)"}"""

    /** v2.1.5 — كتلة معرفة draw_ink للنمط الافتراضي (نص v2.1.3 الأصلي حرفياً). */
    private val DEFAULT_INK_KNOWLEDGE_BLOCK: String = """
=== draw_ink (صفحة رسم LocalSkydive العائمة — المسار الافتراضي لأي أمر رسم) ===
- أخرج كائن JSON واحداً فقط، وأول مفتاحين فيه حرفياً: action ثم strokes:
  {"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."} — بلا Markdown وبلا نص قبله أو بعده وبلا أي action آخر.
- كل ضربة (صف) = [color,width,x,y,x,y,...]: اللون 0..7 (0 حبر · 1 مرجاني · 2 ذهبي · 3 أخضر · 4 أزرق · 5 بنفسجي · 6 وردي · 7 أبيض)؛ العرض 1..8؛ إحداثيات صحيحة 0..100 فقط (x: 0 يسار ← 100 يمين · y: 0 أعلى ← 100 أسفل). من 1..64 ضربة · 2..64 نقطة لكل ضربة · ≤768 نقطة إجمالاً.
- ارسم لوحة مكتملة واضحة: ابدأ بخط مميز 3..6 نقاط (الكنتور الرئيسي)، أكمل الصورة بظل/تفاصيل صغيرة ولمسات لونية، وأعد النقطة الأولى في نهاية أي كنتور تريد قفله.
- ألوان «حوت أزرق + نجوم»: الحوت 4 (أزرق) والنجوم 2 (ذهبي).
- مثال جاهز لـ«ارسم حوت أزرق وفوقه نجوم» (انسخ نفس الصياغة والأسلوب — لا تخرج شيئاً بعد JSON):
$DRAW_INK_WHALE_STARS_EXAMPLE
""".trimIndent()

    /** v2.1.5 — ميزانية الرد لنمط fine: للخارجي (max_tokens=4096) وللمحرك المحلي (max_tokens=1536) — بلا قطع الرد. */
    private const val FINE_BUDGET_EXTERNAL =
        "- ميزانية الرد (مهمة جداً — لا يُقطع الرد): وزّع الجهد على 60..100 ضربة بمتوسط 8..18 نقطة للضربة (إجمالي ~700..1400 نقطة، والحد الأقصى 2048) بلا تكرار زائد للنقاط — كامل JSON يجب أن يكون أقل من 14000 حرف (≈3500 توكن). إن ضاق المجال قدّم الكنتور الخارجي ثم التفاصيل ثم التظليل."
    private const val FINE_BUDGET_LOCAL =
        "- ميزانية الرد (محرك محلي — حد الرد 1536 توكن ≈ 5500 حرف فقط!): وزّع الرسم على 60..100 ضربة قصيرة (3..8 نقاط للضربة عادة · إجمالي ~250..420 نقطة) — كامل JSON أقل من 5500 حرف (≈1375 توكن)؛ قدّم الكنتور الخارجي ثم أهم التفاصيل ثم التظليل إن بقي مجال."

    /** v2.1.5 — كتلة معرفة draw_ink لنمط «دقيق/تفصيلي» (fine): حدود أعلى · ألوان 0..11 · عشرية · توزيع 60..100 ضربة. */
    private fun fineInkKnowledgeBlock(localEngine: Boolean): String = """
=== draw_ink (صفحة رسم LocalSkydive العائمة) — أسلوب «دقيق/تفصيلي» (fine) ===
- أسلوب هذا الأمر: دقيق/تفصيلي (fine) — رسمة غنية: خطوط خارجية نظيفة + تفاصيل داخلية دقيقة + تظليل هاتش/ظلال، ووزّع الرسم على 60..100 ضربة (ضربات قصيرة متعددة للتفاصيل أفضل من ضربة واحدة طويلة).
- أخرج كائن JSON واحداً فقط، وأول مفتاحين فيه حرفياً: action ثم strokes:
  {"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."} — بلا Markdown وبلا نص قبله أو بعده وبلا أي action آخر.
- كل ضربة (صف) = [color,width,x,y,x,y,...]: اللون 0..11 (0 حبر · 1 مرجاني · 2 ذهبي · 3 أخضر · 4 أزرق · 5 بنفسجي · 6 وردي · 7 أبيض · 8 بشرة · 9 بني · 10 رمادي · 11 سماوي)؛ العرض 1..8 (العروض 1..3 أنحف من المعتاد — للتفاصيل الدقيقة)؛ إحداثيات عشرية 0..100 بخانة عشرية واحدة فقط (مثل 42.5 — والأعداد الصحيحة مقبولة أيضاً: 42 = 42.0) (x: 0 يسار ← 100 يمين · y: 0 أعلى ← 100 أسفل). من 1..128 ضربة · 2..160 نقطة لكل ضربة · ≤2048 نقطة إجمالاً.
- ترتيب العمل: (1) الكنتور الخارجي النظيف أولاً بخط 3..6 نقاط مميز، (2) التفاصيل الداخلية (ملامح/خطوط/لمسات بالألوان الإضافية 8..11)، (3) التظليل: خطوط هاتش متوازية قصيرة (2..3 نقاط بعرض 1 بلون 10 رمادي أو 8 بشرة أو 0 حبر) للظلال، (4) اللمسات اللونية الأخيرة. أعد النقطة الأولى في نهاية أي كنتور تريد قفله، وابدأ الرسم من أول ضربة بخط مميز (لا تبدأ بنقطة/خربشة).
${if (localEngine) FINE_BUDGET_LOCAL else FINE_BUDGET_EXTERNAL}
- مثال مصغّر لعين بتفاصيل وتظليل هاتش (استخدم نفس الصياغة والأسلوب — للمشاهد الكاملة وزّع 60..100 ضربة):
$DRAW_INK_FINE_EXAMPLE
""".trimIndent()

    /** v2.1.5 — كتلة معرفة draw_ink لنمط «عريض/كرتوني» (bold): عروض 5..8 فقط · ≤32 ضربة · بلا تفاصيل مجهرية. */
    private val BOLD_INK_KNOWLEDGE_BLOCK: String = """
=== draw_ink (صفحة رسم LocalSkydive العائمة) — أسلوب «عريض/كرتوني» (bold) ===
- أسلوب هذا الأمر: عريض/كرتوني (bold) — خطوط عريضة شديدة (العرض 5..8 فقط) وأشكال بسيطة مسطحة واضحة بلا تفاصيل صغيرة، ضربات أقل: ≤32 ضربة (المثالي 10..24 ضربة).
- أخرج كائن JSON واحداً فقط، وأول مفتاحين فيه حرفياً: action ثم strokes:
  {"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."} — بلا Markdown وبلا نص قبله أو بعده وبلا أي action آخر.
- كل ضربة (صف) = [color,width,x,y,x,y,...]: اللون 0..7 (0 حبر · 1 مرجاني · 2 ذهبي · 3 أخضر · 4 أزرق · 5 بنفسجي · 6 وردي · 7 أبيض)؛ العرض 5..8 فقط (أي عرض أقل من 5 مرفوض)؛ إحداثيات صحيحة 0..100 فقط (x: 0 يسار ← 100 يمين · y: 0 أعلى ← 100 أسفل). من 1..32 ضربة · 2..64 نقطة لكل ضربة · ≤768 نقطة إجمالاً.
- ارسم كنتورات عريضة قليلة مغلقة (أعد النقطة الأولى للقفل) بلا تظليل ناعم ولا تفاصيل مجهرية؛ الشكل يُعرف من صمته: رأس/جسم كبير + ملامح قليلة بارزة (عيون/فم/أذن).
- مثال جاهز لـ«ارسم قطة كرتونية عريضة» (نفس الصياغة — لا تخرج شيئاً بعد JSON):
$DRAW_INK_BOLD_EXAMPLE
""".trimIndent()

    /**
     * v2.1.3 — معرفة `draw_ink` (المسار الافتراضي لأي أمر رسم): الصيغة الإلزامية `[color,width,x,y,...]` ·
     * إحداثيات 0..100 فقط · إغلاق الكنتور بتكرار النقطة الأولى · البدء بخط 3..6 نقاط مميز · مثال جاهز
     * «حوت أزرق + نجوم» بألوان 4 (أزرق) و2 (ذهبي) — صالح للبث الحيّ (action ثم strokes).
     * v2.1.5 — [style]: DEFAULT = النص الأصلي حرفياً (بلا أي تغيير)؛ FINE/BOLD = كتلة بحدود النمط وألوانه ومثاله.
     */
    fun drawInkKnowledgeBlock(style: InkStyle = InkStyle.DEFAULT, localEngine: Boolean = false): String = when (style) {
        InkStyle.DEFAULT -> DEFAULT_INK_KNOWLEDGE_BLOCK
        InkStyle.FINE -> fineInkKnowledgeBlock(localEngine)
        InkStyle.BOLD -> BOLD_INK_KNOWLEDGE_BLOCK
    }

    /**
     * v2.1.5 — سطر أداة `draw_ink` في قائمة GUI Actions للبرومبت النظامي، واعٍ بالنمط [style]:
     * DEFAULT = النص الأصلي حرفياً (8 ألوان · عرض 1..8 · 0..100 صحيحة · ≤64 ضربة)؛ FINE/BOLD = نفس البنية
     * بحدود النمط وألوانه حتى يعرف النموذج النمط وحدوده (والبرومبت كاملًا يحمل الكتلة بالتفصيل والمثال).
     */
    fun drawInkActionSpec(style: InkStyle = InkStyle.DEFAULT, localEngine: Boolean = false): String = when (style) {
        InkStyle.DEFAULT ->
            """- {"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."} (DEFAULT route for ANY drawing request like «ارسم حوت وفوقه نجوم» — no app needed; NEVER open Samsung Notes/PENUP or use draw_path/draw_paths/draw_shape for a plain draw request — the DRAWING ROUTE block carries the full rules and a ready blue-whale + gold-stars example. Draws a finished ORIGINAL illustration as smooth pen strokes on LocalSkydive's own floating ink page — shown live while streaming: 8 colours 0 ink 1 coral 2 gold 3 green 4 blue 5 purple 6 pink 7 white; width 1..8; integer coords 0..100 ONLY (x right, y down); 1..${InkDrawing.MAX_STROKES} strokes, 2..${InkDrawing.MAX_POINTS_PER_STROKE} points per stroke, ≤${InkDrawing.MAX_POINTS} points total; begin with a distinctive 3..6-point line, compose a strong silhouette, add small details and colour accents, repeat the first point to close a contour; after it finishes «💾 حفظ» saves a PNG to Pictures/LocalSkydive and «✕ إغلاق» closes. Add "target":"canvas" ONLY when the user explicitly named a drawing app canvas (Samsung Notes/PENUP) instead: it verifies an unobstructed canvas area, asks the user to approve the stroke count, re-checks the window before every stroke and stops immediately if the keyboard opens or the app/window changes; optional "canvas_rect":[left,top,right,bottom] in 0..1000 picks the canvas area. Keep "action" first and "strokes" second exactly like the example so the live preview can stream.)"""
        InkStyle.FINE -> fineActionSpec(localEngine)
        InkStyle.BOLD ->
            """- {"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."} (DEFAULT route for ANY drawing request like «ارسم حوت وفوقه نجوم» — no app needed; NEVER open Samsung Notes/PENUP or use draw_path/draw_paths/draw_shape for a plain draw request — the DRAWING ROUTE block carries the full rules and a ready example. STYLE FOR THIS REQUEST: BOLD / عريض-كرتوني — thick simple flat cartoon shapes, few strokes: widths 5..8 ONLY (anything below 5 is rejected), ≤32 strokes (ideally 10..24), no fine hatching. Drawn as smooth pen strokes on LocalSkydive's own floating ink page — shown live while streaming: 8 colours 0 ink 1 coral 2 gold 3 green 4 blue 5 purple 6 pink 7 white; integer coords 0..100 ONLY (x right, y down); 1..32 strokes, 2..64 points per stroke, ≤768 points total; begin with a distinctive 3..6-point bold outline, repeat the first point to close a contour; after it finishes «💾 حفظ» saves a PNG to Pictures/LocalSkydive and «✕ إغلاق» closes. Add "target":"canvas" ONLY when the user explicitly named a drawing app canvas (Samsung Notes/PENUP) instead: it verifies an unobstructed canvas area, asks the user to approve the stroke count, re-checks the window before every stroke and stops immediately if the keyboard opens or the app/window changes; optional "canvas_rect":[left,top,right,bottom] in 0..1000 picks the canvas area. Keep "action" first and "strokes" second exactly like the example so the live preview can stream.)"""
    }

    /**
     * v2.1.5 — سطر `draw_ink` في البرومبت لنمط fine، واعٍ بميزانية الرد: الخارجي (4096 توكن · ≤14000 حرف)
     * مقابل المحرك المحلي (1536 توكن · ≤5500 حرف · ضربات قصيرة 3..8 نقاط).
     */
    private fun fineActionSpec(localEngine: Boolean): String {
        val budget = if (localEngine) {
            "LOCAL engine reply budget is 1536 tokens (~5500 chars): 60..100 SHORT strokes with 3..8 points each (~250..420 points total), keep the whole JSON under 5500 chars, prioritise outer contour → key details → hatch shading if room remains"
        } else {
            "keep the whole JSON under 14000 chars (~3500 tokens) — typical 8..18 points per stroke, prioritise outer contour → inner details → hatch shading"
        }
        return """- {"action":"draw_ink","strokes":[[color,width,x,y,x,y,...],...],"reason":"..."} (DEFAULT route for ANY drawing request like «ارسم حوت وفوقه نجوم» — no app needed; NEVER open Samsung Notes/PENUP or use draw_path/draw_paths/draw_shape for a plain draw request — the DRAWING ROUTE block carries the full rules and a ready example. STYLE FOR THIS REQUEST: FINE / دقيق-تفصيلي — a rich detailed illustration: clean outer contours + inner details + hatch shading/shadows, spread over 60..100 strokes. Drawn as smooth pen strokes on LocalSkydive's own floating ink page — shown live while streaming: 12 colours 0 ink 1 coral 2 gold 3 green 4 blue 5 purple 6 pink 7 white 8 skin 9 brown 10 gray 11 cyan; width 1..8 (widths 1..3 draw thinner nibs — use for fine details); DECIMAL coords 0..100 with ONE decimal place like 42.5 ONLY (integers still valid: 42 = 42.0; x right, y down); 1..128 strokes, 2..160 points per stroke, ≤2048 points total; $budget; begin with a distinctive 3..6-point line, repeat the first point to close a contour; after it finishes «💾 حفظ» saves a PNG to Pictures/LocalSkydive and «✕ إغلاق» closes. Add "target":"canvas" ONLY when the user explicitly named a drawing app canvas (Samsung Notes/PENUP) instead: it verifies an unobstructed canvas area, asks the user to approve the stroke count, re-checks the window before every stroke and stops immediately if the keyboard opens or the app/window changes; optional "canvas_rect":[left,top,right,bottom] in 0..1000 picks the canvas area. Keep "action" first and "strokes" second exactly like the example so the live preview can stream.)"""
    }

    /**
     * v2.1.5 — رسالة رفض `draw_ink` عند خروج الرسم عن حدود النمط [style] (تُمرَّر للنموذج فيُعيد المحاولة).
     * DEFAULT = نص v2.1.3 الأصلي حرفياً؛ FINE/BOLD = رسالة بحدود النمط.
     */
    fun drawInkLimitError(style: InkStyle = InkStyle.DEFAULT): String = when (style) {
        InkStyle.DEFAULT ->
            "draw_ink يحتاج strokes: [[color,width,x,y,x,y,...],...] — ألوان 0..${InkDrawing.MAX_COLOR_INDEX} " +
                "وعرض ${InkDrawing.MIN_WIDTH}..${InkDrawing.MAX_WIDTH} وإحداثيات ${InkDrawing.MIN_COORD}..${InkDrawing.MAX_COORD} " +
                "(1..${InkDrawing.MAX_STROKES} ضربة · 2..${InkDrawing.MAX_POINTS_PER_STROKE} نقطة لكل ضربة · ≤${InkDrawing.MAX_POINTS} نقطة) — جاري إعادة المحاولة..."
        InkStyle.FINE ->
            "draw_ink [fine] يحتاج strokes: [[color,width,x,y,x,y,...],...] — ألوان 0..${InkStyle.FINE.maxColorIndex} " +
                "وعرض ${InkStyle.FINE.minWidth}..${InkStyle.FINE.maxWidth} وإحداثيات عشرية 0..100 بخانة عشرية واحدة (مثل 42.5) " +
                "(1..${InkStyle.FINE.maxStrokes} ضربة · 2..${InkStyle.FINE.maxPointsPerStroke} نقطة لكل ضربة · ≤${InkStyle.FINE.maxPoints} نقطة) — جاري إعادة المحاولة..."
        InkStyle.BOLD ->
            "draw_ink [bold] يحتاج strokes: [[color,width,x,y,x,y,...],...] — ألوان 0..${InkStyle.BOLD.maxColorIndex} " +
                "وعرض ${InkStyle.BOLD.minWidth}..${InkStyle.BOLD.maxWidth} وإحداثيات صحيحة 0..100 " +
                "(1..${InkStyle.BOLD.maxStrokes} ضربة · 2..${InkStyle.BOLD.maxPointsPerStroke} نقطة لكل ضربة · ≤${InkStyle.BOLD.maxPoints} نقطة) — جاري إعادة المحاولة..."
    }

    /**
     * v2.1.3 — كتلة مسار الرسم الافتراضي المحقونة في البرومبت لأي أمر رسم بلا ذكر تطبيق صراحةً (أو عند
     * التحويل القسري [inkOnly] بعد فشل كانفس Notes/PENUP مرة واحدة — بلا تكرار محاولات).
     * v2.1.5 — [style]: DEFAULT = نفس الكتلة حرفياً؛ FINE/BOLD = نفس الكتلة + سطر الأسلوب المحدد + كتلة معرفة النمط.
     * v2.1.6 — [canvasStylusUnavailable]: طلب كانفس Notes/PENUP لكن Shizuku غير جاهز → رسالة واضحة + draw_ink.
     */
    fun drawInkRouteBlock(
        inkOnly: Boolean = false,
        style: InkStyle = InkStyle.DEFAULT,
        localEngine: Boolean = false,
        canvasStylusUnavailable: Boolean = false
    ): String {
        val routeLine = when {
            inkOnly ->
                "⛔ فشل الرسم على كانفس Notes/PENUP — $CANVAS_TOUCH_FAILED_MESSAGE " +
                    "انتقل الآن مرة واحدة إلى صفحة الرسم العائمة: أخرج draw_ink فقط (بدون \"target\":\"canvas\") " +
                    "لرسم نفس الطلب، ولا تكرر draw_path/draw_paths/draw_shape ولا فتح Notes/PENUP."
            canvasStylusUnavailable ->
                "⚠️ طلب المستخدم كانفس Notes/PENUP لكن Shizuku غير شغّال/غير مصرَّح: $STYLUS_CANVAS_UNAVAILABLE_MESSAGE " +
                    "ارسم الآن مرة واحدة بـdraw_ink (صفحة LocalSkydive العائمة، بدون \"target\":\"canvas\") — " +
                    "لا تفتح Notes/PENUP ولا ترسل draw_path/draw_paths/draw_shape. اذكر للمستخدم في إجابتك الأخيرة أن Shizuku غير شغّال فاستُخدمت صفحة LocalSkydive."
            else ->
                "المستخدم لم يذكر Samsung Notes ولا PENUP في هذا الطلب: ارسم فقط بـdraw_ink على صفحة LocalSkydive العائمة. " +
                    "ممنوع open_app (لا تفتح Samsung Notes/PENUP) وممنوع draw_path/draw_paths/draw_shape " +
                    "وممنوع \"target\":\"canvas\" في draw_ink."
        }
        val styleLine = when {
            style == InkStyle.DEFAULT -> ""
            localEngine && style == InkStyle.FINE ->
                "أسلوب الرسم المحدد لهذا الأمر: ${style.id} (${style.labelAr}) — النموذج ملزم بحدود هذا النمط وألوانه " +
                    "المذكورة في الكتلة أدناه (لا تستخدم حدود نمط آخر). المحرك المحلي: ميزانية الرد 1536 توكن — التزم بحد ≤5500 حرف ونقاط أقل (3..8 للضربة)."
            else ->
                "أسلوب الرسم المحدد لهذا الأمر: ${style.id} (${style.labelAr}) — النموذج ملزم بحدود هذا النمط وألوانه " +
                    "المذكورة في الكتلة أدناه (لا تستخدم حدود نمط آخر)."
        }
        return buildString {
            appendLine("=== DRAWING ROUTE — DEFAULT: draw_ink (LocalSkydive floating ink page) ===")
            appendLine("- $routeLine")
            if (styleLine.isNotEmpty()) appendLine("- $styleLine")
            appendLine(drawInkKnowledgeBlock(style, localEngine))
            appendLine("- بعد الانتهاء «💾 حفظ» يحفظ PNG في Pictures/LocalSkydive و«✕ إغلاق» يغلق الصفحة.")
            append("=== END DRAWING ROUTE ===")
        }
    }
}
