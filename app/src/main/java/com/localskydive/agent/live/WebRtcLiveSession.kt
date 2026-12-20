package com.localskydive.agent.live

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.skydiveLiveEncoders

/**
 * Freedive Phase 7 — جلسة WebRTC حية (مبنية على `LivePeer.kt` + `org/webrtc/PipAvc.kt` من LarryWg/freedive · رخصة MIT).
 *
 * تنقل فيديو الشاشة (MediaProjection · H264/720p) + الصوت ثنائي الاتجاه (مايك + سماعة) عبر WebRTC
 * إلى `gpt-live-1.2`، مع DataChannel `oai-events` لتبادل الأحداث والتفويضات:
 *  - [start] ينشئ PeerConnection + مسار صوت (مكتوم حتى [enableMedia]) + مرسل فيديو SEND_ONLY (H264 فقط) + قناة `oai-events` ثم يرسل offer عبر [onOffer].
 *  - [answer] يضبط SDP answer الوارد من `/live/sessions` (فقط بعد offer).
 *  - [enableMedia] يُفعّل التقاط الشاشة + المايك (بعد `session.started` فقط — الموافقة الصريحة تُستهلك مرة واحدة).
 *  - [send] يرسل حدث JSON عبر DataChannel (حد 256KB).
 *  - [close] يوقف كل الوسائط فوراً (كتم المايك/السماعة) ثم يحرّر الموارد.
 */
class WebRtcLiveSession(
    private val context: Context,
    private val permission: Intent,
    private val onOffer: (String) -> Unit,
    private val onEvent: (String) -> Unit,
    private val onFailure: () -> Unit,
    private val onVideoStopped: () -> Unit
) : AutoCloseable {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Handler(HandlerThread("Skydive live media").apply { start() }.looper)
    private val stopped = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var open = false
    @Volatile private var audioDevice: JavaAudioDeviceModule? = null
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var connection: PeerConnection? = null
    private var channel: DataChannel? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var video: VideoSource? = null
    private var screen: VideoTrack? = null
    private var videoSender: RtpTransceiver? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    private var offered = false
    private var answered = false
    private var draining = false
    private var size: Pair<Int, Int>? = null
    private val displays = context.getSystemService(DisplayManager::class.java)

    private fun work(block: () -> Unit) {
        if (stopped.get()) return
        worker.post {
            if (stopped.get()) return@post
            try {
                block()
            } catch (_: RuntimeException) {
                fail()
            } catch (_: LinkageError) {
                fail()
            }
        }
    }

    fun start() = work {
        check(factory == null)
        initialize(context.applicationContext)
        val graphics = EglBase.create().also { egl = it }.eglBaseContext
        val device = JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioRecordErrorCallback(audioErrors)
            .setAudioTrackErrorCallback(audioErrors)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .createAudioDeviceModule()
        audioDevice = device
        device.setMicrophoneMute(true)
        val rtc = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(skydiveLiveEncoders(graphics))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(graphics))
            .setAudioDeviceModule(device)
            .createPeerConnectionFactory()
        factory = rtc
        if (stopped.get()) return@work
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val peer = checkNotNull(rtc.createPeerConnection(config, observer))
        connection = peer
        peer.setAudioRecording(false)
        val sound = rtc.createAudioSource(MediaConstraints()).also { audio = it }
        val track = rtc.createAudioTrack("microphone", sound).also { mic = it }
        check(track.setEnabled(false))
        peer.addTrack(track)
        val type = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
        val direction = RtpTransceiver.RtpTransceiverInit(RtpTransceiverDirection.SEND_ONLY)
        val sender = peer.addTransceiver(type, direction).also { videoSender = it }
        val h264 = rtc.getRtpSenderCapabilities(type).codecs.filter { it.name.equals("H264", true) }
        check(h264.isNotEmpty() && sender.setCodecPreferences(h264).isSuccess)
        channel = peer.createDataChannel("oai-events", DataChannel.Init())
        checkNotNull(channel).registerObserver(events)
        peer.createOffer(descriptions, MediaConstraints())
        worker.postDelayed({ if (!offered) fail() }, 10_000)
    }

    private val descriptions = object : SdpObserver {
        override fun onCreateFailure(message: String) = fail()
        override fun onSetFailure(message: String) = fail()
        override fun onCreateSuccess(offer: SessionDescription) = work {
            connection!!.setLocalDescription(this, offer)
        }

        override fun onSetSuccess() = Unit
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) work {
                if (offered) return@work
                val sdp = connection!!.localDescription.description
                check(sdp.contains("H264/") && sdp.contains("m=audio ") && sdp.contains("m=application "))
                offered = true
                main.post { if (!stopped.get()) onOffer(sdp) }
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                state == PeerConnection.PeerConnectionState.FAILED ||
                state == PeerConnection.PeerConnectionState.CLOSED
            ) fail()
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    fun answer(sdp: String) = work {
        check(offered && !answered)
        answered = true
        connection!!.setRemoteDescription(descriptions, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private val events = object : DataChannel.Observer {
        override fun onBufferedAmountChange(amount: Long) = Unit
        override fun onStateChange() = work {
            when (channel!!.state()) {
                DataChannel.State.OPEN -> open = true
                DataChannel.State.CLOSING, DataChannel.State.CLOSED -> fail()
                else -> Unit
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() !in 1..MAX_EVENT_BYTES) return fail()
            // The native buffer is valid only during this callback.
            val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
            val event = try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) {
                return fail()
            }
            if (!stopped.get()) {
                open = true
                main.post { if (!stopped.get()) onEvent(event) }
            } else if (runCatching { JSONObject(event).optString("type") }.getOrNull() == "session.closed") {
                worker.post { if (draining) release() }
            }
        }
    }

    fun send(event: String): Boolean {
        if (stopped.get() || !open || event.length !in 1..MAX_EVENT_BYTES) return false
        work {
            val data = event.encodeToByteArray()
            val pipe = channel!!
            check(data.size <= MAX_EVENT_BYTES && pipe.bufferedAmount() < MAX_EVENT_BYTES)
            check(pipe.send(DataChannel.Buffer(ByteBuffer.wrap(data), false)))
        }
        return true
    }

    // Only the session.started handler may consume the one-use projection grant.
    fun enableMedia() = work {
        val sender = videoSender!!
        check(answered && capture == null && channel!!.state() == DataChannel.State.OPEN)
        check(sender.currentDirection == RtpTransceiverDirection.SEND_ONLY)
        val rtc = factory!!
        val source = rtc.createVideoSource(true).also { video = it }
        val track = rtc.createVideoTrack("screen", source).also { screen = it }
        check(sender.sender.setTrack(track, false))
        val helper = checkNotNull(SurfaceTextureHelper.create("Skydive live screen", egl!!.eglBaseContext))
        texture = helper
        val sink = source.capturerObserver
        val capturer = ScreenCapturerAndroid(permission, projection)
        capturer.initialize(helper, context, object : CapturerObserver by sink {
            override fun onFrameCaptured(frame: VideoFrame) {
                if (!stopped.get()) sink.onFrameCaptured(frame)
            }
        })
        capture = capturer
        if (stopped.get()) return@work
        val (width, height) = screenSize().also { size = it }
        source.adaptOutputFormat(width, height, MAX_FPS)
        capturer.startCapture(width, height, MAX_FPS)
        if (Build.VERSION.SDK_INT < 34) displays.registerDisplayListener(rotation, worker)
        if (stopped.get()) return@work
        check(mic!!.setEnabled(true))
        connection!!.setAudioRecording(true)
        synchronized(stopped) {
            if (!stopped.get()) audioDevice!!.setMicrophoneMute(false)
        }
        // A negotiated encoder can still reject the first frame on some devices.
        worker.postDelayed({
            work {
                connection!!.getStats(sender.sender) { report ->
                    val sent = report.statsMap.values.any { stat ->
                        val bytes = stat.members["bytesSent"] as? Number
                        stat.type == "outbound-rtp" && bytes != null && bytes.toLong() > 0L
                    }
                    if (!sent) fail()
                }
            }
        }, 6000)
    }

    private fun screenSize(): Pair<Int, Int> {
        val display = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val window = context.createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        val bounds = window.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return captureDimensions(bounds.width(), bounds.height())
    }

    private fun resize(next: Pair<Int, Int>) {
        if (next == size) return
        size = next
        video!!.adaptOutputFormat(next.first, next.second, MAX_FPS)
        capture!!.changeCaptureFormat(next.first, next.second, MAX_FPS)
    }

    private val projection = object : MediaProjection.Callback() {
        override fun onStop() = end(onVideoStopped)
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (!isVisible) end(onVideoStopped)
        }
        override fun onCapturedContentResize(width: Int, height: Int) = work {
            resize(captureDimensions(width, height))
        }
    }

    private val rotation = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) work { resize(screenSize()) }
        }

        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    private val audioErrors = object : JavaAudioDeviceModule.AudioRecordErrorCallback,
        JavaAudioDeviceModule.AudioTrackErrorCallback {
        override fun onWebRtcAudioRecordInitError(error: String) = fail()
        override fun onWebRtcAudioRecordError(error: String) = fail()
        override fun onWebRtcAudioRecordStartError(
            code: JavaAudioDeviceModule.AudioRecordStartErrorCode,
            error: String
        ) = fail()

        override fun onWebRtcAudioTrackInitError(error: String) = fail()
        override fun onWebRtcAudioTrackError(error: String) = fail()
        override fun onWebRtcAudioTrackStartError(
            code: JavaAudioDeviceModule.AudioTrackStartErrorCode,
            error: String
        ) = fail()
    }

    private fun fail() = end(onFailure)

    private fun end(report: (() -> Unit)?) {
        if (!stopped.compareAndSet(false, true)) return
        synchronized(stopped) {
            audioDevice?.setMicrophoneMute(true)
            audioDevice?.setSpeakerMute(true)
        }
        worker.postAtFrontOfQueue {
            worker.removeCallbacksAndMessages(null)
            // Drop all media first. The channel can drain without an active microphone.
            runCatching { connection?.setAudioRecording(false) }
            runCatching { connection?.setAudioPlayout(false) }
            runCatching { screen?.setEnabled(false) }
            draining = open && runCatching {
                val bytes = """{"type":"session.close"}""".encodeToByteArray()
                channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) == true
            }.getOrDefault(false)
            runCatching { if (Build.VERSION.SDK_INT < 34) displays.unregisterDisplayListener(rotation) }
            runCatching { capture?.stopCapture() }
            runCatching { capture?.dispose() }
            runCatching { texture?.dispose() }
            if (draining) worker.postDelayed(::release, 1000) else release()
        }
        if (report != null) main.post { if (!closed) report() }
    }

    private fun release() {
        draining = false
        runCatching { channel?.unregisterObserver() }
        runCatching { channel?.dispose() }
        runCatching { connection?.dispose() }
        runCatching { screen?.dispose() }
        runCatching { video?.dispose() }
        runCatching { mic?.dispose() }
        runCatching { audio?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { audioDevice?.release() }
        runCatching { egl?.release() }
        worker.looper.quit()
    }

    override fun close() {
        closed = true
        end(null)
    }

    private companion object {
        private const val MAX_FPS = 30
        private const val MAX_EVENT_BYTES = 256 * 1024
        private var initialized = false

        @Synchronized
        fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                    .createInitializationOptions()
            )
            initialized = true
        }
    }
}
