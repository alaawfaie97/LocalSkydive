package com.localskydive.agent.engine

import com.localskydive.agent.accessibility.ScreenSnapshot
import com.localskydive.agent.safety.SafetyGuard

/**
 * Freedive Phase 3 (مراجعة نهائية) — بوابة أمان الوضع اليدوي المتسلسل.
 *
 * الوضع اليدوي ينفّذ النقر/الكتابة/التمرير محلياً بلا موديل، لذلك يجب أن يمرّ بنفس
 * حراس [SafetyGuard] قبل أي إجراء: حظر تطبيقات البنوك/الدفع/المحافظ · نوافذ النظام
 * (صلاحيات/مثبّت) · شاشات الإدخال الحسّاسة (كلمة مرور/OTP/CAPTCHA) · أهداف
 * الدفع/الحذف/التثبيت الخطيرة في تسمية الخطوة أو في تسمية العنصر الهدف.
 *
 * Kotlin خالص قابل للاختبار على JVM. يعيد سبباً عربياً واضحاً عند الحجب أو null للسماح.
 */
object ManualSafetyGate {

    fun blockedReason(
        snapshot: ScreenSnapshot,
        step: ManualStep,
        safetyEnabled: Boolean,
        targetLabel: String? = null
    ): String? {
        if (!safetyEnabled) return null
        val pkg = snapshot.packageName
        if (SafetyGuard.isBlockedPackage(pkg, enabled = true)) {
            return "التطبيق الحالي ($pkg) محظور أمنياً (بنك/دفع/محفظة/مصادقة)"
        }
        SafetyGuard.detectSystemDialogHandoff(pkg, enabled = true)?.let { reason ->
            return "نافذة نظام حساسة (${reason.arabicLabel}) تتطلب تدخلك اليدوي"
        }
        SafetyGuard.detectSensitiveHandoff(snapshot, enabled = true)?.let { reason ->
            return "الشاشة الحالية تتطلب إدخالاً يدوياً (${reason.arabicLabel})"
        }
        if (SafetyGuard.isDangerousTarget(step.label, enabled = true)) {
            return "الخطوة «${step.label}» تستهدف إجراءً خطيراً (دفع/تحويل/حذف/تثبيت)"
        }
        val target = targetLabel?.trim().orEmpty()
        if (target.isNotEmpty() && SafetyGuard.isDangerousTarget(target, enabled = true)) {
            return "العنصر المستهدف «$target» يخص إجراءً خطيراً (دفع/تحويل/حذف/تثبيت)"
        }
        return null
    }
}
