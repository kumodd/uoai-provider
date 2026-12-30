package com.uoai.asr.engines

import com.uoai.asr.runtime.JniTinyAsrBackend
import com.uoai.asr.runtime.TinyAsrBackend
import com.uoai.core.download.ResumableFileDownloader
import com.uoai.core.resources.ComputeResourceCoordinator
import com.uoai.core.resources.LoadGuardResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

@Serializable
data class InstalledTinyAsrPack(
    val id: String,
    val fileName: String,
    val uncompressedSizeBytes: Long,
    val gzSha256: String,
    val languages: List<String>,
    val catalogVersion: Int = TinyAsrModelCatalog.CATALOG_VERSION,
    val installedAt: Long,
)

data class TinyAsrResolvedPaths(
    val pack: TinyAsrLanguagePack,
    val modelPath: String,
    val vadPath: String,
    val parPath: String?,
    val lidPath: String?,
)

data class TinyAsrModelsStatus(
    val installedPacks: Map<String, InstalledTinyAsrPack> = emptyMap(),
    val auxiliaryReady: Boolean = false,
    val loadedPackId: String? = null,
    val loadedPackIds: Set<String> = emptySet(),
    val loadingPackId: String? = null,
    val downloadingPackId: String? = null,
    val downloadStatusLabel: String? = null,
    val downloadProgress: Float? = null,
    val verifyingPackId: String? = null,
    val lastLoadTimeMs: Map<String, Long> = emptyMap(),
    val errorMessage: String? = null,
) {
    fun isInstalled(packId: String): Boolean = auxiliaryReady && installedPacks.containsKey(packId)
    fun isLoaded(packId: String): Boolean = loadedPackId == packId || packId in loadedPackIds
    fun hasAnyInstalled(): Boolean = auxiliaryReady && installedPacks.isNotEmpty()
    fun totalStorageBytes(): Long = installedPacks.values.sumOf { it.uncompressedSizeBytes }
}

/**
 * Manages on-demand downloading, SHA-256 verification, atomic gunzip extraction, disk validation,
 * and lazy native handle loading for Telegram TinyASR assets inside `context.filesDir/models/tinyasr/`.
 *
 * Zero weights are bundled in the APK.
 */
class TinyAsrModelManager(
    val modelsDir: File,
    private val backend: TinyAsrBackend = JniTinyAsrBackend(),
    private val scope: CoroutineScope,
    private val downloader: ResumableFileDownloader = ResumableFileDownloader(),
    private val resourceCoordinator: ComputeResourceCoordinator? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val verifySha256OnDownload: Boolean = true,
) {
    @Serializable
    private data class Manifest(
        val catalogVersion: Int = TinyAsrModelCatalog.CATALOG_VERSION,
        val packs: Map<String, InstalledTinyAsrPack> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val manifestFile get() = File(modelsDir, "tinyasr_manifest.json")
    private val downloadLock = Mutex()
    private val runtimeLock = Mutex()
    @Volatile private var activeDownloadJob: Job? = null
    private val userCancelledDownload = AtomicBoolean(false)

    private val _status = MutableStateFlow(readDiskStatus())
    val status: StateFlow<TinyAsrModelsStatus> = _status.asStateFlow()

    init {
        modelsDir.mkdirs()
    }

    fun targetPackFile(pack: TinyAsrLanguagePack): File = File(modelsDir, pack.uncompressedFileName)
    fun targetAuxFile(asset: TinyAsrAuxiliaryAsset): File = File(modelsDir, asset.uncompressedFileName)

    fun isAuxiliaryReady(): Boolean = TinyAsrModelCatalog.AUXILIARY_ASSETS.all { asset ->
        val f = targetAuxFile(asset)
        f.isFile && f.length() >= asset.minUncompressedBytes
    }

    fun isInstalled(packId: String): Boolean {
        val pack = TinyAsrModelCatalog.resolvePackOrNull(packId) ?: return false
        val f = targetPackFile(pack)
        return isAuxiliaryReady() && f.isFile && f.length() >= pack.minUncompressedBytes
    }

    fun findInstalledPackForLanguage(langCode: String?): TinyAsrLanguagePack? {
        val norm = langCode?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "auto" } ?: return null
        val base = norm.substringBefore('-').substringBefore(',')
        val installed = _status.value.installedPacks.keys.mapNotNull { TinyAsrModelCatalog.resolvePackOrNull(it) }
        return installed.firstOrNull { p -> p.languages.any { it.equals(norm, ignoreCase = true) } }
            ?: installed.firstOrNull { p -> p.languages.any { it.equals(base, ignoreCase = true) } }
    }

    /** Distinct ordered union of language codes across all installed packs (when auxiliary files are ready). */
    fun allInstalledLanguages(): List<String> {
        if (!isAuxiliaryReady()) return emptyList()
        val langs = LinkedHashSet<String>()
        for (packId in _status.value.installedPacks.keys) {
            TinyAsrModelCatalog.resolvePackOrNull(packId)?.languages?.forEach { code ->
                langs.add(code.lowercase())
            }
        }
        return langs.toList()
    }

    /**
     * Runs standalone `tinylid` + Silero VAD across the union of languages from ALL installed packs,
     * allowing `language=auto` to seamlessly select the right pack without loading every `.tzf`.
     */
    suspend fun detectLanguageAcrossInstalledPacks(pcm16kMono: FloatArray): Pair<String, Float>? {
        val candidates = allInstalledLanguages()
        if (candidates.isEmpty() || pcm16kMono.isEmpty()) return null
        if (candidates.size == 1) return candidates.first() to 1.0f

        val lidFile = targetAuxFile(TinyAsrModelCatalog.TINYLID)
            .takeIf { it.isFile && it.length() >= TinyAsrModelCatalog.TINYLID.minUncompressedBytes }
            ?: return null
        val vadFile = targetAuxFile(TinyAsrModelCatalog.SILERO_VAD)
            .takeIf { it.isFile && it.length() >= TinyAsrModelCatalog.SILERO_VAD.minUncompressedBytes }

        val ready = backend.initLid(lidFile.absolutePath, vadFile?.absolutePath)
        if (!ready) return null
        return backend.detectLanguage(pcm16kMono, candidates)
    }

    private fun currentLoadedPackIds(): Set<String> {
        val paths = backend.loadedModelPaths
        return _status.value.installedPacks.keys.filter { id ->
            val pack = TinyAsrModelCatalog.resolvePackOrNull(id) ?: return@filter false
            targetPackFile(pack).absolutePath in paths
        }.toSet()
    }

    fun resolvePathsForPack(packId: String? = null): TinyAsrResolvedPaths? {
        if (!isAuxiliaryReady()) return null
        val pack = when {
            !packId.isNullOrBlank() -> TinyAsrModelCatalog.resolvePackOrNull(packId)
            _status.value.loadedPackId != null -> TinyAsrModelCatalog.resolvePackOrNull(_status.value.loadedPackId)
            else -> _status.value.installedPacks.keys.firstNotNullOfOrNull { TinyAsrModelCatalog.resolvePackOrNull(it) }
        } ?: return null

        val modelFile = targetPackFile(pack)
        val vadFile = targetAuxFile(TinyAsrModelCatalog.SILERO_VAD)
        if (!modelFile.isFile || modelFile.length() < pack.minUncompressedBytes) return null
        if (!vadFile.isFile || vadFile.length() < TinyAsrModelCatalog.SILERO_VAD.minUncompressedBytes) return null

        val parFile = targetAuxFile(TinyAsrModelCatalog.TINYPAR)
            .takeIf { it.isFile && it.length() >= TinyAsrModelCatalog.TINYPAR.minUncompressedBytes }
        val lidFile = targetAuxFile(TinyAsrModelCatalog.TINYLID)
            .takeIf { it.isFile && it.length() >= TinyAsrModelCatalog.TINYLID.minUncompressedBytes }

        return TinyAsrResolvedPaths(
            pack = pack,
            modelPath = modelFile.absolutePath,
            vadPath = vadFile.absolutePath,
            parPath = parFile?.absolutePath,
            lidPath = lidFile?.absolutePath,
        )
    }

    fun refreshInstalled() {
        val next = readDiskStatus()
        _status.update { cur ->
            cur.copy(
                installedPacks = next.installedPacks,
                auxiliaryReady = next.auxiliaryReady,
            )
        }
    }

    /**
     * Downloads the requested language pack plus any missing shared auxiliary assets
     * (`silero_vad.onnx`, `tinylid.bin`, `tinypar.tpar`), verifies `.gz` size & SHA-256,
     * and atomically gunzips them into [modelsDir].
     */
    suspend fun download(packId: String) = downloadLock.withLock {
        val pack = TinyAsrModelCatalog.resolvePackOrNull(packId)
            ?: throw IllegalArgumentException("Unknown TinyASR language pack '$packId'")

        modelsDir.mkdirs()
        val requiredBytes = estimateRequiredFreeBytes(pack)
        val usableBytes = modelsDir.usableSpace
        if (usableBytes > 0L && usableBytes < requiredBytes) {
            val msg = "Insufficient storage for TinyASR ${pack.displayName}: need ~${requiredBytes / 1_048_576L} MB free, have ${usableBytes / 1_048_576L} MB."
            _status.update { it.copy(errorMessage = msg) }
            return@withLock
        }

        userCancelledDownload.set(false)
        activeDownloadJob = currentCoroutineContext()[Job]
        try {
            // 1. Ensure shared auxiliary models (Silero VAD, TinyLID, TinyPar) are downloaded and extracted.
            for (asset in TinyAsrModelCatalog.AUXILIARY_ASSETS) {
                val outFile = targetAuxFile(asset)
                if (outFile.isFile && outFile.length() >= asset.minUncompressedBytes) continue
                downloadVerifyAndGunzip(
                    packIdForUi = pack.id,
                    label = asset.displayName,
                    url = asset.downloadUrl,
                    gzFile = File(modelsDir, asset.fileNameGz),
                    targetFile = outFile,
                    expectedGzBytes = asset.exactGzSizeBytes,
                    expectedGzSha256 = asset.gzSha256,
                    minUncompressedBytes = asset.minUncompressedBytes,
                )
            }

            // 2. Download & extract language pack (.tzf.gz -> .tzf).
            val targetPack = targetPackFile(pack)
            if (!targetPack.isFile || targetPack.length() < pack.minUncompressedBytes) {
                downloadVerifyAndGunzip(
                    packIdForUi = pack.id,
                    label = pack.displayName,
                    url = pack.downloadUrl,
                    gzFile = File(modelsDir, pack.fileNameGz),
                    targetFile = targetPack,
                    expectedGzBytes = pack.exactGzSizeBytes,
                    expectedGzSha256 = pack.gzSha256,
                    minUncompressedBytes = pack.minUncompressedBytes,
                )
            }

            recordInstalled(pack, targetPack)
            val disk = readDiskStatus()
            _status.update {
                it.copy(
                    installedPacks = disk.installedPacks,
                    auxiliaryReady = disk.auxiliaryReady,
                    downloadingPackId = null,
                    downloadStatusLabel = null,
                    downloadProgress = null,
                    verifyingPackId = null,
                    errorMessage = null,
                )
            }
        } catch (e: CancellationException) {
            if (userCancelledDownload.getAndSet(false)) {
                cleanupPartFiles()
            }
            val disk = readDiskStatus()
            _status.update {
                it.copy(
                    installedPacks = disk.installedPacks,
                    auxiliaryReady = disk.auxiliaryReady,
                    downloadingPackId = null,
                    downloadStatusLabel = null,
                    downloadProgress = null,
                    verifyingPackId = null,
                    errorMessage = null,
                )
            }
            throw e
        } catch (e: Exception) {
            _status.update {
                it.copy(
                    downloadingPackId = null,
                    downloadStatusLabel = null,
                    downloadProgress = null,
                    verifyingPackId = null,
                    errorMessage = e.message ?: "TinyASR download failed for ${pack.displayName}",
                )
            }
        } finally {
            userCancelledDownload.set(false)
            activeDownloadJob = null
        }
    }

    fun cancelDownload(): Boolean {
        val job = activeDownloadJob ?: return false
        userCancelledDownload.set(true)
        job.cancel(CancellationException("TinyASR download cancelled by user"))
        return true
    }

    /**
     * Installs an already-downloaded `.gz` or uncompressed `.tzf` file locally (handy for offline
     * sideloading and JVM tests).
     */
    suspend fun installPackFromFile(
        packId: String,
        sourceFile: File,
        isGzipped: Boolean = sourceFile.name.endsWith(".gz", ignoreCase = true),
        verifySha256: Boolean = false,
    ) = runtimeLock.withLock {
        val pack = TinyAsrModelCatalog.resolvePackOrNull(packId)
            ?: throw IllegalArgumentException("Unknown TinyASR language pack '$packId'")
        modelsDir.mkdirs()
        val target = targetPackFile(pack)
        withContext(Dispatchers.IO) {
            if (isGzipped) {
                if (verifySha256) {
                    val actual = ResumableFileDownloader.sha256(sourceFile)
                    require(actual.equals(pack.gzSha256, ignoreCase = true)) {
                        "SHA-256 mismatch for ${pack.fileNameGz}"
                    }
                }
                gunzipAtomically(sourceFile, target, minUncompressedBytes = pack.minUncompressedBytes)
            } else {
                require(sourceFile.isFile && sourceFile.length() >= pack.minUncompressedBytes) {
                    "Uncompressed pack file is missing or too small"
                }
                if (sourceFile.absolutePath != target.absolutePath) {
                    sourceFile.copyTo(target, overwrite = true)
                }
            }
        }
        recordInstalled(pack, target)
        refreshInstalled()
    }

    suspend fun ensureLoaded(packId: String? = null): Long = runtimeLock.withLock {
        val resolved = resolvePathsForPack(packId)
            ?: run {
                val targetName = packId ?: _status.value.loadedPackId ?: TinyAsrModelCatalog.DEFAULT_PACK.id
                val msg = "TinyASR pack '$targetName' (or VAD/LID/TinyPar auxiliary files) is not installed yet."
                _status.update { it.copy(errorMessage = msg) }
                throw IllegalStateException(msg)
            }

        if (_status.value.loadedPackId == resolved.pack.id && backend.isLoaded && backend.loadedModelPath == resolved.modelPath) {
            return@withLock 0L
        }

        val alreadyCached = resolved.modelPath in backend.loadedModelPaths
        if (!alreadyCached) {
            resourceCoordinator?.let { coord ->
                val guard = coord.canLoadAsr(resolved.pack.minRequiredAvailRamMb)
                if (guard is LoadGuardResult.InsufficientMemory) {
                    _status.update { it.copy(errorMessage = guard.message) }
                    throw IllegalStateException(guard.message)
                }
            }
        }

        _status.update { it.copy(loadingPackId = resolved.pack.id, errorMessage = null) }
        try {
            val loadMs = backend.init(
                modelPath = resolved.modelPath,
                vadPath = resolved.vadPath,
                parPath = resolved.parPath,
                lidPath = resolved.lidPath,
            )
            val cachedIds = currentLoadedPackIds()
            _status.update { st ->
                st.copy(
                    loadedPackId = resolved.pack.id,
                    loadedPackIds = cachedIds,
                    loadingPackId = null,
                    lastLoadTimeMs = if (loadMs > 0L) st.lastLoadTimeMs + (resolved.pack.id to loadMs) else st.lastLoadTimeMs,
                    errorMessage = null,
                )
            }
            loadMs
        } catch (e: Throwable) {
            val cachedIds = currentLoadedPackIds()
            _status.update {
                it.copy(
                    loadingPackId = null,
                    loadedPackId = null,
                    loadedPackIds = cachedIds,
                    errorMessage = "Failed to initialize TinyASR (${resolved.pack.displayName}): ${e.message ?: e::class.simpleName}",
                )
            }
            throw e
        }
    }

    suspend fun unload(releaseLidToo: Boolean = false) = runtimeLock.withLock {
        if (backend.isLoaded || _status.value.loadedPackId != null || _status.value.loadedPackIds.isNotEmpty()) {
            runCatching { backend.release() }
        }
        if (releaseLidToo) {
            runCatching { backend.releaseLid() }
        }
        _status.update { it.copy(loadedPackId = null, loadedPackIds = emptySet(), loadingPackId = null) }
    }

    /** Non-blocking best-effort unload used by low-RAM idle/LLM listeners when idle. */
    suspend fun unloadIfIdle(releaseLidToo: Boolean = true): Boolean {
        if (!runtimeLock.tryLock()) return false
        return try {
            val wasLoaded = backend.isLoaded || _status.value.loadedPackId != null || _status.value.loadedPackIds.isNotEmpty()
            if (wasLoaded) {
                runCatching { backend.release() }
                if (releaseLidToo) {
                    runCatching { backend.releaseLid() }
                }
                _status.update { it.copy(loadedPackId = null, loadedPackIds = emptySet(), loadingPackId = null) }
            }
            wasLoaded
        } finally {
            runtimeLock.unlock()
        }
    }

    suspend fun delete(packId: String): Boolean = runtimeLock.withLock {
        val pack = TinyAsrModelCatalog.resolvePackOrNull(packId) ?: return@withLock false
        if (_status.value.isLoaded(pack.id)) {
            runCatching { backend.release() }
        }
        val f = targetPackFile(pack)
        File(modelsDir, pack.fileNameGz).delete()
        File(modelsDir, pack.fileNameGz + ".part").delete()
        File(modelsDir, pack.uncompressedFileName + ".tmp").delete()
        val deleted = !f.exists() || f.delete()

        val cur = readManifest().packs.toMutableMap()
        cur.remove(pack.id)
        writeManifest(Manifest(TinyAsrModelCatalog.CATALOG_VERSION, cur))

        val disk = readDiskStatus()
        val cachedIds = currentLoadedPackIds()
        _status.update { st ->
            st.copy(
                installedPacks = disk.installedPacks,
                auxiliaryReady = disk.auxiliaryReady,
                loadedPackId = if (st.loadedPackId == pack.id) null else st.loadedPackId,
                loadedPackIds = cachedIds,
                errorMessage = null,
            )
        }
        deleted
    }

    private suspend fun downloadVerifyAndGunzip(
        packIdForUi: String,
        label: String,
        url: String,
        gzFile: File,
        targetFile: File,
        expectedGzBytes: Long,
        expectedGzSha256: String,
        minUncompressedBytes: Long,
    ) {
        _status.update {
            it.copy(
                downloadingPackId = packIdForUi,
                downloadStatusLabel = "Downloading $label…",
                downloadProgress = 0f,
                verifyingPackId = null,
                errorMessage = null,
            )
        }
        downloader.download(
            urlString = url,
            target = gzFile,
            bearerToken = null,
        ) { downloaded, total ->
            val p = total?.takeIf { it > 0L }?.let { (downloaded.toFloat() / it).coerceIn(0f, 1f) }
            _status.update { it.copy(downloadProgress = p) }
        }

        _status.update {
            it.copy(
                downloadingPackId = null,
                downloadStatusLabel = "Verifying & unpacking $label…",
                downloadProgress = 1f,
                verifyingPackId = packIdForUi,
            )
        }

        withContext(Dispatchers.IO) {
            if (verifySha256OnDownload) {
                if (gzFile.length() != expectedGzBytes) {
                    gzFile.delete()
                    throw IllegalStateException("Size mismatch for $label: expected $expectedGzBytes bytes, got ${gzFile.length()}")
                }
                val actualHash = ResumableFileDownloader.sha256(gzFile)
                if (!actualHash.equals(expectedGzSha256, ignoreCase = true)) {
                    gzFile.delete()
                    throw IllegalStateException("SHA-256 verification failed for $label")
                }
            }
            gunzipAtomically(gzFile, targetFile, minUncompressedBytes)
            gzFile.delete()
        }
    }

    private fun estimateRequiredFreeBytes(pack: TinyAsrLanguagePack): Long {
        var total = 0L
        for (asset in TinyAsrModelCatalog.AUXILIARY_ASSETS) {
            val out = targetAuxFile(asset)
            if (!out.isFile || out.length() < asset.minUncompressedBytes) {
                total += asset.exactGzSizeBytes * 2L
            }
        }
        val target = targetPackFile(pack)
        if (!target.isFile || target.length() < pack.minUncompressedBytes) {
            total += pack.exactGzSizeBytes * 3L // .gz + uncompressed .tzf headroom
        }
        return total + STORAGE_SAFETY_HEADROOM_BYTES
    }

    private fun cleanupPartFiles() {
        modelsDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".part") || f.name.endsWith(".tmp")) {
                f.delete()
            }
        }
    }

    @Synchronized
    private fun readDiskStatus(): TinyAsrModelsStatus {
        val auxReady = isAuxiliaryReady()
        val manifest = readManifest()
        val discovered = linkedMapOf<String, InstalledTinyAsrPack>()
        var dirty = false
        for (pack in TinyAsrModelCatalog.ALL_PACKS) {
            val file = targetPackFile(pack)
            val tracked = manifest.packs[pack.id]
            if (file.isFile && file.length() >= pack.minUncompressedBytes) {
                if (tracked != null && tracked.fileName == file.name && tracked.uncompressedSizeBytes == file.length()) {
                    discovered[pack.id] = tracked
                } else {
                    discovered[pack.id] = InstalledTinyAsrPack(
                        id = pack.id,
                        fileName = file.name,
                        uncompressedSizeBytes = file.length(),
                        gzSha256 = tracked?.gzSha256 ?: pack.gzSha256,
                        languages = pack.languages,
                        catalogVersion = TinyAsrModelCatalog.CATALOG_VERSION,
                        installedAt = file.lastModified().takeIf { it > 0 } ?: clock(),
                    )
                    dirty = true
                }
            } else if (tracked != null) {
                dirty = true
            }
        }
        if (dirty) {
            writeManifest(Manifest(TinyAsrModelCatalog.CATALOG_VERSION, discovered))
        }
        return TinyAsrModelsStatus(
            installedPacks = discovered,
            auxiliaryReady = auxReady,
        )
    }

    @Synchronized
    private fun recordInstalled(pack: TinyAsrLanguagePack, uncompressedFile: File) {
        val cur = readManifest().packs.toMutableMap()
        cur[pack.id] = InstalledTinyAsrPack(
            id = pack.id,
            fileName = uncompressedFile.name,
            uncompressedSizeBytes = uncompressedFile.length(),
            gzSha256 = pack.gzSha256,
            languages = pack.languages,
            catalogVersion = TinyAsrModelCatalog.CATALOG_VERSION,
            installedAt = clock(),
        )
        writeManifest(Manifest(TinyAsrModelCatalog.CATALOG_VERSION, cur))
    }

    private fun readManifest(): Manifest {
        if (!manifestFile.isFile) return Manifest()
        return runCatching { json.decodeFromString<Manifest>(manifestFile.readText()) }.getOrDefault(Manifest())
    }

    private fun writeManifest(manifest: Manifest) {
        modelsDir.mkdirs()
        manifestFile.writeText(json.encodeToString(manifest))
    }

    companion object {
        private const val STORAGE_SAFETY_HEADROOM_BYTES = 32L * 1024L * 1024L

        internal fun gunzipAtomically(gzFile: File, targetFile: File, minUncompressedBytes: Long) {
            targetFile.parentFile?.mkdirs()
            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            try {
                GZIPInputStream(FileInputStream(gzFile).buffered(64 * 1024)).use { gis ->
                    FileOutputStream(tmp).buffered(64 * 1024).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = gis.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
                if (tmp.length() < minUncompressedBytes) {
                    throw IllegalStateException(
                        "Extracted ${targetFile.name} is too small (${tmp.length()} bytes, min $minUncompressedBytes)",
                    )
                }
                if (targetFile.exists() && !targetFile.delete()) {
                    throw IllegalStateException("Could not replace existing ${targetFile.name}")
                }
                if (!tmp.renameTo(targetFile)) {
                    throw IllegalStateException("Could not finalize extracted ${targetFile.name}")
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
    }
}
