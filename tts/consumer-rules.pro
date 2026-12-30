# Keep Sherpa-ONNX TTS JNI configs, data models, and native methods (allow R8 to strip unused ASR/KWS/VAD APIs)
-keep class com.k2fsa.sherpa.onnx.OfflineTts** { *; }
-keep class com.k2fsa.sherpa.onnx.GeneratedAudio { *; }
-keep class com.k2fsa.sherpa.onnx.GenerationConfig { *; }
-keep class com.k2fsa.sherpa.onnx.QnnConfig { *; }
-keep class com.k2fsa.sherpa.onnx.HomophoneReplacerConfig { *; }
-keep class com.k2fsa.sherpa.onnx.WaveData { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}

# Keep Piper phonemizer JNI bridge
-keep class com.github.csukuangfj.piper.phonemize.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.github.csukuangfj.piper.phonemize.** {
    native <methods>;
}

# Keep Sherpa-ONNX TTS JNI callback signatures (R8 fullMode otherwise strips/renames Function1.invoke([F)Ljava/lang/Integer;)
-keep interface kotlin.jvm.functions.Function1 {
    public java.lang.Object invoke(java.lang.Object);
}
-keepclassmembers class com.uoai.tts.** implements kotlin.jvm.functions.Function1 {
    public java.lang.Integer invoke(float[]);
    public java.lang.Object invoke(java.lang.Object);
}

# Preserve Kotlinx Serialization models & generated serializers
-keep @kotlinx.serialization.Serializable class com.uoai.tts.** { *; }
-keepclassmembers class com.uoai.tts.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.uoai.tts.**$$serializer { *; }
