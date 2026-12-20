package com.localskydive.agent.localtools

import java.time.Instant

/**
 * إجابة اختصار تحديد النص (ACTION_PROCESS_TEXT) — منطق نقي قابل للاختبار بدون أندرويد.
 *
 * ترتيب المحاولات (كما في Freedive's SelectionActivity):
 * 1) تحويل وحدة من كمية واحدة ("5 km" / "100 °F").
 * 2) حساب رياضي ("12 × 4" / "20% من 50").
 * 3) تحويل موعد بين مدينتين ("15:00 الرياض إلى لندن").
 */
object LocalSelectionAnswer {

    const val MAX_TEXT_LENGTH = 120

    // Intent constants inlined so unit tests on the JVM don't touch android.jar stubs.
    const val ACTION_PROCESS_TEXT = "android.intent.action.PROCESS_TEXT"
    const val MIME_TEXT_PLAIN = "text/plain"
    const val FLAG_GRANT_READ_URI_PERMISSION = 0x00000001
    const val FLAG_GRANT_WRITE_URI_PERMISSION = 0x00000002
    const val FLAG_GRANT_PERSISTABLE_URI_PERMISSION = 0x00000040
    const val FLAG_GRANT_PREFIX_URI_PERMISSION = 0x00000080
    const val FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY = 0x00100000
    const val REJECTED_FLAGS = FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION or
        FLAG_GRANT_PERSISTABLE_URI_PERMISSION or FLAG_GRANT_PREFIX_URI_PERMISSION or
        FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY

    /** التحقق الصارم من أن Intent قادم فعلاً من قائمة تحديد النص (بدون بيانات/روابط غريبة). */
    fun isValidProcessTextRequest(
        action: String?,
        type: String?,
        hasData: Boolean,
        hasClipData: Boolean,
        hasSelector: Boolean,
        flags: Int
    ): Boolean {
        if (action != ACTION_PROCESS_TEXT) return false
        if (type != MIME_TEXT_PLAIN) return false
        if (hasData || hasClipData || hasSelector) return false
        if (flags and REJECTED_FLAGS != 0) return false
        return true
    }

    /** يعيد إجابة للنص المحدد أو null إن لم يكن حساباً/تحويلاً/موعداً واضحاً. */
    fun answerForSelection(text: String, instant: Instant = Instant.now()): String? {
        if (text.length !in 1..MAX_TEXT_LENGTH) return null
        if (text.any { it.isISOControl() }) return null
        val trimmed = text.trim(' ')
        if (trimmed.isEmpty() || trimmed.length > MAX_TEXT_LENGTH) return null
        return LocalUnitConverter.convertSelectedUnits(trimmed)
            ?: LocalMathEngine.calculate(trimmed)
            ?: LocalWorldClock.meetingsOnly(trimmed, instant)
    }
}
