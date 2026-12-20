package com.localskydive.agent.localtools

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * الساعة العالمية المحلية (Freedive Phase 1 · 0 توكنز / بدون إنترنت).
 *
 * مبني على منطق `WorldClock.kt` من مشروع LarryWg/freedive (رخصة MIT)، مع:
 * - مدن عربية/إنجليزية + قاعدة بيانات `ZoneId` في النظام (تحديث التوقيت الصيفي تلقائي).
 * - تحويل أوقات الاجتماعات بين منطقتين (مع رفض الساعات المتخطّاة/المكرّرة أثناء DST).
 * - دعم أسماء المدن العربية (الرياض · جدة · دبي · القاهرة · نيويورك · طوكيو …).
 */
object LocalWorldClock {

    data class City(val zone: String, val arabic: String, val english: String)

    sealed class Meeting {
        data class Converted(
            val from: ZonedDateTime,
            val to: ZonedDateTime,
            val source: City,
            val target: City
        ) : Meeting()

        data class Skipped(val source: City) : Meeting()

        data class Ambiguous(val source: City, val offsets: List<String>) : Meeting()

        object Invalid : Meeting()
    }

    private val clockFormatter = DateTimeFormatter.ofPattern("HH:mm 'UTC'xxxxx", Locale.US)
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val spaces = Regex("""\p{Zs}+""")
    private val trailingPunctuation = Regex("""[?؟.,!:;]+$""")

    private val cities: Map<String, City> by lazy { buildCities() }

    // ===== (1) قاعدة المدن =====

    private fun buildCities(): Map<String, City> {
        val map = HashMap<String, City>()
        fun city(zone: String, arabic: String, english: String, vararg aliases: String) {
            val c = City(zone, arabic, english)
            fun put(raw: String) {
                val key = normalizeCityKey(raw)
                if (key.isNotEmpty()) map.putIfAbsent(key, c)
                if (key.startsWith("ال") && key.length > 3) map.putIfAbsent(key.substring(2), c)
            }
            put(zone)
            put(arabic)
            put(english)
            for (a in aliases) put(a)
        }

        city("UTC", "التوقيت العالمي", "UTC", "GMT", "جرينتش", "غرينتش", "Coordinated Universal Time", "التوقيت العالمي المنسق")
        city("Asia/Riyadh", "الرياض", "Riyadh", "جدة", "جده", "Jeddah", "Jeddah", "مكة", "مكه", "Mecca", "Makkah", "المدينة المنورة", "المدينة", "Medina", "الدمام", "Dammam", "الخبر", "Khobar")
        city("Asia/Dubai", "دبي", "Dubai", "أبوظبي", "ابوظبي", "Abu Dhabi", "الشارقة", "Sharjah", "الإمارات", "UAE")
        city("Asia/Qatar", "الدوحة", "Doha", "قطر", "Qatar")
        city("Asia/Kuwait", "الكويت", "Kuwait")
        city("Asia/Bahrain", "المنامة", "Manama", "البحرين", "Bahrain")
        city("Asia/Muscat", "مسقط", "Muscat", "عمان", "Oman")
        city("Asia/Baghdad", "بغداد", "Baghdad", "العراق", "Iraq")
        city("Asia/Amman", "عمّان", "عمان", "Amman", "الأردن", "Jordan")
        city("Asia/Beirut", "بيروت", "Beirut", "لبنان", "Lebanon")
        city("Asia/Damascus", "دمشق", "Damascus", "سوريا", "Syria")
        city("Asia/Aden", "صنعاء", "Sanaa", "عدن", "Aden", "اليمن", "Yemen")
        city("Africa/Cairo", "القاهرة", "Cairo", "مصر", "Egypt", "الإسكندرية", "Alexandria")
        city("Africa/Khartoum", "الخرطوم", "Khartoum", "السودان", "Sudan")
        city("Africa/Tripoli", "طرابلس", "Tripoli", "ليبيا", "Libya")
        city("Africa/Tunis", "تونس", "Tunis", "Tunisia")
        city("Africa/Algiers", "الجزائر", "Algiers", "Algeria")
        city("Africa/Casablanca", "الدار البيضاء", "Casablanca", "المغرب", "Morocco", "الرباط", "Rabat")
        city("Europe/Istanbul", "إسطنبول", "Istanbul", "استنبول", "تركيا", "Turkey", "أنقرة", "Ankara")
        city("Asia/Tehran", "طهران", "Tehran", "إيران", "Iran")
        city("Asia/Karachi", "كراتشي", "Karachi", "باكستان", "Pakistan", "إسلام آباد", "Islamabad")
        city("Asia/Kolkata", "مومباي", "Mumbai", "نيودلهي", "New Delhi", "دلهي", "Delhi", "الهند", "India", "Kolkata", "كولكاتا")
        city("Asia/Dhaka", "دكا", "Dhaka", "بنغلاديش", "Bangladesh")
        city("Asia/Colombo", "كولومبو", "Colombo", "سريلانكا", "Sri Lanka")
        city("Asia/Kathmandu", "كاتماندو", "Kathmandu", "نيبال", "Nepal")
        city("Asia/Bangkok", "بانكوك", "Bangkok", "تايلاند", "Thailand")
        city("Asia/Ho_Chi_Minh", "هانوي", "Hanoi", "هو تشي منه", "Ho Chi Minh", "فيتنام", "Vietnam")
        city("Asia/Kuala_Lumpur", "كوالالمبور", "Kuala Lumpur", "ماليزيا", "Malaysia")
        city("Asia/Singapore", "سنغافورة", "Singapore", "سنغافوره")
        city("Asia/Jakarta", "جاكرتا", "Jakarta", "إندونيسيا", "Indonesia")
        city("Asia/Manila", "مانيلا", "Manila", "الفلبين", "Philippines")
        city("Asia/Shanghai", "بكين", "Beijing", "شنغهاي", "Shanghai", "قوانغتشو", "Guangzhou", "شنتشن", "Shenzhen", "الصين", "China")
        city("Asia/Hong_Kong", "هونغ كونغ", "Hong Kong", "هونج كونج")
        city("Asia/Taipei", "تايبيه", "Taipei", "تايوان", "Taiwan")
        city("Asia/Seoul", "سيول", "Seoul", "كوريا", "Korea")
        city("Asia/Tokyo", "طوكيو", "Tokyo", "اليابان", "Japan", "أوساكا", "Osaka")
        city("Australia/Sydney", "سيدني", "Sydney", "كانبرا", "Canberra")
        city("Australia/Melbourne", "ملبورن", "Melbourne")
        city("Australia/Brisbane", "بريسبان", "Brisbane")
        city("Australia/Perth", "بيرث", "Perth")
        city("Australia/Adelaide", "أديلايد", "Adelaide")
        city("Pacific/Auckland", "أوكلاند", "Auckland", "نيوزيلندا", "New Zealand", "ولينغتون", "Wellington")
        city("Pacific/Honolulu", "هونولولو", "Honolulu", "هاواي", "Hawaii")
        city("America/Anchorage", "أنكوريج", "Anchorage", "ألاسكا", "Alaska")
        city("America/Los_Angeles", "لوس أنجلوس", "Los Angeles", "سان فرانسيسكو", "San Francisco", "سياتل", "Seattle", "لاس فيغاس", "Las Vegas", "سان دييغو", "San Diego")
        city("America/Phoenix", "فينيكس", "Phoenix")
        city("America/Denver", "دنفر", "Denver")
        city("America/Chicago", "شيكاغو", "Chicago", "هيوستن", "Houston", "دالاس", "Dallas")
        city("America/New_York", "نيويورك", "New York", "New York City", "واشنطن", "Washington", "ميامي", "Miami", "بوسطن", "Boston", "أتلانتا", "Atlanta")
        city("America/Toronto", "تورونتو", "Toronto", "أوتاوا", "Ottawa", "مونتريال", "Montreal", "Montréal")
        city("America/Edmonton", "إدمونتون", "Edmonton", "كالجاري", "Calgary")
        city("America/Winnipeg", "وينيبيغ", "Winnipeg")
        city("America/Vancouver", "فانكوفر", "Vancouver")
        city("America/Halifax", "هاليفاكس", "Halifax")
        city("America/Mexico_City", "مكسيكو سيتي", "Mexico City")
        city("America/Bogota", "بوغوتا", "Bogota", "كولومبيا", "Colombia")
        city("America/Lima", "ليما", "Lima", "بيرو", "Peru")
        city("America/Santiago", "سانتياغو", "Santiago", "تشيلي", "Chile")
        city("America/Sao_Paulo", "ساو باولو", "São Paulo", "Sao Paulo", "البرازيل", "Brazil")
        city("America/Argentina/Buenos_Aires", "بوينس آيرس", "Buenos Aires", "الأرجنتين", "Argentina")
        city("Europe/London", "لندن", "London", "بريطانيا", "Britain", "UK", "المملكة المتحدة", "إنجلترا", "England")
        city("Europe/Dublin", "دبلن", "Dublin", "أيرلندا", "Ireland")
        city("Europe/Paris", "باريس", "Paris", "فرنسا", "France")
        city("Europe/Berlin", "برلين", "Berlin", "ألمانيا", "Germany", "فرانكفورت", "Frankfurt", "ميونخ", "Munich")
        city("Europe/Madrid", "مدريد", "Madrid", "إسبانيا", "Spain", "برشلونة", "Barcelona")
        city("Europe/Rome", "روما", "Rome", "إيطاليا", "Italy", "ميلانو", "Milan")
        city("Europe/Amsterdam", "أمستردام", "Amsterdam", "هولندا", "Netherlands")
        city("Europe/Zurich", "زيورخ", "Zurich", "Zürich", "سويسرا", "Switzerland", "جنيف", "Geneva")
        city("Europe/Vienna", "فيينا", "Vienna", "النمسا", "Austria")
        city("Europe/Brussels", "بروكسل", "Brussels", "بلجيكا", "Belgium")
        city("Europe/Lisbon", "لشبونة", "Lisbon", "البرتغال", "Portugal")
        city("Europe/Warsaw", "وارسو", "Warsaw", "بولندا", "Poland")
        city("Europe/Prague", "براغ", "Prague", "التشيك", "Czechia")
        city("Europe/Budapest", "بودابست", "Budapest", "المجر", "Hungary")
        city("Europe/Athens", "أثينا", "Athens", "اليونان", "Greece")
        city("Europe/Stockholm", "ستوكهولم", "Stockholm", "السويد", "Sweden")
        city("Europe/Oslo", "أوسلو", "Oslo", "النرويج", "Norway")
        city("Europe/Copenhagen", "كوبنهاغن", "Copenhagen", "الدنمارك", "Denmark")
        city("Europe/Helsinki", "هلسنكي", "Helsinki", "فنلندا", "Finland")
        city("Europe/Kyiv", "كييف", "Kyiv", "Kiev", "أوكرانيا", "Ukraine")
        city("Europe/Moscow", "موسكو", "Moscow", "روسيا", "Russia")
        city("Africa/Johannesburg", "جوهانسبرغ", "Johannesburg", "جنوب أفريقيا", "South Africa")
        city("Africa/Nairobi", "نيروبي", "Nairobi", "كينيا", "Kenya")
        city("Africa/Lagos", "لاغوس", "Lagos", "نيجيريا", "Nigeria")
        return map
    }

    private fun normalizeCityKey(raw: String): String {
        val normalized = normalizeClockText(raw)
        val sb = StringBuilder(normalized.length)
        for (ch in normalized) {
            if (ch == ' ' || ch == '-' || ch == '_' || ch == '/' || ch == '\'' || ch == '.' || ch == ',') continue
            sb.append(ch)
        }
        return sb.toString()
    }

    private fun normalizeClockText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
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
                ch == '’' || ch == '‘' -> sb.append('\'')
                ch == '−' || ch == '–' || ch == '—' -> sb.append('-')
                ch in '\u200B'..'\u200F' || ch == '\u061C' || ch == '\u00AD' -> Unit
                ch == '\u00A0' || ch == '\u202F' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().replace(spaces, " ").trim(' ').lowercase(Locale.ROOT)
    }

    private fun cleanCityToken(raw: String): String {
        var t = normalizeClockText(raw).trim(' ', ',', '.', '?', '؟', ':', ';', '!')
        val trailing = listOf(" right now", " now", " حاليا", " هذه اللحظه", " هذه اللحظة", " الحين", " هسه")
        var changed = true
        while (changed) {
            changed = false
            for (s in trailing) {
                if (t.endsWith(s) && t.length > s.length) {
                    t = t.dropLast(s.length).trim(' ')
                    changed = true
                }
            }
        }
        val leading = listOf("مدينة ", "مدينه ", "في ", "بتوقيت ", "توقيت ", "بمدينة ", "بمدينه ")
        changed = true
        while (changed) {
            changed = false
            for (p in leading) {
                if (t.startsWith(p) && t.length > p.length) {
                    t = t.drop(p.length).trim(' ')
                    changed = true
                }
            }
        }
        return t
    }

    /** يجد المدينة من اسم عربي/إنجليزي/معرّف منطقة (يتجاهل "في/ب/ال" والمسافات وحالة الأحرف). */
    fun findCity(raw: String): City? {
        val cleaned = cleanCityToken(raw)
        if (cleaned.isEmpty()) return null
        val base = normalizeCityKey(cleaned)
        if (base.isEmpty()) return null
        lookupKey(base)?.let { return it }
        if (base.startsWith("بال") && base.length > 3) {
            lookupKey(base.substring(3))?.let { return it }
            lookupKey("ال" + base.substring(3))?.let { return it }
        }
        if (base.startsWith("لل") && base.length > 3) {
            lookupKey(base.substring(2))?.let { return it }
        }
        if (base.startsWith("ب") && base.length > 2) {
            val rest = base.substring(1)
            lookupKey(rest)?.let { return it }
            if (rest.startsWith("ال") && rest.length > 3) lookupKey(rest.substring(2))?.let { return it }
        }
        return null
    }

    private fun lookupKey(key: String): City? {
        cities[key]?.let { return it }
        if (key.startsWith("ال") && key.length > 3) cities[key.substring(2)]?.let { return it }
        return null
    }

    private fun City.displayName(): String = if (arabic.isNotBlank()) arabic else english

    // ===== (2) التنسيق والتحويل الصرف =====

    fun formatZoneTime(zdt: ZonedDateTime): String =
        "${zdt.format(clockFormatter)} · ${zdt.toLocalDate().format(dateFormatter)}"

    fun clockText(city: City, instant: Instant = Instant.now()): String {
        val zdt = instant.atZone(ZoneId.of(city.zone))
        return "${city.displayName()} · ${formatZoneTime(zdt)}"
    }

    /**
     * يحوّل وقتاً محلياً في مدينة المصدر إلى مدينة الهدف، مع احترام قواعد DST:
     * - الساعة المتخطّاة (فجوة التوقيت الصيفي) → [Meeting.Skipped].
     * - الساعة المكرّرة → [Meeting.Ambiguous] ما لم يُعطَ [requestedOffset].
     */
    fun convertMeeting(
        source: City,
        target: City,
        date: LocalDate,
        hour: Int,
        minute: Int,
        requestedOffset: ZoneOffset? = null
    ): Meeting {
        if (date.year !in 1..9999 || hour !in 0..23 || minute !in 0..59) return Meeting.Invalid
        return try {
            val zone = ZoneId.of(source.zone)
            val time = date.atTime(hour, minute)
            val valid = zone.rules.getValidOffsets(time)
            if (valid.isEmpty()) return Meeting.Skipped(source)
            if (valid.size > 1 && requestedOffset == null) {
                return Meeting.Ambiguous(
                    source,
                    valid.map { "UTC" + it.id.replace("Z", "+00:00") }
                )
            }
            val offset = valid.singleOrNull { requestedOffset == null || requestedOffset == it }
                ?: return Meeting.Invalid
            val from = ZonedDateTime.ofStrict(time, offset, zone)
            val to = from.withZoneSameInstant(ZoneId.of(target.zone))
            if (to.year !in 1..9999 || to.second != 0) return Meeting.Invalid
            Meeting.Converted(from, to, source, target)
        } catch (_: DateTimeException) {
            Meeting.Invalid
        }
    }

    // ===== (3) تحليل الأسئلة =====

    private val clockPatterns = listOf(
        Regex("""(?:what(?:'s| is) )?(?:the )?(?:current |local )?time in (.+?)(?: (?:right )?now)?"""),
        Regex("""what time is it(?: now)? in (.+?)(?: (?:right )?now)?"""),
        Regex("""(.+?) (?:local )?time(?: now)?"""),
        Regex("""(?:كم|وش|شو|ما|ايش) (?:هي )?(?:الساعه|الوقت)(?: الان| حاليا)? (?:في |بتوقيت |بمدينه |بمدينه |ب)(.+)"""),
        Regex("""(?:الساعه|الوقت)(?: الان| حاليا)? (?:في |بتوقيت |بمدينه |بمدينه |ب)(.+)"""),
        Regex("""(.+?) (?:الان )?(?:كم|وش|شو|ما|ايش) (?:الساعه|الوقت)(?: الان| حاليا)?"""),
        Regex("""(?:وقت|توقيت|ساعه) (.+)""")
    )

    private val datePrefix = Regex("""^([0-9]{4}-[0-9]{2}-[0-9]{2})\s+(.+)$""")
    private val leadingQuestionWords = Regex(
        """^(?:(?:what time is|what time will it be|what is|what's|if it is|if its|convert|meeting at|meeting|call at|at)\s+)+"""
    )
    private val leadingArabicQuestionWords = Regex(
        """^(?:(?:اذا كانت|اذا كان|لو كانت|لو كان|لو|إذا)\s+)?(?:(?:الساعه|موعد|اجتماع|ميعاد|لقاء|وقت)\s*)*"""
    )
    private val timeToken = Regex(
        """^([0-9]{1,2})(?:[:：]([0-9]{2}))?\s*(am|pm|صباحا|صباح|مساء|عصرا|عصر|ظهرا|ظهر|ليلا|ليل)?""" +
            """(?:\s*(?:utc)?([+-][0-9]{2}:[0-9]{2}))?(?:\s+(.*))?$"""
    )
    private val leadingConnectors = Regex("""^(?:(?:in|at|on|to|بتوقيت|توقيت|في|بمدينه|بمدينه)\s+)+""")

    /**
     * جواب سؤال توقيت مدينة ("كم الساعة في الرياض" / "what time is it in Tokyo")
     * أو تحويل موعد بين مدينتين ("15:00 الرياض إلى لندن" / "3pm in Riyadh to Tokyo").
     */
    fun answer(text: String, instant: Instant = Instant.now()): String? {
        if (text.length !in 1..140 || text.any { it.isISOControl() }) return null
        clockAnswer(text, instant)?.let { return it }
        return meetingAnswer(text, instant)
    }

    /** تحويل المواعيد فقط — يُستخدم من نافذة تحديد النص PROCESS_TEXT. */
    fun meetingsOnly(text: String, instant: Instant = Instant.now()): String? {
        if (text.length !in 1..140 || text.any { it.isISOControl() }) return null
        return meetingAnswer(text, instant)
    }

    private fun clockAnswer(text: String, instant: Instant): String? {
        val question = normalizeClockText(text).replace(trailingPunctuation, "").trim(' ')
        if (question.isEmpty()) return null
        for (pattern in clockPatterns) {
            val name = pattern.matchEntire(question)?.groupValues?.getOrNull(1) ?: continue
            val city = findCity(name) ?: continue
            return clockText(city, instant)
        }
        return null
    }

    private fun meetingAnswer(text: String, instant: Instant): String? {
        var q = normalizeClockText(text).replace(trailingPunctuation, "").trim(' ')
        if (q.isEmpty()) return null

        var date: LocalDate? = null
        datePrefix.matchEntire(q)?.let { m ->
            date = try {
                LocalDate.parse(m.groupValues[1])
            } catch (_: DateTimeException) {
                return null
            }
            q = m.groupValues[2]
        }

        q = q.replaceFirst(leadingQuestionWords, "")
        q = q.replaceFirst(leadingArabicQuestionWords, "").trimStart(' ')
        if (q.isEmpty()) return null

        val tm = timeToken.matchEntire(q) ?: return null
        val hourRaw = tm.groupValues[1].toIntOrNull() ?: return null
        val minuteStr = tm.groupValues[2]
        val period = tm.groupValues[3]
        val offsetStr = tm.groupValues[4]
        val rest = tm.groupValues[5].trim()

        val minute = when {
            minuteStr.isNotEmpty() -> minuteStr.toIntOrNull() ?: return null
            period.isEmpty() -> return null
            else -> 0
        }
        val hour = when {
            period.isEmpty() -> hourRaw.takeIf { it in 0..23 } ?: return null
            hourRaw !in 1..12 -> return null
            period == "am" || period == "صباحا" || period == "صباح" -> hourRaw % 12
            period in setOf("pm", "مساء", "عصرا", "عصر", "ظهرا", "ظهر", "ليلا", "ليل") -> hourRaw % 12 + 12
            else -> return null
        }
        if (hour !in 0..23 || minute !in 0..59) return null
        val requestedOffset = offsetStr.takeIf { it.isNotEmpty() }?.let {
            try {
                ZoneOffset.of(it)
            } catch (_: DateTimeException) {
                return null
            }
        }

        if (rest.isEmpty()) return null
        val split = splitMeetingCities(rest) ?: return null
        val sourceCity = findCity(split.first) ?: return null
        val targetCity = findCity(split.second) ?: return null
        val day = date ?: instant.atZone(ZoneId.of(sourceCity.zone)).toLocalDate()

        return when (val result = convertMeeting(sourceCity, targetCity, day, hour, minute, requestedOffset)) {
            is Meeting.Converted ->
                "${sourceCity.displayName()}: ${formatZoneTime(result.from)}\n→ ${targetCity.displayName()}: ${formatZoneTime(result.to)}"
            is Meeting.Skipped ->
                "⏰ توقيت ${sourceCity.displayName()} يتخطّى هذا الوقت (تغيير التوقيت الصيفي).\nاختر وقتاً آخر."
            is Meeting.Ambiguous ->
                "⏰ هذا الوقت يتكرر مرتين في ${sourceCity.displayName()}.\nأضف ${result.offsets.joinToString(" أو ")} بعد الوقت."
            Meeting.Invalid -> null
        }
    }

    private fun splitMeetingCities(restRaw: String): Pair<String, String>? {
        val rest = restRaw.replaceFirst(leadingConnectors, "").trim()
        if (rest.isEmpty()) return null

        val arabicHowMuch = rest.indexOf(" كم ")
        if (arabicHowMuch > 0) {
            val left = stripCityToken(rest.substring(0, arabicHowMuch))
            val right = stripCityToken(rest.substring(arabicHowMuch + 4))
            if (left.isNotEmpty() && right.isNotEmpty()) return left to right
        }
        for (sep in listOf(" to ", " الي ", " إلى ", " الى ")) {
            val idx = rest.indexOf(sep)
            if (idx > 0) {
                val left = stripCityToken(rest.substring(0, idx))
                val right = stripCityToken(rest.substring(idx + sep.length))
                if (left.isNotEmpty() && right.isNotEmpty()) return left to right
            }
        }
        val inIdx = rest.lastIndexOf(" in ")
        if (inIdx > 0) {
            val left = stripCityToken(rest.substring(0, inIdx))
            val right = stripCityToken(rest.substring(inIdx + 4))
            if (left.isNotEmpty() && right.isNotEmpty()) return left to right
        }
        return null
    }

    private fun stripCityToken(raw: String): String {
        var t = raw.trim()
        val leading = listOf(
            "تكون ", "سيكون ", "سوف تكون ", "يوافق ", "تصادف ", "هي ", "هو ",
            "الساعه ", "الوقت ", "في ", "بتوقيت ", "توقيت ", "بمدينه ", "بمدينه ",
            "in ", "at ", "to ", "on "
        )
        var changed = true
        while (changed) {
            changed = false
            for (p in leading) {
                if (t.startsWith(p) && t.length > p.length) {
                    t = t.removePrefix(p).trim(' ')
                    changed = true
                }
            }
        }
        return t.trim(' ', ',', '.', '?', '؟', ':', ';', '!')
    }
}
