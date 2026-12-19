package com.localskydive.agent.voice

import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import com.localskydive.agent.engine.AgentOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

enum class VadState {
    LISTENING,
    SPEAKING,
    SILENCE_COUNTDOWN,
    AUTO_STOP_SPEECH_DONE,
    AUTO_CANCEL_NO_SPEECH
}

data class VadPoll(
    val amplitudePct: Int,
    val elapsedSec: Double,
    val state: VadState
)

/**
 * Direct multimodal audio recording + Gemini Transcribe API (Interactions API).
 * Tries gemini-transcribe-1 -> gemini-3.5-transcribe (official GA dedicated STT model,
 * FREE on Free Tier with Smart Mode & 85+ language code-switching) -> gemini-3.5-flash-lite.
 * Includes adaptive Auto-VAD silence detection so recording stops automatically after you finish speaking!
 */
class GeminiAudioTranscriber(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var recordingStartMs: Long = 0L
    private var peakAmplitude: Int = 0
    private var noiseFloorPct: Int = 6
    private var ambientSum: Int = 0
    private var ambientSamples: Int = 0
    private var speechFrames: Int = 0
    private var speechDetected: Boolean = false
    private var peakSpeechPct: Int = 0
    private var lastSpeechTimeMs: Long = 0L

    @Volatile
    var isRecording: Boolean = false
        private set

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    companion object {
        @Volatile
        private var cachedWorkingModel: String? = null
    }

    fun startRecording(): Boolean {
        stopRecorderOnly()
        peakAmplitude = 0
        noiseFloorPct = 6
        ambientSum = 0
        ambientSamples = 0
        speechFrames = 0
        speechDetected = false
        peakSpeechPct = 0
        lastSpeechTimeMs = 0L
        val outFile = File(context.cacheDir, "gemini_voice_cmd.m4a")
        if (outFile.exists()) outFile.delete()
        audioFile = outFile

        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.isMicrophoneMute == true) {
                AgentOrchestrator.logEvent("⚠️ [Gemini Transcribe] تنبيه: المايكروفون مكتوم في إعدادات النظام (isMicrophoneMute=true)")
            }
        } catch (_: Exception) {
        }

        // Try VOICE_RECOGNITION first (best clarity on Samsung S25 Ultra), fallback to MIC
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        var lastError: String? = null
        for (src in sources) {
            try {
                val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                mr.setAudioSource(src)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioSamplingRate(16000)
                mr.setAudioEncodingBitRate(32000)
                mr.setOutputFile(outFile.absolutePath)
                mr.prepare()
                mr.start()
                recorder = mr
                recordingStartMs = System.currentTimeMillis()
                isRecording = true
                AgentOrchestrator.logEvent("🎙️ [Gemini Transcribe] بدأ التسجيل (source=$src)...")
                return true
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                stopRecorderOnly()
            }
        }
        AgentOrchestrator.logEvent("❌ [Gemini Transcribe] فشل بدء التسجيل: $lastError")
        return false
    }

    /**
     * Polls current mic amplitude (0..100%) and updates peak amplitude.
     */
    fun pollAmplitudePercent(): Int {
        if (!isRecording) return 0
        return try {
            val amp = recorder?.maxAmplitude ?: 0
            if (amp > peakAmplitude) peakAmplitude = amp
            min(100, (amp * 100) / 24000)
        } catch (_: Exception) {
            0
        }
    }

    fun elapsedSeconds(): Double {
        if (!isRecording || recordingStartMs == 0L) return 0.0
        return (System.currentTimeMillis() - recordingStartMs) / 1000.0
    }

    /**
     * Adaptive Voice Activity Detection (Auto-VAD).
     * Calibrates room noise floor, tracks peak speech loudness, and signals AUTO_STOP_SPEECH_DONE
     * automatically after ~1.30s of natural silence once speech finishes!
     */
    fun pollVad(): VadPoll {
        val pct = pollAmplitudePercent()
        val now = System.currentTimeMillis()
        val elapsedMs = if (recordingStartMs > 0L) (now - recordingStartMs) else 0L
        val elapsedSec = elapsedMs / 1000.0

        // Calibrate quiet background noise floor during initial frames (ignore if user spoke immediately)
        if (!speechDetected && ambientSamples < 4 && pct < 18) {
            ambientSum += pct
            ambientSamples++
            noiseFloorPct = (ambientSum / ambientSamples).coerceIn(2, 18)
        }

        val onsetThresh = max(12, noiseFloorPct + 7)
        val activeSpeechThresh = if (speechDetected) {
            max(onsetThresh, (peakSpeechPct * 0.26).toInt().coerceAtMost(28))
        } else {
            onsetThresh
        }

        if (pct >= activeSpeechThresh) {
            speechFrames++
            if (pct > peakSpeechPct) peakSpeechPct = pct
            if (speechFrames >= 2 || pct >= 22) {
                speechDetected = true
            }
            lastSpeechTimeMs = now
        }

        val vadState = when {
            elapsedMs >= 25_000L -> VadState.AUTO_STOP_SPEECH_DONE
            speechDetected -> {
                val silentMs = now - lastSpeechTimeMs
                when {
                    silentMs >= 1300L && elapsedMs >= 1000L -> VadState.AUTO_STOP_SPEECH_DONE
                    silentMs >= 400L -> VadState.SILENCE_COUNTDOWN
                    else -> VadState.SPEAKING
                }
            }
            elapsedMs >= 6500L -> VadState.AUTO_CANCEL_NO_SPEECH
            else -> VadState.LISTENING
        }

        return VadPoll(amplitudePct = pct, elapsedSec = elapsedSec, state = vadState)
    }

    fun cancelRecording() {
        stopRecorderOnly()
        audioFile?.delete()
        audioFile = null
    }

    private fun stopRecorderOnly() {
        isRecording = false
        try {
            val amp = recorder?.maxAmplitude ?: 0
            if (amp > peakAmplitude) peakAmplitude = amp
        } catch (_: Exception) {
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
    }

    suspend fun stopAndTranscribe(
        geminiApiKey: String,
        preferredModel: String = "gemini-transcribe-1"
    ): Result<Pair<String, Long>> = withContext(Dispatchers.IO) {
        val durMs = if (recordingStartMs > 0L) System.currentTimeMillis() - recordingStartMs else 0L
        stopRecorderOnly()
        val file = audioFile
        if (file == null || !file.exists() || file.length() < 400L) {
            val msg = "التسجيل قصير جداً أو فارغ (${file?.length() ?: 0} بايت) — اضغط «تكلم»، تحدث، ثم اضغط «أوقف»."
            AgentOrchestrator.logEvent("⚠️ [Gemini Transcribe] $msg")
            return@withContext Result.failure(IllegalStateException(msg))
        }
        if (geminiApiKey.isBlank()) {
            val msg = "أدخل مفتاح Gemini API أولاً في الإعدادات لتفعيل Gemini Transcribe."
            AgentOrchestrator.logEvent("⚠️ [Gemini Transcribe] $msg")
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val sizeKb = (file.length() / 1024L).coerceAtLeast(1L)
        val peakPct = min(100, (peakAmplitude * 100) / 14000)
        AgentOrchestrator.logEvent(
            "🎙️ [Gemini Transcribe] انتهى التسجيل (${durMs}ms · ${sizeKb}KB · أعلى صوت: ${peakPct}%) — جاري التحويل..."
        )

        val bytes = file.readBytes()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        file.delete()

        val start = System.currentTimeMillis()
        // Order: cached working model first (zero retry overhead!), else user's gemini-transcribe-1 -> official GA gemini-3.5-transcribe -> gemini-3.5-flash-lite
        val candidates = buildList {
            cachedWorkingModel?.let { add(it) }
            add(preferredModel)
            add("gemini-3.5-transcribe")
            add("gemini-3.5-flash-lite")
        }.distinct()

        var lastErr = "خطأ غير معروف"

        for (candidateModel in candidates) {
            val isDedicatedTranscribe = candidateModel.contains("transcribe", ignoreCase = true)
            try {
                val payload = if (isDedicatedTranscribe) {
                    val inputArr = JSONArray().apply {
                        put(
                            JSONObject()
                                .put("type", "audio")
                                .put("data", b64)
                                .put("mime_type", "audio/m4a")
                        )
                    }
                    JSONObject()
                        .put("model", candidateModel)
                        .put("input", inputArr)
                        .put(
                            "generation_config",
                            JSONObject().put(
                                "transcription_config",
                                JSONObject().put("mode", "smart")
                            )
                        )
                } else {
                    val inputArr = JSONArray().apply {
                        put(
                            JSONObject()
                                .put("type", "text")
                                .put(
                                    "text",
                                    "Transcribe this spoken smartphone command verbatim in its original language (Arabic dialect or English). Output ONLY the transcribed text with no quotes or explanation. If only silence/noise, output SILENCE."
                                )
                        )
                        put(
                            JSONObject()
                                .put("type", "audio")
                                .put("data", b64)
                                .put("mime_type", "audio/m4a")
                        )
                    }
                    JSONObject()
                        .put("model", candidateModel)
                        .put("input", inputArr)
                }

                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/interactions")
                    .header("x-goog-api-key", geminiApiKey)
                    .header("Api-Revision", "2026-05-20")
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()

                client.newCall(req).execute().use { resp ->
                    val elapsed = System.currentTimeMillis() - start
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastErr = "Gemini ($candidateModel) HTTP ${resp.code}: ${raw.take(200)}"
                        AgentOrchestrator.logEvent("🔁 [Gemini Transcribe] $lastErr")
                        // On 404 or 400 (model not found / schema mismatch), seamlessly try next candidate!
                        if (resp.code == 404 || resp.code == 400) return@use
                        return@withContext Result.failure(IllegalStateException(lastErr))
                    }
                    val root = JSONObject(raw)
                    val text = extractInteractionText(root).trim()
                    cachedWorkingModel = candidateModel
                    if (text.isBlank() || text.equals("SILENCE", ignoreCase = true)) {
                        val silenceMsg = if (peakPct == 0) {
                            "⚠️ المايكروفون سجّل صمتاً تاماً (0% صوت) — تأكد من تفعيل وصول المايك في لوحة الخصوصية بسامسونج أو أعد تشغيل الشريط العائم."
                        } else {
                            "لم يتم سماع كلام واضح في التسجيل (أعلى مستوى صوت: ${peakPct}%)."
                        }
                        AgentOrchestrator.logEvent("⚠️ [Gemini Transcribe · $candidateModel] $silenceMsg")
                        return@withContext Result.failure(IllegalStateException(silenceMsg))
                    }
                    AgentOrchestrator.logEvent("✅ [Gemini Transcribe · $candidateModel · ${elapsed}ms] النص: \"$text\"")
                    return@withContext Result.success(Pair(text, elapsed))
                }
            } catch (e: Exception) {
                lastErr = "خطأ Gemini Transcribe ($candidateModel): ${e.message}"
                AgentOrchestrator.logEvent("❌ [Gemini Transcribe] $lastErr")
            }
        }
        Result.failure(IllegalStateException(lastErr))
    }

    private fun extractInteractionText(root: JSONObject): String {
        val direct = root.optString("output_text", "").trim()
        if (direct.isNotBlank()) return direct

        val sb = StringBuilder()
        val outputs = root.optJSONArray("outputs")
        if (outputs != null) {
            for (i in 0 until outputs.length()) {
                val item = outputs.optJSONObject(i) ?: continue
                val t = item.optString("text", "")
                if (t.isNotBlank()) sb.append(t)
                val content = item.optJSONArray("content")
                if (content != null) {
                    for (j in 0 until content.length()) {
                        val c = content.optJSONObject(j) ?: continue
                        val ct = c.optString("text", "")
                        if (ct.isNotBlank()) sb.append(ct)
                    }
                }
            }
        }
        if (sb.isNotBlank()) return sb.toString()

        // Also handle raw REST steps[0].content[0].text format used by gemini-3.5-transcribe smart mode
        val steps = root.optJSONArray("steps")
        if (steps != null) {
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                val content = step.optJSONArray("content") ?: continue
                for (j in 0 until content.length()) {
                    val c = content.optJSONObject(j) ?: continue
                    val ct = c.optString("text", "")
                    if (ct.isNotBlank()) sb.append(ct)
                }
            }
        }
        return sb.toString()
    }
}
