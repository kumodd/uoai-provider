# UOAI Provider (com.uoai.provider) Release R8 / ProGuard Rules

# Serialization & reflection metadata required by Kotlinx Serialization / Room / Retrofit-like signatures
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations

# Preserve Kotlinx Serialization models & generated companion serializers across all UOAI modules
-keep @kotlinx.serialization.Serializable class com.uoai.** { *; }
-keepclassmembers class com.uoai.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.uoai.**$$serializer { *; }

# Keep Room databases, entities, and DAOs intact
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class com.uoai.** { *; }
-keep @androidx.room.Dao interface com.uoai.** { *; }

# Keep manifest entry points
-keep class com.uoai.provider.registration.RegistrationActivity { *; }
-keep class com.uoai.provider.service.ProviderService { *; }

# Keep JNI native methods and LiteRT-LM runtime / callback classes (exclude unused ReflectionTool/Tool* so R8 strips kotlin-reflect)
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class !com.google.ai.edge.litertlm.ReflectionTool*, !com.google.ai.edge.litertlm.Tool**, com.google.ai.edge.litertlm.** { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    *** newBuilder(...);
    *** parseFrom(...);
}

# Keep Ktor ServiceLoader SPI providers & volatile AtomicFU fields (Ktor's bundled ktor.pro handles core volatile fields)
-keep class io.ktor.client.engine.okhttp.OkHttpEngineContainer { *; }
-keep class io.ktor.serialization.kotlinx.json.KotlinxSerializationJsonExtensionProvider { *; }
-keepclassmembers class io.ktor.server.cio.** {
    volatile <fields>;
}

# Strip verbose / debug logging in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Benign optional JVM / server logging warnings on Android
-dontwarn org.slf4j.**
-dontwarn ch.qos.logback.**
-dontwarn io.ktor.**
-dontwarn kotlinx.atomicfu.**
-dontwarn org.fusesource.jansi.**
-dontwarn com.google.errorprone.**
-dontwarn org.checkerframework.**
-dontwarn com.google.j2objc.**
-dontwarn java.lang.management.**
-dontwarn java.awt.**
-dontwarn javax.naming.**
-dontwarn sun.misc.Unsafe

# Protobuf compile-time annotations
-dontwarn com.google.auto.value.AutoValue$Builder
-dontwarn com.google.auto.value.AutoValue
-dontwarn com.google.protobuf.Internal$ProtoMethodMayReturnNull
-dontwarn com.google.protobuf.Internal$ProtoNonnullApi
-dontwarn com.google.protobuf.ProtoField
-dontwarn com.google.protobuf.ProtoPresenceBits
-dontwarn com.google.protobuf.ProtoPresenceCheckedField
