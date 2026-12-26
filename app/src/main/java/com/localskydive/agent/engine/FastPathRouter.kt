package com.localskydive.agent.engine

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.accessibility.SkydiveAccessibilityService
import com.localskydive.agent.accessibility.UiElement
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.localtools.LocalMathEngine
import com.localskydive.agent.localtools.LocalUnitConverter
import com.localskydive.agent.localtools.LocalWorldClock
import com.localskydive.agent.memory.TaskLedgerStore
import com.localskydive.agent.overlay.PointerOverlay
import com.localskydive.agent.safety.SafetyGuard
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FastPathResult(
    val handled: Boolean,
    val message: String,
    val latencyMs: Long = 0L,
    val continueWithVlm: Boolean = false,
    val autoTapSendButton: Boolean = false,
    /** Freedive Phase 3: optional status badge (e.g., "✋ Manual · 12ms"). */
    val badge: String = ""
)

class FastPathRouter(private val context: Context) {

    private val appAliases: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf("واتساب", "واتس", "الواتس", "whatsapp", "whats app"),
        "youtube" to listOf("يوتيوب", "اليوتيوب", "youtube"),
        "maps" to listOf("خرائط", "الخرائط", "خرايط", "maps", "google maps"),
        "chrome" to listOf("كروم", "المتصفح", "chrome", "browser"),
        "camera" to listOf("كاميرا", "الكاميرا", "camera"),
        "gallery" to listOf("المعرض", "الصور", "الاستوديو", "gallery", "photos"),
        "settings" to listOf("الاعدادات", "الإعدادات", "الضبط", "settings"),
        "phone" to listOf("الهاتف", "الاتصال", "المكالمات", "phone", "dialer"),
        "messages" to listOf("الرسائل", "رسائل", "messages"),
        "telegram" to listOf("تلغرام", "تليجرام", "تيليجرام", "تلقرام", "telegram"),
        "instagram" to listOf("انستغرام", "انستقرام", "انستجرام", "إنستغرام", "إنستجرام", "انستا", "instagram", "insta"),
        "tiktok" to listOf("تيك توك", "تيكتوك", "تكتوك", "tiktok"),
        "facebook" to listOf("فيسبوك", "فيس بوك", "facebook"),
        "x" to listOf("تويتر", "اكس", "إكس", "twitter"),
        "gmail" to listOf("جيميل", "الايميل", "الإيميل", "البريد", "gmail"),
        "clock" to listOf("الساعة", "المنبه", "clock", "alarm"),
        "calendar" to listOf("التقويم", "calendar"),
        "notes" to listOf("الملاحظات", "ملاحظات", "notes", "samsung notes"),
        "calculator" to listOf("الحاسبة", "الالة الحاسبة", "calculator"),
        "termux" to listOf("تيرمكس", "termux")
    )

    private val knownPackages: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "youtube" to listOf("com.google.android.youtube"),
        "maps" to listOf("com.google.android.apps.maps"),
        "chrome" to listOf("com.android.chrome", "com.sec.android.app.sbrowser"),
        "camera" to listOf("com.sec.android.app.camera"),
        "gallery" to listOf("com.sec.android.gallery3d", "com.google.android.apps.photos"),
        "settings" to listOf("com.android.settings"),
        "phone" to listOf("com.samsung.android.dialer", "com.google.android.dialer"),
        "messages" to listOf("com.google.android.apps.messaging", "com.samsung.android.messaging"),
        "telegram" to listOf("org.telegram.messenger"),
        "instagram" to listOf("com.instagram.android"),
        "tiktok" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        "facebook" to listOf("com.facebook.katana"),
        "x" to listOf("com.twitter.android"),
        "gmail" to listOf("com.google.android.gm"),
        "clock" to listOf("com.sec.android.app.clockpackage", "com.google.android.deskclock"),
        "calendar" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
        "notes" to listOf("com.samsung.android.app.notes"),
        "calculator" to listOf("com.sec.android.app.popupcalculator", "com.google.android.calculator"),
        "termux" to listOf("com.termux")
    )

    suspend fun tryHandle(
        rawCommand: String,
        service: SkydiveAccessibilityService,
        safetyEnabled: Boolean
    ): FastPathResult {
        val start = System.currentTimeMillis()
        val cmd = rawCommand.trim()
        val lower = cmd.lowercase()
        val norm = ScreenVerifier.normalizeText(cmd)

        // 1. Instant Stop
        if (SafetyGuard.isStopCommand(cmd)) {
            SafetyGuard.requestCancel()
            return FastPathResult(true, "تم إيقاف التنفيذ فوراً.", elapsed(start))
        }

        // 1.5. Freedive Phase 1 — Instant offline local tools (0 tokens / no network):
        // unit conversion · math/percentages · world clock & timezone meeting conversion.
        LocalUnitConverter.answer(cmd)?.let { answer ->
            return FastPathResult(true, answer, elapsed(start))
        }
        LocalMathEngine.calculate(cmd)?.let { answer ->
            return FastPathResult(true, answer, elapsed(start))
        }
        LocalWorldClock.answer(cmd)?.let { answer ->
            return FastPathResult(true, answer, elapsed(start))
        }

        // 1.6 Freedive Phase 3 — Manual mode without model (0 tokens): tap/type/scroll until/point to
        // + chains up to 6 steps via "then" / "ثم" / "->" / "→". Auto-stops on app/window change.
        if (AgentPreferences(context).manualModeWithoutModel) {
            val manualSteps = ManualCommandParser.parse(cmd)
            if (manualSteps != null) {
                return runManualChain(manualSteps, service, safetyEnabled, start)
            }
        }

        // 2. Device & installed app info queries (instant, zero model)
        if (norm.contains("android version") || norm.contains("اصدار الاندرويد") ||
            norm.contains("اصدار النظام") || norm.contains("نسخه الاندرويد")
        ) {
            val info = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"
            return FastPathResult(true, info, elapsed(start))
        }

        // Instant installed app version query (e.g. "شو اصدار تطبيق واتساب عندي" / "what version of whatsapp")
        val asksVersion = norm.contains("اصدار") || norm.contains("نسخه") || norm.contains("version")
        if (asksVersion) {
            val appVer = findInstalledAppVersion(lower)
            if (appVer != null) {
                return FastPathResult(true, appVer, elapsed(start))
            }
        }

        if (norm.contains("battery") || norm.contains("البطاريه") || norm.contains("بطاريه") ||
            norm.contains("نسبه الشحن") || norm.contains("كم الشحن")
        ) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            return FastPathResult(true, "نسبة البطارية الحالية: $pct%", elapsed(start))
        }

        if (norm == "time" || norm.contains("what time") || norm.contains("كم الساعه") || norm.contains("الساعه كم")) {
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return FastPathResult(true, "الساعة الآن: $timeStr", elapsed(start))
        }

        // 3. Global navigation & system shades (exact phrases so compound commands continue to VLM)
        if (norm in setOf("back", "go back", "ارجع", "رجوع", "للخلف", "عوده")) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            return FastPathResult(true, "تم الرجوع للخلف.", elapsed(start))
        }
        if (norm in setOf("home", "go home", "الرئيسيه", "الشاشه الرئيسيه", "الصفحه الرئيسيه")) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            return FastPathResult(true, "تم الانتقال للشاشة الرئيسية.", elapsed(start))
        }
        if (norm in setOf("recents", "recent apps", "التطبيقات الاخيره", "اخر التطبيقات", "المهام الاخيره")) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            return FastPathResult(true, "تم فتح التطبيقات الأخيرة.", elapsed(start))
        }
        if (norm in setOf(
                "notifications", "open notifications", "show notifications",
                "الاشعارات", "افتح الاشعارات", "شريط الاشعارات", "اسحب الاشعارات", "نزل الاشعارات"
            )
        ) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            return FastPathResult(true, "تم فتح شريط الإشعارات.", elapsed(start))
        }
        if (norm in setOf(
                "quick settings", "open quick settings", "control center",
                "الاعدادات السريعه", "الضبط السريع", "افتح الاعدادات السريعه", "لوحه التحكم"
            )
        ) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            return FastPathResult(true, "تم فتح الإعدادات السريعة.", elapsed(start))
        }
        if (norm in setOf(
                "take screenshot", "screenshot", "capture screen",
                "لقطه شاشه", "خذ لقطه شاشه", "صور الشاشه", "سكرين شوت"
            )
        ) {
            val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
            return FastPathResult(
                true,
                if (ok) "تم التقاط لقطة شاشة." else "تعذر التقاط لقطة شاشة من هذا الوضع.",
                elapsed(start)
            )
        }
        if (norm in setOf("lock screen", "lock phone", "اقفل الشاشه", "قفل الشاشه", "اقفل الجوال")) {
            val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            return FastPathResult(
                true,
                if (ok) "تم قفل الشاشة." else "تعذر قفل الشاشة.",
                elapsed(start)
            )
        }

        // 4. Scrolling
        if (norm in setOf("scroll down", "down", "انزل", "انزل لتحت", "مرر للاسفل", "نزل لتحت")) {
            service.scroll("down")
            return FastPathResult(true, "تم التمرير للأسفل.", elapsed(start))
        }
        if (norm in setOf("scroll up", "up", "اطلع", "اطلع لفوق", "مرر للاعلي", "طلع لفوق")) {
            service.scroll("up")
            return FastPathResult(true, "تم التمرير للأعلى.", elapsed(start))
        }
        if (norm in setOf("scroll left", "مرر لليسار", "مرر يسار", "اسحب لليسار")) {
            service.scroll("left")
            return FastPathResult(true, "تم التمرير لليسار.", elapsed(start))
        }
        if (norm in setOf("scroll right", "مرر لليمين", "مرر يمين", "اسحب لليمين")) {
            service.scroll("right")
            return FastPathResult(true, "تم التمرير لليمين.", elapsed(start))
        }

        // 4.5. Quick volume / media controls
        val mediaCmd = when (norm) {
            "volume up", "louder", "ارفع الصوت", "علي الصوت", "زيد الصوت" -> "volume_up"
            "volume down", "quieter", "وطي الصوت", "اخفض الصوت", "نقص الصوت" -> "volume_down"
            "mute", "اكتم الصوت", "كتم الصوت", "صامت" -> "mute"
            "play pause", "pause", "pause music", "وقف الصوت", "ايقاف مؤقت", "تشغيل مؤقت" -> "play_pause"
            "next track", "next song", "الاغنيه التاليه", "المقطع التالي" -> "next"
            "previous track", "previous song", "الاغنيه السابقه", "المقطع السابق" -> "previous"
            else -> null
        }
        if (mediaCmd != null) {
            val res = com.localskydive.agent.tools.AndroidToolBox(context).mediaControl(mediaCmd)
            return FastPathResult(true, res.output, elapsed(start))
        }

        // 5. Search Google Maps directly
        val mapsPrefixes = listOf(
            "search google maps for ", "search maps for ", "find on maps ",
            "ابحث في الخرائط عن ", "ابحث بالخرائط عن ", "دور في الخرائط على ", "خرائط "
        )
        for (prefix in mapsPrefixes) {
            if (lower.startsWith(prefix)) {
                val query = cmd.substring(prefix.length).trim()
                if (query.isNotBlank()) {
                    val uri = Uri.parse("geo:0,0?q=${Uri.encode(query)}")
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage("com.google.android.apps.maps")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(fallback)
                    }
                    return FastPathResult(true, "تم فتح الخرائط والبحث عن: $query", elapsed(start))
                }
            }
        }

        // 6. Search YouTube directly
        val ytPrefixes = listOf(
            "search youtube for ", "youtube ",
            "ابحث في يوتيوب عن ", "ابحث باليوتيوب عن ", "شغل على يوتيوب "
        )
        for (prefix in ytPrefixes) {
            if (lower.startsWith(prefix)) {
                val query = cmd.substring(prefix.length).trim()
                if (query.isNotBlank()) {
                    val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    return FastPathResult(true, "تم البحث في يوتيوب عن: $query", elapsed(start))
                }
            }
        }

        // 6.5. Smart WhatsApp message to phone number
        // Supports BOTH word orders:
        // - "افتح واتساب وارسل للرقم 0500000000 مرحبا"
        // - "افتح واتساب وارسل مرحبا للرقم 0500000000"
        val waKeywords = listOf("واتساب", "واتس", "whatsapp")
        val sendKeywords = listOf("ارسل", "أرسل", "ابعت", "ابعث", "بعت", "send", "message")
        if (waKeywords.any { lower.contains(it) } && sendKeywords.any { lower.contains(it) }) {
            val phoneMatch = Regex("""(\+?\d[\d\s\-]{7,15}\d)""").find(cmd)
            if (phoneMatch != null) {
                val rawDigits = phoneMatch.value.replace(Regex("""[^\d]"""), "")
                val intlPhone = when {
                    rawDigits.startsWith("00") -> rawDigits.drop(2)
                    rawDigits.length == 10 && rawDigits.startsWith("05") -> "966" + rawDigits.drop(1)
                    else -> rawDigits
                }
                val messageText = extractWhatsAppMessage(cmd, phoneMatch.range)
                val encodedText = Uri.encode(messageText)
                val uri = Uri.parse("https://api.whatsapp.com/send?phone=$intlPhone&text=$encodedText")
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage("com.whatsapp")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    context.startActivity(intent)
                } catch (_: Exception) {
                    val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(fallback)
                }
                return FastPathResult(
                    handled = true,
                    message = "تم فتح محادثة واتساب مع $intlPhone وتجهيز الرسالة: \"$messageText\" — جاري الضغط على إرسال...",
                    latencyMs = elapsed(start),
                    continueWithVlm = true,
                    autoTapSendButton = messageText.isNotBlank()
                )
            }
        }

        // 7. Open App by name (supports dialectal Arabic like "افتحلي" and mid-sentence app names like "افتحلي الرسائل في تطبيق انستجرام")
        val openPrefixes = listOf(
            "open ", "launch ", "start ", "go to ",
            "افتحلي ", "افتح لي ", "افتح ", "شغلي ", "شغل لي ", "شغل ", "شغّل ", "فوت على ", "روح على "
        )
        for (prefix in openPrefixes) {
            if (lower.startsWith(prefix)) {
                val target = cmd.substring(prefix.length).trim()
                val isCompound = isCompoundCommand(target) || target.split(" ").size > 2
                val launched = launchAppByName(target)
                if (launched != null) {
                    return FastPathResult(
                        handled = true,
                        message = if (isCompound) "تم فتح $launched — جاري إكمال باقي الأمر..." else "تم فتح $launched",
                        latencyMs = elapsed(start),
                        continueWithVlm = isCompound
                    )
                }
            }
        }

        // 7.5. Mid-sentence app mention — skip when command explicitly targets sandbox/background tools
        val isBackgroundToolRequest = containsExplicitBackgroundTool(lower)
        val mentionedCanonical = if (isBackgroundToolRequest) null else findMentionedCanonicalApp(lower)
        if (mentionedCanonical != null && !TaskLedgerStore.requestsFreshSelection(cmd)) {
            val pkgs = knownPackages[mentionedCanonical].orEmpty()
            val alreadyOpen = pkgs.any { it == service.currentPackageName }
            if (!alreadyOpen) {
                val launched = launchAppByName(mentionedCanonical)
                if (launched != null) {
                    return FastPathResult(
                        handled = true,
                        message = "تم فتح $launched — جاري إكمال الأمر داخله...",
                        latencyMs = elapsed(start),
                        continueWithVlm = true
                    )
                }
            }
        }

        // 8. Type text into focused / editable field
        val typePrefixes = listOf("type ", "write ", "اكتب ")
        for (prefix in typePrefixes) {
            if (lower.startsWith(prefix)) {
                val textToType = cmd.substring(prefix.length).trim()
                if (SafetyGuard.isBlockedPackage(service.currentPackageName, safetyEnabled)) {
                    return FastPathResult(true, "محظور أمنياً: لا يمكن الكتابة التلقائية داخل تطبيقات الدفع/البنوك.", elapsed(start))
                }
                val snap = service.captureScreenSnapshot()
                val handoff = SafetyGuard.detectSensitiveHandoff(snap, safetyEnabled)
                if (handoff != null) {
                    return FastPathResult(
                        true,
                        "توقف أمني: الشاشة الحالية تتطلب إدخالاً يدوياً (${handoff.arabicLabel}).",
                        elapsed(start)
                    )
                }
                val ok = service.typeText(textToType)
                if (ok) {
                    return FastPathResult(true, "تمت كتابة: $textToType", elapsed(start))
                }
            }
        }

        // 9. Tap visible UI element by text (fuzzy Arabic/English match + clickable-ancestor promotion!)
        val tapPrefixes = listOf("tap ", "click ", "press ", "اضغط على ", "إضغط على ", "أضغط على ", "اضغط ", "إضغط ", "أضغط ", "اكبس على ", "اكبس ")
        for (prefix in tapPrefixes) {
            if (lower.startsWith(prefix)) {
                val targetText = cmd.substring(prefix.length).trim()
                if (SafetyGuard.isBlockedPackage(service.currentPackageName, safetyEnabled) ||
                    SafetyGuard.detectSystemDialogHandoff(service.currentPackageName, safetyEnabled) != null ||
                    SafetyGuard.isDangerousTarget(targetText, safetyEnabled)
                ) {
                    return FastPathResult(true, "تم الحظر أمنياً: إجراء دفع أو شاشة صلاحيات/تثبيت حساسة.", elapsed(start))
                }
                val snapshot = service.captureScreenSnapshot()
                val view = ScreenVerifier.SnapshotView(
                    packageName = snapshot.packageName,
                    screenWidth = snapshot.screenWidth,
                    screenHeight = snapshot.screenHeight,
                    displayId = snapshot.displayId,
                    elements = snapshot.elements.map { el ->
                        ScreenVerifier.ElementView(
                            index = el.index,
                            label = el.displayLabel,
                            text = el.text,
                            contentDescription = el.contentDescription,
                            viewId = el.viewId,
                            className = el.className,
                            bounds = ScreenVerifier.BoundsBox(
                                el.bounds.left, el.bounds.top, el.bounds.right, el.bounds.bottom
                            ),
                            clickable = el.clickable,
                            editable = el.editable,
                            scrollable = el.scrollable,
                            isPassword = el.isPassword
                        )
                    }
                )
                val resolved = ScreenVerifier.resolveTarget(view, label = targetText)
                if (resolved != null && resolved.confidence >= 0.65) {
                    val label = resolved.element.effectiveLabel.ifBlank { targetText }
                    if (SafetyGuard.isDangerousTarget(label, safetyEnabled)) {
                        return FastPathResult(true, "تم الحظر أمنياً: العنصر '$label' يخص عملية دفع.", elapsed(start))
                    }
                    service.tapAt(resolved.tapX.toFloat(), resolved.tapY.toFloat())
                    val parentTag = if (resolved.usedAncestorFallback) " (عبر الحاوية القابلة للنقر)" else ""
                    return FastPathResult(true, "تم النقر على: $label$parentTag", elapsed(start))
                }
            }
        }

        // Not matched by deterministic Fast Path -> fall through to Local VLM (Sico-GUI-4B)
        return FastPathResult(false, "", elapsed(start))
    }

    private fun findInstalledAppVersion(lowerCmd: String): String? {
        val pm = context.packageManager
        val canonical = findMentionedCanonicalApp(lowerCmd)
        if (canonical != null) {
            for (pkg in knownPackages[canonical].orEmpty()) {
                try {
                    val pi = pm.getPackageInfo(pkg, 0)
                    val label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                    return "إصدار تطبيق $label: ${pi.versionName} (Build $code)"
                } catch (_: Exception) {
                }
            }
        }
        // Fallback: match any installed launcher app mentioned in the query
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val matched = apps.firstOrNull { ri ->
            val label = ri.loadLabel(pm).toString().lowercase()
            label.length >= 3 && lowerCmd.contains(label)
        }
        if (matched != null) {
            val pkg = matched.activityInfo.packageName
            return try {
                val pi = pm.getPackageInfo(pkg, 0)
                val label = matched.loadLabel(pm).toString()
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                "إصدار تطبيق $label: ${pi.versionName} (Build $code)"
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun containsExplicitBackgroundTool(lowerCmd: String): Boolean {
        val markers = listOf(
            "run_python", "run_linux", "sandbox_export", "delegate_harness",
            "web_search", "fetch_url", "read_document", "list_downloads",
            "بايثون", "ساندبوكس", "sandbox"
        )
        return markers.any { lowerCmd.contains(it) }
    }

    internal fun findMentionedCanonicalApp(lowerCmd: String): String? {
        for ((canonical, aliases) in appAliases) {
            if (aliases.any { alias -> alias.length >= 3 && matchesWholeWordAlias(lowerCmd, alias) }) {
                return canonical
            }
        }
        return null
    }

    private fun matchesWholeWordAlias(text: String, alias: String): Boolean {
        val isArabic = alias.any { it in '\u0600'..'\u06FF' }
        val pattern = if (isArabic) {
            """(?<![\p{L}\p{N}_])(?:و|ف|ب|ل|ك)?(?:ال)?${Regex.escape(alias)}(?![\p{L}\p{N}_])"""
        } else {
            """(?<![\p{L}\p{N}_])${Regex.escape(alias)}(?![\p{L}\p{N}_])"""
        }
        return Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    fun launchAppByName(query: String): String? {
        val q = query.lowercase().trim()
        val pm = context.packageManager

        // Check known aliases first
        for ((canonical, aliases) in appAliases) {
            if (q == canonical || aliases.any { q == it || q.contains(it) }) {
                val pkgs = knownPackages[canonical].orEmpty()
                for (pkg in pkgs) {
                    val launchIntent = pm.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launchIntent)
                        val label = try {
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        } catch (_: Exception) {
                            canonical
                        }
                        return label
                    }
                }
            }
        }

        // Dynamic fallback: search all installed launcher apps
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val matched = apps.firstOrNull { ri ->
            val label = ri.loadLabel(pm).toString().lowercase()
            label == q || label.contains(q)
        }
        if (matched != null) {
            val pkg = matched.activityInfo.packageName
            val launchIntent = pm.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                return matched.loadLabel(pm).toString()
            }
        }
        return null
    }

    private fun extractWhatsAppMessage(cmd: String, phoneRange: IntRange): String {
        val afterPhone = cmd.substring(phoneRange.last + 1).trim()
            .replace(Regex("""^(رسالة|رساله|كلمة|كلمه|نص|saying|message|text)\s+"""), "")
            .trim()
        if (afterPhone.isNotBlank()) return afterPhone

        // Message was placed BEFORE the phone number: e.g. "افتح تطبيق واتساب وارسل مرحبا للرقم 0500000000"
        val beforePhone = cmd.substring(0, phoneRange.first).trim()
        val sendRegex = Regex("""(ارسل|أرسل|ابعت|ابعث|بعت|send|message)\s+(.+)""", RegexOption.IGNORE_CASE)
        val match = sendRegex.find(beforePhone)
        val candidate = match?.groupValues?.getOrNull(2).orEmpty()
            .replace(Regex("""\s*(إلى|الى|لرقم|للرقم|الرقم|رقم|to|number|for)\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(رسالة|رساله|كلمة|كلمه|نص)\s+"""), "")
            .trim()
        return candidate
    }

    private fun isCompoundCommand(text: String): Boolean {
        val l = text.lowercase()
        val connectors = listOf(
            " و", " ثم ", " وبعدين ", " بعدين ", " وارسل", " وأرسل", " وابحث", " واكتب", " واضغط",
            " and ", " then ", " send ", " search ", " type ", " tap ", " click ", " message "
        )
        return connectors.any { l.contains(it) }
    }

    // ===== Freedive Phase 3 — Manual Chained Commands (0 tokens, offline) =====

    private suspend fun runManualChain(
        steps: List<ManualStep>,
        service: SkydiveAccessibilityService,
        safetyEnabled: Boolean,
        start: Long
    ): FastPathResult {
        val appCtx = context.applicationContext
        val first = service.captureScreenSnapshot()
        val startPkg = first.packageName
        val startWin = first.windowGeneration
        val done = mutableListOf<String>()
        var snapshot = first
        for ((idx, step) in steps.withIndex()) {
            if (SafetyGuard.isCancelled()) {
                return FastPathResult(
                    handled = true,
                    message = "🛑 Manual mode cancelled.\n" + manualSummary(done),
                    latencyMs = elapsed(start),
                    badge = "✋ Manual · ${elapsed(start)}ms"
                )
            }
            ManualSafetyGate.blockedReason(snapshot, step, safetyEnabled)?.let { reason ->
                return manualChainBlocked(steps, idx, reason, done, start)
            }
            val stop = ManualCommandParser.chainStopReason(startPkg, startWin, snapshot.packageName, snapshot.windowGeneration)
            if (stop != ManualChainStop.NONE) {
                return manualChainStopped(steps, idx, stop, startPkg, snapshot.packageName, done, start)
            }
            when (val result = executeManualStep(appCtx, service, snapshot, step, safetyEnabled)) {
                is ManualStepOutcome.Done -> done.add("${idx + 1}. ${result.message}")
                is ManualStepOutcome.Failed -> return FastPathResult(
                    handled = true,
                    message = "⚠️ Step ${idx + 1}/${steps.size} failed (${step.describe()}): ${result.message}\n" + manualSummary(done),
                    latencyMs = elapsed(start),
                    badge = "✋ Manual · ${elapsed(start)}ms"
                )
                is ManualStepOutcome.Blocked -> return manualChainBlocked(steps, idx, result.reason, done, start)
            }
            if (idx < steps.lastIndex) {
                delay(540L)
                snapshot = service.captureScreenSnapshot()
            }
        }
        return FastPathResult(
            handled = true,
            message = "✋ Manual mode (${steps.size} step(s) · 0 tokens):\n" + manualSummary(done),
            latencyMs = elapsed(start),
            badge = "✋ Manual · ${elapsed(start)}ms"
        )
    }

    private fun manualSummary(done: List<String>): String =
        if (done.isEmpty()) "No steps were executed." else done.joinToString("\n")

    private fun manualChainBlocked(
        steps: List<ManualStep>,
        idx: Int,
        reason: String,
        done: List<String>,
        start: Long
    ): FastPathResult {
        AgentOrchestrator.logEvent(
            "🛡️ [Manual] Blocked at step ${idx + 1}/${steps.size} (${steps[idx].describe()}): $reason — no action performed"
        )
        return FastPathResult(
            handled = true,
            message = "🛡️ Step ${idx + 1}/${steps.size} (${steps[idx].describe()}) blocked by safety guard: $reason\nNo action performed.\n" + manualSummary(done),
            latencyMs = elapsed(start),
            badge = "🛡️ Manual · Blocked · ${elapsed(start)}ms"
        )
    }

    private fun manualChainStopped(
        steps: List<ManualStep>,
        idx: Int,
        stop: ManualChainStop,
        startPkg: String,
        currentPkg: String,
        done: List<String>,
        start: Long
    ): FastPathResult {
        val why = when (stop) {
            ManualChainStop.APP_CHANGED -> "App changed ($startPkg → $currentPkg)"
            ManualChainStop.WINDOW_CHANGED -> "Active window changed"
            ManualChainStop.NONE -> ""
        }
        return FastPathResult(
            handled = true,
            message = "⛔ Chain stopped at step ${idx + 1}/${steps.size}: $why.\n" + manualSummary(done),
            latencyMs = elapsed(start),
            badge = "✋ Manual · Stopped · ${elapsed(start)}ms"
        )
    }

    private sealed class ManualStepOutcome {
        data class Done(val message: String) : ManualStepOutcome()
        data class Failed(val message: String) : ManualStepOutcome()
        data class Blocked(val reason: String) : ManualStepOutcome()
    }

    private suspend fun executeManualStep(
        appCtx: Context,
        service: SkydiveAccessibilityService,
        snapshot: ScreenSnapshot,
        step: ManualStep,
        safetyEnabled: Boolean
    ): ManualStepOutcome {
        return when (step.kind) {
            ManualStepKind.TAP -> {
                val el = manualFindTarget(snapshot, step.label)
                if (el == null) {
                    ManualStepOutcome.Failed("Could not find element \"${step.label}\" on screen")
                } else {
                    val target = snapshot.findClickableTarget(el)
                    ManualSafetyGate.blockedReason(snapshot, step, safetyEnabled, target.displayLabel)?.let {
                        return ManualStepOutcome.Blocked(it)
                    }
                    val ok = service.tapAt(target.tapCenterX.toFloat(), target.tapCenterY.toFloat())
                    if (ok) ManualStepOutcome.Done("Tap \"${step.label}\" (${target.bestLogLabel.take(30)})")
                    else ManualStepOutcome.Failed("Could not tap \"${step.label}\"")
                }
            }
            ManualStepKind.TYPE -> {
                val fields = snapshot.elements.filter { it.editable && !it.isPassword }
                val field = when {
                    step.label.isBlank() -> fields.firstOrNull { it.isFocused } ?: fields.firstOrNull()
                    else -> fields.firstOrNull {
                        it.displayLabel.isNotBlank() && (
                            it.displayLabel.contains(step.label, ignoreCase = true) ||
                                step.label.contains(it.displayLabel, ignoreCase = true)
                            )
                    } ?: fields.firstOrNull { it.text.contains(step.label, ignoreCase = true) }
                        ?: snapshot.findBestMatch(step.label)?.takeIf { it.editable && !it.isPassword }
                }
                if (field == null) {
                    ManualStepOutcome.Failed("Could not find text field \"${step.label}\"")
                } else {
                    ManualSafetyGate.blockedReason(snapshot, step, safetyEnabled, field.displayLabel)?.let {
                        return ManualStepOutcome.Blocked(it)
                    }
                    if (!field.isFocused) {
                        service.tapAt(field.tapCenterX.toFloat(), field.tapCenterY.toFloat())
                        delay(320L)
                    }
                    val ok = service.typeText(step.text)
                    if (ok) ManualStepOutcome.Done("Type \"${step.text}\" into \"${step.label.ifBlank { field.bestLogLabel.take(24) }}\"")
                    else ManualStepOutcome.Failed("Could not type into \"${step.label.ifBlank { field.bestLogLabel.take(24) }}\"")
                }
            }
            ManualStepKind.POINT -> {
                val el = manualFindTarget(snapshot, step.label)
                if (el == null) {
                    ManualStepOutcome.Failed("Could not find \"${step.label}\" to point to")
                } else {
                    ManualSafetyGate.blockedReason(snapshot, step, safetyEnabled, el.displayLabel)?.let {
                        return ManualStepOutcome.Blocked(it)
                    }
                    PointerOverlay.show(appCtx, el.effectiveBounds, step.label, 4000L)
                    ManualStepOutcome.Done("Point to \"${step.label}\" (${el.bestLogLabel.take(30)})")
                }
            }
            ManualStepKind.SCROLL_UNTIL -> scrollUntilManual(appCtx, service, snapshot, step, safetyEnabled)
        }
    }

    private suspend fun scrollUntilManual(
        appCtx: Context,
        service: SkydiveAccessibilityService,
        first: ScreenSnapshot,
        step: ManualStep,
        safetyEnabled: Boolean
    ): ManualStepOutcome {
        var snapshot = first
        val startPkg = first.packageName
        val startWin = first.windowGeneration
        for (attempt in 0..MANUAL_MAX_SCROLLS) {
            val hit = manualFindTarget(snapshot, step.label)
            if (hit != null) {
                ManualSafetyGate.blockedReason(snapshot, step, safetyEnabled, hit.displayLabel)?.let {
                    return ManualStepOutcome.Blocked(it)
                }
                PointerOverlay.show(appCtx, hit.effectiveBounds, step.label, 4000L)
                return ManualStepOutcome.Done("Scrolled ${step.direction} until \"${step.label}\"" +
                    " (found ${hit.bestLogLabel.take(30)} after $attempt scroll(s))")
            }
            if (attempt == MANUAL_MAX_SCROLLS) break
            ManualSafetyGate.blockedReason(snapshot, step, safetyEnabled)?.let {
                return ManualStepOutcome.Blocked(it)
            }
            service.scroll(step.direction, distanceFraction = 0.42f, durationMs = 420L)
            delay(520L)
            val next = service.captureScreenSnapshot()
            when (ManualCommandParser.chainStopReason(startPkg, startWin, next.packageName, next.windowGeneration)) {
                ManualChainStop.APP_CHANGED -> return ManualStepOutcome.Failed("App changed while scrolling to \"${step.label}\"")
                ManualChainStop.WINDOW_CHANGED -> return ManualStepOutcome.Failed("Window changed while scrolling to \"${step.label}\"")
                ManualChainStop.NONE -> {}
            }
            snapshot = next
        }
        return ManualStepOutcome.Failed("\"${step.label}\" did not appear after $MANUAL_MAX_SCROLLS scrolls")
    }

    private fun manualFindTarget(snapshot: ScreenSnapshot, label: String): UiElement? {
        if (label.isBlank()) return null
        snapshot.findBestMatch(label)?.let { return it }
        val q = label.trim().lowercase()
        return snapshot.elements.firstOrNull {
            !it.isPassword && it.displayLabel.isNotBlank() &&
                (it.displayLabel.trim().lowercase().contains(q) || q.contains(it.displayLabel.trim().lowercase()))
        }
    }

    private fun elapsed(start: Long): Long = System.currentTimeMillis() - start

    companion object {
        private const val MANUAL_MAX_SCROLLS = 8
    }
}
