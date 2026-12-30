package com.uoai.asr.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class TinyAsrWord(
    val text: String,
    val startSec: Double,
    val endSec: Double,
    val join: Boolean = false,
)

data class TinyAsrPass1Update(
    val committedWords: List<TinyAsrWord> = emptyList(),
    val replacedWords: List<TinyAsrWord>? = null,
    val openWords: List<TinyAsrWord> = emptyList(),
    val tailWords: List<TinyAsrWord> = emptyList(),
    val language: String = "auto",
    val languageConfidence: Float = 0f,
    val eouProbability: Float? = null,
    val hasPartialEvent: Boolean = false,
)

data class TinyAsrFullResult(
    val text: String,
    val paragraphs: List<String>,
    val words: List<TinyAsrWord>,
    val language: String,
    val languageConfidence: Float = 0f,
)

/**
 * Replaceable backend interface decoupling [com.uoai.asr.engines.TinyAsrEngine] from JNI so the
 * full streaming, Pass-2 JSON, cross-pack TinyLID routing, LRU caching, resampling, and memory
 * lifecycle logic can be deterministically tested on the JVM.
 */
interface TinyAsrBackend {
    val isLoaded: Boolean
    val loadedModelPath: String?
    val loadedModelPaths: Set<String>
    val supportedLanguages: List<String>

    fun setMaxCachedModels(maxModels: Int)

    suspend fun init(
        modelPath: String,
        vadPath: String,
        parPath: String?,
        lidPath: String?,
    ): Long

    suspend fun initLid(lidPath: String, vadPath: String?): Boolean

    suspend fun detectLanguage(
        pcm16kMono: FloatArray,
        candidates: List<String>,
    ): Pair<String, Float>?

    suspend fun releaseLid()

    suspend fun configureSession(language: String?, beamWidth: Int = 4)

    /** Pass 1 (streaming): pushes 16 kHz mono float PCM into Silero VAD + greedy decode. */
    suspend fun feedPcm(pcm16kMono: FloatArray): TinyAsrPass1Update

    /** Finishes active Pass 1 session (triggers tinypar full-context replace if loaded). */
    suspend fun finalizeSession(): TinyAsrPass1Update

    /** Pass 2 (full-context): Silero VAD + beam search (width [beamWidth]) + tinypar. */
    suspend fun transcribeFile(
        pcm16kMono: FloatArray,
        language: String?,
        beamWidth: Int = 4,
    ): TinyAsrFullResult

    suspend fun release()
}

/**
 * Thread-safe JNI implementation backed by `libuoai_tinyasr.so` (`TinyAsrNative`).
 * Maintains an access-ordered LRU cache of loaded `.tzf` handles (1 on low-RAM devices, up to 3
 * on 8 GB+ devices) plus a standalone `tinylid` handle shared across all installed packs.
 */
class JniTinyAsrBackend : TinyAsrBackend {
    private data class CachedPack(
        val handle: Long,
        val languages: List<String>,
    )

    private val lock = Mutex()
    private val packHandles = LinkedHashMap<String, CachedPack>(4, 0.75f, true)

    @Volatile private var maxCachedModels: Int = 1
    @Volatile private var activeHandle: Long = 0L
    @Volatile private var lidHandle: Long = 0L
    @Volatile override var loadedModelPath: String? = null
        private set
    @Volatile override var supportedLanguages: List<String> = emptyList()
        private set

    override val isLoaded: Boolean get() = activeHandle != 0L
    override val loadedModelPaths: Set<String>
        get() = synchronized(packHandles) { packHandles.keys.toSet() }

    override fun setMaxCachedModels(maxModels: Int) {
        maxCachedModels = maxModels.coerceIn(1, 4)
    }

    override suspend fun init(
        modelPath: String,
        vadPath: String,
        parPath: String?,
        lidPath: String?,
    ): Long = withContext(Dispatchers.Default) {
        lock.withLock {
            if (!TinyAsrNative.isLibraryAvailable) {
                throw IllegalStateException("TinyASR native library (libuoai_tinyasr.so) is not loaded on this device.")
            }

            // Fast path: pack already resident in LRU cache (moves entry to MRU position).
            val cached = synchronized(packHandles) { packHandles[modelPath] }
            if (cached != null) {
                activeHandle = cached.handle
                loadedModelPath = modelPath
                supportedLanguages = cached.languages
                return@withLock 0L
            }

            // Evict least-recently-used pack(s) before allocating the new one.
            val toEvict = mutableListOf<Long>()
            synchronized(packHandles) {
                while (packHandles.size >= maxCachedModels && packHandles.isNotEmpty()) {
                    val eldest = packHandles.entries.iterator()
                    val entry = eldest.next()
                    toEvict += entry.value.handle
                    eldest.remove()
                }
            }
            for (evicted in toEvict) {
                if (activeHandle == evicted) {
                    activeHandle = 0L
                    loadedModelPath = null
                    supportedLanguages = emptyList()
                }
                TinyAsrNative.nativeRelease(evicted)
            }

            // Avoid duplicating ~4 MB tinylid RAM per cached pack when standalone LID is loaded.
            val perPackLid = if (lidHandle != 0L) null else lidPath
            val t0 = System.currentTimeMillis()
            val h = TinyAsrNative.nativeInitEngine(modelPath, vadPath, parPath, perPackLid)
            if (h == 0L) {
                throw IllegalStateException("TinyASR failed to initialize from '$modelPath'")
            }
            val langs = TinyAsrNative.nativeSupportedLanguages(h)
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            synchronized(packHandles) {
                packHandles[modelPath] = CachedPack(h, langs)
            }
            activeHandle = h
            loadedModelPath = modelPath
            supportedLanguages = langs
            (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        }
    }

    override suspend fun initLid(lidPath: String, vadPath: String?): Boolean = withContext(Dispatchers.Default) {
        lock.withLock {
            if (!TinyAsrNative.isLibraryAvailable) return@withLock false
            if (lidHandle != 0L) return@withLock true
            val h = TinyAsrNative.nativeInitLid(lidPath, vadPath)
            if (h != 0L) {
                lidHandle = h
                true
            } else {
                false
            }
        }
    }

    override suspend fun detectLanguage(
        pcm16kMono: FloatArray,
        candidates: List<String>,
    ): Pair<String, Float>? = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = lidHandle
            if (h == 0L || pcm16kMono.isEmpty()) return@withLock null
            val csv = candidates.joinToString(",")
            val raw = TinyAsrNative.nativeDetectLanguage(h, pcm16kMono, csv)
            TinyAsrJsonParser.parseLidResult(raw)
        }
    }

    override suspend fun releaseLid(): Unit = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = lidHandle
            lidHandle = 0L
            if (h != 0L) {
                TinyAsrNative.nativeReleaseLid(h)
            }
        }
    }

    override suspend fun configureSession(language: String?, beamWidth: Int): Unit = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = requireHandle()
            val raw = TinyAsrNative.nativeConfigureSession(h, language, beamWidth)
            TinyAsrJsonParser.checkError(raw)
        }
    }

    override suspend fun feedPcm(pcm16kMono: FloatArray): TinyAsrPass1Update = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = requireHandle()
            val raw = TinyAsrNative.nativeFeedPcm(h, pcm16kMono)
            TinyAsrJsonParser.parseEventsEnvelope(raw)
        }
    }

    override suspend fun finalizeSession(): TinyAsrPass1Update = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = requireHandle()
            val raw = TinyAsrNative.nativeFinalize(h)
            TinyAsrJsonParser.parseEventsEnvelope(raw)
        }
    }

    override suspend fun transcribeFile(
        pcm16kMono: FloatArray,
        language: String?,
        beamWidth: Int,
    ): TinyAsrFullResult = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = requireHandle()
            val raw = TinyAsrNative.nativeTranscribeFile(h, pcm16kMono, language, beamWidth)
            TinyAsrJsonParser.parseFileEnvelope(raw)
        }
    }

    override suspend fun release(): Unit = withContext(Dispatchers.Default) {
        lock.withLock {
            val handles = synchronized(packHandles) {
                val list = packHandles.values.map { it.handle }
                packHandles.clear()
                list
            }
            activeHandle = 0L
            loadedModelPath = null
            supportedLanguages = emptyList()
            for (h in handles) {
                if (h != 0L) TinyAsrNative.nativeRelease(h)
            }
        }
    }

    private fun requireHandle(): Long {
        val h = activeHandle
        if (h == 0L) throw IllegalStateException("TinyASR native handle is not initialized")
        return h
    }
}

/** Parses TinyASR v10 C API JSON payloads and formats punctuated text / paragraphs cleanly. */
object TinyAsrJsonParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseLidResult(rawJson: String): Pair<String, Float>? {
        val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val detected = obj["detected"]?.jsonPrimitive?.booleanOrNull ?: false
        val lang = obj["language"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        if (!detected) return null
        val prob = obj["prob"]?.jsonPrimitive?.floatOrNull ?: 0f
        return lang to prob
    }

    fun checkError(rawJson: String) {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return
        val err = obj["error"]?.jsonPrimitive?.contentOrNull
        if (!err.isNullOrBlank()) {
            throw IllegalStateException("TinyASR native error: $err")
        }
    }

    fun parseEventsEnvelope(rawJson: String): TinyAsrPass1Update {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val err = obj["error"]?.jsonPrimitive?.contentOrNull
        if (!err.isNullOrBlank()) {
            throw IllegalStateException("TinyASR native error: $err")
        }
        val lang = obj["language"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "auto"
        val prob = obj["language_prob"]?.jsonPrimitive?.floatOrNull ?: 0f
        val events = obj["events"]?.jsonArray ?: JsonArray(emptyList())

        val committed = mutableListOf<TinyAsrWord>()
        var replaced: List<TinyAsrWord>? = null
        var open = emptyList<TinyAsrWord>()
        var tail = emptyList<TinyAsrWord>()
        var eouProb: Float? = null
        var hasPartial = false

        for (el in events) {
            val ev = el as? JsonObject ?: continue
            when (ev["type"]?.jsonPrimitive?.contentOrNull) {
                "commit" -> committed += parseWordArray(ev["words"])
                "replace" -> replaced = parseWordArray(ev["words"])
                "partial" -> {
                    hasPartial = true
                    open = parseWordArray(ev["open"])
                    tail = parseWordArray(ev["tail"])
                }
                "eou" -> eouProb = ev["p"]?.jsonPrimitive?.floatOrNull
            }
        }

        return TinyAsrPass1Update(
            committedWords = committed,
            replacedWords = replaced,
            openWords = open,
            tailWords = tail,
            language = lang,
            languageConfidence = prob,
            eouProbability = eouProb,
            hasPartialEvent = hasPartial,
        )
    }

    fun parseFileEnvelope(rawJson: String): TinyAsrFullResult {
        val obj = json.parseToJsonElement(rawJson).jsonObject
        val err = obj["error"]?.jsonPrimitive?.contentOrNull
        if (!err.isNullOrBlank()) {
            throw IllegalStateException("TinyASR native error: $err")
        }
        val lang = obj["language"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "auto"
        val prob = obj["language_prob"]?.jsonPrimitive?.floatOrNull ?: 0f
        val chunks = obj["chunks"]?.jsonArray ?: JsonArray(emptyList())

        val allWords = mutableListOf<TinyAsrWord>()
        for (chunkEl in chunks) {
            val chunkArr = chunkEl as? JsonArray ?: continue
            allWords += parseWordArray(chunkArr)
        }
        val (fullText, paragraphs) = assembleParagraphs(allWords)
        return TinyAsrFullResult(
            text = fullText,
            paragraphs = paragraphs,
            words = allWords.filter { it.text != "\n" && it.text != "\n\n" },
            language = lang,
            languageConfidence = prob,
        )
    }

    fun parseWordArray(el: JsonElement?): List<TinyAsrWord> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val start = obj["start"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val end = obj["end"]?.jsonPrimitive?.doubleOrNull ?: start
            val join = obj["join"]?.jsonPrimitive?.booleanOrNull ?: false
            TinyAsrWord(text = text, startSec = start, endSec = end, join = join)
        }
    }

    /** Joins TinyASR words honoring `join` flags and `tinypar` `\n` / `\n\n` markers. */
    fun joinWords(words: List<TinyAsrWord>): String = assembleParagraphs(words).first

    fun assembleParagraphs(words: List<TinyAsrWord>): Pair<String, List<String>> {
        if (words.isEmpty()) return "" to emptyList()
        val sb = StringBuilder()
        var atLineStart = true
        for (w in words) {
            val token = w.text
            if (token == "\n\n" || token == "\n") {
                if (sb.isNotEmpty()) {
                    while (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.deleteCharAt(sb.length - 1)
                    sb.append(token)
                    atLineStart = true
                }
                continue
            }
            if (token.isEmpty()) continue
            val attachWithoutSpace = atLineStart || w.join || isClosingPunctuationOnly(token)
            if (!attachWithoutSpace) {
                sb.append(' ')
            }
            sb.append(token)
            atLineStart = false
        }
        val full = sb.toString().trim()
        if (full.isEmpty()) return "" to emptyList()
        val paragraphs = full
            .split(Regex("\\n{2,}"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return full to paragraphs
    }

    private fun isClosingPunctuationOnly(token: String): Boolean {
        if (token.length != 1) return false
        return token[0] in setOf('.', ',', '!', '?', ';', ':', ')', ']', '}', '。', '，', '！', '？', '।')
    }
}
