package com.uoai.asr.runtime

/**
 * Direct JNI bridge to `libuoai_tinyasr.so` (Telegram TinyASR v10 static library + Silero VAD +
 * TinyLID + TinyPar). Kept strictly internal to `:asr` and guarded behind `AsrEngine`.
 */
object TinyAsrNative {
    @Volatile var isLibraryAvailable: Boolean = false
        private set

    init {
        isLibraryAvailable = runCatching {
            System.loadLibrary("uoai_tinyasr")
            true
        }.getOrDefault(false)
    }

    external fun nativeVersion(): Int

    external fun nativeInitEngine(
        modelPath: String,
        vadPath: String,
        parPath: String?,
        lidPath: String?,
    ): Long

    external fun nativeConfigureSession(
        handle: Long,
        language: String?,
        beamWidth: Int,
    ): String

    external fun nativeFeedPcm(
        handle: Long,
        pcm16kFloatArray: FloatArray,
    ): String

    external fun nativeFinalize(handle: Long): String

    external fun nativeTranscribeFile(
        handle: Long,
        pcm16kFloatArray: FloatArray,
        language: String?,
        beamWidth: Int,
    ): String

    external fun nativeSupportedLanguages(handle: Long): String

    external fun nativeRelease(handle: Long)

    external fun nativeInitLid(lidPath: String, vadPath: String?): Long

    external fun nativeDetectLanguage(
        lidHandle: Long,
        pcm16kFloatArray: FloatArray,
        candidatesCsv: String?,
    ): String

    external fun nativeReleaseLid(lidHandle: Long)
}
