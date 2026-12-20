package com.localskydive.agent.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import androidx.core.content.ContextCompat
import com.localskydive.agent.MainActivity
import com.localskydive.agent.overlay.FloatingOverlayService

/**
 * Freedive Phase 1 — جلسة المساعد الرقمي الافتراضي.
 *
 * عند تفعيل إيماءة المساعد (Home long-press / power-button gesture) تُفتح جلسة
 * بلا واجهة خاصة، تُخفي نفسها فوراً وتفتح الشريط العائم (FloatingOverlayService)
 * فوق التطبيق الحالي. إن لم تكن صلاحية الظهور فوق التطبيقات مفعّلة تُفتح شاشة
 * التطبيق الرئيسية لتوضيح الصلاحية المطلوبة.
 */
class SkydiveVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = SkydiveAssistantSession(this)
}

private class SkydiveAssistantSession(ctx: Context) : VoiceInteractionSession(ctx) {

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        try {
            if (FloatingOverlayService.isOverlayPermissionGranted(context)) {
                val intent = Intent(context, FloatingOverlayService::class.java)
                ContextCompat.startForegroundService(context, intent)
            } else {
                startAssistantActivity(mainIntent())
            }
        } catch (_: RuntimeException) {
            try {
                startAssistantActivity(mainIntent())
            } catch (_: RuntimeException) {
                // لا شيء إضافي — الجلسة تُغلق أدناه دائماً.
            }
        } finally {
            hide()
        }
    }

    private fun mainIntent(): Intent = Intent(context, MainActivity::class.java).addFlags(
        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    )
}
