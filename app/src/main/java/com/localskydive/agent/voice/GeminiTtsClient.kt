package com.localskydive.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class TtsModelOption(val id: String, val labelAr: String, val detailAr: String)
data class TtsVoiceOption(val name: String, val labelAr: String)
data class TtsStyleOption(val id: String, val labelAr: String, val languageHint: String)

/** Result of selecting a speech engine (Gemini, Edge TTS, or Android device TTS). */
data class TtsResult(
    val engine: String,
    val fallbackReason: String? = null,
    val modelLabel: String? = null
) {
    val usedGemini: Boolean get() = engine == ENGINE_GEMINI
    val usedEdge: Boolean get() = engine == ENGINE_EDGE

    companion object {
        const val ENGINE_GEMINI = "gemini_tts"
        const val ENGINE_EDGE = "edge_tts"
        const val ENGINE_ANDROID = "android_tts"
    }
}

/**
 * كتالوج أصوات/موديلات Gemini TTS + دوال نقية (بدون أي استدعاءات أندرويد)
 * قابلة للاختبار على الـJVM.
 *
 * ملاحظات (ديسمبر 2026):
 *  - الموديلات الحالية: gemini-3.8-flash-tts (الأحدث/الأفضل) و gemini-3.8-flash-lite-tts (أرخص/أسرع).
 *  - موديلات Preview القديمة (gemini-3.1-flash-tts-preview / gemini-2.5-flash-preview-tts /
 *    gemini-2.5-pro-preview-tts) اتوقّفت 18 ديسمبر 2026 — لا تُستخدم أبداً.
 *  - التكلفة: ≈ $0.50/1M نص + $9/1M صوت (≈ $0.004/دقيقة صوت)؛ تتضاعف من 1/1/2027. الردود القصيرة (≤260 حرف) تكلفتها شبه معدومة.
 */
object GeminiTtsCatalog {
    const val DEFAULT_MODEL = "gemini-3.8-flash-tts"
    const val LITE_MODEL = "gemini-3.8-flash-lite-tts"
    const val DEFAULT_VOICE = "Kore"
    const val DEFAULT_STYLE = "ar_fusha"
    const val DEFAULT_SAMPLE_RATE = 24000
    const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"

    const val VOICE_OUT_ANDROID = "android_tts"
    const val VOICE_OUT_EDGE = "edge_tts"
    const val VOICE_OUT_GEMINI = "gemini_tts"
    const val VOICE_OUT_AUTO = "auto"

    val MODELS: List<TtsModelOption> = listOf(
        TtsModelOption(
            DEFAULT_MODEL,
            "Flash 3.8 TTS (Best)",
            "gemini-3.8-flash-tts · Latest — 100+ languages & expressive · ≈\$0.004/min"
        ),
        TtsModelOption(
            LITE_MODEL,
            "Flash-Lite 3.8 TTS (Faster/Cheaper)",
            "gemini-3.8-flash-lite-tts · Faster & lower cost (≈\$6/1M audio)"
        )
    )

    val VOICES: List<TtsVoiceOption> = listOf(
        TtsVoiceOption("Kore", "Kore (Warm & Clear)"),
        TtsVoiceOption("Leda", "Leda (Bright Female)"),
        TtsVoiceOption("Zephyr", "Zephyr (Crisp Female)"),
        TtsVoiceOption("Aoede", "Aoede (Refined Female)"),
        TtsVoiceOption("Puck", "Puck (Lively Male)"),
        TtsVoiceOption("Fenrir", "Fenrir (Strong Male)"),
        TtsVoiceOption("Charon", "Charon (Deep Male)"),
        TtsVoiceOption("Orus", "Orus (Formal Male)")
    )

    val STYLES: List<TtsStyleOption> = listOf(
        TtsStyleOption("ar_fusha", "Arabic (Modern Standard)", "ar"),
        TtsStyleOption("ar_khaleeji", "Arabic (Gulf Friendly)", "ar"),
        TtsStyleOption("en", "English (Natural)", "en")
    )

    fun normalizeVoiceOutMode(raw: String?): String {
        val v = raw?.trim()?.lowercase().orEmpty()
        return when (v) {
            VOICE_OUT_ANDROID, "android", "device" -> VOICE_OUT_ANDROID
            VOICE_OUT_EDGE, "edge", "microsoft" -> VOICE_OUT_EDGE
            VOICE_OUT_GEMINI, "gemini", "google" -> VOICE_OUT_GEMINI
            else -> VOICE_OUT_AUTO
        }
    }

    fun normalizeModel(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return MODELS.firstOrNull { it.id == v }?.id ?: DEFAULT_MODEL
    }

    fun normalizeVoice(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return VOICES.firstOrNull { it.name.equals(v, ignoreCase = true) }?.name ?: DEFAULT_VOICE
    }

    fun normalizeStyle(raw: String?): String {
        val v = raw?.trim()?.lowercase().orEmpty()
        return STYLES.firstOrNull { it.id == v }?.id ?: DEFAULT_STYLE
    }

    fun languageHintFor(style: String?): String =
        STYLES.firstOrNull { it.id == normalizeStyle(style) }?.languageHint ?: "ar"

    /** رابط استدعاء الموديل (اسم الموديل يظهر حرفياً في المسار). */
    fun endpointFor(model: String?): String {
        val m = normalizeModel(model)
        return "$API_BASE/$m:generateContent"
    }

    /** برومبت الأسلوب: التوجيه باللغة المطلوبة يُدمج مع النص قبل الإرسال لموديل الصوت. */
    fun stylePrompt(text: String, style: String?): String {
        return when (normalizeStyle(style)) {
            "ar_khaleeji" -> "اقرأ النص التالي بلهجة خليجية ودّية وطبيعية بصوت واضح:\n$text"
            "en" -> "Read the following text aloud in clear, natural English:\n$text"
            else -> "اقرأ النص التالي بالعربية الفصحى البسيطة بصوت واضح وطبيعي:\n$text"
        }
    }

    /** جسم طلب Gemini TTS (generateContent + AUDIO + voiceConfig). */
    fun buildRequestBody(
        text: String,
        voiceName: String? = DEFAULT_VOICE,
        style: String? = DEFAULT_STYLE
    ): JSONObject {
        val parts = JSONArray().put(
            JSONObject().put("text", stylePrompt(text, style))
        )
        val contents = JSONArray().put(
            JSONObject().put("parts", parts)
        )
        val speechConfig = JSONObject().put(
            "voiceConfig",
            JSONObject().put(
                "prebuiltVoiceConfig",
                JSONObject().put("voiceName", normalizeVoice(voiceName))
            )
        )
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)
        return JSONObject()
            .put("contents", contents)
            .put("generationConfig", generationConfig)
    }

    /**
     * يستخرج أول صوت PCM من رد generateContent:
     * candidates[0].content.parts[*].inlineData.{data, mimeType} — PCM 16-bit LE mono (عادة 24kHz).
     * @return (PCM bytes, sampleRate) أو null إذا لم يوجد صوت.
     */
    fun extractInlineAudio(root: JSONObject): Pair<ByteArray, Int>? {
        val candidates = root.optJSONArray("candidates") ?: return null
        for (i in 0 until candidates.length()) {
            val cand = candidates.optJSONObject(i) ?: continue
            val content = cand.optJSONObject("content") ?: continue
            val parts = content.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val part = parts.optJSONObject(j) ?: continue
                val inline = part.optJSONObject("inlineData")
                    ?: part.optJSONObject("inline_data")
                    ?: continue
                val data = inline.optString("data", "")
                if (data.isBlank()) continue
                val mime = inline.optString("mimeType", inline.optString("mime_type", ""))
                val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it in 8000..48000 }
                    ?: DEFAULT_SAMPLE_RATE
                val pcm = try {
                    Base64.getDecoder().decode(data)
                } catch (_: Exception) {
                    continue
                }
                if (pcm.isNotEmpty()) return pcm to rate
            }
        }
        return null
    }

    /** رسالة الخطأ من رد JSON (error.message) إن وُجدت. */
    fun extractErrorMessage(raw: String): String {
        return try {
            JSONObject(raw).optJSONObject("error")?.optString("message", "")?.takeIf { it.isNotBlank() }
                ?: raw.take(160)
        } catch (_: Exception) {
            raw.take(160)
        }
    }

    /** تغليف PCM 16-bit mono داخل WAV (RIFF/WAVE) لتشغيله عبر MediaPlayer. */
    fun wrapWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val rate = sampleRate.coerceIn(8000, 48000)
        val channels = 1
        val bitsPerSample = 16
        val dataSize = pcm.size
        val byteRate = rate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val totalSize = 44 + dataSize
        val out = ByteArray(totalSize)
        fun putAscii(offset: Int, s: String) {
            for (k in s.indices) out[offset + k] = s[k].code.toByte()
        }
        fun putIntLE(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
        fun putShortLE(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }
        putAscii(0, "RIFF")
        putIntLE(4, totalSize - 8)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putIntLE(16, 16) // PCM fmt chunk size
        putShortLE(20, 1) // audio format = PCM
        putShortLE(22, channels)
        putIntLE(24, rate)
        putIntLE(28, byteRate)
        putShortLE(32, blockAlign)
        putShortLE(34, bitsPerSample)
        putAscii(36, "data")
        putIntLE(40, dataSize)
        System.arraycopy(pcm, 0, out, 44, dataSize)
        return out
    }
}

/** قرار اختيار مصدر النطق (نقي — قابل للاختبار). */
data class TtsSourceDecision(
    val useGemini: Boolean,
    val reason: String
)

/**
 * سياسة اختيار المصدر:
 *  - android_tts: الجهاز دائماً.
 *  - gemini_tts / auto: جوجل إن توفّر مفتاح Gemini ولم نكن في فترة تخطٍّ مؤقتة بعد فشل متكرر،
 *    وإلا الجهاز. (auto بلا مفتاح = الجهاز بصمت؛ gemini_tts بلا مفتاح = fallback مع سبب.)
 */
object TtsSourcePolicy {
    const val FAILURE_COOLDOWN_MS = 60_000L
    const val MAX_CONSECUTIVE_FAILURES = 2

    fun decide(
        mode: String?,
        hasGeminiKey: Boolean,
        consecutiveFailures: Int,
        msSinceLastFailure: Long
    ): TtsSourceDecision {
        val m = GeminiTtsCatalog.normalizeVoiceOutMode(mode)
        if (m == GeminiTtsCatalog.VOICE_OUT_ANDROID) {
            return TtsSourceDecision(false, "Mode: Device TTS")
        }
        if (m == GeminiTtsCatalog.VOICE_OUT_EDGE) {
            return TtsSourceDecision(false, "Mode: Edge TTS (Free)")
        }
        if (!hasGeminiKey) {
            return TtsSourceDecision(false, "Gemini API key not configured")
        }
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES &&
            msSinceLastFailure in 0 until FAILURE_COOLDOWN_MS
        ) {
            return TtsSourceDecision(false, "Temporarily skipping Google after repeated failures")
        }
        return TtsSourceDecision(
            true,
            if (m == GeminiTtsCatalog.VOICE_OUT_AUTO) "Auto: Google available" else "Mode: Gemini TTS"
        )
    }
}

/**
 * عميل Gemini TTS (gemini-3.8-flash-tts / gemini-3.8-flash-lite-tts):
 *  - POST https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent
 *    بترويسة x-goog-api-key، وجسم فيه responseModalities=["AUDIO"] + speechConfig.voiceConfig.
 *  - يستقبل inlineData.data = PCM 16-bit LE mono (24kHz افتراضياً)، يغلّفه WAV ويشغّله عبر MediaPlayer
 *    بخصائص صوتية USAGE_ASSISTANT / CONTENT_TYPE_SPEECH.
 *  - مهلة 15 ثانية، ودعم إلغاء فوري (stop) — لا تشغيل بالتوازي (طلب أحدث يستبدل الأقدم).
 */
class GeminiTtsClient(private val context: Context) {

    private val appContext: Context = context.applicationContext

    private val http = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activePlayer: MediaPlayer? = null

    /**
     * استدعاء حاجب (يُنفّذ على Dispatchers.IO): يجلب الصوت من Gemini ثم يشغّله حتى ينتهي.
     * @return Result.success(زمن الاستجابة الكلي ms) أو Result.failure(سبب الفشل).
     */
    fun speak(
        text: String,
        apiKey: String,
        model: String = GeminiTtsCatalog.DEFAULT_MODEL,
        voiceName: String = GeminiTtsCatalog.DEFAULT_VOICE,
        style: String = GeminiTtsCatalog.DEFAULT_STYLE
    ): Result<Long> {
        val clean = text.trim().take(MAX_TEXT_CHARS)
        if (clean.isBlank()) return Result.failure(IllegalArgumentException("Empty text"))
        if (apiKey.isBlank()) return Result.failure(IllegalStateException("Missing Gemini API key"))

        val gen = generation.incrementAndGet()
        val useModel = GeminiTtsCatalog.normalizeModel(model)
        val url = GeminiTtsCatalog.endpointFor(useModel)
        val body = GeminiTtsCatalog.buildRequestBody(clean, voiceName, style).toString()
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json; charset=utf-8")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = http.newCall(request)
        activeCall = call
        val startedAt = System.currentTimeMillis()
        return try {
            val resp = call.execute()
            resp.use { r ->
                val raw = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    Result.failure<Long>(
                        IllegalStateException("HTTP ${r.code}: ${GeminiTtsCatalog.extractErrorMessage(raw)}")
                    )
                } else {
                    val root = try {
                        JSONObject(raw)
                    } catch (_: Exception) {
                        null
                    }
                    if (root == null) {
                        Result.failure<Long>(IllegalStateException("Invalid JSON response from Gemini TTS"))
                    } else {
                        val audio = GeminiTtsCatalog.extractInlineAudio(root)
                        when {
                            audio == null ->
                                Result.failure<Long>(IllegalStateException("Gemini TTS returned no audio (empty inlineData)"))
                            generation.get() != gen ->
                                Result.failure<Long>(IllegalStateException("Request cancelled (superseded by newer speech)"))
                            !playWav(audio.first, audio.second, gen) ->
                                Result.failure<Long>(
                                    IllegalStateException(
                                        if (generation.get() != gen) "Playback cancelled" else "Audio playback failed"
                                    )
                                )
                            else -> Result.success(System.currentTimeMillis() - startedAt)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Result.failure<Long>(IllegalStateException("${e.javaClass.simpleName}: ${e.message ?: "Network error"}"))
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    private fun playWav(pcm: ByteArray, sampleRate: Int, gen: Int): Boolean {
        if (pcm.size < 2) return false
        val rate = sampleRate.coerceIn(8000, 48000)
        val wavFile = File(appContext.cacheDir, WAV_CACHE_NAME)
        try {
            wavFile.writeBytes(GeminiTtsCatalog.wrapWav(pcm, rate))
        } catch (_: Exception) {
            return false
        }
        val player = MediaPlayer()
        val done = CountDownLatch(1)
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(wavFile.absolutePath)
            player.setOnCompletionListener { done.countDown() }
            player.setOnErrorListener { _, _, _ ->
                done.countDown()
                true
            }
            player.prepare()
            if (generation.get() != gen) return false
            activePlayer = player
            player.start()
            val durationMs = (pcm.size.toLong() * 1000L) / (rate.toLong() * 2L)
            val deadline = System.currentTimeMillis() + durationMs + 3000L
            while (generation.get() == gen && System.currentTimeMillis() < deadline) {
                if (done.await(40L, TimeUnit.MILLISECONDS)) break
            }
            return generation.get() == gen
        } catch (_: Exception) {
            return false
        } finally {
            if (activePlayer === player) activePlayer = null
            try {
                player.reset()
            } catch (_: Exception) {
            }
            try {
                player.release()
            } catch (_: Exception) {
            }
        }
    }

    /** إلغاء فوري: يلغي أي طلب شبكة جارٍ ويوقف التشغيل الحالي. */
    fun stop() {
        generation.incrementAndGet()
        try {
            activeCall?.cancel()
        } catch (_: Exception) {
        }
        activeCall = null
        val p = activePlayer
        if (p != null) {
            try {
                if (p.isPlaying) p.stop()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        stop()
    }

    companion object {
        const val TIMEOUT_MS = 15_000L
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val MAX_TEXT_CHARS = 600
        const val WAV_CACHE_NAME = "gemini_tts_reply.wav"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
