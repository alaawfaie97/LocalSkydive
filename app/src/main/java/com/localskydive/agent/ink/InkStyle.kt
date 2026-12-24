package com.localskydive.agent.ink

import com.localskydive.agent.memory.SkillMemoryStore
import kotlin.math.roundToInt

/**
 * v2.1.5 — أنماط الرسم (Drawing Styles) لـ`draw_ink` — Kotlin نقي قابل للاختبار:
 *
 * - [DEFAULT] «الحالي/افتراضي»: نفس حدود وسلوك الإصدارات السابقة حرفياً (64 ضربة · 768 نقطة · 64 نقطة/ضربة ·
 *   إحداثيات صحيحة 0..100 · 8 ألوان 0..7 · عرض 1..8). هو الافتراضي ولا تتغيّر نتائجه.
 * - [FINE] «دقيق/تفصيلي»: حدود أعلى (128 ضربة · 2048 نقطة · 160 نقطة/ضربة) · إحداثيات عشرية 0..100 بخانة عشرية
 *   واحدة — تُخزَّن داخلياً بأعشار 0.0..100.0 (0..1000 عبر [coordScale]) · 12 لوناً (0..7 كما هي بلا تغيير ترتيب +
 *   8 بشرة · 9 بني · 10 رمادي · 11 سماوي) · سماحية أنحف للعرض 1..3 ([InkDrawing.nibFactor]).
 * - [BOLD] «عريض/كرتوني»: خطوط عريضة 5..8 فقط · ≤32 ضربة · نفس الإحداثيات الصحيحة 0..100 والألوان 0..7.
 *
 * **التوافق الخلفي:** القيم الصحيحة 0..100 (أوامر/امتحانات قديمة) تبقى صالحة ومفهومة في كل الأنماط — في
 * FINE يتحوّل العدد الصحيح 50 مثلاً إلى 50.0 (500 عُشر) عبر [coordFromNumber]، وفي DEFAULT/BOLD يبقى 50.
 * حدود DEFAULT مطابقة لثوابت [InkDrawing] (MAX_STROKES/MAX_POINTS/...).
 *
 * **الاختيار:** [fromCommand] يقرأ نمط الرسم من نص الأمر («بأسلوب دقيق/تفصيلي/ناعم/واقعي/نظيف» → FINE ·
 * «بأسلوب عريض/كرتوني/بسيط» → BOLD · بلا ذكر → null) ويخص الأمر الحالي فقط؛ [resolve] يرجع النمط المحفوظ في
 * الإعدادات («أسلوب الرسم الافتراضي») عند عدم ذكر أي نمط. لا تُعدَّل أي إعدادات محفوظة من هنا.
 */
enum class InkStyle(
    val id: String,
    val labelAr: String,
    val maxStrokes: Int,
    val maxPoints: Int,
    val maxPointsPerStroke: Int,
    val minWidth: Int,
    val maxWidth: Int,
    val colorCount: Int,
    /** مجال الإحداثيات: 100 = صحيحة 0..100 · 1000 = أعشار 0.0..100.0 (دقة 0.1). */
    val coordScale: Int,
    /** هل يقبل النمط إحداثيات عشرية بخانة واحدة؟ (FINE فقط). */
    val decimals: Boolean
) {
    DEFAULT("default", "الحالي", 64, 768, 64, 1, 8, 8, 100, false),
    FINE("fine", "دقيق/تفصيلي", 128, 2048, 160, 1, 8, 12, 1000, true),
    BOLD("bold", "عريض/كرتوني", 32, 768, 64, 5, 8, 8, 100, false);

    val maxColorIndex: Int get() = colorCount - 1
    val maxRow: Int get() = 2 + 2 * maxPointsPerStroke
    val maxCoord: Int get() = coordScale

    /**
     * تحويل إحداثية خام (0..100) إلى وحدات هذا النمط:
     * - FINE: أعشار 0..1000 — تقريب لأقرب عُشر (12.34→123 · 42.25→422/423 حسب التقريب) ثم رفض ما خرج عن
     *   المجال 0..100.0 (مثال: 100.1 → null · -0.1 → null · 100.0 → 1000 · 0 → 0).
     * - DEFAULT/BOLD: صحيحة 0..100 بسلوك الاقتطاع القديم (50.9→50) ثم رفض ما خرج عن 0..100.
     */
    fun coordFromNumber(value: Double): Int? {
        if (!value.isFinite()) return null
        if (decimals) {
            val scaled = (value * coordScale / 100.0).roundToInt()
            return scaled.takeIf { it in 0..coordScale }
        }
        val n = value.toInt()
        return n.takeIf { it in 0..coordScale }
    }

    companion object {
        /** أقصى عدد ضربات بين كل الأنماط (128 = حد fine) — لحجم مصفوفات العرض الحيّ. */
        const val MAX_STROKES_ANY = 128

        /** نمط من معرّف محفوظ — أي قيمة غير معروفة/فارغة ترجع الافتراضي [DEFAULT]. */
        fun fromId(id: String?): InkStyle = fromIdOrNull(id) ?: DEFAULT

        /** نمط من معرّف محفوظ — null إذا لم يُعرف (للتمييز عند الحاجة). */
        fun fromIdOrNull(id: String?): InkStyle? {
            val key = id?.trim()?.lowercase().orEmpty()
            if (key.isEmpty()) return null
            return values().firstOrNull { it.id == key }
        }

        // v2.1.5 — كلمات اختيار النمط من نص الأمر (بعد التطبيع: همزات/ة/ى/تشكيل/حالة الأحرف).
        // ملاحظة: «دقيقة» (minute) لا تُطابق «دقيق» (fine) — كلمة كاملة فقط.
        private val fineWords = setOf(
            "دقيق", "تفصيلي", "تفصيليه", "مفصل", "مفصله", "ناعم", "ناعمه", "واقعي", "واقعيه",
            "نظيف", "نظيفه", "fine", "detailed", "realistic", "clean", "soft"
        )
        private val boldWords = setOf(
            "عريض", "عريضه", "كرتوني", "كرتونيه", "بسيط", "بسيطه",
            "bold", "cartoon", "cartoony", "simple", "thick"
        )
        private val negationWords = setOf("مو", "مش", "غير", "لا", "ليس", "بلا", "بدون", "not", "no", "without")

        /**
         * اختيار نمط الرسم من نص الأمر (يخص الأمر الحالي فقط):
         * «بأسلوب دقيق/تفصيلي/ناعم/واقعي/نظيف» → [FINE] · «بأسلوب عريض/كرتوني/بسيط» → [BOLD] · بلا ذكر → null.
         *
         * - يُطبَّع النص عبر [SkillMemoryStore.normalizeArabicLite] (إزالة تشكيل/تطويل · أ→ا · ة→ه · ى→ي · lowercase).
         * - مطابقة كلمات كاملة (إحداثيات/كلمات ملتصقة لا تُطابق خطأً).
         * - عند ذكر نمطين يُعتمد **آخر** ذكر (تصحيح لاحق يتقدّم). الكلمة المسبوقة بنفي (مو/مش/غير/لا/not…) تُتجاهل.
         */
        fun fromCommand(command: String?): InkStyle? {
            if (command.isNullOrBlank()) return null
            val lite = SkillMemoryStore.normalizeArabicLite(command)
            val tokens = lite.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            var chosen: InkStyle? = null
            for ((i, token) in tokens.withIndex()) {
                val style = when {
                    token in fineWords -> FINE
                    token in boldWords -> BOLD
                    else -> null
                } ?: continue
                val prev = tokens.getOrNull(i - 1)
                if (prev != null && prev in negationWords) continue
                chosen = style
            }
            return chosen
        }

        /** النمط الفعّال لهذا الأمر: ما ذُكر في نص الأمر، وإلا النمط المحفوظ في الإعدادات ([savedDefault]). */
        fun resolve(command: String?, savedDefault: InkStyle): InkStyle = fromCommand(command) ?: savedDefault
    }
}
