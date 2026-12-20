package com.localskydive.agent.ink

/**
 * Freedive Phase 5 — مواضع صفحة الرسم + حارس كانفس التطبيقات الخارجية
 * (مبني على `InkPlacement.kt` من LarryWg/freedive · رخصة MIT — Kotlin نقي قابل للاختبار).
 */

/** مستطيل بوحدات البكسل (يسار/أعلى/يمين/أسفل). */
data class InkBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun intersect(other: InkBox): InkBox = InkBox(
        maxOf(left, other.left), maxOf(top, other.top),
        minOf(right, other.right), minOf(bottom, other.bottom)
    )

    fun contains(other: InkBox): Boolean =
        other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom
}

/**
 * إيجاد أقرب مستطيل حر (وليس أول زاوية مطابقة) داخل المنطقة الآمنة [safe] لعرض صفحة بحجم
 * [width]×[height] بدون تغطية [anchor] أو أي مستطيل في [occupied] (بفجوة [gap]).
 * المرشّحات: الموضع المثالي (المنتصف) + حواف كل العوائق — بحث حتمي قابل للاختبار.
 */
fun inkPlacement(
    safe: InkBox,
    width: Int,
    height: Int,
    anchor: InkBox?,
    occupied: List<InkBox>,
    gap: Int
): InkBox? {
    if (width !in 1..safe.width || height !in 1..safe.height || gap < 0) return null
    val focus = anchor ?: safe
    if (focus.width <= 0 || focus.height <= 0 || focus.left < safe.left || focus.top < safe.top ||
        focus.right > safe.right || focus.bottom > safe.bottom
    ) return null
    val idealX = focus.left + (focus.width - width) / 2
    val idealY = focus.top + (focus.height - height) / 2
    val blocks = (occupied + listOfNotNull(anchor))
        .filter { it.right > it.left && it.bottom > it.top }.distinct().sortedBy { it.top }
    val columns = mutableSetOf(idealX.coerceIn(safe.left, safe.right - width))
    for (block in blocks) {
        columns += block.left - gap - width
        columns += block.right + gap
    }
    var closest: InkBox? = null
    var score = Long.MAX_VALUE
    for (x in columns) {
        if (x !in safe.left..safe.right - width) continue
        var floor = safe.top
        fun consider(ceiling: Int) {
            if (ceiling - floor < height) return
            val y = idealY.coerceIn(floor, ceiling - height)
            val dx = x.toLong() - idealX
            val dy = y.toLong() - idealY
            val distance = dx * dx + dy * dy
            if (distance < score) {
                score = distance
                closest = InkBox(x, y, x + width, y + height)
            }
        }
        for (block in blocks) {
            if (x >= block.right + gap || x + width <= block.left - gap) continue
            consider(minOf(safe.bottom, block.top - gap))
            floor = maxOf(floor, block.bottom + gap)
            if (floor > safe.bottom - height) break
        }
        consider(safe.bottom)
    }
    return closest
}

// ===== حارس الرسم داخل تطبيق رسم خارجي (Canvas) =====

/**
 * مستطيل الكانفس الافتراضي على صفحة 1000 معيارية: وسط الكانفس بعيداً عن شريط الحالة/التولبار أعلى
 * (~y<130) وشريط الأدوات أسفل (~y>850).
 */
val DEFAULT_CANVAS_RECT_1000: List<Float> = listOf(120f, 200f, 880f, 800f)

/** الحد الأدنى لمنطقة رسم مقبولة (بكسل) حتى لا تُرسم ضربات على شريط/زر صغير. */
const val INK_CANVAS_MIN_WIDTH_PX = 240
const val INK_CANVAS_MIN_HEIGHT_PX = 240

/**
 * يحوّل مستطيل الرسم (0..1000 معياري اختياري — وإلا [DEFAULT_CANVAS_RECT_1000]) إلى بكسل داخل المنطقة
 * الآمنة للشاشة (بعد شريط الحالة وأسفل شريط الملاحة). يعيد null إذا كانت المنطقة أصغر من الحد الأدنى.
 */
fun inkCanvasArea(
    screenW: Int,
    screenH: Int,
    statusTop: Int,
    navBottom: Int,
    requested1000: List<Float>?,
    minWidthPx: Int = INK_CANVAS_MIN_WIDTH_PX,
    minHeightPx: Int = INK_CANVAS_MIN_HEIGHT_PX
): InkBox? {
    if (screenW <= 0 || screenH <= 0) return null
    val safeTop = statusTop.coerceIn(0, screenH - 1)
    val safeBottom = (screenH - navBottom).coerceIn(safeTop + 1, screenH)
    val safe = InkBox(0, safeTop, screenW, safeBottom)
    if (safe.isEmpty) return null
    val rect = if (requested1000 != null && requested1000.size == 4 &&
        requested1000.all { it.isFinite() }
    ) requested1000 else DEFAULT_CANVAS_RECT_1000
    fun px(v: Float, total: Int): Int = ((v.coerceIn(0f, 1000f) / 1000f) * total).toInt()
    val raw = InkBox(px(rect[0], screenW), px(rect[1], screenH), px(rect[2], screenW), px(rect[3], screenH))
    val area = raw.intersect(safe)
    if (area.width < minWidthPx || area.height < minHeightPx) return null
    return area
}

/** نتيجة فحص النافذة قبل بدء الرسم وقبل كل ضربة. */
enum class InkCanvasStop { NONE, SCREEN_OFF, KEYBOARD_OPEN, APP_CHANGED, WINDOW_CHANGED, AREA_BLOCKED }

/** الخط الأساسي المعتمد عند موافقة المستخدم: التطبيق + نافذته النشطة. */
data class InkCanvasBaseline(val packageName: String, val windowId: Int)

/** قراءة لحظية للنافذة/المنطقة (تُبنى في [com.localskydive.agent.ink.InkOverlayController]). */
data class InkCanvasProbe(
    val packageName: String,
    val windowId: Int,
    val screenInteractive: Boolean,
    val keyboardVisible: Boolean,
    val appFocused: Boolean,
    val areaWithinOwner: Boolean,
    val areaCoveredByHigher: Boolean
)

/**
 * قرار الاستمرار/التوقف قبل كل ضربة (دالة نقية):
 *  - الشاشة مقفلة → SCREEN_OFF · لوحة المفاتيح ظاهرة → KEYBOARD_OPEN
 *  - تغيّر التطبيق → APP_CHANGED · فقد التركيز/تغيّرت النافذة → WINDOW_CHANGED
 *  - منطقة الرسم خرجت من حدود نافذة التطبيق أو حجبتها نافذة أعلى → AREA_BLOCKED
 */
fun inkCanvasStop(baseline: InkCanvasBaseline, probe: InkCanvasProbe, area: InkBox): InkCanvasStop {
    if (area.isEmpty) return InkCanvasStop.AREA_BLOCKED
    if (!probe.screenInteractive) return InkCanvasStop.SCREEN_OFF
    if (probe.keyboardVisible) return InkCanvasStop.KEYBOARD_OPEN
    if (probe.packageName.isBlank() || probe.packageName != baseline.packageName) return InkCanvasStop.APP_CHANGED
    if (!probe.appFocused || probe.windowId != baseline.windowId) return InkCanvasStop.WINDOW_CHANGED
    if (!probe.areaWithinOwner || probe.areaCoveredByHigher) return InkCanvasStop.AREA_BLOCKED
    return InkCanvasStop.NONE
}

/** رسالة عربية لسبب التوقف (تُعرض للمستخدم وتُسجَّل باللوج). */
fun inkCanvasStopMessage(stop: InkCanvasStop): String = when (stop) {
    InkCanvasStop.NONE -> ""
    InkCanvasStop.SCREEN_OFF -> "الشاشة مقفلة"
    InkCanvasStop.KEYBOARD_OPEN -> "ظهرت لوحة المفاتيح أثناء الرسم"
    InkCanvasStop.APP_CHANGED -> "تغيّر التطبيق النشط"
    InkCanvasStop.WINDOW_CHANGED -> "تغيّرت النافذة النشطة (فقد التطبيق التركيز)"
    InkCanvasStop.AREA_BLOCKED -> "منطقة الرسم غير مرئية أو محجوبة الآن"
}
