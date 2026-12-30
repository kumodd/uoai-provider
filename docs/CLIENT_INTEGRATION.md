# Client Integration & Build Guide

## 1. Prerequisites & Toolchain
- **JDK 17** is required for Gradle `8.14` / AGP `8.13.2` / Kotlin `2.3.21`:
  ```bash
  export JAVA_HOME=$(/usr/libexec/java_home -v 17)
  ```
- **Android SDK & NDK:** `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`, NDK `28.2.13676358`, ABI `arm64-v8a`.

## 2. Building the Project, SDK AAR, and Release Bundle
```bash
# Run all unit tests across all modules (27 suites, 124 tests)
./gradlew testDebugUnitTest

# Assemble the Provider debug APK and reusable Client SDK AAR
./gradlew :provider-app:assembleDebug :sdk:assembleRelease

# Build signed production release Android App Bundle (.aab) and release APK
./gradlew :provider-app:bundleRelease :provider-app:assembleRelease

# Optional: if :sample-client is present in your workspace
./gradlew :sample-client:assembleDebug
./gradlew :sample-client:assembleDebug -PclientAppId=com.uoai.sample2
```

Artifacts produced:
- Signed Release AAB: `provider-app/build/outputs/bundle/release/provider-app-release.aab` (`29.08 MB`, R8 fullMode + resource shrinking + 16 KB aligned `.so` libs)
- Signed Release APK: `provider-app/build/outputs/apk/release/provider-app-release.apk` (`55.28 MB`, `arm64-v8a`)
- Client SDK AAR: `sdk/build/outputs/aar/sdk-release.aar` (~90–112 KB, zero model weights or native libraries)

## 3. Integrating the Kotlin SDK (`:sdk`)

### AndroidManifest.xml
`sdk-release.aar` automatically merges `INTERNET`, `<queries><package android:name="com.uoai.provider" /></queries>`, and a loopback-only `networkSecurityConfig` (`127.0.0.1` / `localhost`). If you are integrating without the AAR or overriding `networkSecurityConfig`, declare:
```xml
<uses-permission android:name="android.permission.INTERNET" />
<queries>
    <package android:name="com.uoai.provider" />
</queries>
```

### Registration & Approval Flow
```kotlin
val ai = UniversalAIClient(context)

// 1. One-time registration via OS-verified startActivityForResult
if (!ai.isRegistered) {
    startActivityForResult(ai.registrationIntent(), REQ_REGISTER)
}

// 2. In onActivityResult: stores the token encrypted via Android Keystore
override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    if (requestCode == REQ_REGISTER) {
        when (val res = ai.handleRegistrationResult(resultCode, data)) {
            RegistrationResult.Approved -> { /* Ready to connect */ }
            is RegistrationResult.Denied -> { /* Handle rejection: res.code, res.message */ }
        }
    }
}
```

### Non-Streaming & Streaming Inference
Use `"auto"` (the SDK default) so requests route automatically to whichever LiteRT-LM model (Gemma 4 or Qwen) is currently loaded on the provider:
```kotlin
// Verify provider health & token validity
val health = ai.connect()

// Non-streaming generation
val response = ai.generate(
    prompt = "Explain neural networks in one sentence.",
    model = "auto",
    maxTokens = 128
)
println(response.text)

// Streaming generation (cancelling the Flow collector automatically cancels the provider request)
ai.generateStream(
    prompt = "Explain deep learning.",
    maxTokens = 256
).collect { token ->
    print(token)
}
```

### Client-Owned & Provider-Owned Tools
```kotlin
// Requesting a client-owned tool call
val docTool = ClientToolSpec(
    name = "read_selected_document",
    description = "Read the currently open note in the client app",
    parameters = buildJsonObject { put("type", "object") }
)
val result = ai.generate(
    prompt = "Summarize my currently selected document.",
    tools = listOf(docTool)
)
if (result.toolCalls.isNotEmpty()) {
    // Execute the function inside the client app, then send the role="tool" message back via ai.chat(...)
}

// Allowing provider-owned safe tools (e.g. calculator, device_info)
val calcAnswer = ai.generate(
    prompt = "What is (12.5 * 4) + 3?",
    useProviderTools = true
)
```

### Audio (ASR & TTS) and Full Handover Docs
- For Speech-to-Text (`/v1/audio/transcriptions`, `/v1/audio/stream`) and offline Text-to-Speech (`/v1/audio/speech`, `/v1/audio/tts/*`), see [AUDIO_API_DOCUMENTATION.md](AUDIO_API_DOCUMENTATION.md).
- For the complete external developer integration playbook (both `:sdk` AAR and direct OkHttp/SSE), see [EXTERNAL_DEVELOPER_HANDOVER.md](EXTERNAL_DEVELOPER_HANDOVER.md) and [API_SPECIFICATION.md](API_SPECIFICATION.md).
