package com.localskydive.agent.localtools

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * محوّل الوحدات المحلي (Freedive Phase 1 · 0 توكنز / بدون إنترنت).
 *
 * مبني على منطق `Conversions.kt` من مشروع LarryWg/freedive (رخصة MIT)، مع:
 * - الأبعاد: الطول · المساحة · الوزن · الحجم · الحرارة · السرعة · التخزين · المدة.
 * - مصطلحات عربية: ميل · كم · فهرنهايت · مئوية · جيجا · باوند · لتر · دقيقة · ساعة …
 * - تطبيع الأرقام العربية والحروف العربية (ة/ه · أ/ا · ى/ي) قبل المطابقة.
 * - رفض المدخلات الملتبسة: وحدات من أبعاد مختلفة، تحويلات ناقصة، رموز مختصرة بلا تفريق حالة (gb/mb).
 */
object LocalUnitConverter {

    private enum class Dimension { LENGTH, AREA, DURATION, TEMPERATURE, VOLUME, MASS, SPEED, STORAGE }

    private data class Measure(
        val dimension: Dimension,
        val symbol: String,
        val scale: BigDecimal,
        val offset: BigDecimal
    )

    private val measures: Map<String, Measure> by lazy { buildMeasures() }

    private val spaces = Regex("""\p{Zs}+""")
    private val metricAreaSymbol = Regex("""(?:sq\.? ?)?[cmk]?m(?:\^?2|\.)?""", RegexOption.IGNORE_CASE)
    private const val AMOUNT = """[+-]?(?:[0-9]{1,15}(?:\.[0-9]{1,9})?|\.[0-9]{1,9})"""
    private val singleMeasure = Regex("""$AMOUNT ?(.+)""")
    private val howMany = Regex(
        """^(?:how many\s+|كم\s+(?:هو\s+|هي\s+)?)(.+?)\s+(?:in|are in|is in|في|ب)\s+($AMOUNT)\s*(.+?)$""",
        RegexOption.IGNORE_CASE
    )
    private val conversion = Regex(
        """^(?:(?:convert|what is|what's|change|turn|حول|تحويل|بدل|اقلب|حول لي)\s+)?""" +
            """(?:([0-9]{1,8}) ?(?:ft|feet|foot|قدم|اقدام|أقدام|′|') ?)?""" +
            """($AMOUNT) ?(sq\.? in\.?|.+?)""" +
            """(?: (?:to|in|into) |\s*(?:->|→|=)\s*| (?:إلى|الى|الي|كم|يساوي|تساوي|يعادل|تعادل|تقابل|ل|ب|بـ) )(.+?)$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * يحوّل "5 km to miles" / "١٠٠ فهرنهايت إلى مئوية" ويعيد "5 km ≈ 3.10686 mi".
     * يعيد null لأي نص ليس تحويلاً صريحاً بين وحدتين متوافقتين.
     */
    fun convertUnits(text: String): String? {
        if (text.length !in 3..120 || text.none { it.isDigit() || it in '٠'..'٩' || it in '۰'..'۹' }) return null
        if (text.any { it.isISOControl() }) return null
        val request = normalizeConversion(text)
        if (request.isEmpty()) return null

        howMany.matchEntire(request)?.let { m ->
            val targetName = m.groupValues[1].trim()
            val number = m.groupValues[2]
            val sourceName = m.groupValues[3].trim()
            val from = unit(sourceName)
            val to = unit(targetName)
            if (from != null && to != null && from.dimension == to.dimension) {
                return convertAmount(null, number, from, to, compound = false)
            }
        }

        val match = conversion.matchEntire(request) ?: return null
        val feet = match.groupValues[1]
        val number = match.groupValues[2]
        val source = match.groupValues[3]
        val target = match.groupValues[4].trim()
        val from = unit(source) ?: return null
        val compound = isCompoundTarget(target)
        val to = if (compound) measures[normalizeKey("in")] ?: return null else unit(target) ?: return null
        return convertAmount(feet.takeIf { it.isNotEmpty() }, number, from, to, compound)
    }

    private fun isCompoundTarget(target: String): Boolean =
        normalizeKey(target).lowercase() in setOf(
            "ft in", "feet and inches", "قدم وانش", "قدم وبوصه", "قدم وبوصات", "اقدام وبوصات"
        )

    /**
     * تحويل من نص محدد فقط (مثل EXTRA_PROCESS_TEXT): "5 km" أو "100 °F" → الوحدة المقابلة الشائعة.
     */
    fun convertSelectedUnits(text: String): String? {
        convertUnits(text)?.let { return it }
        if (text.length !in 2..120 || text.any { it.isISOControl() }) return null
        val value = normalizeConversion(text)
        if (value.isEmpty()) return null
        val name = singleMeasure.matchEntire(value)?.groupValues?.get(1) ?: return null
        val target = when (unit(name)?.symbol) {
            "°F" -> "°C"
            "°C" -> "°F"
            "mi" -> "km"
            "km" -> "mi"
            "ft" -> "m"
            "m" -> "ft"
            "in" -> "cm"
            "cm" -> "in"
            "lb" -> "kg"
            "kg" -> "lb"
            "mph" -> "km/h"
            "km/h" -> "mph"
            else -> return null
        }
        return convertUnits("$value to $target")
    }

    /** المدخل الموحد للسؤال الرئيسي: تحويل كامل أو تحويل كمية واحدة. */
    fun answer(text: String): String? = convertUnits(text) ?: convertSelectedUnits(text)

    private fun convertAmount(
        feet: String?,
        number: String,
        from: Measure,
        to: Measure,
        compound: Boolean
    ): String? {
        if (from.dimension != to.dimension) return null
        val effectiveTo = to

        var amount = try {
            number.toBigDecimal()
        } catch (_: NumberFormatException) {
            return null
        }
        var label = "${amount.stripTrailingZeros().toPlainString()} ${from.symbol}"
        if (feet != null) {
            if (from.symbol != "in" || !number.first().isDigit()) return null
            if (amount >= BigDecimal("12")) return null
            label = "$feet ft $label"
            amount += feet.toBigDecimal() * BigDecimal("12")
        }
        val base = (amount + from.offset) * from.scale
        if (base.signum() < 0) return null
        val numerator = base - effectiveTo.offset * effectiveTo.scale
        val result = if (compound && numerator >= effectiveTo.scale) {
            numerator.divide(effectiveTo.scale, 2, RoundingMode.HALF_UP)
        } else rounded(numerator, effectiveTo.scale)
        val relation = if ((result * effectiveTo.scale).compareTo(numerator) == 0) "=" else "≈"
        val answerText = if (compound && numerator >= effectiveTo.scale) {
            val (wholeFeet, inches) = result.divideAndRemainder(BigDecimal("12"))
            "${wholeFeet.stripTrailingZeros().toPlainString()} ft ${inches.stripTrailingZeros().toPlainString()} in"
        } else {
            "${result.stripTrailingZeros().toPlainString()} ${effectiveTo.symbol}"
        }
        return "$label $relation $answerText"
    }

    private fun rounded(numerator: BigDecimal, denominator: BigDecimal): BigDecimal {
        val value = numerator.divide(denominator, MathContext.DECIMAL128).stripTrailingZeros()
        if (value.scale() <= 0 || value.precision() <= 12) return value
        return value.setScale(maxOf(2, 6 - value.precision() + value.scale()), RoundingMode.HALF_UP)
    }

    private fun normalizeArabic(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640' -> Unit
                ch == 'أ' || ch == 'إ' || ch == 'آ' || ch == 'ٱ' -> sb.append('ا')
                ch == 'ى' -> sb.append('ي')
                ch == 'ة' -> sb.append('ه')
                ch == 'ؤ' -> sb.append('و')
                ch == 'ئ' -> sb.append('ي')
                ch in '٠'..'٩' -> sb.append('0' + (ch - '٠'))
                ch in '۰'..'۹' -> sb.append('0' + (ch - '۰'))
                ch == '٫' -> sb.append('.')
                ch == '٬' -> Unit
                ch == '−' || ch == '–' -> sb.append('-')
                ch in '\u200B'..'\u200F' || ch == '\u061C' || ch == '\u00AD' -> Unit
                ch == '\u00A0' || ch == '\u202F' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun normalizeKey(raw: String): String = normalizeArabic(raw).replace(spaces, " ").trim(' ')

    private fun normalizeConversion(text: String): String =
        normalizeKey(text).trimEnd('?', '؟', '.', '!', '。').trim(' ')

    private fun buildMeasures(): Map<String, Measure> {
        val map = HashMap<String, Measure>()
        fun add(kind: Dimension, symbol: String, scale: String, aliases: String, offset: String = "0") {
            val measure = Measure(kind, symbol, scale.toBigDecimal(), offset.toBigDecimal())
            map[normalizeKey(symbol)] = measure
            for (alias in aliases.split('|')) {
                val key = normalizeKey(alias)
                if (key.isNotEmpty()) map[key] = measure
            }
        }

        add(Dimension.LENGTH, "mm", "0.001", "millimeter|millimeters|millimetre|millimetres|مليمتر|ملليمتر|ملم|مم")
        add(Dimension.LENGTH, "cm", "0.01", "centimeter|centimeters|centimetre|centimetres|سنتيمتر|سنتيميتر|سنتم|سم")
        add(Dimension.LENGTH, "m", "1", "meter|meters|metre|metres|متر|امتار")
        add(Dimension.LENGTH, "km", "1000", "kilometer|kilometers|kilometre|kilometres|كيلومتر|كيلو متر|كلم|كم")
        add(Dimension.LENGTH, "in", "0.0254", "inch|inches|انش|إنش|بوصة|بوصه|بوصات|\"|″")
        add(Dimension.LENGTH, "ft", "0.3048", "foot|feet|قدم|اقدام|أقدام|'|′")
        add(Dimension.LENGTH, "yd", "0.9144", "yard|yards|ياردة|يارد|يارده")
        add(Dimension.LENGTH, "mi", "1609.344", "mile|miles|ميل|اميال|أميال")

        fun square(length: String, aliases: String) {
            val scale = map.getValue(normalizeKey(length)).scale.pow(2)
            val symbols = "${length}2|$length^2|sq $length|sq$length|sq. $length|sq. $length."
            add(Dimension.AREA, "${length}²", scale.toPlainString(), "$symbols|$aliases")
        }

        square("mm", "square millimeter|square millimeters|square millimetre|square millimetres|مليمتر مربع|ملليمتر مربع|ملم مربع|مم مربع")
        square("cm", "square centimeter|square centimeters|square centimetre|square centimetres|سنتيمتر مربع|سم مربع|سم2|سم²")
        square("m", "square meter|square meters|square metre|square metres|متر مربع|مترمربع|م مربع|م2|م²")
        square("km", "square kilometer|square kilometers|square kilometre|square kilometres|كيلومتر مربع|كم مربع|كم2|كم²")
        square("in", "square inch|square inches|بوصة مربعة|انش مربع|انش2|انش²")
        square("ft", "square foot|square feet|قدم مربع|قدم2|قدم²")
        square("yd", "square yard|square yards|ياردة مربعة")
        square("mi", "square mile|square miles|ميل مربع")
        add(Dimension.AREA, "acre", "4046.8564224", "ac|acres|اكر|أكر")
        add(Dimension.AREA, "ha", "10000", "hectare|hectares|هكتار|هكتارات")

        add(Dimension.DURATION, "ms", "0.001", "millisecond|milliseconds|مللي ثانية|ملي ثانية|مللي ثانيه|ملي ثانيه")
        add(Dimension.DURATION, "s", "1", "second|seconds|sec|secs|ثانية|ثانيه|ثوان|ثواني|ث")
        add(Dimension.DURATION, "min", "60", "minute|minutes|mins|دقيقة|دقيقه|دقائق|دقايق|د")
        add(Dimension.DURATION, "h", "3600", "hour|hours|hr|hrs|ساعة|ساعه|ساعات|س")
        add(Dimension.DURATION, "d", "86400", "day|days|يوم|ايام|أيام")
        add(Dimension.DURATION, "wk", "604800", "week|weeks|wks|اسبوع|أسبوع|أسابيع|اسابيع")

        // Nine times kelvin keeps all temperature scales exact until the final division.
        add(Dimension.TEMPERATURE, "K", "9", "k|kelvin|كلفن")
        add(
            Dimension.TEMPERATURE, "°C", "9",
            "c|C|°c|℃|celsius|degrees celsius|degrees c|deg c|مئوية|مئويه|درجة مئوية|درجه مئويه|درجة مئويه|درجه مئوية|سيليزية|سيلسيوس|سيلزيوس|مئوي",
            "273.15"
        )
        add(
            Dimension.TEMPERATURE, "°F", "5",
            "f|F|°f|℉|fahrenheit|degrees fahrenheit|degrees f|deg f|فهرنهايت|فهرنهيت|درجة فهرنهايت|درجه فهرنهايت|فهرنهايتية",
            "459.67"
        )

        add(Dimension.VOLUME, "mL", "1", "ml|milliliter|milliliters|millilitre|millilitres|ملليلتر|مليلتر|مللي لتر|ملي لتر|مل")
        add(Dimension.VOLUME, "L", "1000", "l|liter|liters|litre|litres|لتر|ليتر|لترات")
        add(Dimension.VOLUME, "cm³", "1", "cm3|cc|cubic centimeter|cubic centimeters|سنتيمتر مكعب|سم مكعب|سم3|سم³|سي سي")
        add(Dimension.VOLUME, "m³", "1000000", "m3|cubic meter|cubic meters|cubic metre|cubic metres|متر مكعب|م3|م³")
        add(Dimension.VOLUME, "US gal", "3785.411784", "us gal|us gallon|us gallons|جالون|جالون امريكي")
        add(Dimension.VOLUME, "US qt", "946.352946", "us qt|us quart|us quarts|كوارت امريكي")
        add(Dimension.VOLUME, "US pt", "473.176473", "us pt|us pint|us pints|باينت امريكي")
        add(Dimension.VOLUME, "US cup", "236.5882365", "us cup|us cups|كوب|كوب امريكي")
        add(Dimension.VOLUME, "US fl oz", "29.5735295625", "us fl oz|us fluid ounce|us fluid ounces|اونصة سائلة امريكية")
        add(Dimension.VOLUME, "imp gal", "4546.09", "imperial gallon|imperial gallons|uk gallon|uk gallons|جالون بريطاني|جالون امبراطوري")
        add(Dimension.VOLUME, "imp qt", "1136.5225", "imperial quart|imperial quarts|uk quart|uk quarts|كوارت بريطاني")
        add(Dimension.VOLUME, "imp pt", "568.26125", "imperial pint|imperial pints|uk pint|uk pints|باينت بريطاني")
        add(Dimension.VOLUME, "imp fl oz", "28.4130625", "imperial fluid ounce|imperial fluid ounces|اونصة سائلة بريطانية")

        add(Dimension.MASS, "mg", "0.001", "milligram|milligrams|ملليغرام|مليغرام|مللي غرام|ملي غرام|مغ")
        add(Dimension.MASS, "g", "1", "gram|grams|غرام|جرام|غرامات|جرامات|غم|غ")
        add(Dimension.MASS, "kg", "1000", "kilogram|kilograms|kilo|kilos|كيلوغرام|كيلو جرام|كيلوجرام|كيلو غرام|كجم|كج|كيلو")
        add(Dimension.MASS, "t", "1000000", "tonne|tonnes|metric ton|metric tons|طن|طن متري|اطنان|أطنان")
        add(Dimension.MASS, "st", "6350.29318", "stone|stones|ستون")
        add(Dimension.MASS, "oz", "28.349523125", "ounce|ounces|oz|اونصة|أونصة|اونصه|اوقية|أوقية")
        add(Dimension.MASS, "lb", "453.59237", "pound|pounds|lbs|باوند|رطل|ارطال|أرطال|باوندات")

        add(
            Dimension.SPEED, "km/h", "1",
            "kmh|kph|km/h|kilometers per hour|kilometres per hour|كم/س|كم/ساعة|كم/ساعه|كلم/س|كيلومتر في الساعة|كيلومتر/ساعة|كيلومتر/ساعه"
        )
        add(Dimension.SPEED, "m/s", "3.6", "m/s|meters per second|metres per second|م/ث|متر في الثانية|متر/ثانية|متر/ث")
        add(Dimension.SPEED, "mph", "1.609344", "mph|mi/h|miles per hour|ميل في الساعة|ميل/ساعة|ميل/ساعه|ميل بالساعة")

        add(Dimension.STORAGE, "bit", "0.125", "bits|بت|بتات")
        add(Dimension.STORAGE, "B", "1", "byte|bytes|بايت")
        add(Dimension.STORAGE, "kB", "1000", "KB|kilobyte|kilobytes|كيلوبايت|كيلو بايت")
        add(Dimension.STORAGE, "MB", "1000000", "megabyte|megabytes|ميجابايت|ميجا بايت|ميغابايت|ميغا بايت|ميجا|ميغا")
        add(Dimension.STORAGE, "GB", "1000000000", "gigabyte|gigabytes|جيجابايت|جيجا بايت|غيغابايت|غيغا بايت|جيجا|غيغا")
        add(Dimension.STORAGE, "TB", "1000000000000", "terabyte|terabytes|تيرابايت|تيرا بايت|تيرا")
        add(Dimension.STORAGE, "kbit", "125", "kilobit|kilobits|كيلوبت|كيلو بت")
        add(Dimension.STORAGE, "Mb", "125000", "Mbit|megabit|megabits|ميجابت|ميجا بت|ميغابت")
        add(Dimension.STORAGE, "Gb", "125000000", "Gbit|gigabit|gigabits|جيجابت|جيجا بت|غيغابت")
        add(Dimension.STORAGE, "Tb", "125000000000", "Tbit|terabit|terabits|تيرابت|تيرا بت")
        add(Dimension.STORAGE, "KiB", "1024", "kibibyte|kibibytes|كيبيبايت")
        add(Dimension.STORAGE, "MiB", "1048576", "mebibyte|mebibytes|ميبيبايت")
        add(Dimension.STORAGE, "GiB", "1073741824", "gibibyte|gibibytes|جيبيبايت")
        add(Dimension.STORAGE, "TiB", "1099511627776", "tebibyte|tebibytes|تيبيبايت")
        return map
    }

    private fun unit(name: String): Measure? {
        val key = normalizeKey(name)
        measures[key]?.let { return it }
        // Keep prefixes case sensitive even in abbreviations like sq mm.
        if (key.length <= 2 || key.any { it.code >= 128 } || metricAreaSymbol.matches(key)) return null
        return measures[key.lowercase()]
    }
}
