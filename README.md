# LocalSkydive — On-Device & Cloud AI Android Agent

**LocalSkydive** is an autonomous voice and vision AI agent for Android that reads your screen, understands UI hierarchies, and executes multi-step tasks across apps — either **100% locally on-device using Qualcomm Hexagon NPU / OpenCL / CPU (bundled `llama.cpp`, no Termux required)** or via **external cloud APIs** (Gemini, OpenAI-compatible endpoints, DeepSeek, OpenRouter, etc.).

---

## ✨ Key Features

### 1. Dual AI Engine (On-Device NPU or Cloud API)
- **🏠 Local On-Device Mode (No Termux, Fully Offline):**
  - Automatically inspects your device hardware (SoC, RAM) and recommends the best quantized Vision-Language Model preset (7 built-in presets including `Sico-GUI-4B`, `Sico-GUI-2B`, `Sico-GUI-9B`, `GELab-Zero-4B`, `UI-TARS-1.5-7B`, and `Qwen2.5-VL-3B`).
  - Direct resumable downloads from HuggingFace for both the GGUF model and its multimodal vision projector (`mmproj`).
  - Bundled `llama.cpp` server (`libllama_server.so`) with **Qualcomm Hexagon NPU (HTP v73–v85)**, OpenCL GPU, and CPU fallback.
- **🌐 Cloud API Mode:**
  - Built-in presets for **Gemini**, **DeepSeek**, **OpenRouter**, **OpenCode Go**, and any custom OpenAI-compatible endpoint.
  - **Per-Model Thinking Level:** Configure reasoning effort (`Auto`, `Off`, `Low`, `Medium`, `High`, `Max`) independently per model.
  - Per-provider API key storage encrypted via **Android KeyStore (AES-GCM)**.
  - Live model fetcher and searchable model picker.

### 2. Visual Grounding & Deep Screen Reading
- **Set-of-Mark (SoM) Overlays:** Draws numbered target badges `[0], [1], [2]...` directly over interactive UI elements before sending screenshots to vision models, eliminating blind coordinate guesses.
- **Deep Screen Reading:** Extracts rich `AccessibilityNodeInfo` metadata (`hintText`, `stateDescription`, `roleDescription`, `paneTitle`, `collectionInfo`, Compose `testTag`, action lists), performs lazy WebView retries, orders multi-script (LTR/RTL) text naturally, and supports `collect_list` for deduplicated scrolling list extraction.
- **Post-Action Verification & Self-Healing (`ScreenVerifier` & `TurnVerifier`):** Verifies structural UI diffs after every gesture, self-heals failed taps via `ACTION_CLICK` or clickable parents, and prevents infinite loops.
- **Turbo Decision Mode:** Optional fast step evaluation via Gemini Decisions API (`0` output tokens) for low-latency tapping and safety checks.

### 3. Smart Voice Input (STT) & Spoken Replies (TTS)
- **Voice Input:** Supports **Gemini Transcribe** with automatic voice activity detection (**Auto-VAD** silence cutoff), Android Online Speech, and Offline Local Speech.
- **Spoken Replies:** Supports **Google Gemini TTS** (multiple voices & styles) and native **Android TTS** with automatic fallback.

### 4. Android System Tools, Shizuku & Virtual Display
- **Built-in `AndroidToolBox`:** `list_apps`, `open_app`, `get_app_info`, `get_device_info`, `open_uri`, `open_settings`, `media_control`, `clipboard`, `read_file`, and `write_file`.
- **Shizuku Integration (Optional):** Execute safe shell commands (`dumpsys`, `settings`, `pm`, `cmd media_session`) and run the agent inside an **off-screen Background Virtual Display** so you can keep using your phone while tasks run.

### 5. Two-Tier Skill Memory & Long-Term Memory
- **⚡ Instant Skills:** Tool-only commands are cached and replayed in `<50ms` with `0` tokens.
- **📖 Learned Playbooks:** Multi-step UI flows are recorded and injected as reference playbooks on future runs, with **export/import as `SKILL.md`**.
- **🕸️ Long-Term Memory:** Persistent preferences, facts, and entity relations with hybrid recall.

### 6. Built-in MCP Server & External MCP Client
- **On-Device MCP Server (JSON-RPC):** Expose your Android device's screen reading, gestures, notifications, and tools to external AI agents (e.g. Claude Desktop or local MCP clients) over localhost or Wi-Fi LAN with Bearer token auth.
- **External MCP Client:** Connect LocalSkydive to external MCP servers and invoke their tools from the agent loop.

### 7. Safety Guardrails & Floating Assistant
- **`SafetyGuard`:** Blocks banking/payment apps, purchase/transfer confirmations, and destructive shell commands; protects system permission dialogs and package installers.
- **Prompt Injection Sanitizer:** Filters adversarial prompt injections embedded in untrusted on-screen text.
- **Smart Manual Handoff:** Pauses automatically for OTPs, passwords, or CAPTCHAs and lets you resume with one tap.
- **Floating Bar, Home Screen Widget & Quick Settings Tile:** Auto-hides during execution and restores when done.

### 8. Assistant UX, Offline Tools, Live Ink, OAuth & Realtime Sessions
- **Instant Offline Local Tools (`localtools/`):** Zero-token math (`LocalMathEngine`), unit conversion (`LocalUnitConverter`), and world clock / timezone meeting conversion (`LocalWorldClock`) wired into `FastPathRouter` and exposed in the system text selection menu (`ACTION_PROCESS_TEXT` via `TextSelectionActivity`). Supports English & Arabic input formats.
- **Default Digital Assistant (`assistant/`):** Register LocalSkydive as Android's default digital assistant (`VoiceInteractionService`) to launch the floating bar with the power button or corner swipe.
- **Accessibility Upgrades:** API 32+ guarded Native Drag (`ACTION_DRAG_START` / `ACTION_DRAG_DROP` with path fallback) and API 33+ guarded `InputConnection` search submission (`IME_ACTION_SEARCH` with SHA-256 freshness validation).
- **Floating Overlays (`overlay/`):**
  - **Smart Floating Answer Card (`FloatingAnswerOverlay`):** Draggable card with `AnswerPlacementEngine` anchor/keyboard avoidance, copy/speak controls, and scoped "Ask a follow-up…" input.
  - **Pointer Mode (`point_to_element` / `PointerOverlay`):** Highlights an element with an animated arrow and halo without tapping.
  - **Email Draft Card (`draft_email` / `EmailDraftOverlay`):** Plain-text draft card with **Copy** and **Open in mail app** (`mailto:` with empty recipient — never sends automatically).
- **Control & Safety (`Pause/Resume`, `StepReview`, `Manual Mode`):**
  - **Pause / Resume (`AgentRunState.PAUSED`):** Suspend screenshots/planning/network mid-run from the floating bar or notification; resumes with a fresh screen capture.
  - **Step Review (`StepReviewPolicy` + `StepReviewOverlay`):** Defaults to **OFF** (with one-time legacy migration); optional `QUICK` (mutating actions) or `STRICT` (every interactive step) "Allow once" confirmation bar with 25-second timeout, live target-movement recalibration (`MOVED` retargeting), and automatic invalidation on window change or disappearance.
  - **Offline Manual Mode (`ManualCommandParser` + `ManualSafetyGate`):** Chain up to 6 offline commands (`Tap`, `Type`, `Scroll until`, `Point to`) with `0` tokens and automatic stop on app/window change.
  - **Main-Thread Gesture Safety (`SkydiveGesture.tapNoWait`):** Non-blocking dispatch helper to prevent `dispatchGesture` callback deadlocks on the main thread.
- **Voice Continuity (`ContinuousVoiceSession` & `SpeculativePlanner`):**
  - **Keep Listening After Task** *(off by default)*: Automatically reopens the mic after verified completion and TTS playback, stopping on "stop listening", Stop button, 2-minute silence, OTP handoff, screen lock, or app switch.
  - **Plan While Listening** *(off by default)*: Text-only speculative first-step request after 240ms partial transcript stability.
- **Live Streaming Ink, Styles & Shizuku Stylus Drawing (`ink/`, `DrawingFlowCoordinator`, `CanvasStylusInjector`):**
  - `draw_ink` styles (`InkStyle`: **Standard**, **Fine** with decimal coords/128 strokes/12 colors, and **Bold**) selectable per command or via Settings.
  - Guarded external canvas drawing (`draw_path`, `draw_paths`, `draw_shape`, `draw_ink(target="canvas")`) with optional **Shizuku stylus injection** (`input stylus motionevent`), region-aware pixel verification (`PixelVerifier`), pre-draw diagnostics (`DrawDebugRecorder`), and automatic fallback to the floating ink page.
- **Ground-Truth RunTrace & RunReport (`RunTrace`, `RunReport`, `RunVideoService`):**
  - Per-step native screenshots, overlaid tap coordinates, UI trees, and diffs exported as a shareable ZIP (`FileProvider` + `Downloads/LocalSkydive/`), with automatic pruning of expired runs/exports and optional `MediaProjection` MP4 recording.
- **Phase 1 Reliability & Privileged Tooling:**
  - **Shizuku UserService (`ISkydiveShizukuService.aidl`, `SkydiveShizukuUserService`, `ShizukuCommandPolicy`):** Policy-validated shell commands with throttled auto-binding and privileged secondary UI hierarchy dumps.
  - **Decision Caching (`DecisionCacheStore`):** Fingerprint-keyed LRU cache for safe navigation actions with strict safety exclusions and automatic eviction on miss/aborted/rejected replay.
  - **Deterministic Flow & OCR Helpers:** `DeterministicFlowEngine` for structured guarded flows and `UnlabeledNodeOcr` for matching OCR text to unlabeled nodes.
  - **Android 17 / 16KB Alignment Checker:** `scripts/check_16kb_alignment.py` verifies ELF `LOAD` segment alignment inside APKs.
- **Browser OAuth & Gemini Nano (`auth/`, `GeminiNanoClient`):**
  - PKCE loopback OAuth (`OAuthLoopbackService` `shortService`) for **ChatGPT Responses API** (`store=false`, SSE, RSA JWKS `id_token` verification) and **OpenRouter** temporary keys, encrypted via `SecurePrefs`.
  - **Gemini Nano** on-device system model support via ML Kit (`com.google.mlkit:genai-prompt:1.0.0`).
- **Live & Realtime Sessions (`live/`):**
  - **Realtime WebSocket (`RealtimeWsClient`):** Streams partial transcripts, UI tree text, and change-only thumbnails to `gpt-realtime` *(off by default)*.
  - **WebRTC Live Calls (`WebRtcLiveSession` + `LiveCallService`):** Explicit per-call `MediaProjection` + microphone consent, bidirectional audio/video with `gpt-live-1.2` (`io.github.webrtc-sdk:android:150.7871.10`), barge-in interruption, and auto-stop after 10 minutes, screen lock, or permission/model change *(off by default)*.

---

## 🏗️ Project Structure

```text
app/src/main/
├── java/com/localskydive/agent/
│   ├── MainActivity.kt              # 3-tab dark UI (Answers, Logs, Settings)
│   ├── accessibility/               # Accessibility service, SoM, DeepReading, gestures, Native Drag, IME search
│   ├── assistant/                   # Default Digital Assistant (VoiceInteractionService)
│   ├── auth/                        # Browser OAuth PKCE (ChatGPT Responses & OpenRouter) + loopback service
│   ├── config/                      # AgentPreferences & Android KeyStore SecurePrefs
│   ├── engine/                      # AgentOrchestrator, LocalVlmClient, GeminiNano, StepReview, Manual, Speculative
│   ├── ink/                         # Streaming ink model, SSE parser, floating canvas & PNG export
│   ├── live/                        # OpenAI Realtime WebSocket & WebRTC Live Call Service
│   ├── localtools/                  # Offline math, unit conversion, world clock, PROCESS_TEXT helper
│   ├── mcp/                         # Local MCP JSON-RPC server & External MCP client
│   ├── memory/                      # Two-tier SkillMemory, SKILL.md codec, LongTermMemory, TaskLedger
│   ├── models/                      # ModelCatalog (7 presets) & resumable HuggingFace downloader
│   ├── overlay/                     # Floating bar, answer card, pointer, email draft, step review overlays
│   ├── safety/                      # SafetyGuard & PromptInjectionSanitizer
│   ├── tile/                        # Quick Settings Tile
│   ├── tools/                       # AndroidToolBox, ShizukuBridge, NotificationListener, EmailDraftParser
│   ├── ui/                          # Interactive ItemPicker, Manual Handoff bridge, TextSelectionActivity
│   ├── virtualdisplay/              # Background Virtual Display controller (via Shizuku)
│   ├── voice/                       # Gemini Audio (Auto-VAD), TTS, ContinuousVoiceCoordinator
│   └── widget/                      # Home Screen Widget
├── java/org/webrtc/                 # Custom WebRTC video encoder helpers for Live Sessions
├── jniLibs/arm64-v8a/               # Prebuilt llama.cpp + Qualcomm Hexagon NPU / OpenCL libraries
└── res/                             # Adaptive launcher icon, dark Material UI layouts, strings, assistant xml
```

---

## 📱 Setup on Android

1. **Install the APK** (Android 11+ / `minSdk 30`, `arm64-v8a`).
2. Open the **⚙️ Settings** tab → **1. Permissions & Activation**:
   - Enable **Accessibility Service** for `LocalSkydive Agent`.
     - *Android 13+ / One UI note:* If the toggle is greyed out ("Restricted setting"), tap **Open App Info** → top-right menu (`⋮`) → **Allow restricted settings**, then return and enable it.
   - *(Optional)* Grant **Display Over Other Apps** (for the floating bar), **Microphone** (for voice), **Notification Access**, and link **Shizuku** (for shell tools & Virtual Display).
3. **Choose an AI Engine** (Section 4):
   - **🏠 Local (NPU):** Download a model preset in Section 3, then tap **▶️ Start Local Engine**.
   - **🌐 Cloud API:** Switch to **Cloud API**, choose a provider preset, paste your API key, and tap **💾 Save & Test Connection**.
4. Switch to **💬 Answers** (or launch the Floating Bar) and type or speak a command!

---

## 🛠️ Building from Source

### Requirements
- **JDK 17**
- **Android SDK** (`compileSdk = 34`, `minSdk = 30`, `targetSdk = 34`)
- **Android Studio** or **Gradle 8.2+**

### Build via Gradle
```bash
# Run unit tests
gradle testDebugUnitTest

# Build Debug APK
gradle assembleDebug
```

Or on Windows PowerShell:
```powershell
.\build.ps1
```

The APK will be generated at:
`app/build/outputs/apk/debug/app-debug.apk`

> **Note on Native Libraries:** `app/src/main/jniLibs/arm64-v8a/` bundles prebuilt `llama.cpp` and Qualcomm Hexagon HTP shared libraries (`*.so`). If you fork or host this repository, consider tracking `*.so` files with **Git LFS** or attaching them as release artifacts.

---

## 📄 License

This project is licensed under the **MIT License** — see [LICENSE](LICENSE) for details.
