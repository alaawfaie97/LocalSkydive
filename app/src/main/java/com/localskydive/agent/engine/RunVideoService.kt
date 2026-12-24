package com.localskydive.agent.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import com.localskydive.agent.R
import java.io.File

/**
 * بطاقة t_c367c780 — خدمة أمامية لنوع `mediaProjection` تسجّل شاشة الجهاز إلى MP4 أثناء التشغيلة.
 *
 * تُشغَّل فقط بعد موافقة MediaProjection الصريحة من Activity ([RunVideoRecorder.arm])، وتبقى
 * مسلّحة (إشعار دائم «جاهز») حتى [ACTION_DISARM] أو إيقاف النظام للمشروع (فيُشترط طلب موافقة جديدة).
 * عند ACTION_START_RECORD تُنشأ VirtualDisplay + MediaRecorder إلى `runs/<runId>/screen.mp4` بنفس
 * الـMediaProjection المحفوظ (موافقة واحدة لكل جلسة)، وعند ACTION_STOP_RECORD يتوقف التسجيل ويُصان
 * الملف. أي فشل يُبقي الخدمة بلا تسجيل ويكمل الوكيل أثره باللقطات فقط.
 */
class RunVideoService : Service() {

    companion object {
        const val ACTION_ARM = "com.localskydive.agent.runvideo.ARM"
        const val ACTION_DISARM = "com.localskydive.agent.runvideo.DISARM"
        const val ACTION_START_RECORD = "com.localskydive.agent.runvideo.START_RECORD"
        const val ACTION_STOP_RECORD = "com.localskydive.agent.runvideo.STOP_RECORD"
        const val ACTION_STOP_FROM_NOTIFICATION = "com.localskydive.agent.runvideo.STOP_FROM_NOTIF"
        const val EXTRA_OUT = "out"

        private const val CHANNEL = "skydive_run_video"
        private const val NOTIFICATION_ID = 1009

        /** أقصى عرض للفيديو (يحافظ على حجم معقول + يمنع مشاكل أبعاد H.264 على بعض الأجهزة). */
        private const val MAX_WIDTH = 720
        private const val FRAME_RATE = 24
        private const val BIT_RATE = 2_000_000

        @Volatile
        private var instance: RunVideoService? = null

        /** طلب إيقاف التسجيل من أي خيط (يُنفَّذ على الخيط الرئيسي للخدمة). */
        fun requestStopRecord() {
            val svc = instance
            if (svc != null) {
                svc.main.post { svc.stopRecording() }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var outputPath: String? = null
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ARM -> {
                ensureForeground()
                if (ensureProjection()) {
                    RunVideoRecorder.updateState(true, false, "armed")
                    updateNotification(getString(R.string.run_trace_notification_idle))
                } else {
                    disarmAndStop()
                }
            }
            ACTION_START_RECORD -> {
                ensureForeground()
                val path = intent.getStringExtra(EXTRA_OUT)
                if (path.isNullOrBlank()) {
                    RunVideoRecorder.updateState(projection != null, false, if (projection != null) "armed" else "off")
                } else {
                    startRecording(path)
                }
            }
            ACTION_STOP_RECORD -> {
                stopRecording()
                if (projection != null) {
                    updateNotification(getString(R.string.run_trace_notification_idle))
                } else {
                    disarmAndStop()
                }
            }
            ACTION_DISARM, ACTION_STOP_FROM_NOTIFICATION -> disarmAndStop()
            else -> {
                // أعاد النظام إنشاء الخدمة بلا أمر (لا موافقة محفوظة) → لا تسليح.
                disarmAndStop()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        stopRecordingInternal()
        releaseProjection()
        RunVideoRecorder.updateState(false, false, "off")
        super.onDestroy()
    }

    private fun createChannel() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    getString(R.string.run_trace_channel_title),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(getString(R.string.run_trace_notification_idle)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            foregroundStarted = true
        } catch (_: Throwable) {
            foregroundStarted = false
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, RunVideoService::class.java)
            .setAction(ACTION_STOP_FROM_NOTIFICATION)
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.run_trace_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_skydive)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    getString(R.string.run_trace_notification_stop),
                    stopPending
                ).build()
            )
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (foregroundStarted) nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    /** يحوّل موافقة MediaProjection المحفوظة (مرة واحدة) إلى MediaProjection حيّ مسجَّل عليه callback. */
    private fun ensureProjection(): Boolean {
        if (projection != null) return true
        val consent = RunVideoRecorder.consumeConsent()
        if (consent == null) {
            RunVideoRecorder.updateState(false, false, "off", "لا موافقة مشاركة شاشة محفوظة")
            return false
        }
        return try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val mp = mpm?.getMediaProjection(consent.resultCode, consent.data)
            if (mp == null) {
                RunVideoRecorder.updateState(false, false, "off", "getMediaProjection رجع null")
                false
            } else {
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        main.post {
                            if (projection === mp) {
                                stopRecordingInternal()
                                releaseProjection()
                                RunVideoRecorder.updateState(false, false, "off")
                                stopForegroundCompat()
                                stopSelf()
                            }
                        }
                    }
                }
                mp.registerCallback(cb, main)
                projectionCallback = cb
                projection = mp
                true
            }
        } catch (t: Throwable) {
            RunVideoRecorder.updateState(false, false, "error", t.message ?: "MediaProjection error")
            false
        }
    }

    /** أبعاد فيديو زوجية من مضاعفات 16 بالاعتماد على دقة الشاشة الحقيقية (بعرض ≤ 720). */
    private fun targetVideoSize(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        try {
            val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
            }
        } catch (_: Throwable) {
        }
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            dm.setTo(resources.displayMetrics)
        }
        val rawW = dm.widthPixels.coerceAtLeast(16)
        val rawH = dm.heightPixels.coerceAtLeast(16)
        val scale = minOf(1f, MAX_WIDTH.toFloat() / rawW.toFloat())
        var w = ((rawW * scale).toInt() / 16) * 16
        var h = ((rawH * scale).toInt() / 16) * 16
        if (w < 16) w = 16
        if (h < 16) h = 16
        val dpi = (dm.densityDpi * scale).toInt().coerceIn(80, 640)
        return Triple(w, h, dpi)
    }

    /**
     * t_39b27dbf: MediaProjection على أندرويد 14+ — توكن الموافقة يُستخدم مرة واحدة فقط لـ
     * `createVirtualDisplay`؛ إعادة الاستخدام على تشغيلة ثانية ترمي IllegalStateException.
     * عند ذلك نُحرر التوكن ونُلغي التسليح (armed=false) ونوقف الخدمة كي تعرض الواجهة «مطفأ»
     * وتطلب موافقة جديدة تلقائياً في التشغيلة القادمة (الطلب يحتاج Activity — من الخدمة لا يمكن).
     */
    private fun startRecording(path: String) {
        if (projection == null && !ensureProjection()) return
        stopRecordingInternal()
        val proj = projection ?: return
        val outFile = File(path)
        var created: MediaRecorder? = null
        try {
            outFile.parentFile?.mkdirs()
            val (w, h, dpi) = targetVideoSize()
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            created = rec
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(w, h)
            rec.setVideoFrameRate(FRAME_RATE)
            rec.setVideoEncodingBitRate(BIT_RATE)
            rec.setOutputFile(path)
            rec.prepare()
            val vd = proj.createVirtualDisplay(
                "SkydiveRunRecord",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                rec.surface,
                null,
                main
            )
            if (vd == null) {
                try {
                    rec.reset()
                    rec.release()
                } catch (_: Throwable) {
                }
                throw IllegalStateException("createVirtualDisplay رجع null")
            }
            virtualDisplay = vd
            recorder = rec
            outputPath = path
            rec.start()
            RunVideoRecorder.updateState(true, true, "recording")
            updateNotification(getString(R.string.run_trace_notification_recording))
        } catch (t: Throwable) {
            try {
                created?.reset()
            } catch (_: Throwable) {
            }
            try {
                created?.release()
            } catch (_: Throwable) {
            }
            try {
                virtualDisplay?.release()
            } catch (_: Throwable) {
            }
            virtualDisplay = null
            recorder = null
            outputPath = null
            try {
                if (outFile.exists()) outFile.delete()
            } catch (_: Throwable) {
            }
            // t_39b27dbf: IllegalStateException من createVirtualDisplay = التوكن استُهلك (أندرويد 14+):
            // أعد التسليح لكل تشغيلة (إلغاء التوكن + armed=false) بدل تركه «armed» على توكن ميت.
            if (t is IllegalStateException) {
                disarmAndStop()
                RunVideoRecorder.updateState(false, false, "needs_consent", t.message ?: "createVirtualDisplay error")
            } else {
                RunVideoRecorder.updateState(projection != null, false, "error", t.message ?: "recorder error")
            }
        }
    }

    private fun stopRecording() {
        stopRecordingInternal()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // t_39b27dbf: أندرويد 14+ — توكن MediaProjection لا يصلح لـcreateVirtualDisplay ثانٍ؛ نُنهي التوكن
            // ونُلغي التسليح بعد كل تشغيلة فيعرض الزر «مطفأ» ويطلب موافقة جديدة للتشغيلة القادمة.
            releaseProjection()
            RunVideoRecorder.updateState(false, false, "off", "انتهت التشغيلة — أعد التسليح (موافقة جديدة) للتشغيلة القادمة")
            stopForegroundCompat()
            stopSelf()
        } else {
            RunVideoRecorder.updateState(projection != null, false, if (projection != null) "armed" else "off")
        }
    }

    private fun stopRecordingInternal() {
        val rec = recorder
        recorder = null
        var stopFailed = false
        if (rec != null) {
            try {
                rec.stop()
            } catch (_: Throwable) {
                stopFailed = true
            }
            try {
                rec.reset()
            } catch (_: Throwable) {
            }
            try {
                rec.release()
            } catch (_: Throwable) {
            }
        }
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        val path = outputPath
        outputPath = null
        if (path != null && (stopFailed || !File(path).let { it.exists() && it.length() > 0L })) {
            // تسجيل بلا إطارات/فشل إيقاف → لا نترك ملفاً تالفاً (يكمل الأثر باللقطات).
            try {
                File(path).delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseProjection() {
        val mp = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        try {
            if (mp != null && cb != null) mp.unregisterCallback(cb)
        } catch (_: Throwable) {
        }
        try {
            mp?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        foregroundStarted = false
    }

    private fun disarmAndStop() {
        stopRecordingInternal()
        releaseProjection()
        RunVideoRecorder.updateState(false, false, "off")
        stopForegroundCompat()
        stopSelf()
    }
}
