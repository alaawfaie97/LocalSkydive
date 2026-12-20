package com.localskydive.agent.assistant

import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession

/**
 * Freedive Phase 1 — خدمة المساعد الرقمي الافتراضي (Default Assistant).
 *
 * تُسجَّل في المانيفست بصلاحية BIND_VOICE_INTERACTION وملف @xml/skydive_assistant.
 * لا تطلب أي Assist data/screenshot من النظام — عند إيماءة المساعد تفتح الجلسة
 * الشريط العائم الخاص بنا (FloatingOverlayService) فوق التطبيق الحالي.
 */
class SkydiveVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        setDisabledShowContext(
            VoiceInteractionSession.SHOW_WITH_SCREENSHOT or VoiceInteractionSession.SHOW_WITH_ASSIST
        )
    }
}
