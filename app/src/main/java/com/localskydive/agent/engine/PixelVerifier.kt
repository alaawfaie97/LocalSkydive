package com.localskydive.agent.engine

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * v2.1.1 — تحقق بكسل للرسم (Pixel-level drawing verification) — **واعٍ بمنطقة الإيماءة**.
 *
 * شجرة إمكانية الوصول (Accessibility tree) لا تتغيّر عندما يُرسم خط/شكل على كانفس
 * (Samsung Notes / PENUP / أي لوحة رسم): نفس العناصر ونفس الحدود → `ScreenVerifier.computeChangeScore`
 * يعطي ΔS=0.00 → TurnVerifier كان يقول «no-effect» فيعيد النموذج العبث بإعدادات القلم.
 * هذا الكائن يوفّر دليلًا بديلًا نقيًا (zero Android deps) وقابلًا للاختبار بوحدة:
 *
 * - `compare(...)` يقارن لقطتين مصغّرتين (thumbnail) قبل/بعد الإيماءة مع **استثناء شريط الحالة العلوي**.
 * - `drawRegionForPaths(...)` يحوّل bounding box لنقاط الإيماءة (بكسل الشاشة) إلى منطقة في الـthumbnail
 *   (+هامش)، و`compare(..., region=...)` يحسب النسبة **داخل منطقة الرسم فقط** — لأن شكلًا صغيرًا
 *   (نجمة scale 0.16 ≈ 220×450px) مساحته أقل من 0.5% من الشاشة فيذوب أثره في مقارنة الشاشة كاملةً
 *   (< 2%) وترفضه العتبة رغم أنه رُسم فعلاً. داخل المنطقة يظهر الأثر 4–10%.
 */
object PixelVerifier {

    /** نسبة الصفوف العلوية المستثناة من المقارنة (شريط الحالة: ساعة/بطارية/إشعارات). */
    const val STATUS_BAR_SKIP_FRACTION = 0.06f

    /** فرق إضاءة (0..255) يُعتبر عنده البكسل «متغيّرًا» — يتجاهل ضجيج JPEG/التدرّج الطيف. */
    const val PIXEL_LUMA_DELTA = 24

    /** العتبة: ≥ 2% من بكسل المنطقة المقارنة (الشاشة كاملة أو منطقة الرسم) تغيّرت = دليل رسم/إيماءة أثّرت. */
    const val DRAWING_PIXEL_CHANGE_THRESHOLD = 0.02

    /** أدنى عدد بكسل متغيّر داخل منطقة الرسم (bbox) لاعتبار الإيماءة «رسمت فعلاً» — يمنع ضجيج بكسل واحد. */
    const val REGION_MIN_CHANGED_PIXELS = 2

    /** هامش حول bbox الإيماءة داخل الـthumbnail (نسبة من بُعد الـthumbnail تُضاف لكل جهة). */
    const val REGION_PADDING_FRACTION = 0.04f

    /**
     * دقة اللقطة المصغّرة لإيماءات الرسم (128×128 بدل 64×64): خطوط القلم الرفيعة تذوب أكثر عند 64
     * فتقلّ حساسية كشف الشكل الصغير. النقر العادي (tap) يبقى على 64×64.
     */
    const val DRAWING_THUMB_SAMPLE_SIZE = 128

    /** إجراءات الرسم/السحب التي قد تغيّر البكسل بلا أي تغيير في شجرة إمكانية الوصول. */
    private val drawingGestureKinds = setOf(
        "drag", "swipe_path", "draw_path", "draw_paths", "draw_shape"
    )

    /** هل هذا نوع إجراء رسم/سحب يمكن إثباته بدليل البكسل عندما تبقى الشجرة بلا تغيير؟ */
    fun isDrawingGesture(actionKind: String): Boolean =
        actionKind.trim().lowercase(Locale.US) in drawingGestureKinds

    /** لقطة مصغّرة ARGB (عادة 64×64 للنقرات أو 128×128 للرسم) تُقارن قبل/بعد الإجراء. */
    data class Thumb(
        val width: Int,
        val height: Int,
        val argb: IntArray
    ) {
        val pixelCount: Int get() = width * height

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Thumb) return false
            return width == other.width && height == other.height && argb.contentEquals(other.argb)
        }

        override fun hashCode(): Int {
            var result = width
            result = 31 * result + height
            result = 31 * result + argb.contentHashCode()
            return result
        }
    }

    /** مستطيل داخل الـthumbnail (بكسل، شامل الطرفين). */
    data class ThumbRegion(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left + 1).coerceAtLeast(0)
        val height: Int get() = (bottom - top + 1).coerceAtLeast(0)
        val pixelCount: Int get() = width * height
    }

    /**
     * منطقة إيماءة الرسم: حدود bbox لنقاط الإيماءة في بكسل الشاشة (min/max) + منطقة الـthumbnail
     * المقابلة بعد الهامش (تُمرَّر إلى [compare] كـ`region`).
     */
    data class DrawRegion(
        val screenLeft: Int,
        val screenTop: Int,
        val screenRight: Int,
        val screenBottom: Int,
        val thumb: ThumbRegion
    ) {
        val screenWidthPx: Int get() = (screenRight - screenLeft).coerceAtLeast(0)
        val screenHeightPx: Int get() = (screenBottom - screenTop).coerceAtLeast(0)
    }

    data class Result(
        val changedRatio: Double,
        val meanAbsDiff: Double,
        val changedPixels: Int,
        val comparedPixels: Int,
        val skippedTopRows: Int,
        /** عدد بكسلات منطقة الرسم المقارنة (0 = مقارنة الشاشة كاملة). */
        val regionPixels: Int = 0,
        /** حد أدنى مطلق لبكسل المتغيّر داخل المنطقة (0 = لا حد إضافي). */
        val minChangedPixels: Int = 0,
        /**
         * v2.1.2 — بكسل **خارج** منطقة الرسم (bbox الإيماءة) تغيّر. للتشخيص فقط: لا يُحتسب دليل رسم
         * (لوحة ألوان/أدوات PENUP أو شريط/إشعار يغيّر البكسل خارج bbox لا يعني أن خطاً رُسم).
         */
        val outsideChangedPixels: Int = 0,
        /** إجمالي بكسل الشاشة المقارَن خارج منطقة الرسم (0 = لا منطقة). */
        val outsideComparedPixels: Int = 0
    ) {
        /** ≥ 2% من البكسل المقارن **داخل المنطقة** تغيّر (و≥ الحد الأدنى المطلق) = دليل بصري على الرسم. */
        val changed: Boolean
            get() = changedRatio >= DRAWING_PIXEL_CHANGE_THRESHOLD && changedPixels >= minChangedPixels

        /** هل جرت المقارنة داخل منطقة رسم محدّدة (bbox) بدل الشاشة كاملة؟ */
        fun inRegion(): Boolean = regionPixels > 0

        fun percentText(): String = String.format(Locale.US, "%.1f", changedRatio * 100.0)

        /** نسبة البكسل المتغيّر خارج منطقة الرسم (للتشخيص فقط — لا يُستخدم في تصنيف النجاح). */
        val outsideChangedRatio: Double
            get() = if (outsideComparedPixels > 0) outsideChangedPixels.toDouble() / outsideComparedPixels else 0.0

        fun outsidePercentText(): String = String.format(Locale.US, "%.1f", outsideChangedRatio * 100.0)

        /** هل تغيّر خارج bbox فوق العتبة؟ (يُذكر باللوج فقط — لا يُعتبر رسمًا). */
        fun outsideChanged(): Boolean =
            outsideComparedPixels > 0 &&
                outsideChangedPixels >= REGION_MIN_CHANGED_PIXELS &&
                outsideChangedRatio >= DRAWING_PIXEL_CHANGE_THRESHOLD

        /** ملخص أرقام داخل/خارج bbox لسطر اللوج: «داخل 64/1056px (6.1%) · خارج 12/14376px (0.1%)». */
        fun insideOutsideText(): String =
            "داخل $changedPixels/${comparedPixels}px (${percentText()}%) · خارج $outsideChangedPixels/${outsideComparedPixels}px (${outsidePercentText()}%)"
    }

    /**
     * v2.1.2 — تصنيف دليل الرسم: يُقبل **فقط** إذا جاء من داخل bbox الإيماءة (منطقة الرسم) وبفوق العتبة.
     * أي تغيّر بكسل خارج bbox (لوحة ألوان/أدوات PENUP، شريط، إشعار) يُتجاهل ولا يُعتبر نجاحًا،
     * ومقارنة الشاشة كاملةً (بلا region) لا تُقبل دليلًا لإيماءة رسم.
     */
    fun drawingConfirmed(result: Result?): Boolean =
        result != null && result.inRegion() && result.changed

    fun thumbFromArgb(argb: IntArray, width: Int, height: Int): Thumb {
        val w = width.coerceAtLeast(0)
        val h = height.coerceAtLeast(0)
        val needed = w * h
        val copy = if (argb.size == needed) argb.copyOf() else {
            IntArray(needed) { idx -> if (idx < argb.size) argb[idx] else 0 }
        }
        return Thumb(w, h, copy)
    }

    /** إضاءة بكسل ARGB (0..255) بأوزان Rec.601. */
    fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    /**
     * يحوّل نقاط إيماءات الرسم (بكسل الشاشة: `screenWidth×screenHeight`) إلى [DrawRegion]:
     * bounding box لكل المسارات (`min/max x/y`) + هامش [padFraction] من أبعاد الـthumbnail لكل جهة،
     * مع تحويل مستقل للمحورين (لأن `Bitmap.createScaledBitmap` يمدّ الشاشة على كامل الـthumbnail).
     * يُرجع null عند عدم صلاحية الأبعاد أو غياب نقاط صالحة.
     */
    fun drawRegionForPaths(
        paths: List<List<Pair<Float, Float>>>,
        screenWidth: Int,
        screenHeight: Int,
        thumbWidth: Int,
        thumbHeight: Int,
        padFraction: Float = REGION_PADDING_FRACTION
    ): DrawRegion? {
        if (screenWidth <= 0 || screenHeight <= 0 || thumbWidth <= 0 || thumbHeight <= 0) return null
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
        minX = minX.coerceIn(0f, screenWidth.toFloat())
        maxX = maxX.coerceIn(0f, screenWidth.toFloat())
        minY = minY.coerceIn(0f, screenHeight.toFloat())
        maxY = maxY.coerceIn(0f, screenHeight.toFloat())
        if (maxX < minX) { val t = minX; minX = maxX; maxX = t }
        if (maxY < minY) { val t = minY; minY = maxY; maxY = t }

        val scaleX = thumbWidth.toFloat() / screenWidth.toFloat()
        val scaleY = thumbHeight.toFloat() / screenHeight.toFloat()
        val pad = padFraction.coerceIn(0f, 0.5f)
        val padCols = ceil(thumbWidth * pad).toInt()
        val padRows = ceil(thumbHeight * pad).toInt()
        val left = (floor(minX * scaleX).toInt() - padCols).coerceIn(0, thumbWidth - 1)
        val right = (ceil(maxX * scaleX).toInt() + padCols).coerceIn(0, thumbWidth - 1)
        val top = (floor(minY * scaleY).toInt() - padRows).coerceIn(0, thumbHeight - 1)
        val bottom = (ceil(maxY * scaleY).toInt() + padRows).coerceIn(0, thumbHeight - 1)
        if (left > right || top > bottom) return null
        return DrawRegion(
            screenLeft = floor(minX).toInt(),
            screenTop = floor(minY).toInt(),
            screenRight = ceil(maxX).toInt(),
            screenBottom = ceil(maxY).toInt(),
            thumb = ThumbRegion(left, top, right, bottom)
        )
    }

    /**
     * يقارن لقطتين مصغّرتين بكسلًا ببكسل بعد استثناء الصفوف العلوية (شريط الحالة).
     * - `region = null`: مقارنة الشاشة كاملةً (سلوك النقرات العادي — كما هو).
     * - `region != null`: المقارنة داخل منطقة الرسم فقط (bbox + هامش)، والنسبة من بكسل المنطقة،
     *   مع حد أدنى مطلق [regionMinChangedPixels] بكسل متغيّر.
     * يُرجع null عند اختلاف الأبعاد/لقطات فارغة/منطقة فارغة بعد الاستثناء (لا دليل بديل — يبقى الحكم للشجرة).
     */
    fun compare(
        before: Thumb,
        after: Thumb,
        skipTopFraction: Float = STATUS_BAR_SKIP_FRACTION,
        lumaDelta: Int = PIXEL_LUMA_DELTA,
        region: ThumbRegion? = null,
        regionMinChangedPixels: Int = REGION_MIN_CHANGED_PIXELS
    ): Result? {
        if (before.width <= 0 || before.height <= 0) return null
        if (before.width != after.width || before.height != after.height) return null
        val width = before.width
        val height = before.height
        if (before.argb.size < width * height || after.argb.size < width * height) return null

        val skippedRows = floor(height * skipTopFraction.coerceIn(0f, 0.5f))
            .toInt()
            .coerceIn(0, height - 1)
        val left: Int
        val right: Int
        val top: Int
        val bottom: Int
        if (region != null) {
            left = region.left.coerceIn(0, width - 1)
            right = region.right.coerceIn(0, width - 1)
            top = max(region.top.coerceIn(0, height - 1), skippedRows)
            bottom = region.bottom.coerceIn(0, height - 1)
            if (left > right || top > bottom) return null
        } else {
            left = 0
            right = width - 1
            top = skippedRows
            bottom = height - 1
        }
        var changed = 0
        var compared = 0
        var sumAbs = 0L
        for (y in top..bottom) {
            val row = y * width
            for (x in left..right) {
                val delta = abs(luma(before.argb[row + x]) - luma(after.argb[row + x]))
                sumAbs += delta
                if (delta >= lumaDelta) changed++
                compared++
            }
        }
        if (compared <= 0) return null
        // v2.1.2 — إحصاء البكسل **خارج** منطقة الرسم (تحت شريط الحالة وما عدا مستطيل bbox) للتشخيص
        // فقط: لوحة ألوان/أدوات PENUP قد تغيّر 12% من الشاشة خارج bbox الإيماءة دون أن يُرسم خط.
        var outsideChanged = 0
        var outsideCompared = 0
        if (region != null) {
            for (y in skippedRows until height) {
                val row = y * width
                val regionRow = y in top..bottom
                for (x in 0 until width) {
                    if (regionRow && x >= left && x <= right) continue
                    val delta = abs(luma(before.argb[row + x]) - luma(after.argb[row + x]))
                    if (delta >= lumaDelta) outsideChanged++
                    outsideCompared++
                }
            }
        }
        return Result(
            changedRatio = changed.toDouble() / compared.toDouble(),
            meanAbsDiff = sumAbs.toDouble() / compared.toDouble(),
            changedPixels = changed,
            comparedPixels = compared,
            skippedTopRows = skippedRows,
            regionPixels = if (region != null) compared else 0,
            minChangedPixels = if (region != null) regionMinChangedPixels.coerceAtLeast(0) else 0,
            outsideChangedPixels = outsideChanged,
            outsideComparedPixels = outsideCompared
        )
    }

    /** نسبة البكسل المتغيّر فقط (0.0 عند تعذّر المقارنة). */
    fun changedRatio(
        before: Thumb,
        after: Thumb,
        skipTopFraction: Float = STATUS_BAR_SKIP_FRACTION
    ): Double = compare(before, after, skipTopFraction)?.changedRatio ?: 0.0
}
