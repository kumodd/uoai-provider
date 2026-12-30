# Business Requirements Document (BRD) — Universal Offline AI Provider

## 1. Executive Summary
**Universal Offline AI Provider** (`com.uoai.provider`, `v1.0.2`, `versionCode = 5`) is an on-device Android AI infrastructure application and offline AI workspace. It loads and manages shared **LiteRT-LM (`.litertlm`)** LLMs (**Gemma 4** & **Qwen**), offline **Speech-to-Text (ASR)** engines (Direct Gemma 4 Audio, `whisper.cpp`, Cactus 4.0 Hinglish, plus optional external audio providers), and offline neural **Text-to-Speech (TTS)** (`sherpa-onnx` + `piper-phonemize`), exposing them over a loopback-only (`127.0.0.1:8765`) OpenAI-compatible HTTP + SSE API alongside a full built-in ChatGPT-style multimodal chat workspace.

**Core Principle:** *One shared on-device AI inference layer, one provider application, multiple independent client applications.*

## 2. Requirements Traceability Matrix

| Requirement | Summary | Implementation Location | Status |
|---|---|---|---|
| **FR-01** | LLM Model Management (Resumable download, local `.litertlm` import, SHA-256 verification, hardware RAM checks, load/unload, 8 lifecycle states) | `:inference` (`ModelManager.kt`, `ResumableFileDownloader.kt`, `ModelState.kt`) | Verified on device |
| **FR-02** | Local AI API Server (`127.0.0.1:8765`, LLM `/v1/health`, `/v1/models`, `/v1/capabilities`, `/v1/chat/completions`, `/v1/cancel`, plus `/v1/audio/*` ASR & TTS routes) | `:provider-api` (`KtorLocalHttpServer.kt`, `ProviderApi.kt`) | Verified on device |
| **FR-03** | Shared LiteRT-LM Inference Engine (`0.19.1`, Gemma 4 E2B/E4B/12B/26B-A4B/31B & Qwen 3/3.5, `512–32,768` context, `AUTO/CPU/GPU/NPU`) | `:inference` (`DefaultInferenceEngine.kt`, `LiteRtLmRuntimeAdapter.kt`) | Verified on device |
| **FR-04** | Inference Queue & Priority Scheduling (FIFO + priority, `16` global / `4` per-client limits, per-request cancellation) | `:inference` (`DefaultInferenceEngine.kt`) | Verified (`27` suites, `124` unit tests, `0` failures) |
| **FR-05** | Client Application Registration (OS `callingPackage` + single-signer SHA-256 certificate pinning, Room-stored SHA-256 token hashes, granular permissions) | `:client-management` (`RegistrationActivity.kt`, `CallerIdentityResolver.kt`, `ClientRepository.kt`) | Verified on device |
| **FR-06** | Reusable Kotlin Android Client SDK (AAR, zero weights, Keystore token vault, auto-merged loopback manifest & R8 rules) | `:sdk` (`UniversalAIClient.kt`, `ApiClient.kt`, `TokenStore.kt`) | Verified (`sdk-release.aar`) |
| **FR-07** | Client Configuration Format (`model = "auto"` default, dynamic `/v1/capabilities`) | `:sdk` (`Models.kt`) | Verified |
| **FR-08** | Tool Calling & Plugin Architecture (Client-owned `tools` & provider-owned `PluginManager` with deterministic `calculator` and `device_info`) | `:inference`, `:plugins` (`ToolCallingSupport.kt`, `PluginManager.kt`, `BuiltinTools.kt`) | Verified |
| **FR-09** | ChatGPT-Style Chat-First Workspace & Rich Offline Rendering (Unified drawer, searchable chat history, multimodal Files/Photos/Camera/Audio dialog, real-time voice input, native Compose LaTeX math/plots/charts/Mermaid/code/tables, assistant TTS playback) | `:provider-app` (`ChatsScreen.kt`, `ChatViewModel.kt`, `MarkdownText.kt`, `MathRenderer.kt`, `ChartAndDiagramRenderer.kt`) | Verified on device |
| **FR-10** | Dedicated Client, Model & Plugin Management Screens (`Models` [LLM/ASR/TTS + Voice Lab], `Overview`, `Clients`, `Plugins`) | `:provider-app` (`ModelsScreen.kt`, `DashboardScreen.kt`, `ClientsScreen.kt`, `PluginsScreen.kt`) | Verified on device |
| **FR-11** | On-Device ASR & External Audio Inference (Direct Gemma 4 Audio, `whisper.cpp` Q5_1, Cactus 4.0 Hinglish, real-time `LiveAudioChunker`, Keystore-encrypted external providers) | `:asr`, `:provider-api` | Verified on device |
| **FR-12** | On-Device Neural TTS (`sherpa-onnx` v2.0.3 + `piper-phonemize`, 7 voice families, hardware-aware INT8/FP16/FP32 RAM guard, streaming playback, `/v1/audio/speech`) | `:tts`, `:provider-api` | Implemented & tested |
| **FR-13** | Optional Android Automation Subsystem (Separated from `:provider-app`; allow-listed intents + opt-in Accessibility boundary) | `:android-integration` | Retained standalone |
| **Section 7** | Room v2 Database (`AppDatabase`, `MIGRATION_1_2`) with 10 entities (8 provider/client/audit/model/plugin tables + `chat_sessions` & `chat_messages` for built-in Chats; external client API prompts are never stored) | `:core` (`Entities.kt`, `Daos.kt`, `AppDatabase.kt`) | Verified |
| **Section 8** | Persistent Android Service Lifecycle (`ProviderService`, `FOREGROUND_SERVICE_SPECIAL_USE`, `START_STICKY`, `android:stopWithTask="false"` so loaded LLMs remain resident across app close; stale request cleanup on startup) | `:provider-app` (`ProviderService.kt`, `ProviderApplication.kt`) | Verified on device |
| **Section 9** | Production Release Optimization & Play Compliance (`arm64-v8a`, R8 fullMode + resource shrinking, 16 KB ELF page alignment, `29.08 MB` signed `.aab`, `55.28 MB` `.apk`) | `provider-app/build.gradle.kts`, `proguard-rules.pro` | Verified (`jarsigner` + `readelf` + `bundleRelease`) |
