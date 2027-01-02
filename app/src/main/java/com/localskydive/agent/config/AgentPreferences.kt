package com.localskydive.agent.config

import android.content.Context
import android.content.SharedPreferences
import com.localskydive.agent.auth.ChatGptResponses
import com.localskydive.agent.engine.StepReviewMode
import com.localskydive.agent.engine.StepReviewPolicy
import com.localskydive.agent.engine.ThinkingPolicy
import com.localskydive.agent.ink.InkStyle
import com.localskydive.agent.voice.EdgeTtsCatalog
import com.localskydive.agent.voice.GeminiTtsCatalog
import java.security.SecureRandom

class AgentPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("local_skydive_prefs", Context.MODE_PRIVATE)
    private val securePrefs = SecurePrefs(prefs)

    init {
        migrateLegacySecrets()
        migrateStepReviewMode()
    }

    /**
     * One-time migration for `step_review_mode`:
     *  - "strict" stays STRICT (explicitly enabled by the user).
     *  - Any other legacy value (including old default "quick" or blank) becomes "off".
     */
    private fun migrateStepReviewMode() {
        if (prefs.getBoolean(KEY_STEP_REVIEW_MIGRATED, false)) return
        val legacyRaw = prefs.getString(KEY_STEP_REVIEW_MODE, null)
        val migrated = StepReviewPolicy.migrateLegacyMode(legacyRaw)
        prefs.edit()
            .putString(KEY_STEP_REVIEW_MODE, migrated.id)
            .putBoolean(KEY_STEP_REVIEW_MIGRATED, true)
            .apply()
    }

    /** True when AndroidKeyStore AES-GCM encryption is active and no stored secrets are plaintext. */
    val isSecretsEncrypted: Boolean
        get() = securePrefs.isKeystoreEncryptionActive() &&
            secretKeysSnapshot().none { securePrefs.hasPlaintextSecret(it) }

    /** True when AndroidKeyStore AES-GCM encryption is available on this device. */
    fun isKeystoreEncryptionActive(): Boolean = securePrefs.isKeystoreEncryptionActive()

    /** True when [prefKey] currently stores a non-empty KeyStore-encrypted value. */
    fun isKeyEncrypted(prefKey: String): Boolean = securePrefs.isKeyEncrypted(prefKey)

    /** Lists all known sensitive preference keys (names only, never values). */
    fun secretKeysSnapshot(): List<String> {
        val dynamicApiKeys = prefs.all.keys.filter { it.startsWith(API_KEY_PREFIX) }
        return (listOf(
            KEY_EXT_KEY, KEY_GEMINI_AUDIO_KEY, KEY_MCP_AUTH_TOKEN,
            KEY_CHATGPT_ACCESS, KEY_CHATGPT_REFRESH, KEY_OPENROUTER_OAUTH_KEY
        ) + dynamicApiKeys).distinct()
    }

    private fun migrateLegacySecrets() {
        securePrefs.migrateKeys(secretKeysSnapshot())
    }

    // ===== Freedive Phase 6 — OAuth accounts (ChatGPT Responses · OpenRouter) encrypted via SecurePrefs =====

    var chatGptAccessToken: String
        get() = securePrefs.getSecret(KEY_CHATGPT_ACCESS, "")
        set(value) = securePrefs.putSecret(KEY_CHATGPT_ACCESS, value.trim())

    var chatGptRefreshToken: String
        get() = securePrefs.getSecret(KEY_CHATGPT_REFRESH, "")
        set(value) = securePrefs.putSecret(KEY_CHATGPT_REFRESH, value.trim())

    var chatGptExpiresAtSec: Long
        get() = prefs.getLong(KEY_CHATGPT_EXPIRES_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_CHATGPT_EXPIRES_AT, value).apply()

    var chatGptClientId: String
        get() = prefs.getString(KEY_CHATGPT_CLIENT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHATGPT_CLIENT_ID, value.trim()).apply()

    var chatGptPendingClientId: String
        get() = prefs.getString(KEY_CHATGPT_PENDING_CLIENT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHATGPT_PENDING_CLIENT_ID, value.trim()).apply()

    var chatGptSubjectHash: String
        get() = prefs.getString(KEY_CHATGPT_SUBJECT_HASH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHATGPT_SUBJECT_HASH, value.trim()).apply()

    var chatGptHostId: String
        get() = prefs.getString(KEY_CHATGPT_HOST_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHATGPT_HOST_ID, value.trim()).apply()

    var chatGptModel: String
        get() = prefs.getString(KEY_CHATGPT_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHATGPT_MODEL, value.trim()).apply()

    var openRouterOAuthKey: String
        get() = securePrefs.getSecret(KEY_OPENROUTER_OAUTH_KEY, "")
        set(value) = securePrefs.putSecret(KEY_OPENROUTER_OAUTH_KEY, value.trim())

    fun chatGptSignedIn(): Boolean = chatGptAccessToken.isNotBlank() || chatGptRefreshToken.isNotBlank()

    fun hasChatGptRegistration(): Boolean = chatGptClientId.isNotBlank() || chatGptPendingClientId.isNotBlank()

    fun clearChatGptTokens() {
        securePrefs.putSecret(KEY_CHATGPT_ACCESS, "")
        securePrefs.putSecret(KEY_CHATGPT_REFRESH, "")
        prefs.edit().putLong(KEY_CHATGPT_EXPIRES_AT, 0L).apply()
    }

    fun clearChatGptRegistration() {
        clearChatGptTokens()
        prefs.edit()
            .remove(KEY_CHATGPT_CLIENT_ID)
            .remove(KEY_CHATGPT_PENDING_CLIENT_ID)
            .remove(KEY_CHATGPT_SUBJECT_HASH)
            .apply()
    }

    // Local NPU Server settings
    var vlmBaseUrl: String
        get() = prefs.getString(KEY_VLM_URL, DEFAULT_VLM_URL) ?: DEFAULT_VLM_URL
        set(value) = prefs.edit().putString(KEY_VLM_URL, value.trim().trimEnd('/')).apply()

    var vlmModelName: String
        get() = prefs.getString(KEY_VLM_MODEL, DEFAULT_VLM_MODEL) ?: DEFAULT_VLM_MODEL
        set(value) = prefs.edit().putString(KEY_VLM_MODEL, value.trim()).apply()

    var localBackendMode: String
        get() = prefs.getString(KEY_LOCAL_BACKEND_MODE, "auto_npu") ?: "auto_npu"
        set(value) = prefs.edit().putString(KEY_LOCAL_BACKEND_MODE, value).apply()

    // External API settings (Gemini, OpenCode Go, DeepSeek, OpenRouter, Custom)
    var useExternalApi: Boolean
        get() = prefs.getBoolean(KEY_USE_EXTERNAL, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_EXTERNAL, value).apply()

    var externalBaseUrl: String
        get() = prefs.getString(KEY_EXT_URL, DEFAULT_GEMINI_URL) ?: DEFAULT_GEMINI_URL
        set(value) = prefs.edit().putString(KEY_EXT_URL, value.trim().trimEnd('/')).apply()

    var externalModelName: String
        get() = prefs.getString(KEY_EXT_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL
        set(value) = prefs.edit().putString(KEY_EXT_MODEL, value.trim()).apply()

    var externalApiKey: String
        get() {
            val perProvider = getKeyForUrl(externalBaseUrl)
            if (perProvider.isNotBlank()) return perProvider
            return securePrefs.getSecret(KEY_EXT_KEY, "")
        }
        set(value) {
            val clean = value.trim()
            securePrefs.putSecret(KEY_EXT_KEY, clean)
            saveKeyForUrl(externalBaseUrl, clean)
        }

    fun providerBucket(baseUrl: String): String = providerBucketFor(baseUrl)

    fun getKeyForUrl(baseUrl: String): String {
        val bucket = providerBucket(baseUrl)
        return securePrefs.getSecret("$API_KEY_PREFIX$bucket", "")
    }

    fun saveKeyForUrl(baseUrl: String, key: String) {
        val clean = key.trim()
        val bucket = providerBucket(baseUrl)
        val editor = prefs.edit().putString("$API_KEY_PREFIX$bucket", securePrefs.encodeForStorage(clean))
        if (bucket == "gemini" && clean.isNotBlank()) {
            editor.putString(KEY_GEMINI_AUDIO_KEY, securePrefs.encodeForStorage(clean))
        }
        editor.apply()
    }

    var externalSendVision: Boolean
        get() = prefs.getBoolean(KEY_EXT_VISION, true)
        set(value) = prefs.edit().putBoolean(KEY_EXT_VISION, value).apply()

    // Dedicated Gemini API key (used for Gemini Audio STT & Turbo Decision 2 even when on OpenCode Go / Local NPU)
    var geminiApiKey: String
        get() {
            val saved = securePrefs.getSecret(KEY_GEMINI_AUDIO_KEY, "")
            if (saved.isNotBlank()) return saved
            return securePrefs.getSecret(KEY_API_KEY_GEMINI, "")
        }
        set(value) {
            val clean = value.trim()
            val editor = prefs.edit().putString(KEY_GEMINI_AUDIO_KEY, securePrefs.encodeForStorage(clean))
            if (clean.isNotBlank()) {
                editor.putString(KEY_API_KEY_GEMINI, securePrefs.encodeForStorage(clean))
            }
            editor.apply()
        }

    fun resolvedGeminiKey(): String {
        val direct = geminiApiKey
        if (direct.isNotBlank()) return direct
        val fromGeminiBucket = securePrefs.getSecret(KEY_API_KEY_GEMINI, "")
        if (fromGeminiBucket.isNotBlank()) return fromGeminiBucket
        if (externalBaseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) &&
            externalApiKey.isNotBlank()
        ) {
            return externalApiKey
        }
        return ""
    }

    var useGeminiVoice: Boolean
        get() = if (prefs.contains(KEY_USE_GEMINI_VOICE)) {
            prefs.getBoolean(KEY_USE_GEMINI_VOICE, false)
        } else {
            resolvedGeminiKey().isNotBlank()
        }
        set(value) = prefs.edit().putBoolean(KEY_USE_GEMINI_VOICE, value).apply()

    /** "gemini" | "android_online" | "android_offline" */
    var voiceMode: String
        get() {
            val saved = prefs.getString(KEY_VOICE_MODE, null)
            if (!saved.isNullOrBlank()) return saved
            return when {
                useGeminiVoice -> VOICE_GEMINI
                preferOfflineSpeech -> VOICE_ANDROID_OFFLINE
                else -> VOICE_ANDROID_ONLINE
            }
        }
        set(value) {
            val clean = when (value) {
                VOICE_GEMINI, VOICE_ANDROID_OFFLINE, VOICE_ANDROID_ONLINE -> value
                else -> VOICE_ANDROID_ONLINE
            }
            prefs.edit()
                .putString(KEY_VOICE_MODE, clean)
                .putBoolean(KEY_USE_GEMINI_VOICE, clean == VOICE_GEMINI)
                .putBoolean(KEY_OFFLINE_SPEECH, clean == VOICE_ANDROID_OFFLINE)
                .apply()
        }

    var useTurboDecision: Boolean
        get() = prefs.getBoolean(KEY_TURBO_DECISION, false)
        set(value) = prefs.edit().putBoolean(KEY_TURBO_DECISION, value).apply()

    var ttsEnabled: Boolean
        get() = prefs.getBoolean(KEY_TTS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TTS_ENABLED, value).apply()

    // Voice reply (TTS) engine selection — Device / Edge TTS (Free) / Gemini TTS / Auto
    /** android_tts | edge_tts | gemini_tts | auto */
    var voiceOutMode: String
        get() = GeminiTtsCatalog.normalizeVoiceOutMode(prefs.getString(KEY_VOICE_OUT_MODE, null))
        set(value) = prefs.edit()
            .putString(KEY_VOICE_OUT_MODE, GeminiTtsCatalog.normalizeVoiceOutMode(value))
            .apply()

    /** Free Edge Neural TTS voice (default: en-US-AndrewMultilingualNeural) */
    var ttsEdgeVoice: String
        get() = EdgeTtsCatalog.normalizeVoice(prefs.getString(KEY_TTS_EDGE_VOICE, null))
        set(value) = prefs.edit()
            .putString(KEY_TTS_EDGE_VOICE, EdgeTtsCatalog.normalizeVoice(value))
            .apply()

    /** gemini-3.8-flash-tts (افتراضي) | gemini-3.8-flash-lite-tts */
    var ttsGeminiModel: String
        get() = GeminiTtsCatalog.normalizeModel(prefs.getString(KEY_TTS_GEMINI_MODEL, null))
        set(value) = prefs.edit()
            .putString(KEY_TTS_GEMINI_MODEL, GeminiTtsCatalog.normalizeModel(value))
            .apply()

    /** Kore | Leda | Zephyr | Aoede | Puck | Fenrir | Charon | Orus */
    var ttsGeminiVoice: String
        get() = GeminiTtsCatalog.normalizeVoice(prefs.getString(KEY_TTS_GEMINI_VOICE, null))
        set(value) = prefs.edit()
            .putString(KEY_TTS_GEMINI_VOICE, GeminiTtsCatalog.normalizeVoice(value))
            .apply()

    /** ar_fusha (افتراضي) | ar_khaleeji | en — أسلوب الكلام المطلوب من Gemini TTS */
    var ttsGeminiStyle: String
        get() = GeminiTtsCatalog.normalizeStyle(prefs.getString(KEY_TTS_GEMINI_STYLE, null))
        set(value) = prefs.edit()
            .putString(KEY_TTS_GEMINI_STYLE, GeminiTtsCatalog.normalizeStyle(value))
            .apply()

    /** ar (افتراضي) أو en — مشتق من أسلوب الكلام (يُدمج الأسلوب في برومبت الطلب) */
    var ttsGeminiLanguageHint: String
        get() = GeminiTtsCatalog.languageHintFor(ttsGeminiStyle)
        set(value) {
            val v = value.trim().lowercase()
            if (v.startsWith("en")) {
                if (ttsGeminiStyle != GeminiTtsCatalog.STYLES.first { it.id == "en" }.id) {
                    ttsGeminiStyle = "en"
                }
            } else if (ttsGeminiStyle == "en") {
                ttsGeminiStyle = TTS_STYLE_FUSHA
            }
        }

    var shizukuToolsEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHIZUKU_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SHIZUKU_ENABLED, value).apply()

    var autoLearnEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LEARN, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_LEARN, value).apply()

    // v2.0 Super Features
    var useVirtualDisplay: Boolean
        get() = prefs.getBoolean(KEY_USE_VIRTUAL_DISPLAY, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_VIRTUAL_DISPLAY, value).apply()

    var antiPromptInjectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANTI_PROMPT_INJECTION, true)
        set(value) = prefs.edit().putBoolean(KEY_ANTI_PROMPT_INJECTION, value).apply()

    var otpHandoffEnabled: Boolean
        get() = prefs.getBoolean(KEY_OTP_HANDOFF, true)
        set(value) = prefs.edit().putBoolean(KEY_OTP_HANDOFF, value).apply()

    var longTermMemoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_LONG_TERM_MEMORY, true)
        set(value) = prefs.edit().putBoolean(KEY_LONG_TERM_MEMORY, value).apply()

    var mcpServerPort: Int
        get() = prefs.getInt(KEY_MCP_PORT, 8765).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_MCP_PORT, value.coerceIn(1024, 65535)).apply()

    var mcpBindLan: Boolean
        get() = prefs.getBoolean(KEY_MCP_BIND_LAN, false)
        set(value) = prefs.edit().putBoolean(KEY_MCP_BIND_LAN, value).apply()

    var mcpAuthToken: String
        get() {
            val existing = securePrefs.getSecret(KEY_MCP_AUTH_TOKEN, "")
            if (existing.isNotBlank()) return existing
            val generated = generateRandomTokenHex()
            securePrefs.putSecret(KEY_MCP_AUTH_TOKEN, generated)
            return generated
        }
        set(value) = securePrefs.putSecret(KEY_MCP_AUTH_TOKEN, value.trim())

    fun regenerateMcpAuthToken(): String {
        val fresh = generateRandomTokenHex()
        mcpAuthToken = fresh
        return fresh
    }

    private fun generateRandomTokenHex(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // Active resolved helpers
    fun activeBaseUrl(): String = if (useExternalApi) externalBaseUrl else vlmBaseUrl
    fun activeModelName(): String = if (useExternalApi) externalModelName else vlmModelName
    fun activeApiKey(): String = when {
        !useExternalApi -> ""
        ChatGptResponses.isResponsesBase(externalBaseUrl) -> chatGptAccessToken
        else -> externalApiKey
    }
    fun activeSendVision(): Boolean = if (useExternalApi) externalSendVision else true

    // Per-model «مستوى التفكير» (thinking level): tiny "model=level" map stored as one string.
    // Missing model => "auto" (smart default per provider/model, see ThinkingPolicy).
    var thinkingLevelsRaw: String
        get() = prefs.getString(KEY_THINKING_LEVELS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_THINKING_LEVELS, value).apply()

    /** Saved level id for this model: "auto" | "off" | "low" | "medium" | "high" | "max". */
    fun thinkingLevelFor(modelName: String): String =
        ThinkingPolicy.levelFor(thinkingLevelsRaw, modelName).id

    fun setThinkingLevelFor(modelName: String, levelId: String) {
        thinkingLevelsRaw = ThinkingPolicy.withLevel(
            thinkingLevelsRaw,
            modelName,
            ThinkingPolicy.Level.fromId(levelId)
        )
    }

    var safetyGuardEnabled: Boolean
        get() = prefs.getBoolean(KEY_SAFETY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SAFETY_ENABLED, value).apply()

    // Live visual feedback, touch interrupt, verification & privacy toggles
    var liveAnnotationsEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_ANNOTATIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_ANNOTATIONS, value).apply()

    /** Freedive Phase 2 — Smart floating answer card over current app (draggable + follow-up). */
    var showFloatingAnswerCard: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FLOATING_ANSWER, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FLOATING_ANSWER, value).apply()

    /** Freedive Phase 3 — Step review mode: "off" (default), "quick", or "strict". */
    var stepReviewMode: String
        get() = StepReviewPolicy.normalizeMode(prefs.getString(KEY_STEP_REVIEW_MODE, null)).id
        set(value) = prefs.edit()
            .putString(KEY_STEP_REVIEW_MODE, StepReviewPolicy.normalizeMode(value).id)
            .apply()

    var stepReviewStrict: Boolean
        get() = stepReviewMode == StepReviewMode.STRICT.id
        set(value) {
            stepReviewMode = if (value) StepReviewMode.STRICT.id else StepReviewMode.OFF.id
        }

    /** Default drawing style for `draw_ink`: "default", "fine", or "bold". */
    var inkStyleDefault: String
        get() = InkStyle.fromId(prefs.getString(KEY_INK_STYLE_DEFAULT, null)).id
        set(value) = prefs.edit().putString(KEY_INK_STYLE_DEFAULT, InkStyle.fromId(value).id).apply()

    val inkStyleDefaultStyle: InkStyle
        get() = InkStyle.fromId(inkStyleDefault)

    /** Optional: route normal drawing commands to an external drawing canvas using Shizuku stylus gestures. */
    var canvasStylusDrawEnabled: Boolean
        get() = prefs.getBoolean(KEY_CANVAS_STYLUS_DRAW, false)
        set(value) = prefs.edit().putBoolean(KEY_CANVAS_STYLUS_DRAW, value).apply()

    /** Freedive Phase 3 — Manual mode without model (chained offline commands, 0 tokens). */
    var manualModeWithoutModel: Boolean
        get() = prefs.getBoolean(KEY_MANUAL_NO_MODEL, false)
        set(value) = prefs.edit().putBoolean(KEY_MANUAL_NO_MODEL, value).apply()

    /** Freedive Phase 4 — Keep listening after task completes (off by default for privacy). */
    var keepListeningAfterTask: Boolean
        get() = prefs.getBoolean(KEY_KEEP_LISTENING, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_LISTENING, value).apply()

    /** Freedive Phase 4 — Plan while listening (240ms debounce, text-only; off by default). */
    var planWhileListening: Boolean
        get() = prefs.getBoolean(KEY_PLAN_WHILE_LISTENING, false)
        set(value) = prefs.edit().putBoolean(KEY_PLAN_WHILE_LISTENING, value).apply()

    /** Freedive Phase 7 — Realtime WebSocket live mode (off by default). */
    var liveRealtimeEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_REALTIME, false)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_REALTIME, value).apply()

    /** Freedive Phase 7 — WebRTC Live Call Sessions (off by default). */
    var liveSessionsEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_SESSIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_SESSIONS, value).apply()

    /** OpenAI token for Realtime/Live Sessions (never logged). */
    fun liveToken(): String {
        val active = if (useExternalApi) {
            when {
                ChatGptResponses.isResponsesBase(externalBaseUrl) -> chatGptAccessToken
                externalBaseUrl.contains("api.openai.com", ignoreCase = true) -> activeApiKey()
                externalModelName.trim().startsWith("realtime/", ignoreCase = true) -> activeApiKey()
                else -> ""
            }
        } else {
            ""
        }
        if (active.isNotBlank()) return active.trim()
        return getKeyForUrl("https://api.openai.com/v1").trim()
    }

    var pauseOnUserTouchEnabled: Boolean
        get() = prefs.getBoolean(KEY_PAUSE_ON_USER_TOUCH, true)
        set(value) = prefs.edit().putBoolean(KEY_PAUSE_ON_USER_TOUCH, value).apply()

    var actionVerificationEnabled: Boolean
        get() = prefs.getBoolean(KEY_ACTION_VERIFICATION, true)
        set(value) = prefs.edit().putBoolean(KEY_ACTION_VERIFICATION, value).apply()

    var blockSystemInstallersEnabled: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_SYSTEM_INSTALLERS, true)
        set(value) = prefs.edit().putBoolean(KEY_BLOCK_SYSTEM_INSTALLERS, value).apply()

    var clipboardFallbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_FALLBACK, false)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_FALLBACK, value).apply()

    var adaptiveZoomEnabled: Boolean
        get() = prefs.getBoolean(KEY_ADAPTIVE_ZOOM, true)
        set(value) = prefs.edit().putBoolean(KEY_ADAPTIVE_ZOOM, value).apply()

    /**
     * v2.1.0 «قراءة الشاشة المتقدمة» (Node Dump v2 + WebView retry + State-first + StepSummary +
     * TurnVerifier + ترتيب القراءة). تعمل تلقائياً مع خدمة إمكانية الوصول بلا أي إذن إضافي.
     */
    var screenDeepReadEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_DEEP_READ, true)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_DEEP_READ, value).apply()

    var speechLanguage: String
        get() = prefs.getString(KEY_SPEECH_LANG, DEFAULT_SPEECH_LANG) ?: DEFAULT_SPEECH_LANG
        set(value) = prefs.edit().putString(KEY_SPEECH_LANG, value).apply()

    var preferOfflineSpeech: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_SPEECH, false)
        set(value) = prefs.edit().putBoolean(KEY_OFFLINE_SPEECH, value).apply()

    var selectedPresetId: String?
        get() = prefs.getString(KEY_PRESET_ID, null)
        set(value) = prefs.edit().putString(KEY_PRESET_ID, value).apply()

    // Thinking Brain v3 — Post-run self-learning & rootless PRoot sandbox toggles
    var autoLearnSkillsEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LEARN_SKILLS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_LEARN_SKILLS, value).apply()

    var sandboxNetworkEnabled: Boolean
        get() = prefs.getBoolean(KEY_SANDBOX_NETWORK, false)
        set(value) = prefs.edit().putBoolean(KEY_SANDBOX_NETWORK, value).apply()

    var sandboxMountDownloads: Boolean
        get() = prefs.getBoolean(KEY_SANDBOX_MOUNT_DOWNLOADS, false)
        set(value) = prefs.edit().putBoolean(KEY_SANDBOX_MOUNT_DOWNLOADS, value).apply()

    var sandboxAutoApprove: Boolean
        get() = prefs.getBoolean(KEY_SANDBOX_AUTO_APPROVE, false)
        set(value) = prefs.edit().putBoolean(KEY_SANDBOX_AUTO_APPROVE, value).apply()

    companion object {
        const val DEFAULT_VLM_URL = "http://127.0.0.1:8080"
        const val DEFAULT_VLM_MODEL = "sico-gui-4b"
        const val DEFAULT_GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
        const val DEFAULT_GEMINI_MODEL = "gemini-4-hydrogen"
        const val DEFAULT_VERCEL_URL = "https://ai-gateway.vercel.sh/v1"
        const val DEFAULT_VERCEL_MODEL = "deepseek/deepseek-v4.1-flash"
        const val DEFAULT_SPEECH_LANG = "en-US"

        fun providerBucketFor(baseUrl: String): String {
            val u = baseUrl.lowercase()
            return when {
                u.contains("generativelanguage.googleapis.com") -> "gemini"
                u.contains("opencode.ai") -> "opencode"
                u.contains("vercel.sh") || u.contains("vercel.com") -> "vercel"
                u.contains("deepseek.com") -> "deepseek"
                u.contains("openrouter.ai") -> "openrouter"
                u.contains("openai.com") -> "openai"
                else -> "custom"
            }
        }

        const val VOICE_GEMINI = "gemini"
        const val VOICE_ANDROID_ONLINE = "android_online"
        const val VOICE_ANDROID_OFFLINE = "android_offline"

        const val VOICE_OUT_ANDROID = GeminiTtsCatalog.VOICE_OUT_ANDROID
        const val VOICE_OUT_EDGE = GeminiTtsCatalog.VOICE_OUT_EDGE
        const val VOICE_OUT_GEMINI = GeminiTtsCatalog.VOICE_OUT_GEMINI
        const val VOICE_OUT_AUTO = GeminiTtsCatalog.VOICE_OUT_AUTO
        const val DEFAULT_VOICE_OUT_MODE = VOICE_OUT_AUTO
        const val DEFAULT_TTS_GEMINI_MODEL = GeminiTtsCatalog.DEFAULT_MODEL
        const val DEFAULT_TTS_GEMINI_VOICE = GeminiTtsCatalog.DEFAULT_VOICE
        const val TTS_STYLE_FUSHA = "ar_fusha"
        const val TTS_STYLE_KHALEEJI = "ar_khaleeji"
        const val TTS_STYLE_EN = "en"

        const val API_KEY_PREFIX = "api_key_"
        const val KEY_EXT_KEY = "external_api_key"
        const val KEY_GEMINI_AUDIO_KEY = "gemini_audio_key"
        const val KEY_API_KEY_GEMINI = "api_key_gemini"
        const val KEY_MCP_AUTH_TOKEN = "mcp_auth_token"

        // Freedive Phase 6 — OAuth account keys (secrets encrypted via SecurePrefs)
        private const val KEY_CHATGPT_ACCESS = "chatgpt_oauth_access"
        private const val KEY_CHATGPT_REFRESH = "chatgpt_oauth_refresh"
        private const val KEY_CHATGPT_EXPIRES_AT = "chatgpt_oauth_expires_at"
        private const val KEY_CHATGPT_CLIENT_ID = "chatgpt_oauth_client_id"
        private const val KEY_CHATGPT_PENDING_CLIENT_ID = "chatgpt_oauth_pending_client_id"
        private const val KEY_CHATGPT_SUBJECT_HASH = "chatgpt_oauth_subject_hash"
        private const val KEY_CHATGPT_HOST_ID = "chatgpt_oauth_host_id"
        private const val KEY_CHATGPT_MODEL = "chatgpt_oauth_model"
        private const val KEY_OPENROUTER_OAUTH_KEY = "openrouter_oauth_key"

        private const val KEY_VLM_URL = "vlm_base_url"
        private const val KEY_VLM_MODEL = "vlm_model_name"
        private const val KEY_LOCAL_BACKEND_MODE = "local_backend_mode"
        private const val KEY_USE_EXTERNAL = "use_external_api"
        private const val KEY_EXT_URL = "external_base_url"
        private const val KEY_EXT_MODEL = "external_model_name"
        private const val KEY_EXT_VISION = "external_send_vision"
        private const val KEY_USE_GEMINI_VOICE = "use_gemini_voice"
        private const val KEY_VOICE_MODE = "voice_mode"
        private const val KEY_TURBO_DECISION = "use_turbo_decision"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_VOICE_OUT_MODE = "voice_out_mode"
        private const val KEY_TTS_EDGE_VOICE = "tts_edge_voice"
        private const val KEY_TTS_GEMINI_MODEL = "tts_gemini_model"
        private const val KEY_TTS_GEMINI_VOICE = "tts_gemini_voice"
        private const val KEY_TTS_GEMINI_STYLE = "tts_gemini_style"
        private const val KEY_SHIZUKU_ENABLED = "shizuku_tools_enabled"
        private const val KEY_AUTO_LEARN = "auto_learn_enabled"
        private const val KEY_SAFETY_ENABLED = "safety_guard_enabled"
        private const val KEY_SPEECH_LANG = "speech_language"
        private const val KEY_OFFLINE_SPEECH = "prefer_offline_speech"
        private const val KEY_PRESET_ID = "selected_preset_id"
        private const val KEY_USE_VIRTUAL_DISPLAY = "use_virtual_display"
        private const val KEY_ANTI_PROMPT_INJECTION = "anti_prompt_injection_enabled"
        private const val KEY_OTP_HANDOFF = "otp_handoff_enabled"
        private const val KEY_LONG_TERM_MEMORY = "long_term_memory_enabled"
        private const val KEY_MCP_PORT = "mcp_server_port"
        private const val KEY_MCP_BIND_LAN = "mcp_bind_lan"
        private const val KEY_THINKING_LEVELS = "thinking_levels"
        private const val KEY_LIVE_ANNOTATIONS = "live_annotations_enabled"
        private const val KEY_SHOW_FLOATING_ANSWER = "show_floating_answer_card"
        private const val KEY_STEP_REVIEW_MODE = "step_review_mode"
        private const val KEY_STEP_REVIEW_MIGRATED = "step_review_mode_migrated_v2"
        private const val KEY_INK_STYLE_DEFAULT = "ink_style_default"
        private const val KEY_CANVAS_STYLUS_DRAW = "canvas_stylus_draw_enabled"
        private const val KEY_MANUAL_NO_MODEL = "manual_no_model_enabled"
        private const val KEY_KEEP_LISTENING = "keep_listening_after_task"
        private const val KEY_PLAN_WHILE_LISTENING = "plan_while_listening"
        private const val KEY_LIVE_REALTIME = "live_realtime_enabled"
        private const val KEY_LIVE_SESSIONS = "live_sessions_enabled"
        private const val KEY_PAUSE_ON_USER_TOUCH = "pause_on_user_touch_enabled"
        private const val KEY_ACTION_VERIFICATION = "action_verification_enabled"
        private const val KEY_BLOCK_SYSTEM_INSTALLERS = "block_system_installers_enabled"
        private const val KEY_CLIPBOARD_FALLBACK = "clipboard_fallback_enabled"
        private const val KEY_ADAPTIVE_ZOOM = "adaptive_zoom_enabled"
        private const val KEY_SCREEN_DEEP_READ = "screen_deep_read_enabled"
        private const val KEY_AUTO_LEARN_SKILLS = "auto_learn_skills_enabled"
        private const val KEY_SANDBOX_NETWORK = "sandbox_network_enabled"
        private const val KEY_SANDBOX_MOUNT_DOWNLOADS = "sandbox_mount_downloads"
        private const val KEY_SANDBOX_AUTO_APPROVE = "sandbox_auto_approve"
    }
}
