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

### 2. Thinking Brain v3 (Levels 1–3 Autonomous Harness)
- **Level 1 — Thinking Agent Core (`engine/LivingPlan.kt`, `ReflectorEngine.kt`, `PostRunReflector.kt`, `AgentSkillLibrary.kt`, `AskUserBridge.kt`):**
  - **Living Plan & Goal Tracker:** Dynamic multi-step plan with `pending / in_progress / completed / blocked` statuses, updated live by the model (`plan_update`) and injected into every turn.
  - **Active Self-Reflection Critic:** Automatically detects stalls, repeated failed taps, and oscillating loops, injecting targeted recovery critique into the next turn.
  - **Dynamic `SKILL.md` Library (`assets/skills/` + `SkillLibraryActivity`):** Ships with 6 built-in markdown playbooks (WhatsApp, YouTube, Files & Docs, Settings, Web Research, Sandbox Python) plus optional post-run auto-learning of new reusable skills.
  - **Interactive `ask_user` Bottom Sheet (`AskUserActivity`):** Lets the agent pause and request a missing parameter, choice, or confirmation cleanly instead of guessing.
- **Level 2 — Stateful Harness & Background Super-Tools (`AgentSessionContext.kt`, `WebResearchTool.kt`, `ManagedMcpRegistry.kt`, `PersonalVaultStore.kt`, `TraceRedactor.kt`):**
  - **Stateful Multi-Turn Context & Artifact Store:** Tracks generated files and cross-turn summaries with adaptive output budgets (`OutputBudgetPolicy`) and strict `user`/`assistant` turn alternation.
  - **Safe Parallel Tool Batching (`tool_batch`):** Runs read-only background tools concurrently (`web_search`, `fetch_url`, `vault_get`, `read_device_file`, `get_device_info`, `list_apps`, `read_mcp_resource`, etc.) with zero UI interference.
  - **Web Research (`web_search` & `fetch_url`):** Built-in search and clean readable-text extraction with SSRF/DNS private-IP protection (`WebResearchTool`).
  - **Managed MCP Hub (`McpHubActivity`):** One-tap presets and custom MCP servers with per-tool approval policies (`AUTO`, `ASK`, `DENY`).
  - **Encrypted Personal Context Vault (`PersonalVaultActivity`):** AES-GCM KeyStore-backed facts (`vault_get` / `vault_set`) automatically redacted from RunTrace logs via `TraceRedactor`.
- **Level 3 — Document & On-Device OCR Studio (`ocr/`) + Rootless ARM64 Linux/Python Sandbox (`sandbox/`, `cpp/`):**
  - **Document & On-Device OCR Studio (`OcrStudioActivity`):** Native on-device PDF extraction (`pdfbox-android`), DOCX XML parsing (including tables), on-demand **Nuqta-Arabic-OCR-0.8B** (`llama.cpp` GGUF) and **PP-OCRv5 ONNX** (`onnxruntime-android` 16KB-aligned) models, plus optional **DeepSeek Files API** cloud parsing (`text_recognition` & `rich_layout_recognition`).
  - **Rootless ARM64 Linux & Python Sandbox (`SandboxStudioActivity`):** Runs Alpine Linux 3.20 + Python 3.12 (`openpyxl`, `pillow`, `pypdf`, `python-docx`, `beautifulsoup4`, `requests`, `lxml`, `markdown`, `tabulate`) and optional Node.js/npm/Git + CLI harnesses (`run_python`, `run_linux`, `sandbox_export`, `delegate_harness`) **without root** via 16KB-aligned ARM64 PRoot + PocketSpawn (`libproot_bin.so`, `libproot_loader.so`, `libpocketspawn.so`). Rootfs packages download on demand (zero bloat in the base APK), and exported files open directly via `FileProvider` and `Downloads/LocalSkydive/`.

### 3. Visual Grounding & Deep Screen Reading
- **Set-of-Mark (SoM) Overlays:** Draws numbered target badges `[0], [1], [2]...` directly over interactive UI elements before sending screenshots to vision models, eliminating blind coordinate guesses.
- **Deep Screen Reading:** Extracts rich `AccessibilityNodeInfo` metadata (`hintText`, `stateDescription`, `roleDescription`, `paneTitle`, `collectionInfo`, Compose `testTag`, action lists), performs lazy WebView retries, orders multi-script (LTR/RTL) text naturally, and supports `collect_list` for deduplicated scrolling list extraction.
- **Post-Action Verification & Self-Healing (`ScreenVerifier` & `TurnVerifier`):** Verifies structural UI diffs after every gesture, self-heals failed taps via `ACTION_CLICK` or clickable parents, and prevents infinite loops.
- **Turbo Decision Mode:** Optional fast step evaluation via Gemini Decisions API (`0` output tokens) for low-latency tapping and safety checks.

### 4. Smart Voice Input (STT) & Spoken Replies (TTS)
- **Voice Input:** Supports **Gemini Transcribe** with automatic voice activity detection (**Auto-VAD** silence cutoff), Android Online Speech, and Offline Local Speech.
- **Spoken Replies:** Supports **Google Gemini TTS** (multiple voices & styles), free **Microsoft Edge Neural TTS** (`EdgeTtsClient`, 10 voices across multilingual English & Arabic dialects, zero API key required), and native **Android TTS** with automatic fallback (`Gemini → Edge Free → Device`).

### 5. Android System Tools, Shizuku & Virtual Display
- **Built-in `AndroidToolBox`:** `list_apps`, `open_app`, `get_app_info`, `get_device_info` (including live RAM & storage stats), `open_uri`, `open_settings` (including `memory` / `device_care`), `open_saved_file` (HTML/SVG/PNG/PDF/XLSX/DOCX via `FileProvider`), `media_control`, `clipboard`, `read_file`, and `write_file`.
- **Shizuku Integration (Optional):** Execute safe shell commands (`dumpsys`, `settings`, `pm`, `cmd media_session`), fall back to a **Shizuku Secondary UI Tree** (`SecondaryUiTreeMerger`) when primary accessibility trees are sparse or incomplete WebViews, and run the agent inside an **off-screen Background Virtual Display** so you can keep using your phone while tasks run.

### 6. Two-Tier Skill Memory & Long-Term Memory
- **⚡ Instant Skills:** Tool-only commands are cached and replayed in `<50ms` with `0` tokens.
- **📖 Learned Playbooks:** Multi-step UI flows are recorded and injected as reference playbooks on future runs, with **export/import as `SKILL.md`**.
- **🕸️ Long-Term Memory:** Persistent preferences, facts, and entity relations with hybrid recall.

### 7. Built-in MCP Server & External MCP Client
- **On-Device MCP Server (JSON-RPC):** Expose your Android device's screen reading, gestures, notifications, and tools to external AI agents (e.g. Claude Desktop or local MCP clients) over localhost or Wi-Fi LAN with Bearer token auth.
- **External MCP Client & Managed Hub:** Connect LocalSkydive to external MCP servers with granular approval policies and invoke their tools from the agent loop.

### 8. Safety Guardrails & Floating Assistant
- **`SafetyGuard`:** Blocks banking/payment apps, purchase/transfer confirmations, and destructive shell commands; protects system permission dialogs and package installers.
- **Prompt Injection Sanitizer & Trace Redactor:** Filters adversarial prompt injections embedded in untrusted on-screen text and strips vault secrets from exported traces.
- **Smart Manual Handoff:** Pauses automatically for OTPs, passwords, or CAPTCHAs and lets you resume with one tap.
- **Floating Bar, Home Screen Widget & Quick Settings Tile:** Auto-hides during execution and restores when done.

### 9. Assistant UX, Offline Tools, Live Ink, OAuth & Realtime Sessions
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
  - **Shizuku UserService (`ISkydiveShizukuService.aidl`, `SkydiveShizukuUserService`, `ShizukuCommandPolicy`):** Policy-validated shell commands with throttled auto-binding and privileged secondary UI hierarchy dumps merged automatically via `SecondaryUiTreeMerger`.
  - **Screenshot Retry & Diagnostics (`ScreenshotRetryPolicy`):** Retries throttled `takeScreenshot` calls, reuses fresh frames within the same step, logs exact capture failure reasons, and notifies the model whenever no image is attached.
  - **Game / Canvas Screen Support (`CanvasScreenPolicy` + `wait` action):** Detects `SurfaceView`/`TextureView`-dominated game screens, evaluates actions by pixel diffs instead of static UI trees, stops cleanly rather than tapping blindly when captures fail, and adds a bounded `wait` action (1–5s) for loading/animations/turns.
  - **Decision Caching (`DecisionCacheStore`):** Fingerprint-keyed LRU cache for safe navigation actions with strict safety exclusions and automatic eviction on miss/aborted/rejected replay.
  - **Deterministic Flow & OCR Helpers:** `DeterministicFlowEngine` for structured guarded flows and `UnlabeledNodeOcr` for matching OCR text to unlabeled nodes.
  - **Android 17 / 16KB Alignment Checker:** `scripts/check_16kb_alignment.py` verifies ELF `LOAD` segment alignment inside APKs.
- **Browser OAuth & Gemini Nano (`auth/`, `GeminiNanoClient`):**
  - PKCE loopback OAuth (`OAuthLoopbackService` `shortService`) for **ChatGPT Responses API** (`store=false`, SSE, RSA JWKS `id_token` verification) and **OpenRouter** temporary keys, encrypted via `SecurePrefs`.
  - **Gemini Nano** on-device system model support via ML Kit (`com.google.mlkit:genai-prompt:1.0.0`).
- **Live & Realtime Sessions (`live/`):**
  - **Realtime WebSocket (`RealtimeWsClient`):** Streams partial transcripts, UI tree text, and change-only thumbnails to `gpt-realtime` *(off by default)*.
  - **WebRTC Live Calls (`WebRtcLiveSession` + `LiveCallService`):** Explicit per-call `MediaProjection` + microphone consent, bidirectional audio/video with `gpt-live-1.2` (`io.github.webrtc-sdk:android:150.7871.10`), barge-in interruption, and auto-stop after 10 minutes, screen lock, or permission/model change *(off by default)*.

### 10. Describe-a-Widget (Live Home Screen Widgets)
- **Describe it in your own words** (Settings → `🧩 Describe-a-Widget`): the model draws the layout and picks live data, e.g. a weather card with a chart, a water counter with a `+` button, or a countdown to an event in your calendar.
- **Live data & expressions:** free public HTTPS JSON APIs, manual editable `fields` (via the quick-edit sheet `WidgetInputActivity`), safe `calc` expressions, ranked `items`, the phone's calendar (read only, permission asked the first time a widget needs it), battery, notification count, dates, and live countdowns (with Arabic AM/PM time parsing fixes). Every source is tested before saving, and values the model hard-codes without a source are rejected.
- **Auto-refresh & resilience:** `WidgetSystemRefreshReceiver` automatically refreshes widgets and re-arms tick alarms on reboot (`BOOT_COMPLETED`), app updates, time/timezone changes, and midnight date changes.
- **Interaction:** counters, toggles, quick-edit input fields, pages, refresh, and open-link/open-app buttons. A command button only opens LocalSkydive with the command typed in; nothing runs until you tap Run.
- **Several designs at once:** each home screen widget can show a different design, and resizing switches between a wide and a compact layout. Long-press a widget → Settings to change its design.
- **Data only, no code:** the model returns a validated JSON design (`widget/AgentWidgetSpec.kt`) that the app renders natively. Requests to local networks and IP addresses are blocked.
- **Privacy:** your description, and data fetched from public APIs while designing, go to the AI model you selected. Calendar events are read and shown on the phone only.

---

## 🏗️ Project Structure

```text
app/src/main/
├── assets/
│   ├── licenses/                    # Third-party open-source notices (PRoot GPL-2.0, talloc LGPL-3.0, etc.)
│   └── skills/                      # Built-in SKILL.md playbooks (WhatsApp, YouTube, Docs, Settings, Web, Sandbox)
├── cpp/                             # Optional CMake/NDK 27 build for 16KB-aligned ARM64 PRoot + PocketSpawn
├── java/com/localskydive/agent/
│   ├── MainActivity.kt              # 3-tab dark UI (Answers, Logs, Settings) + Thinking Brain Studios launcher
│   ├── accessibility/               # Accessibility service, SoM, DeepReading, gestures, Native Drag, IME search
│   ├── assistant/                   # Default Digital Assistant (VoiceInteractionService)
│   ├── auth/                        # Browser OAuth PKCE (ChatGPT Responses & OpenRouter) + loopback service
│   ├── config/                      # AgentPreferences & Android KeyStore SecurePrefs
│   ├── engine/                      # AgentOrchestrator, LivingPlan, Reflector, SessionContext, LocalVlmClient, StepReview
│   ├── ink/                         # Streaming ink model, SSE parser, floating canvas & PNG export
│   ├── live/                        # OpenAI Realtime WebSocket & WebRTC Live Call Service
│   ├── localtools/                  # Offline math, unit conversion, world clock, PROCESS_TEXT helper
│   ├── mcp/                         # Local MCP JSON-RPC server, External MCP client & ManagedMcpRegistry
│   ├── memory/                      # AgentSkillLibrary, PersonalVaultStore, SkillMemory, LongTermMemory, TaskLedger
│   ├── models/                      # ModelCatalog (7 presets) & resumable HuggingFace downloader
│   ├── ocr/                         # PDF/DOCX extraction, Nuqta-Arabic-OCR, PP-OCRv5 ONNX, DeepSeek Files API, OCR Studio
│   ├── overlay/                     # Floating bar, answer card, pointer, email draft, step review overlays
│   ├── safety/                      # SafetyGuard, PromptInjectionSanitizer & TraceRedactor
│   ├── sandbox/                     # Rootless ARM64 PRoot runner, Alpine/Python installer, SandboxExporter, Sandbox Studio
│   ├── tile/                        # Quick Settings Tile
│   ├── tools/                       # AndroidToolBox, WebResearchTool, ShizukuBridge, NotificationListener, SavedFilePolicy
│   ├── ui/                          # AskUserActivity, SkillLibraryActivity, McpHubActivity, PersonalVaultActivity, Pickers
│   ├── virtualdisplay/              # Background Virtual Display controller (via Shizuku)
│   ├── voice/                       # Gemini Audio (Auto-VAD), TTS, ContinuousVoiceCoordinator
│   └── widget/                      # Home Screen Widget & Describe-a-Widget (schema, canvas layout, live data)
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

> **Note on Native Libraries & Optional PRoot Sandbox Build:**
> - `app/src/main/jniLibs/arm64-v8a/` bundles prebuilt `llama.cpp` and Qualcomm Hexagon HTP shared libraries (`*.so`). If you fork or host this repository, consider tracking `*.so` files with **Git LFS** or attaching them as release artifacts.
> - The optional **Rootless ARM64 PRoot Sandbox** CMake build (`app/src/main/cpp/CMakeLists.txt`) activates automatically when **Android NDK 27** + **CMake 3.22.1** and the third-party upstream PRoot/talloc sources (`app/src/main/cpp/third_party/{proot,talloc,android-shmem}`) are present (or forced via `-PsandboxNativeBuild=true`). Without them, the rest of the app builds cleanly with zero NDK requirement. See `app/src/main/assets/licenses/` for third-party license notices (GPL-2.0, LGPL-3.0, Apache-2.0, BSD-3-Clause).
> - Run `python scripts/check_16kb_alignment.py app/build/outputs/apk/debug/app-debug.apk` to verify 16KB ELF `LOAD` alignment for all packaged `arm64-v8a` shared libraries.

---

## 📄 License

This project is licensed under the **MIT License** — see [LICENSE](LICENSE) for details.
