-keep class com.uoai.tts.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}
-keep class com.github.csukuangfj.piper.phonemize.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class com.github.csukuangfj.piper.phonemize.** {
    native <methods>;
}
-keepclassmembers class com.uoai.tts.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.uoai.tts.**$$serializer { *; }
