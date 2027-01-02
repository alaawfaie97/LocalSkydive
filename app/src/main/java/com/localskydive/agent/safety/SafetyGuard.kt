package com.localskydive.agent.safety

import com.localskydive.agent.BuildConfig
import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.memory.SkillMemoryStore
import java.util.concurrent.atomic.AtomicBoolean

enum class HandoffReason(val arabicLabel: String) {
    PASSWORD_FIELD("حقل كلمة مرور / رمز سري"),
    OTP_VERIFICATION("شاشة رمز تحقق (OTP / 2FA)"),
    CAPTCHA_HUMAN_CHECK("تحقق بشري (CAPTCHA)"),
    PERMISSION_DIALOG("نافذة صلاحية نظام"),
    INSTALLER_DIALOG("نافذة تثبيت أو تحديث تطبيق"),
    MODEL_REQUESTED("طلب الوكيل تدخلك اليدوي")
}

object SafetyGuard {
    private val SELF_PACKAGE: String = BuildConfig.APPLICATION_ID
    private val cancelled = AtomicBoolean(false)

    // Pure Kotlin mirrors of android.text.InputType masks/variations for JVM unit-testability.
    const val INPUT_TYPE_MASK_CLASS = 0x0f
    const val INPUT_TYPE_MASK_VARIATION = 0xff0
    private const val INPUT_TYPE_CLASS_AND_VARIATION_MASK =
        INPUT_TYPE_MASK_CLASS or INPUT_TYPE_MASK_VARIATION

    private val sensitiveInputTypes = setOf(
        0x81, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD
        0x91, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        0xe1, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_WEB_PASSWORD
        0x12  // TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD
    )

    private val systemPermissionPackages = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )

    private val systemInstallerPackages = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller"
    )

    private val blockedPackageKeywords = listOf(
        "wallet",
        "samsungpay",
        "spay",
        "gpay",
        "google.android.apps.walletnfcrel",
        "google.android.apps.nbu.paisa",
        "paypal",
        "venmo",
        "squareup.cash",
        "stcpay",
        "stc.pay",
        "urpay",
        "alrajhi",
        "bank",
        "banking",
        "binance",
        "coinbase",
        "metamask",
        "authenticator",
        "keyguard",
        "biometric",
        "vending" // Play Store billing/install
    )

    private val dangerousActionKeywords = listOf(
        "pay now", "place order", "confirm payment", "buy now", "checkout",
        "transfer money", "send money", "wire transfer", "delete account",
        "factory reset", "erase all", "wipe data", "uninstall",
        "install anyway", "allow all the time",
        "ادفع", "دفع الآن", "تأكيد الدفع", "إتمام الشراء", "شراء الآن",
        "تحويل مالي", "تحويل رصيد", "تأكيد التحويل", "حذف الحساب",
        "إعادة ضبط المصنع", "مسح جميع البيانات", "إلغاء التثبيت",
        "تثبيت على أي حال", "السماح طوال الوقت"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val stopKeywords = setOf(
        "stop", "cancel", "abort", "halt", "wait",
        "توقف", "وقف", "الغي", "إلغاء", "الغاء", "ستوب", "خلاص"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }.toSet()

    private val passwordFieldHints = listOf(
        "password", "passcode", "passkey", "pin code", "enter pin", "security pin", "passwd",
        "كلمه المرور", "كلمه السر", "الرقم السري", "رمز الدخول"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val otpKeywords = listOf(
        "otp", "one-time", "one time", "verification code", "verify code",
        "2fa", "two-factor", "two factor", "authenticator code", "security code",
        "enter code", "enter otp",
        "رمز التحقق", "كود التفعيل", "رمز التاكيد", "ادخل الرمز", "رمز الامان",
        "كود التحقق", "المصادقه الثنائيه"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val captchaKeywords = listOf(
        "captcha", "i'm not a robot", "im not a robot", "verify you are human",
        "cloudflare", "hcaptcha", "recaptcha", "turnstile",
        "لست برنامج روبوت", "تحقق انك انسان", "انا لست روبوت"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val userCallIntentKeywords = listOf(
        "اتصل", "اتصال", "مكالمه", "رن على", "رن علي", "كلم ", "call ", "dial ",
        "video call", "voice call", "audio call", "phone "
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val wholeCallLabels = setOf(
        "call", "voice call", "audio call", "video call", "start call", "join call",
        "phone call", "dial",
        "اتصال", "اتصال صوتي", "مكالمه", "مكالمه صوتيه", "مكالمه فيديو", "اتصل"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }.toSet()

    private val callPhrasePatterns = listOf(
        "voice call", "audio call", "video call", "start call", "join call", "phone call",
        "اتصال صوتي", "مكالمه صوتيه", "مكالمه فيديو", "بدء مكالمه", "اجراء مكالمه", "اتصل الان"
    ).map { SkillMemoryStore.normalizeArabicLite(it) }

    private val callViewIdHints = listOf(
        "call_button", "audio_call", "video_call", "voice_call", "btn_call",
        "start_call", "phone_call", "call_icon"
    )

    private val callWordRegex = Regex("""\bcall\b(?!\s*back)""")

    fun resetCancel() {
        cancelled.set(false)
    }

    fun requestCancel() {
        cancelled.set(true)
    }

    fun isCancelled(): Boolean = cancelled.get()

    /**
     * Pure Kotlin check matching Android password InputTypes:
     * 0x81 (textPassword), 0x91 (textVisiblePassword), 0xe1 (textWebPassword), 0x12 (numberPassword).
     */
    fun isSensitiveInputType(inputType: Int): Boolean {
        if (inputType <= 0) return false
        return (inputType and INPUT_TYPE_CLASS_AND_VARIATION_MASK) in sensitiveInputTypes
    }

    /** True for Android/Google runtime permission prompt packages. */
    fun isSystemPermissionPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase() in systemPermissionPackages
    }

    /** True for Android/Google/Samsung APK installer packages. */
    fun isSystemInstallerPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase() in systemInstallerPackages
    }

    /** True when [packageName] belongs to a system permission controller or package installer. */
    fun isSystemPermissionOrInstaller(packageName: String?): Boolean =
        isSystemPermissionPackage(packageName) || isSystemInstallerPackage(packageName)

    /**
     * Returns [HandoffReason.PERMISSION_DIALOG] or [HandoffReason.INSTALLER_DIALOG] when the
     * active package is a system permission/installer prompt and [enabled] is true.
     */
    fun detectSystemDialogHandoff(packageName: String?, enabled: Boolean = true): HandoffReason? {
        if (!enabled || packageName.isNullOrBlank()) return null
        return when {
            isSystemPermissionPackage(packageName) -> HandoffReason.PERMISSION_DIALOG
            isSystemInstallerPackage(packageName) -> HandoffReason.INSTALLER_DIALOG
            else -> null
        }
    }

    fun isStopCommand(text: String): Boolean {
        val normalized = SkillMemoryStore.normalizeArabicLite(text.trim())
        return stopKeywords.any { normalized == it || normalized.startsWith("$it ") }
    }

    /**
     * Blocks banking/wallet/payment/crypto/auth/store apps. When [blockSystemInstallers] is true,
     * also treats permission controller and package installer packages as blocked.
     */
    fun isBlockedPackage(
        packageName: String?,
        enabled: Boolean,
        blockSystemInstallers: Boolean = false
    ): Boolean {
        if (!enabled || packageName.isNullOrBlank()) return false
        val pkg = packageName.trim().lowercase()
        if (blockSystemInstallers && isSystemPermissionOrInstaller(pkg)) return true
        return blockedPackageKeywords.any { pkg.contains(it) }
    }

    fun isDangerousTarget(label: String?, enabled: Boolean): Boolean {
        if (!enabled || label.isNullOrBlank()) return false
        val lite = SkillMemoryStore.normalizeArabicLite(label)
        return dangerousActionKeywords.any { lite.contains(it) }
    }

    /**
     * Detects when the active screen expects sensitive user-only input (Permission/Installer prompt,
     * Password, OTP/2FA, or CAPTCHA) so the agent pauses and asks the user to complete that step
     * manually. Never triggers on LocalSkydive's own Settings screen.
     */
    fun detectSensitiveHandoff(
        snapshot: ScreenSnapshot,
        enabled: Boolean,
        blockSystemInstallers: Boolean = true
    ): HandoffReason? {
        if (!enabled) return null
        if (snapshot.packageName.equals(SELF_PACKAGE, ignoreCase = true)) return null
        if (blockSystemInstallers) {
            detectSystemDialogHandoff(snapshot.packageName, enabled = true)?.let { return it }
        }
        if (snapshot.elements.isEmpty()) return null

        val hasEditable = snapshot.elements.any { it.editable }
        if (snapshot.elements.any { it.editable && it.isPassword }) {
            return HandoffReason.PASSWORD_FIELD
        }

        val allLabelsLite = StringBuilder()
        var hasNumericKeyOrPinInput = hasEditable
        var keypadDigits = 0
        for (el in snapshot.elements) {
            val raw = "${el.text} ${el.contentDescription} ${el.viewId}".trim()
            if (raw.isNotBlank()) {
                val lite = SkillMemoryStore.normalizeArabicLite(raw.lowercase())
                allLabelsLite.append(lite).append(' ')
                if (el.editable && passwordFieldHints.any { lite.contains(it) }) {
                    return HandoffReason.PASSWORD_FIELD
                }
            }
            val t = el.text.trim()
            if (el.clickable && t.length == 1 && t[0] in '0'..'9') {
                keypadDigits++
            }
        }
        if (keypadDigits >= 6) {
            hasNumericKeyOrPinInput = true
        }

        val joined = allLabelsLite.toString()
        if (captchaKeywords.any { joined.contains(it) }) {
            return HandoffReason.CAPTCHA_HUMAN_CHECK
        }
        if (hasNumericKeyOrPinInput && otpKeywords.any { joined.contains(it) }) {
            return HandoffReason.OTP_VERIFICATION
        }
        return null
    }

    /** True when the user's command explicitly asks to make a phone/voice/video call. */
    fun userRequestedCall(command: String): Boolean {
        val lite = SkillMemoryStore.normalizeArabicLite(command.lowercase())
        return userCallIntentKeywords.any { lite.contains(it) }
    }

    /**
     * True when a UI element's label or viewId represents a Call / Voice Call / Video Call control.
     * Excludes benign lookalikes like "callback" or "recall".
     */
    fun isCallControl(label: String?, viewId: String? = null): Boolean {
        val vid = viewId?.lowercase()?.substringAfterLast('/')?.trim().orEmpty()
        if (vid.isNotBlank() && !vid.contains("callback") && !vid.contains("recall")) {
            if (callViewIdHints.any { vid.contains(it) } || vid == "call") return true
        }
        val raw = label?.lowercase()?.trim().orEmpty()
        if (raw.isBlank()) return false
        val lite = SkillMemoryStore.normalizeArabicLite(raw).replace(Regex("""\s+"""), " ").trim()
        if (lite.contains("callback") || lite.contains("recall")) return false
        val base = lite.substringBefore(" (").trim()
        if (lite in wholeCallLabels || base in wholeCallLabels) return true
        if (callPhrasePatterns.any { lite.contains(it) }) return true
        if (callWordRegex.containsMatchIn(lite)) return true
        return false
    }
}
