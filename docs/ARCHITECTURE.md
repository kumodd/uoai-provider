# Universal Offline AI Provider — Architecture

## System Overview

```text
+---------------------------------------------------------------------------------------------------+
|                             Provider App (:provider-app, com.uoai.provider)                       |
|  ChatGPT-Style Chat-First UI (Chats + Rich Native Renderers: LaTeX Math, Canvas Charts/Mermaid,   |
|  Code/Tables, Multimodal Attachments, Real-Time Voice Input, TTS Playback)                        |
|  Unified Navigation Drawer: New Chat | Search & History | Models (LLM/ASR/TTS + Voice Lab) |      |
|                             Overview | Clients | Plugins                                          |
|  RegisterClientActivity (OS-verified IPC)  |  ProviderService (START_STICKY, stopWithTask=false)  |
+------------------------------------------------+--------------------------------------------------+
                                                 |
       +-----------------------------------------+-----------------------------------------+
       v                                         v                                         v
+------------------------+            +-----------------------+               +------------------------+
|  Client Management     |            |  Local Provider API   |               |  Inference (:inference)|
|  (:client-management)  |            |  (:provider-api)      |               |  LiteRT-LM 0.19.1      |
|  - OS caller pkg +     |            |  - Ktor CIO loopback  |               |  - Gemma 4 & Qwen      |
|    SHA-256 cert pin    |            |    127.0.0.1:8765/v1  |               |    (.litertlm)         |
|  - Token hash vault    |            |  - LLM, ASR & TTS     |               |  - CPU / GPU / NPU     |
|  - Per-client perms    |            |    HTTP & SSE routes  |               |  - 512..32K context    |
+-----------+------------+            +-----------+-----------+               |  - Priority scheduler  |
            |                                     |                           |  - Resumable download  |
            |                  +------------------+------------------+        +-----------+------------+
            |                  v                                     v                    |
            |       +------------------------+          +------------------------+        |
            |       |  ASR Engine (:asr)     |          |  TTS Engine (:tts)     |        |
            |       |  - Gemma 4 direct audio|          |  - sherpa-onnx v2.0.3  |        |
            |       |  - whisper.cpp (JNI)   |          |  - piper-phonemize     |        |
            |       |  - Cactus 4.0 Hinglish |          |  - 7 voice families    |        |
            |       |  - LiveAudioChunker    |          |  - RAM/VRAM guard      |        |
            |       |  - External providers  |          |  - Streaming playback  |        |
            |       +-----------+------------+          +-----------+------------+        |
            |                   |                                   |                     |
            +-------------------+-----------------+-----------------+---------------------+
                                                  v
                                +------------------------------------+
                                |          Core (:core)              |
                                |  - Room v2 DB (10 entities)        |
                                |  - Keystore SecretVault (AES-GCM)  |
                                |  - Hardware & memory profiler      |
                                |  - Domain models & error envelopes |
                                +------------------------------------+
                                                  ^
                                +------------------------------------+
                                |        Plugins (:plugins)          |
                                |  - calculator, device_info         |
                                +------------------------------------+

External Android Client Apps  ──(Intent REGISTER + Loopback HTTP/SSE 127.0.0.1:8765)──>  :provider-api
  (Optionally using :sdk AAR — zero model weights, Keystore token vault, auto-merged manifest)
```

---

## Module Boundaries

1. **`:provider-app`**
   - Jetpack Compose (`Compose BOM 2025.04.01`) application using a **chat-first architecture**: launches directly into `ChatsScreen` with a unified navigation drawer (`New Chat`, searchable chat history with rename/delete, `Models` [LLM / ASR / TTS + Voice Lab], `Overview`, `Clients`, `Plugins`).
   - **Native Rich Response Rendering (offline, zero WebView):**
     - `MarkdownText.kt`: Streaming Markdown with syntax-highlighted fenced code blocks, callouts, task lists, and responsive GFM tables with `[View Chart | Show Table]` toggle.
     - `MathRenderer.kt`: Block & inline LaTeX math renderer with `MathAxisLine` and expandable interactive `[Plot]` function graphs.
     - `ChartAndDiagramRenderer.kt`: Animated Canvas bar/line/pie charts, mathematical function plots, and Mermaid flowcharts & sequence diagrams.
   - **Multimodal & Voice Input:** Attachment picker dialog (`Files`, `Photos`, `Camera` via `FileProvider`, `Audio`, Gemma 4 `Video` validation), one-tap real-time chunked mic transcription into the chat composer, and inline assistant TTS playback (`Listen`).
   - Hosts `ProviderService` (`FOREGROUND_SERVICE_SPECIAL_USE`, `START_STICKY`, `android:stopWithTask="false"`) and `RegisterClientActivity`.
   - Hilt DI (`2.58`) wires all feature modules cleanly.

2. **`:core`**
   - Shared domain entities, enums, configuration models, hardware/RAM profiler, Android Keystore `SecretVault` (`AES-256-GCM`), and structured API error envelopes.
   - **Room v2 Database (`AppDatabase`, `MIGRATION_1_2`)** containing **10 entities**:
     - Provider/API metadata (`8` tables): `registered_clients`, `client_credentials`, `inference_requests`, `models`, `plugins`, `plugin_tools`, `permissions`, `audit_logs`.
     - Built-in Provider Chats (`2` tables): `chat_sessions`, `chat_messages` (cascade delete, indexed by `updated_at`, `session_id`, `order_index`).
   - **Client Privacy Boundary:** External client app prompts and responses arriving over `/v1/chat/completions` are **never persisted** in the database—only request metadata (client ID, status, latency, token counts) is logged.

3. **`:inference`**
   - **LiteRT-LM `0.19.1` Runtime (`LiteRtLmRuntimeAdapter`):** Exclusively runs `.litertlm` bundles (legacy MediaPipe / `.task` / Gemma 3 support has been removed).
   - Supports **Gemma 4** (`gemma-4-e2b` Audio+Text, `gemma-4-e4b` Audio+Text, `gemma-4-12b`, `gemma-4-26b-a4b`, `gemma-4-31b`) and compact **Qwen** (`qwen3-0.6b`, `qwen3.5-0.8b`) models.
   - Configurable hardware backend (`AUTO`, `CPU`, `GPU`, `NPU`), context window (`512`–`32,768`), max output tokens (up to `32,768`), and sampling (`temperature`, `top_p`, `top_k`).
   - `ModelManager` + `ResumableFileDownloader` (Ktor OkHttp with HTTP Range resume, SHA-256 checksum verification, local `.litertlm` import).
   - `InferenceScheduler`: single-worker sequential inference queue (`16` global / `4` per client), priority scheduling, and per-request cancellation.
   - `ToolCallOrchestrator`: parses structured `<tool_call>` payloads for both client-owned `tools` and provider-owned `use_provider_tools`.

4. **`:asr`**
   - Multi-engine speech-to-text stack:
     - **Direct Gemma 4 Multimodal (`gemma4`):** Passes raw audio directly into Gemma 4 E2B/E4B's Conformer audio encoder (preferred engine).
     - **`whisper.cpp` (`whisper`):** JNI-compiled `libwhisper_jni.so` (`arm64-v8a`, ARMv8.2 FP16 + SDOT) supporting `tiny`, `base`, and `small` Q5_1 models across 99 languages.
     - **Cactus 4.0 Hinglish (`cactus`):** 4-bit `akshar-v4`, `akshar-lite-v4`, and `shruti-hi` with Devanagari, Roman, or dual-script output.
     - **Real-Time Mic Transcription:** `LiveAudioChunker` + `OrderedChunkProcessor` for streaming microphone speech directly into Chats and Voice Lab.
     - **External Audio Inference Providers:** Pluggable HTTP routing to OpenAI-compatible audio/chat or Google Gemini multimodal endpoints with Keystore-encrypted API keys.
   - Unified media decoder (`WAV`, raw `PCM`, `MP3`, `M4A`/`MP4`/`AAC`, `OGG`/`Opus`, `FLAC` -> 16 kHz mono PCM).

5. **`:tts`**
   - Offline neural TTS powered by **`sherpa-onnx` v2.0.3** + **`piper-phonemize` v1.6.1** (packaged via local Maven repo `tts/local-maven`).
   - Trimmed `espeak-ng-data` keeping `en_dict`, `hi_dict`, `ml_dict`, and core phoneme tables to minimize APK/AAB size.
   - 7 curated voice families: Piper Hindi (`Pratham`, `Priyamvada`, `Rohan`), Kokoro Multilingual v1.0 (`EN+HI`), Piper English US (`Lessac`), PocketTTS (zero-shot voice cloning), and Piper Malayalam (`Meera`).
   - Hardware-aware RAM/VRAM compatibility matrix (`INT8` / `FP16` / `FP32`), bundled compressed mono MP3 voice previews (`tts_samples/`), and low-latency streaming `AudioTrack` playback.

6. **`:provider-api`**
   - Embedded Ktor CIO (`3.1.2`) server bound strictly to `127.0.0.1:8765`.
   - Routes:
     - Core LLM: `GET /v1/health`, `GET /v1/models`, `GET /v1/capabilities`, `POST /v1/chat/completions` (JSON + SSE), `POST /v1/cancel`.
     - ASR & External Audio: `GET /v1/audio/status`, `GET /v1/audio/models`, `GET/POST/DELETE /v1/audio/providers`, `POST /v1/audio/transcriptions`, `POST /v1/audio/stream`, `POST /v1/audio/models/load`, `POST /v1/audio/models/unload`.
     - TTS: `GET /v1/audio/tts/models`, `GET /v1/audio/tts/recommend`, `POST /v1/audio/speech`, `POST /v1/audio/tts/models/load`, `POST /v1/audio/tts/models/unload`.
   - Enforces Bearer token verification, per-client permission checks, `2 MiB` max request body (LLM) / `25 MiB` upload cap (ASR), and `300 s` request timeout.

7. **`:client-management`**
   - `PackageManager` single-signer SHA-256 certificate verification + `callingPackage` inspection during `RegisterClientActivity`.
   - Token generation (`uoai_<random>`), SHA-256 hashing before Room storage, per-client permission & token-cap enforcement, and instant revocation.

8. **`:plugins`**
   - Deterministic, offline-only provider tools (`calculator`, `device_info`) exposed when a client sets `use_provider_tools: true`.

9. **`:sdk`**
   - Standalone lightweight Android client library (`sdk-release.aar`, zero model weights or native libraries) providing Keystore-backed token storage, registration Intent helpers, preflight health/capability checks, streaming SSE `Flow`, cancellation, and auto-merged loopback `networkSecurityConfig` + R8 `consumer-rules.pro`.

10. **`:android-integration` & `:sample-client`**
    - `:android-integration` is retained in the repository for standalone Android integration helpers and is not bundled into `:provider-app`.
    - `:sample-client` (optional module when present) demonstrates `:sdk` usage in an external client app.

---

## Persistent Service Lifecycle (`ProviderService`)

- `ProviderService` runs as an Android foreground service (`FOREGROUND_SERVICE_SPECIAL_USE`) with **`START_STICKY`** and **`android:stopWithTask="false"`**.
- Because UOAI Provider serves as a **shared local AI layer for other apps**, once a model is loaded and the API server is running, swiping away or closing the UOAI Provider UI keeps both the Ktor loopback server (`127.0.0.1:8765`) and the loaded LLM resident in memory.
- Users retain full control via the persistent notification or the app's **Overview / Models** screens to explicitly stop the API server or unload models to reclaim RAM.
- Client apps should still handle `ProviderNotRunningException` / `ModelNotReadyException` gracefully (e.g., after device reboot, manual stop, or OS low-memory kill) by offering a one-tap **Open Provider** action.

---

## Security & Trust Model

- **Loopback Only:** Ktor binds strictly to `127.0.0.1:8765`; never reachable over Wi-Fi or cellular interfaces.
- **OS-Verified Registration:** `RegisterClientActivity` reads `callingPackage` from the Android Binder/ActivityManager (`startActivityForResult`) and pins the caller's single-signer SHA-256 certificate. Multi-signer APKs and spoofed extras are rejected.
- **Credential Hygiene:** Client Bearer tokens are returned once via `RESULT_OK` and stored only as SHA-256 hashes in Room. External audio provider API keys are encrypted in Android Keystore (`AES-256-GCM`) and never returned by API endpoints.
- **Request Isolation:** `/v1/cancel` verifies that the authenticated client owns the target `request_id`.

---

## Build, Native Libraries & Release Optimization (`v1.0.2`)

- **Target ABI:** `arm64-v8a` (`minSdk 26`, `targetSdk 36`, `compileSdk 36`, NDK `28.2.13676358`).
- **16 KB Page-Size Compliance:** All 8 packaged native `.so` libraries are stripped and verified `0x4000` (16 KB) ELF `PT_LOAD` aligned for Android 15+/16 Play Store compatibility.
- **App Size Optimization (`48.17 MB` -> `29.08 MB` `.aab`, `-39.6%`):**
  - R8 fullMode code shrinking + resource shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`).
  - Launcher mipmaps converted to WebP; bundled TTS preview samples compressed to mono MP3; `espeak-ng-data` trimmed to active languages (`en`, `hi`, `ml` + core phoneme tables).
  - Unused transitive native libraries (`libsherpa-onnx-c-api.so`, `libsherpa-onnx-cxx-api.so`) and desktop `jansi` artifacts excluded from packaging; `localeFilters = ["en"]`.
- **Verification:** `27` unit test suites, `124` tests, `0` failures (`./gradlew testDebugUnitTest`).
