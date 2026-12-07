import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

val keystorePropsFile = rootProject.file("signing/keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use(::load)
    }
}

// Unused espeak-ng language dictionaries from piper-phonemize AAR; app TTS catalog uses en, hi, and ml only.
val excludedEspeakDicts = listOf(
    "af_dict", "am_dict", "an_dict", "ar_dict", "as_dict", "az_dict", "ba_dict", "be_dict", "bg_dict", "bn_dict",
    "bpy_dict", "bs_dict", "ca_dict", "chr_dict", "cmn_dict", "cs_dict", "cv_dict", "cy_dict", "da_dict", "de_dict",
    "el_dict", "eo_dict", "es_dict", "et_dict", "eu_dict", "fa_dict", "fi_dict", "fr_dict", "ga_dict", "gd_dict",
    "gn_dict", "grc_dict", "gu_dict", "hak_dict", "haw_dict", "he_dict", "hr_dict", "ht_dict", "hu_dict", "hy_dict",
    "ia_dict", "id_dict", "io_dict", "is_dict", "it_dict", "ja_dict", "jbo_dict", "ka_dict", "kk_dict", "kl_dict",
    "kn_dict", "ko_dict", "kok_dict", "ku_dict", "ky_dict", "la_dict", "lb_dict", "lfn_dict", "lt_dict", "lv_dict",
    "mi_dict", "mk_dict", "mr_dict", "ms_dict", "mt_dict", "mto_dict", "my_dict", "nci_dict", "ne_dict", "nl_dict",
    "no_dict", "nog_dict", "om_dict", "or_dict", "pa_dict", "pap_dict", "piqd_dict", "pl_dict", "pt_dict", "py_dict",
    "qdb_dict", "qu_dict", "quc_dict", "qya_dict", "ro_dict", "ru_dict", "sd_dict", "shn_dict", "si_dict", "sjn_dict",
    "sk_dict", "sl_dict", "smj_dict", "sq_dict", "sr_dict", "sv_dict", "sw_dict", "ta_dict", "te_dict", "th_dict",
    "tk_dict", "tn_dict", "tr_dict", "tt_dict", "ug_dict", "uk_dict", "ur_dict", "uz_dict", "vi_dict", "yue_dict",
)

android {
    namespace = "com.uoai.provider"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "com.uoai.provider"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "1.0.2"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }
    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                storeFile = rootProject.file("signing/" + keystoreProps.getProperty("storeFile").removePrefix("../signing/"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo { include = false }
            ndk { debugSymbolLevel = "NONE" }
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    bundle {
        language { enableSplit = true }
        density { enableSplit = true }
        abi { enableSplit = true }
    }
    buildFeatures { compose = true }
    androidResources {
        localeFilters += listOf("en")
        noCompress += listOf("mp3")
        ignoreAssetsPattern = (
            listOf("!.svn", "!.git", "!.ds_store", "!*.scc", ".*", "<dir>_*", "!CVS", "!thumbs.db", "!picasa.ini", "!*~") +
                excludedEspeakDicts.map { "!$it" }
            ).joinToString(":")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging {
        jniLibs {
            // libsherpa-onnx-jni.so statically includes C/C++ APIs and links only libonnxruntime.so; these two are unused.
            excludes += setOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so",
            )
        }
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/androidx/**/LICENSE.txt",
                "META-INF/*.version",
                "META-INF/native-image/**",
                "org/fusesource/jansi/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "okhttp3/internal/publicsuffix/NOTICE",
            )
        }
    }
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":inference"))
    implementation(project(":asr"))
    implementation(project(":tts"))
    implementation(project(":provider-api"))
    implementation(project(":client-management"))
    implementation(project(":plugins"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    ksp("org.jetbrains.kotlin:kotlin-metadata-jvm:2.3.21")
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
}
