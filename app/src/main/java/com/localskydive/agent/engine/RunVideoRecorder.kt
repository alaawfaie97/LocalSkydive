package com.localskydive.agent.engine

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import java.io.File

/**
 * بطاقة t_c367c780 — تحكم تسجيل الشاشة مع التشغيلة (MediaProjection · يبدأ فقط بعد موافقة صريحة).
 *
 * - «موافقة مرة لكل جلسة»: [arm] يُستدعى من Activity بعد `createScreenCaptureIntent()` بنجاح؛ يحفظ
 *   الموافقة (تُستهلك مرة واحدة عند `getMediaProjection`) ويشغّل [RunVideoService] كخدمة أمامية
 *   (نوع mediaProjection) تبقى مسلّحة حتى [disarm] أو قتل العملية.
 * - عند بدء التشغيلة: [RunTrace.begin] يستدعي [onRunStart] فيبدأ التسجيل تلقائياً إلى
 *   `runs/<runId>/screen.mp4` على نفس الـMediaProjection (بلا طلب موافقة جديد).
 * - عند انتهاء التشغيلة: [RunTrace.finish] يستدعي [onRunStop] فيتوقف التسجيل ويُصان الملف.
 * - أي فشل/رفض: يكمل الأثر باللقطات + الـtimeline فقط ولا يتأثر الوكيل.
 */
object RunVideoRecorder {

    data class Consent(val resultCode: Int, val data: Intent)

    private val lock = Any()
    private var consent: Consent? = null

    @Volatile
    private var armed = false

    @Volatile
    private var recording = false

    @Volatile
    private var lastStatus = "off"

    @Volatile
    private var lastError = ""

    /** هل الخدمة مسلّحة الآن (موافقة محفوظة + جاهز للبدء مع التشغيلة القادمة)؟ */
    fun isArmed(): Boolean = armed

    fun isRecording(): Boolean = recording

    fun lastError(): String = lastError

    /** حالة مختصرة تُكتب في `run_meta.json` (off · armed · recording · error …). */
    fun statusSummary(): String = when {
        recording -> "recording"
        armed -> "armed"
        lastStatus.isNotBlank() -> lastStatus
        else -> "off"
    }

    /**
     * بعد موافقة MediaProjection من Activity: يخزّن الموافقة ويشغّل خدمة التسجيل الأمامية.
     * يرجع false إن رُفضت الموافقة أو تعذّر بدء الخدمة.
     */
    fun arm(context: Context, resultCode: Int, data: Intent?): Boolean {
        if (resultCode != Activity.RESULT_OK || data == null) return false
        val app = context.applicationContext
        synchronized(lock) {
            consent = Consent(resultCode, data)
        }
        lastError = ""
        return try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, RunVideoService::class.java).setAction(RunVideoService.ACTION_ARM)
            )
            // تسليح تفاؤلي: الخدمة تؤكّده أو تُرجعه false عند فشل getMediaProjection.
            armed = true
            lastStatus = "arming"
            true
        } catch (t: Throwable) {
            synchronized(lock) { consent = null }
            armed = false
            lastError = t.message ?: "startForegroundService failed"
            lastStatus = "error"
            false
        }
    }

    /** إلغاء التسليح وإيقاف الخدمة/التسجيل (زر الواجهة). */
    fun disarm(context: Context) {
        val app = context.applicationContext
        try {
            app.startService(
                Intent(app, RunVideoService::class.java).setAction(RunVideoService.ACTION_DISARM)
            )
        } catch (_: Throwable) {
        }
        armed = false
        recording = false
        lastStatus = "off"
    }

    /**
     * بدء تسجيل التشغيلة إلى [outFile] إن كانت الخدمة مسلّحة. يرجع true إن أُرسل الطلب للخدمة.
     * بلا تسليح/عند الفشل: يكمل الأثر باللقطات فقط.
     */
    fun onRunStart(context: Context, outFile: File): Boolean {
        if (!armed) return false
        val app = context.applicationContext
        return try {
            app.startService(
                Intent(app, RunVideoService::class.java)
                    .setAction(RunVideoService.ACTION_START_RECORD)
                    .putExtra(RunVideoService.EXTRA_OUT, outFile.absolutePath)
            )
            true
        } catch (t: Throwable) {
            lastError = t.message ?: "start record failed"
            false
        }
    }

    /** إيقاف تسجيل التشغيلة الحالية (مع إبقاء التسليح جاهزاً للتشغيلة التالية). */
    fun onRunStop() {
        RunVideoService.requestStopRecord()
    }

    /** حارس الامتلاء: لو المساحة الحرة < 1GB يتوقف التسجيل فوراً ويكمل الـtimeline فقط. */
    fun onStorageLow() {
        RunVideoService.requestStopRecord()
    }

    internal fun consumeConsent(): Consent? = synchronized(lock) {
        val c = consent
        consent = null
        c
    }

    internal fun updateState(armedNow: Boolean, recordingNow: Boolean, status: String, error: String = "") {
        armed = armedNow
        recording = recordingNow
        if (status.isNotBlank()) lastStatus = status
        if (error.isNotBlank()) lastError = error
    }
}
