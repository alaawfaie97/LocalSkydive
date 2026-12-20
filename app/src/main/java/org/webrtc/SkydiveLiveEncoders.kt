package org.webrtc

import android.media.MediaCodecList
import android.media.MediaFormat

// Freedive Phase 7 — منقول من `src/control/kotlin/org/webrtc/PipAvc.kt` في LarryWg/freedive (رخصة MIT).
// The SDK's MediaCodec adapter is package-private. Its factory skips software AVC.
internal fun skydiveLiveEncoders(context: EglBase.Context): VideoEncoderFactory {
    val standard = DefaultVideoEncoderFactory(context, false, false)
    if (standard.supportedCodecs.any { it.name.equals("H264", true) }) return standard
    for (codec in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
        if (!codec.isEncoder || !codec.isSoftwareOnly || MediaFormat.MIMETYPE_VIDEO_AVC !in codec.supportedTypes) continue
        val caps = codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val color = MediaCodecUtils.selectColorFormat(MediaCodecUtils.ENCODER_COLOR_FORMATS, caps) ?: continue
        val baseline = H264Utils.DEFAULT_H264_BASELINE_PROFILE_CODEC
        return object : VideoEncoderFactory {
            override fun getSupportedCodecs() = arrayOf(baseline)
            override fun createEncoder(info: VideoCodecInfo): VideoEncoder? {
                if (info.name != baseline.name || !H264Utils.isSameH264Profile(baseline.params, info.params)) return null
                return HardwareVideoEncoder(
                    MediaCodecWrapperFactoryImpl(),
                    codec.name,
                    VideoCodecMimeType.H264,
                    null,
                    color,
                    info.params,
                    10,
                    0,
                    BaseBitrateAdjuster(),
                    null
                )
            }
        }
    }
    return standard
}
