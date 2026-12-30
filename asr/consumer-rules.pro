# Keep JNI native bridges and C++ callback entry points
-keep class com.uoai.asr.runtime.WhisperNative** { *; }
-keep class com.uoai.asr.runtime.CactusNative** { *; }
-keep class com.uoai.asr.runtime.TinyAsrNative** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.uoai.asr.** {
    native <methods>;
}
-keepclassmembers class * {
    void onSegment(int, long, long, java.lang.String, float);
}

# Preserve Kotlinx Serialization models & generated serializers
-keep @kotlinx.serialization.Serializable class com.uoai.asr.** { *; }
-keepclassmembers class com.uoai.asr.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.uoai.asr.**$$serializer { *; }

