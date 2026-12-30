# Universal Offline AI Provider (`com.uoai.provider`)

**Universal Offline AI Provider (UOAI Provider)** is an Android shared on-device AI inference layer that runs **Gemma 4 & Qwen LLMs**, **offline Speech-to-Text (ASR)**, and **offline neural Text-to-Speech (TTS)** locally on a user's device—exposing a secure, OpenAI-compatible loopback HTTP/SSE API (`http://127.0.0.1:8765/v1`) to authorized Android client apps alongside a full built-in ChatGPT-style offline chat workspace.

Instead of every Android app bundling multi-gigabyte model weights and separate native runtimes, UOAI Provider manages a single shared model lifecycle, hardware-aware memory budget, OS-verified client trust, and persistent background service.

---

## Current Release Snapshot (`v1.0.2`, `versionCode = 5`)

| Metric / Property | Verified Value |
|---|---|
| **Package ID** | `com.uoai.provider` |
| **Version** | `1.0.2` (`versionCode = 5`) |
| **Android SDK** | `minSdk 26` · `targetSdk 36` · `compileSdk 36` |
| **Toolchain** | JDK 17 · Gradle `8.14` · AGP `8.13.2` · Kotlin `2.3.21` · KSP `2.3.14` · NDK `28.2.13676358` |
| **ABI & Alignment** | `arm64-v8a` · All native `.so` libraries stripped and `0x4000` (16 KB) ELF page-aligned |
| **Release `.aab` Size** | **29.08 MB** (`30,491,121` bytes, R8 fullMode + resource shrinking + WebP icons) |
| **Release `.apk` Size** | **55.28 MB** (`arm64-v8a`) |
| **Automated Unit Tests** | **27 test suites · 124 tests · 0 failures** |

---

## Core Capabilities

### 1. Shared Local AI Inference Layer
- **Loopback-Only HTTP & SSE API (`127.0.0.1:8765/v1`):** Powered by embedded Ktor CIO—never binds to `0.0.0.0` or external interfaces.
- **Persistent Foreground Service (`ProviderService`):** Runs as `FOREGROUND_SERVICE_SPECIAL_USE` with `START_STICKY` and `android:stopWithTask="false"` so a loaded LLM and the local API server remain active in memory even after the user closes or swipes away the app, until explicitly stopped or unloaded.
- **OS-Verified Zero-Trust Client Access:** Client apps register via `Intent("com.uoai.provider.action.REGISTER")` (`startActivityForResult`), verified by Android OS `callingPackage` and single-signer APK SHA-256 certificate. Approved apps receive a per-client `uoai_<token>` (stored hashed with SHA-256 in Room) with granular permissions (`chat`, `streaming`, `toolCalling`, `speech_to_text`, `asr_model_control`, `text_to_speech`, `tts_model_control`) and token caps.
- **Safe Tool Calling:** Supports both client-owned OpenAI-style function schemas (`tools`) and provider-owned deterministic tools (`calculator`, `device_info`) via `use_provider_tools: true`.

### 2. On-Device LLM Runtime (`LiteRT-LM 0.19.1`)
- Runs `.litertlm` model bundles via `LiteRtLmRuntimeAdapter` with configurable `AUTO` / `CPU` / `GPU` / `NPU` backend selection and context windows from `512` up to `32,768` tokens.
- Supports **Gemma 4** (`gemma-4-e2b` Audio+Text, `gemma-4-e4b` Audio+Text, `gemma-4-12b`, `gemma-4-26b-a4b`, `gemma-4-31b`) and compact **Qwen** models (`qwen3-0.6b`, `qwen3.5-0.8b`).
- Resumable model downloads (`ResumableFileDownloader` via Ktor OkHttp), SHA-256 verification, hardware RAM checks, and local `.litertlm` file import.

### 3. ChatGPT-Style Chat-First Workspace & Rich Offline Rendering
- Opens directly into **Chats** with a unified navigation drawer (`New Chat`, searchable chat history with rename/delete, `Models` [LLM / ASR / TTS + Voice Lab], `Overview`, `Clients`, `Plugins`).
- **Multimodal Composer:** Unified attachment dialog supporting Files, Photos, Camera capture (`FileProvider`), Audio clips, Gemma 4 Video checks, and one-tap **real-time streaming voice-to-text** mic input directly into the prompt field.
- **Rich Offline Response Formatting:** Native Jetpack Compose renderers (zero WebView) for:
  - Block & inline **LaTeX math** (`MathRenderer.kt`) with `MathAxisLine` and expandable interactive `[Plot]` function graphs.
  - Animated Canvas **charts, function plots, and Mermaid flowcharts/sequence diagrams** (`ChartAndDiagramRenderer.kt`).
  - Syntax-highlighted fenced code blocks, callouts, task lists, and responsive GFM tables with `[View Chart | Show Table]` toggle (`MarkdownText.kt`).
  - Built-in assistant message **Listen** (TTS playback) and live token-per-second telemetry.

### 4. On-Device Speech-to-Text (ASR) & External Audio Providers (`:asr`)
- **Direct Gemma 4 Multimodal Audio (`gemma4`) — Preferred:** Native Conformer audio encoder in Gemma 4 E2B / E4B for multilingual and Hinglish transcription.
- **`whisper.cpp` (`whisper`):** 99-language offline Q5_1 models (`tiny`, `base`, `small`) compiled with ARMv8.2 FP16 + SDOT acceleration.
- **Cactus 4.0 Hinglish (`cactus`):** Lightweight 4-bit `akshar-v4`, `akshar-lite-v4`, and `shruti-hi` with Devanagari, Roman, or dual-script output.
- **Real-Time Chunked Voice Input:** `LiveAudioChunker` + `OrderedChunkProcessor` for live mic transcription in Chats and Voice Lab.
- **External Audio Inference Providers:** Optional user-configured OpenAI-compatible audio/chat or Gemini multimodal endpoints with API keys encrypted via Android Keystore (`AES-256-GCM`).

### 5. Offline Neural Text-to-Speech (TTS) (`:tts`)
- Powered by **`sherpa-onnx` v2.0.3** + **`piper-phonemize` v1.6.1** (trimmed `espeak-ng-data` for English, Hindi, and Malayalam).
- 7 curated voice families: **Piper Hindi** (Pratham, Priyamvada, Rohan), **Kokoro Multilingual v1.0** (EN+HI), **Piper English US** (Lessac), **PocketTTS** (zero-shot voice cloning), and **Piper Malayalam** (Meera).
- Hardware-aware RAM/VRAM compatibility matrix (`INT8` / `FP16` / `FP32`), bundled compressed mono MP3 voice previews, streaming `AudioTrack` playback, and HTTP endpoints (`/v1/audio/speech`, `/v1/audio/tts/*`).

---

## Repository Module Layout

| Module | Role |
|---|---|
| `:provider-app` | Main Android Jetpack Compose app (`com.uoai.provider`): chat-first UI, drawer navigation, `ProviderService`, `RegisterClientActivity`, Hilt DI graph |
| `:core` | Shared domain models, Room v2 database (`AppDatabase`, 10 entities), repositories, hardware profiler, Android Keystore `SecretVault`, error envelopes |
| `:inference` | LiteRT-LM `0.19.1` runtime adapter (`LiteRtLmRuntimeAdapter`), model catalog, resumable downloader, priority inference scheduler, tool-call orchestrator |
| `:asr` | `whisper.cpp` JNI engine, Cactus 4.0 Hinglish engine, Gemma 4 direct audio bridge, `LiveAudioChunker`, audio decoder, external inference HTTP providers |
| `:tts` | `sherpa-onnx` + `piper-phonemize` engine, TTS catalog & hardware-aware memory recommender, streaming audio playback, voice sample assets |
| `:provider-api` | Embedded Ktor CIO loopback HTTP/SSE server (`127.0.0.1:8765`), Bearer token auth, LLM / ASR / TTS routes, request cancellation & timeouts |
| `:client-management` | OS-verified client registration (`PackageManager` single-signer SHA-256), token issuance/revocation, per-client permissions |
| `:plugins` | Provider-owned deterministic tool registry (`calculator`, `device_info`) |
| `:sdk` | Lightweight Android client SDK (`sdk-release.aar`, zero model weights) with Keystore token storage, SSE streaming, cancellation, and auto-merged loopback manifest |
| `:android-integration` | Standalone Android integration helpers (retained in repo; not bundled in `:provider-app`) |
| `:sample-client` | Optional reference Android client app demonstrating `:sdk` integration (included when directory is present) |

---

## Build, Test & Release Commands

> **Prerequisite:** Use **JDK 17** (`JAVA_HOME`) and Android SDK `36` with NDK `28.2.13676358`.

```bash
# Run all unit tests across modules (27 suites, 124 tests)
./gradlew testDebugUnitTest

# Build & install debug APK on a connected arm64-v8a device
./gradlew :provider-app:installDebug

# Build signed production release Android App Bundle (.aab)
./gradlew :provider-app:bundleRelease

# Build signed production release APK
./gradlew :provider-app:assembleRelease

# Build standalone client SDK AAR (sdk/build/outputs/aar/sdk-release.aar)
./gradlew :sdk:assembleRelease
```

---

## Documentation Index

| Document | Audience & Contents |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | System architecture, module boundaries, Room v2 schema, persistent `ProviderService` lifecycle, and release optimization details |
| [docs/API_SPECIFICATION.md](docs/API_SPECIFICATION.md) | Complete HTTP/SSE API specification (`127.0.0.1:8765/v1`), authentication, tool calling, error codes, and SDK/direct HTTP guides |
| [docs/AUDIO_API_DOCUMENTATION.md](docs/AUDIO_API_DOCUMENTATION.md) | Full ASR (Gemma 4, Whisper, Cactus, external providers) and offline TTS (`sherpa-onnx`) endpoint reference & examples |
| [docs/CLIENT_INTEGRATION.md](docs/CLIENT_INTEGRATION.md) | Quickstart guide for integrating `:sdk` or building client apps against `com.uoai.provider` |
| [docs/EXTERNAL_DEVELOPER_HANDOVER.md](docs/EXTERNAL_DEVELOPER_HANDOVER.md) | Standalone handover guide for external Android teams integrating via `sdk-release.aar` or direct HTTP/SSE |
| [docs/BRD.md](docs/BRD.md) | Business Requirements Document & traceability matrix |
| [playstore-assets/PLAY_STORE_LISTING.md](playstore-assets/PLAY_STORE_LISTING.md) | Google Play Store listing copy, release notes, and binary size summary |
