package com.uoai.asr.engines

/** Verified auxiliary model file hosted in `TelegramMessenger/TinyASR/resolve/main/models/`. */
data class TinyAsrAuxiliaryAsset(
    val id: String,
    val displayName: String,
    val fileNameGz: String,
    val uncompressedFileName: String,
    val exactGzSizeBytes: Long,
    val gzSha256: String,
    val minUncompressedBytes: Long,
) {
    val downloadUrl: String
        get() = "${TinyAsrModelCatalog.HF_BASE_URL}/$fileNameGz"
}

/** Verified downloadable TinyASR INT4 language pack (`.tzf.gz` -> `.tzf`). */
data class TinyAsrLanguagePack(
    val id: String,
    val displayName: String,
    val fileNameGz: String,
    val uncompressedFileName: String,
    val languages: List<String>,
    val exactGzSizeBytes: Long,
    val gzSha256: String,
    val minUncompressedBytes: Long = 10L * 1024L * 1024L,
    val approxRamMb: Int = 44,
    val minRequiredAvailRamMb: Long = 128L,
    val recommended: Boolean = false,
    val description: String = "",
) {
    val downloadUrl: String
        get() = "${TinyAsrModelCatalog.HF_BASE_URL}/$fileNameGz"
}

/**
 * Verified catalog of Telegram's TinyASR (`TelegramMessenger/TinyASR`, GPL-3.0+) model packs
 * and shared auxiliary assets. Exact byte sizes and SHA-256 digests were queried from the
 * Hugging Face API.
 *
 * NOTE: Hugging Face distributes gzip-compressed archives (`.gz`), whereas TinyASR's v10 C API
 * expects uncompressed `.tzf`, `.onnx`, `.bin`, and `.tpar` files on disk.
 */
object TinyAsrModelCatalog {
    const val CATALOG_VERSION = 1
    const val HF_REPO = "TelegramMessenger/TinyASR"
    const val HF_BASE_URL = "https://huggingface.co/$HF_REPO/resolve/main/models"
    const val LICENSE = "GPL-3.0+"

    val SILERO_VAD = TinyAsrAuxiliaryAsset(
        id = "silero_vad",
        displayName = "Silero VAD (v5/v6 ONNX)",
        fileNameGz = "silero_vad.onnx.gz",
        uncompressedFileName = "silero_vad.onnx",
        exactGzSizeBytes = 1_936_861L,
        gzSha256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
        minUncompressedBytes = 500_000L,
    )

    val TINYLID = TinyAsrAuxiliaryAsset(
        id = "tinylid",
        displayName = "TinyLID (78-language ID)",
        fileNameGz = "tinylid.bin.gz",
        uncompressedFileName = "tinylid.bin",
        exactGzSizeBytes = 3_877_996L,
        gzSha256 = "40237963d6012b31ac8a62a3efe887f0a1a1a07ed6dd99bf0b3e48b739029876",
        minUncompressedBytes = 1_000_000L,
    )

    val TINYPAR = TinyAsrAuxiliaryAsset(
        id = "tinypar",
        displayName = "TinyPar (Paragraphing & punctuation)",
        fileNameGz = "tinypar.tpar.gz",
        uncompressedFileName = "tinypar.tpar",
        exactGzSizeBytes = 714_826L,
        gzSha256 = "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50",
        minUncompressedBytes = 100_000L,
    )

    val AUXILIARY_ASSETS: List<TinyAsrAuxiliaryAsset> = listOf(SILERO_VAD, TINYLID, TINYPAR)

    val EN_RU_UK = TinyAsrLanguagePack(
        id = "en-ru-uk",
        displayName = "English · Russian · Ukrainian",
        fileNameGz = "en-ru-uk.tzf.gz",
        uncompressedFileName = "en-ru-uk.tzf",
        languages = listOf("en", "ru", "uk"),
        exactGzSizeBytes = 33_400_935L,
        gzSha256 = "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53",
        recommended = true,
        description = "Recommended INT4 pack covering English, Russian, and Ukrainian (~33 MB download).",
    )

    val EN_ES_IT_PT = TinyAsrLanguagePack(
        id = "en-es-it-pt",
        displayName = "English · Spanish · Italian · Portuguese",
        fileNameGz = "en-es-it-pt.tzf.gz",
        uncompressedFileName = "en-es-it-pt.tzf",
        languages = listOf("en", "es", "it", "pt"),
        exactGzSizeBytes = 32_201_841L,
        gzSha256 = "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20",
        recommended = true,
        description = "Western European & English INT4 pack (~32 MB download).",
    )

    val HI_MR_UR = TinyAsrLanguagePack(
        id = "hi-mr-ur",
        displayName = "Hindi · Marathi · Urdu",
        fileNameGz = "hi-mr-ur.tzf.gz",
        uncompressedFileName = "hi-mr-ur.tzf",
        languages = listOf("hi", "mr", "ur"),
        exactGzSizeBytes = 31_845_582L,
        gzSha256 = "e3e961db0dfb0fc7508b70015280a1e7aae97d5a458840ca08b7d475e59a94ed",
        recommended = true,
        description = "Indo-Aryan INT4 pack for Hindi, Marathi, and Urdu (~32 MB download).",
    )

    val TA_TE_KN_ML = TinyAsrLanguagePack(
        id = "ta-te-kn-ml",
        displayName = "Tamil · Telugu · Kannada · Malayalam",
        fileNameGz = "ta-te-kn-ml.tzf.gz",
        uncompressedFileName = "ta-te-kn-ml.tzf",
        languages = listOf("ta", "te", "kn", "ml"),
        exactGzSizeBytes = 38_749_394L,
        gzSha256 = "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853",
        description = "South Indian Dravidian languages INT4 pack (~39 MB download).",
    )

    val GU_BN_PA_SI_OR_AS = TinyAsrLanguagePack(
        id = "gu-bn-pa-si-or-as",
        displayName = "Gujarati · Bengali · Punjabi · Sinhala · Odia · Assamese",
        fileNameGz = "gu-bn-pa-si-or-as.tzf.gz",
        uncompressedFileName = "gu-bn-pa-si-or-as.tzf",
        languages = listOf("gu", "bn", "pa", "si", "or", "as"),
        exactGzSizeBytes = 38_290_793L,
        gzSha256 = "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d",
        description = "Eastern & Western Indic languages INT4 pack (~38 MB download).",
    )

    val FR_DE = TinyAsrLanguagePack(
        id = "fr-de",
        displayName = "French · German",
        fileNameGz = "fr-de.tzf.gz",
        uncompressedFileName = "fr-de.tzf",
        languages = listOf("fr", "de"),
        exactGzSizeBytes = 32_274_593L,
        gzSha256 = "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226",
        description = "French & German INT4 pack (~32 MB download).",
    )

    val AR = TinyAsrLanguagePack(
        id = "ar",
        displayName = "Arabic",
        fileNameGz = "ar.tzf.gz",
        uncompressedFileName = "ar.tzf",
        languages = listOf("ar"),
        exactGzSizeBytes = 31_288_180L,
        gzSha256 = "ab77dcb6a17fd2b4b0d0ecf1534f6b1147ab28dbabcd6e5a4c4340bdd5eeb4e3",
        description = "Arabic INT4 pack (~31 MB download).",
    )

    val ZH = TinyAsrLanguagePack(
        id = "zh",
        displayName = "Chinese (Mandarin)",
        fileNameGz = "zh.tzf.gz",
        uncompressedFileName = "zh.tzf",
        languages = listOf("zh"),
        exactGzSizeBytes = 37_248_428L,
        gzSha256 = "533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59",
        description = "Mandarin Chinese INT4 pack (~37 MB download).",
    )

    val JA = TinyAsrLanguagePack(
        id = "ja",
        displayName = "Japanese",
        fileNameGz = "ja.tzf.gz",
        uncompressedFileName = "ja.tzf",
        languages = listOf("ja"),
        exactGzSizeBytes = 38_764_152L,
        gzSha256 = "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7",
        description = "Japanese INT4 pack (~39 MB download).",
    )

    val KO = TinyAsrLanguagePack(
        id = "ko",
        displayName = "Korean",
        fileNameGz = "ko.tzf.gz",
        uncompressedFileName = "ko.tzf",
        languages = listOf("ko"),
        exactGzSizeBytes = 37_771_646L,
        gzSha256 = "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0",
        description = "Korean INT4 pack (~38 MB download).",
    )

    val ID_MS = TinyAsrLanguagePack(
        id = "id-ms",
        displayName = "Indonesian · Malay",
        fileNameGz = "id-ms.tzf.gz",
        uncompressedFileName = "id-ms.tzf",
        languages = listOf("id", "ms"),
        exactGzSizeBytes = 31_307_736L,
        gzSha256 = "5f4dc3a9a59b4ffbac3dfcef3cbd487c1859cb3967f38c1400e7a85230ae7eac",
        description = "Indonesian & Malay INT4 pack (~31 MB download).",
    )

    val TR_AZ = TinyAsrLanguagePack(
        id = "tr-az",
        displayName = "Turkish · Azerbaijani",
        fileNameGz = "tr-az.tzf.gz",
        uncompressedFileName = "tr-az.tzf",
        languages = listOf("tr", "az"),
        exactGzSizeBytes = 31_313_496L,
        gzSha256 = "8c24de3262e4615cb0734a32be7ebf9e48eaddf60d9a9bfd4f95d16bb0691a78",
        description = "Turkish & Azerbaijani INT4 pack (~31 MB download).",
    )

    val PL_CS_SK = TinyAsrLanguagePack(
        id = "pl-cs-sk",
        displayName = "Polish · Czech · Slovak",
        fileNameGz = "pl-cs-sk.tzf.gz",
        uncompressedFileName = "pl-cs-sk.tzf",
        languages = listOf("pl", "cs", "sk"),
        exactGzSizeBytes = 31_813_763L,
        gzSha256 = "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd",
        description = "West Slavic INT4 pack (~32 MB download).",
    )

    val NL_SV_NO_DA_IS_AF = TinyAsrLanguagePack(
        id = "nl-sv-no-da-is-af",
        displayName = "Dutch · Swedish · Norwegian · Danish · Icelandic · Afrikaans",
        fileNameGz = "nl-sv-no-da-is-af.tzf.gz",
        uncompressedFileName = "nl-sv-no-da-is-af.tzf",
        languages = listOf("nl", "sv", "no", "da", "is", "af"),
        exactGzSizeBytes = 38_278_216L,
        gzSha256 = "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234",
        description = "Germanic languages INT4 pack (~38 MB download).",
    )

    val VI = TinyAsrLanguagePack(
        id = "vi",
        displayName = "Vietnamese",
        fileNameGz = "vi.tzf.gz",
        uncompressedFileName = "vi.tzf",
        languages = listOf("vi"),
        exactGzSizeBytes = 36_794_068L,
        gzSha256 = "57435cb0ccc03aabd571b15fe550dcb5474f7abc75d4e7f541aaa7d5cf6d25fe",
        description = "Vietnamese INT4 pack (~37 MB download).",
    )

    val DEFAULT_PACK: TinyAsrLanguagePack = EN_RU_UK

    val ALL_PACKS: List<TinyAsrLanguagePack> = listOf(
        EN_RU_UK,
        EN_ES_IT_PT,
        HI_MR_UR,
        TA_TE_KN_ML,
        GU_BN_PA_SI_OR_AS,
        FR_DE,
        AR,
        ZH,
        JA,
        KO,
        ID_MS,
        TR_AZ,
        PL_CS_SK,
        NL_SV_NO_DA_IS_AF,
        VI,
    )

    fun allPacks(): List<TinyAsrLanguagePack> = ALL_PACKS

    fun resolvePackOrNull(idOrModel: String?): TinyAsrLanguagePack? {
        val raw = idOrModel?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val cleaned = raw
            .removePrefix("tinyasr-")
            .removePrefix("tinyasr/")
            .removeSuffix(".tzf.gz")
            .removeSuffix(".tzf")
        return ALL_PACKS.firstOrNull { it.id == cleaned }
    }

    fun findPackForLanguage(langCode: String?): TinyAsrLanguagePack? {
        val norm = langCode?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "auto" } ?: return null
        val base = norm.substringBefore('-').substringBefore(',')
        return ALL_PACKS.firstOrNull { pack -> pack.languages.any { it.equals(norm, ignoreCase = true) } }
            ?: ALL_PACKS.firstOrNull { pack -> pack.languages.any { it.equals(base, ignoreCase = true) } }
    }
}
