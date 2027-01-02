package com.localskydive.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.AgentOrchestrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

/**
 * Voice reply speaker:
 *  - android_tts: local Android TTS (device voice).
 *  - edge_tts: free Microsoft Edge Neural TTS via [EdgeTtsClient] (online, no API key).
 *  - gemini_tts: Gemini 3.8 Flash TTS via [GeminiTtsClient] (falls back to Edge TTS, then Device TTS).
 *  - auto (default): Gemini TTS when a key is available and healthy -> Edge TTS (free) -> Device TTS.
 *
 * Routing happens in [speak] using `AgentPreferences.voiceOutMode` (or [setMode]).
 * Consecutive Gemini failures (2 in a row) cool down Google for 60s to avoid latency.
 */
object TtsSpeaker {
    /** Freedive Phase 4 — Observer notified once when TTS finishes, fails, or is stopped. */
    interface UtteranceObserver {
        fun onUtteranceFinished(completed: Boolean)
    }

    private val utteranceObservers = CopyOnWriteArraySet<UtteranceObserver>()

    @Volatile
    private var speaking = false

    @Volatile
    private var currentUtteranceId: String = ""

    val isSpeaking: Boolean get() = speaking

    fun addUtteranceObserver(observer: UtteranceObserver) {
        utteranceObservers.add(observer)
    }

    fun removeUtteranceObserver(observer: UtteranceObserver) {
        utteranceObservers.remove(observer)
    }

    private fun finishUtterance(completed: Boolean) {
        if (!speaking) return
        speaking = false
        currentUtteranceId = ""
        for (observer in utteranceObservers) {
            try {
                observer.onUtteranceFinished(completed)
            } catch (_: Exception) {
            }
        }
    }

    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    @Volatile
    private var initInFlight = false

    @Volatile
    private var modeOverride: String? = null

    @Volatile
    private var pendingText: String? = null

    private var gemini: GeminiTtsClient? = null
    private var edge: EdgeTtsClient? = null

    private var consecutiveGeminiFailures = 0

    @Volatile
    private var lastGeminiFailureAt = 0L

    private val generation = AtomicInteger(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) {
        val app = context.applicationContext
        if (gemini == null) gemini = GeminiTtsClient(app)
        if (edge == null) edge = EdgeTtsClient(app)
        if (tts != null || initInFlight) return
        initInFlight = true
        ready = false
        tts = TextToSpeech(app) { status ->
            initInFlight = false
            if (status == TextToSpeech.SUCCESS) {
                ready = true
                try {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            if (utteranceId != null && utteranceId == currentUtteranceId) {
                                finishUtterance(true)
                            }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            if (utteranceId != null && utteranceId == currentUtteranceId) {
                                finishUtterance(false)
                            }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            if (utteranceId != null && utteranceId == currentUtteranceId) {
                                finishUtterance(false)
                            }
                        }
                    })
                } catch (_: Exception) {
                }
                try {
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                } catch (_: Exception) {
                }
                // عالج الجملة التي التُقطت أثناء انتظار تهيئة المحرك (بلا ابتلاع)
                val pending = pendingText
                pendingText = null
                if (!pending.isNullOrBlank()) speakAndroid(pending)
            } else {
                ready = false
                try {
                    tts?.shutdown()
                } catch (_: Exception) {
                }
                tts = null
            }
        }
    }

    /** تحديد وضع مصدر الصوت برمجياً (in-memory) — يُستخدم من الواجهة عند تغيير الإعداد. */
    fun setMode(mode: String) {
        modeOverride = GeminiTtsCatalog.normalizeVoiceOutMode(mode)
    }

    /** يعيد تحميل الإعدادات من التخزين (يمسح أي تخصيص مؤقت ويعيد التهيئة عند اللزوم). */
    fun reloadSettings(context: Context) {
        modeOverride = null
        init(context)
    }

    fun speak(context: Context, text: String) = speak(context, text, null)

    fun speak(
        context: Context,
        text: String,
        onEngineSelected: ((TtsResult) -> Unit)?
    ) {
        val clean = text.trim().take(MAX_CHARS)
        if (clean.isBlank()) return
        val app = context.applicationContext
        init(app)

        val gen = generation.incrementAndGet()
        stopActivePlayback()
        speaking = false
        currentUtteranceId = ""

        val prefs = try {
            AgentPreferences(app)
        } catch (_: Exception) {
            null
        }
        val mode = modeOverride ?: prefs?.voiceOutMode ?: GeminiTtsCatalog.VOICE_OUT_ANDROID
        val normalized = GeminiTtsCatalog.normalizeVoiceOutMode(mode)
        val edgeVoice = prefs?.ttsEdgeVoice ?: EdgeTtsCatalog.DEFAULT_VOICE

        // 1) Free Edge Neural TTS mode (online, no API key required)
        if (normalized == GeminiTtsCatalog.VOICE_OUT_EDGE) {
            speakEdge(app, clean, edgeVoice, gen, onEngineSelected)
            return
        }

        val apiKey = prefs?.resolvedGeminiKey().orEmpty()
        val now = System.currentTimeMillis()
        val msSinceLastFailure = if (lastGeminiFailureAt <= 0L) Long.MAX_VALUE else now - lastGeminiFailureAt
        val decision = TtsSourcePolicy.decide(
            mode = mode,
            hasGeminiKey = apiKey.isNotBlank(),
            consecutiveFailures = consecutiveGeminiFailures,
            msSinceLastFailure = msSinceLastFailure
        )

        if (!decision.useGemini) {
            if (normalized == GeminiTtsCatalog.VOICE_OUT_GEMINI) {
                log("⚠️ Gemini TTS unavailable (${decision.reason}) — trying fallback")
            }
            // In auto mode or when Gemini is unavailable: try free Edge TTS, then Device TTS.
            if (normalized != GeminiTtsCatalog.VOICE_OUT_ANDROID) {
                speakEdge(
                    app = app,
                    clean = clean,
                    edgeVoice = edgeVoice,
                    gen = gen,
                    onEngineSelected = onEngineSelected,
                    fallbackFrom = if (normalized == GeminiTtsCatalog.VOICE_OUT_GEMINI) decision.reason else null
                )
                return
            }
            speakAndroid(clean)
            onEngineSelected?.invoke(TtsResult(TtsResult.ENGINE_ANDROID, decision.reason))
            return
        }

        val client = gemini ?: GeminiTtsClient(app).also { gemini = it }
        val model = prefs?.ttsGeminiModel ?: GeminiTtsCatalog.DEFAULT_MODEL
        val voiceName = prefs?.ttsGeminiVoice ?: GeminiTtsCatalog.DEFAULT_VOICE
        val style = prefs?.ttsGeminiStyle ?: GeminiTtsCatalog.DEFAULT_STYLE
        speaking = true
        currentUtteranceId = "gemini_tts_$gen"
        scope.launch {
            val res = client.speak(
                text = clean,
                apiKey = apiKey,
                model = model,
                voiceName = voiceName,
                style = style
            )
            // Superseded by a newer speech request or cancelled: ignore silently without fallback
            if (generation.get() != gen) return@launch
            res.onSuccess { ms ->
                consecutiveGeminiFailures = 0
                lastGeminiFailureAt = 0L
                log("🔊 [Gemini TTS · $model · $voiceName] Spoken via Google (${ms}ms)")
                finishUtterance(true)
                onEngineSelected?.invoke(TtsResult(TtsResult.ENGINE_GEMINI, null))
            }.onFailure { err ->
                consecutiveGeminiFailures += 1
                lastGeminiFailureAt = System.currentTimeMillis()
                val reason = err.message ?: err.javaClass.simpleName
                if (generation.get() != gen) return@onFailure
                log("⚠️ Gemini TTS failed ($reason) — falling back to Edge TTS")
                speakEdge(app, clean, edgeVoice, gen, onEngineSelected, fallbackFrom = reason)
            }
        }
    }

    private fun speakEdge(
        app: Context,
        clean: String,
        edgeVoice: String,
        gen: Int,
        onEngineSelected: ((TtsResult) -> Unit)?,
        fallbackFrom: String? = null
    ) {
        val client = edge ?: EdgeTtsClient(app).also { edge = it }
        speaking = true
        currentUtteranceId = "edge_tts_$gen"
        scope.launch {
            val res = client.speak(clean, edgeVoice)
            if (generation.get() != gen) return@launch
            res.onSuccess { ms ->
                val label = EdgeTtsCatalog.labelFor(edgeVoice)
                log("🔊 [Edge TTS · $label] Spoken free (${ms}ms)")
                finishUtterance(true)
                onEngineSelected?.invoke(
                    TtsResult(
                        engine = TtsResult.ENGINE_EDGE,
                        fallbackReason = fallbackFrom,
                        modelLabel = "$label · ${ms}ms"
                    )
                )
            }.onFailure { err ->
                if (generation.get() != gen) return@onFailure
                val reason = err.message ?: err.javaClass.simpleName
                log("⚠️ Edge TTS failed — using Device TTS ($reason)")
                speakAndroid(clean)
                onEngineSelected?.invoke(TtsResult(TtsResult.ENGINE_ANDROID, reason))
            }
        }
    }

    private fun speakAndroid(clean: String) {
        val engine = tts
        if (engine == null || !ready) {
            // المهيّئ ليس جاهزاً بعد — التقط الجملة ونفّذها فور اكتمال onInit
            pendingText = clean
            speaking = true
            currentUtteranceId = ""
            return
        }
        val hasArabic = clean.any { it in '\u0600'..'\u06FF' }
        val locale = if (hasArabic) pickArabicLocale(engine) else Locale.US
        val utteranceId = "skydive_tts_${generation.get()}"
        speaking = true
        currentUtteranceId = utteranceId
        try {
            engine.language = locale
            engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        } catch (_: Exception) {
            finishUtterance(false)
        }
    }

    private fun pickArabicLocale(engine: TextToSpeech): Locale {
        val candidates = listOf(
            Locale.forLanguageTag("ar-SA"),
            Locale.forLanguageTag("ar-EG"),
            Locale("ar")
        )
        for (c in candidates) {
            val avail = try {
                engine.isLanguageAvailable(c)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (avail >= TextToSpeech.LANG_AVAILABLE) return c
        }
        return Locale("ar")
    }

    private fun stopActivePlayback() {
        pendingText = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        try {
            gemini?.stop()
        } catch (_: Exception) {
        }
        try {
            edge?.stop()
        } catch (_: Exception) {
        }
    }

    fun stop() {
        generation.incrementAndGet()
        stopActivePlayback()
        if (speaking) {
            finishUtterance(false)
        }
    }

    private fun log(entry: String) {
        try {
            AgentOrchestrator.logEvent(entry)
        } catch (_: Exception) {
        }
    }

    const val MAX_CHARS = 260
}
