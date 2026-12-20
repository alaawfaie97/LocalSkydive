package com.localskydive.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.localskydive.agent.engine.AgentOrchestrator
import kotlin.math.roundToInt

class VoiceCommandManager(
    private val context: Context,
    private val onListeningStateChanged: (Boolean) -> Unit,
    private val onPartialText: (String) -> Unit,
    private val onFinalText: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onRmsPercent: (Int) -> Unit = {},
    private val onNeedSystemDialogFallback: (() -> Unit)? = null,
    /**
     * Freedive Phase 4 — Called on NO_MATCH / SPEECH_TIMEOUT before the default error message.
     * Return true if continuous voice handled it (restart within 2 min budget or stop).
     */
    private val onRecognizerSilence: (() -> Boolean)? = null
) {
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var gotReadyCallback = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastLang: String = "ar-SA"
    private var lastPreferOffline: Boolean = false
    private var retriedOnlineFallback: Boolean = false
    private var retryStage: Int = 0
    private var readyWatchdog: Runnable? = null

    fun startListening(languageTag: String = "ar-SA", preferOffline: Boolean = false) {
        lastLang = languageTag
        lastPreferOffline = preferOffline
        retriedOnlineFallback = false
        retryStage = 0
        mainHandler.post {
            startInternal(languageTag, preferOffline = preferOffline)
        }
    }

    private fun cancelWatchdog() {
        readyWatchdog?.let { mainHandler.removeCallbacks(it) }
        readyWatchdog = null
    }

    private fun startInternal(languageTag: String, preferOffline: Boolean) {
        cancelWatchdog()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            val msg = "System speech recognition is not available on this device."
            AgentOrchestrator.logEvent("❌ [Android Voice] $msg")
            if (onNeedSystemDialogFallback != null) {
                onNeedSystemDialogFallback.invoke()
            } else {
                onError(msg)
            }
            return
        }
        destroyRecognizerOnly()
        gotReadyCallback = false
        AgentOrchestrator.logEvent("🎙️ [Android Voice] Listening started (lang='${languageTag.ifBlank { "default" }}', offline=$preferOffline, try=${retryStage + 1})...")

        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    cancelWatchdog()
                    gotReadyCallback = true
                    isListening = true
                    onListeningStateChanged(true)
                    AgentOrchestrator.logEvent("🎙️ [Android Voice] Microphone ready — speak now...")
                }

                override fun onBeginningOfSpeech() {
                    AgentOrchestrator.logEvent("🗣️ [Android Voice] Speech detected...")
                }

                override fun onRmsChanged(rmsdB: Float) {
                    // Android rmsdB typically ranges from -2 to +10
                    val pct = (((rmsdB + 2f) / 12f) * 100f).roundToInt().coerceIn(0, 100)
                    onRmsPercent(pct)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    isListening = false
                    onListeningStateChanged(false)
                }

                override fun onError(error: Int) {
                    cancelWatchdog()
                    isListening = false
                    onListeningStateChanged(false)

                    // Freedive Phase 4 — Continuous listening: silence/timeout handled by coordinator.
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        if (onRecognizerSilence?.invoke() == true) {
                            return
                        }
                    }

                    if (preferOffline && !retriedOnlineFallback && error in setOf(
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                            SpeechRecognizer.ERROR_CLIENT
                        )
                    ) {
                        retriedOnlineFallback = true
                        lastPreferOffline = false
                        AgentOrchestrator.logEvent("🔁 [Android Voice] Offline speech unavailable (code $error) — falling back to online Android voice...")
                        mainHandler.postDelayed({
                            startInternal(languageTag, preferOffline = false)
                        }, 150L)
                        return
                    }

                    if ((error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) && retryStage < 2
                    ) {
                        retryStage++
                        val fallbackLang = if (retryStage == 1) {
                            languageTag.substringBefore("-")
                        } else {
                            ""
                        }
                        AgentOrchestrator.logEvent("🔁 [Android Voice] Language error (code $error) — trying '$fallbackLang'...")
                        mainHandler.postDelayed({
                            startInternal(fallbackLang, preferOffline = lastPreferOffline)
                        }, 150L)
                        return
                    }

                    // On Samsung phones, if SpeechRecognizer fails with client/lang/busy/audio error,
                    // automatically open the reliable System Voice Popup Dialog if available!
                    if (onNeedSystemDialogFallback != null && error in setOf(
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                            SpeechRecognizer.ERROR_CLIENT,
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                            SpeechRecognizer.ERROR_SERVER
                        )
                    ) {
                        AgentOrchestrator.logEvent("🔁 [Android Voice] Code $error — switching to system voice dialog...")
                        onNeedSystemDialogFallback.invoke()
                        return
                    }

                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "No clear command heard — speak closer or enable Gemini Audio in Settings."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out with no speech — try Gemini Audio in Settings."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Please grant Microphone permission."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Network error during speech recognition (check internet connection)."
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            "Language pack not supported (code $error) — enable Gemini Audio in Settings."
                        SpeechRecognizer.ERROR_AUDIO -> "Could not open microphone (may be in use by another app or blocked by privacy settings)."
                        else -> "Speech recognition error (code $error)."
                    }
                    AgentOrchestrator.logEvent("❌ [Android Voice] Code $error: $msg")
                    onError(msg)
                }

                override fun onResults(results: Bundle?) {
                    cancelWatchdog()
                    isListening = false
                    onListeningStateChanged(false)
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotBlank()) {
                        AgentOrchestrator.logEvent("✅ [Android Voice] Text: \"$text\"")
                        onFinalText(text)
                    } else {
                        AgentOrchestrator.logEvent("⚠️ [Android Voice] No speech captured.")
                        onError("No speech captured.")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotBlank()) {
                        onPartialText(text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (languageTag.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            }
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (preferOffline) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        try {
            recognizer?.startListening(intent)
            isListening = true
            onListeningStateChanged(true)
            // Watchdog: if Samsung RecognitionService silently hangs without calling onReadyForSpeech
            val wd = Runnable {
                if (!gotReadyCallback && isListening) {
                    AgentOrchestrator.logEvent("⚠️ [Android Voice] Speech engine did not respond within 3.5s — switching automatically...")
                    destroyRecognizerOnly()
                    isListening = false
                    onListeningStateChanged(false)
                    if (onNeedSystemDialogFallback != null) {
                        onNeedSystemDialogFallback.invoke()
                    } else {
                        onError("System speech engine did not respond — enable Gemini Audio in Settings.")
                    }
                }
            }
            readyWatchdog = wd
            mainHandler.postDelayed(wd, 3500L)
        } catch (e: Exception) {
            cancelWatchdog()
            isListening = false
            onListeningStateChanged(false)
            AgentOrchestrator.logEvent("❌ [Android Voice] Exception starting microphone: ${e.message}")
            if (onNeedSystemDialogFallback != null) {
                onNeedSystemDialogFallback.invoke()
            } else {
                onError("Could not start microphone: ${e.message}")
            }
        }
    }

    private fun destroyRecognizerOnly() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    fun stopListening() {
        cancelWatchdog()
        isListening = false
        mainHandler.post {
            destroyRecognizerOnly()
            onListeningStateChanged(false)
        }
    }

    fun isActive(): Boolean = isListening
}
