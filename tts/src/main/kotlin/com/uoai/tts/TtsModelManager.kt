package com.uoai.tts

import com.uoai.core.download.ResumableFileDownloader
import com.uoai.core.resources.ComputeResourceCoordinator
import com.uoai.tts.hardware.CompatibilityStatus
import com.uoai.tts.hardware.MemoryEstimateConfig
import com.uoai.tts.hardware.TtsHardwareDetector
import com.uoai.tts.hardware.TtsHardwareSnapshot
import com.uoai.tts.hardware.TtsMemoryEstimator
import com.uoai.tts.hardware.TtsModelRecommender
import com.uoai.tts.hardware.TtsRecommendationReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class TtsModelLifecycleState {
    NOT_INSTALLED,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    INSTALLED,
    LOADING,
    READY,
    UNLOADING,
    ERROR,
}

@Serializable
data class InstalledTtsModel(
    val presetId: String,
    val dirName: String,
    val totalDiskBytes: Long,
    val sha256: String,
    val installedAt: Long,
)

data class TtsStatus(
    val state: TtsModelLifecycleState = TtsModelLifecycleState.NOT_INSTALLED,
    val selectedPreset: TtsModelPreset = TtsModelCatalog.defaultPreset(),
    val loadedPreset: TtsModelPreset? = null,
    val installed: Map<String, InstalledTtsModel> = emptyMap(),
    val downloadingPresetId: String? = null,
    val downloadProgress: Float? = null,
    val errorMessage: String? = null,
    val lastLoadStats: TtsLoadStats? = null,
    val lastUnloadStats: TtsUnloadStats? = null,
    val recommendation: TtsRecommendationReport? = null,
) {
    fun isInstalled(presetId: String): Boolean = installed.containsKey(presetId)
    fun totalCacheBytes(): Long = installed.values.sumOf { it.totalDiskBytes }
}

/**
 * Coordinates hardware/memory detection, safe model recommendations, resumable cancellable archive
 * downloads, SHA-256 verification, `.tar.bz2` extraction, and load/unload lifecycle for `:tts`.
 */
class TtsModelManager(
    private val modelsDir: File,
    private val provider: TtsProvider,
    private val hardwareDetector: TtsHardwareDetector,
    private val scope: CoroutineScope,
    private val downloader: ResumableFileDownloader = ResumableFileDownloader(),
    private val resourceCoordinator: ComputeResourceCoordinator? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val verifySha256OnDownload: Boolean = true,
) {
    @Serializable
    private data class Manifest(
        val installed: Map<String, InstalledTtsModel> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val manifestFile get() = File(modelsDir, "tts_manifest.json")
    private val downloadLock = Mutex()
    private val runtimeLock = Mutex()
    @Volatile private var activeDownloadJob: Job? = null
    private val userCancelledDownload = AtomicBoolean(false)

    private val _status = MutableStateFlow(
        TtsStatus(
            state = if (provider.isLoaded) TtsModelLifecycleState.READY else TtsModelLifecycleState.NOT_INSTALLED,
            loadedPreset = provider.loadedPreset,
            installed = emptyMap(),
        ),
    )
    val status: StateFlow<TtsStatus> = _status.asStateFlow()

    init {
        modelsDir.mkdirs()
        val discovered = discoverInstalled()
        val selected = _status.value.selectedPreset
        val initialState = when {
            provider.isLoaded -> TtsModelLifecycleState.READY
            discovered.containsKey(selected.id) -> TtsModelLifecycleState.INSTALLED
            else -> TtsModelLifecycleState.NOT_INSTALLED
        }
        _status.update {
            it.copy(
                state = initialState,
                installed = discovered,
            )
        }
        resourceCoordinator?.registerTrimListener { trimLevel ->
            // 15 = TRIM_MEMORY_RUNNING_CRITICAL, 20 = TRIM_MEMORY_UI_HIDDEN (ignore UI-hide & mild trims).
            if (trimLevel >= 15 && trimLevel != 20) {
                scope.launch {
                    runtimeLock.withLock {
                        if (!provider.isSynthesizing) {
                            unloadIfLoaded()
                        }
                    }
                }
            }
        }
    }

    fun inspectHardware(): TtsHardwareSnapshot = hardwareDetector.inspect()

    fun installedDirFor(presetId: String): File? {
        val entry = _status.value.installed[presetId] ?: return null
        val dir = File(modelsDir, entry.dirName)
        return dir.takeIf { isValidModelDir(it, TtsModelCatalog.findById(presetId)) }
    }

    fun evaluateFamily(
        familyId: String,
        concurrentHeavyModelReserveMb: Long = 0L,
    ): TtsRecommendationReport {
        val family = TtsModelCatalog.findFamily(familyId) ?: TtsModelCatalog.FAMILIES.first()
        val hardware = hardwareDetector.inspect()
        val installedDirs = _status.value.installed.mapValues { (id, info) -> File(modelsDir, info.dirName) }
        val report = TtsModelRecommender.evaluateFamily(
            family = family,
            hardware = hardware,
            installedDirsByPresetId = installedDirs,
            estimateConfig = MemoryEstimateConfig(concurrentHeavyModelReserveMb = concurrentHeavyModelReserveMb),
        )
        _status.update { it.copy(recommendation = report) }
        return report
    }

    fun selectPreset(presetId: String) {
        val preset = TtsModelCatalog.findById(presetId) ?: return
        _status.update { cur ->
            val nextState = when {
                cur.downloadingPresetId != null -> cur.state
                cur.loadedPreset?.id == preset.id && provider.isLoaded -> TtsModelLifecycleState.READY
                provider.isLoaded -> TtsModelLifecycleState.READY
                cur.isInstalled(preset.id) -> TtsModelLifecycleState.INSTALLED
                else -> TtsModelLifecycleState.NOT_INSTALLED
            }
            cur.copy(selectedPreset = preset, state = nextState, errorMessage = null)
        }
    }

    fun cancelDownload(): Boolean {
        val job = activeDownloadJob ?: return false
        userCancelledDownload.set(true)
        job.cancel(CancellationException("TTS download cancelled by user"))
        return true
    }

    suspend fun download(
        presetId: String,
        overrideMemoryGuard: Boolean = false,
        concurrentHeavyModelReserveMb: Long = 0L,
    ) {
        val preset = TtsModelCatalog.findById(presetId)
            ?: throw IllegalArgumentException("Unknown TTS preset: $presetId")
        downloadPresetWithFallback(preset, overrideMemoryGuard, concurrentHeavyModelReserveMb)
    }

    internal suspend fun downloadPresetWithFallback(
        preset: TtsModelPreset,
        overrideMemoryGuard: Boolean = false,
        concurrentHeavyModelReserveMb: Long = 0L,
    ) = downloadLock.withLock {
        if (installedDirFor(preset.id) != null) {
            selectPreset(preset.id)
            return@withLock
        }

        val report = evaluateFamily(preset.familyId, concurrentHeavyModelReserveMb)
        val compat = report.configurations.firstOrNull { it.preset.id == preset.id }
        if (compat != null && compat.status == CompatibilityStatus.INCOMPATIBLE && !overrideMemoryGuard) {
            val msg = "Blocked download: ${compat.reason} Enable manual memory override if you still wish to proceed."
            _status.update { it.copy(errorMessage = msg) }
            throw TtsInsufficientMemoryException(msg)
        }

        val archivesDir = File(modelsDir, "_archives").apply { mkdirs() }
        val archiveFile = File(archivesDir, preset.archiveFileName)
        val archivePart = File(archivesDir, "${preset.archiveFileName}.part")
        val stagingDir = File(modelsDir, ".staging_${preset.id}")
        val finalDir = File(modelsDir, preset.id)

        val usableMb = (modelsDir.usableSpace / 1_048_576L).coerceAtLeast(0L)
        val requiredDiskMb = (preset.archiveBytes / 1_048_576L) + preset.estimatedExtractedDiskMb + 64L
        if (usableMb in 1L until requiredDiskMb) {
            val msg = "Not enough storage to download & extract ${preset.displayName}: needs ~${requiredDiskMb} MB, free ${usableMb} MB."
            _status.update { it.copy(state = TtsModelLifecycleState.ERROR, errorMessage = msg) }
            throw IllegalStateException(msg)
        }

        userCancelledDownload.set(false)
        activeDownloadJob = currentCoroutineContext()[Job]
        try {
            _status.update {
                it.copy(
                    state = TtsModelLifecycleState.DOWNLOADING,
                    selectedPreset = preset,
                    downloadingPresetId = preset.id,
                    downloadProgress = 0f,
                    errorMessage = null,
                )
            }

            val hasMirrorFallback = preset.hfFallbackFiles.isNotEmpty()
            var usedMirrorFallback = false
            try {
                downloader.download(
                    urlString = preset.downloadUrl,
                    target = archiveFile,
                    tokenHostSuffix = "huggingface.co",
                    maxAttempts = if (hasMirrorFallback) 1 else 3,
                    connectTimeoutOverrideMs = if (hasMirrorFallback) 10_000 else null,
                ) { done, total ->
                    val frac = total?.takeIf { it > 0 }?.let { (done.toFloat() / it).coerceIn(0f, 1f) }
                    _status.update { it.copy(downloadProgress = frac) }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (primaryErr: Exception) {
                if (!hasMirrorFallback) throw primaryErr
                archivePart.delete()
                archiveFile.delete()
                usedMirrorFallback = true
                downloadHfMirrorFiles(preset, stagingDir, finalDir)
            }

            if (!usedMirrorFallback) {
                currentCoroutineContext().ensureActive()
                if (verifySha256OnDownload && preset.sha256.isNotBlank()) {
                    _status.update { it.copy(state = TtsModelLifecycleState.VERIFYING, downloadProgress = null) }
                    val actualSha = withContext(Dispatchers.IO) { ResumableFileDownloader.sha256(archiveFile) }
                    if (!actualSha.equals(preset.sha256, ignoreCase = true)) {
                        archiveFile.delete()
                        throw IllegalStateException("Checksum verification failed for ${preset.archiveFileName}")
                    }
                }

                currentCoroutineContext().ensureActive()
                _status.update { it.copy(state = TtsModelLifecycleState.EXTRACTING, downloadProgress = null) }
                withContext(Dispatchers.IO) {
                    val root = TtsArchiveExtractor.extractTarBz2(archiveFile, stagingDir)
                    if (!isValidModelDir(root, preset)) {
                        stagingDir.deleteRecursively()
                        throw IllegalStateException("Extracted archive does not contain valid ${preset.backend.displayName} weights")
                    }
                    if (finalDir.exists()) finalDir.deleteRecursively()
                    if (!root.renameTo(finalDir)) {
                        root.copyRecursively(finalDir, overwrite = true)
                    }
                    stagingDir.deleteRecursively()
                    archiveFile.delete()
                }
            }

            val totalBytes = finalDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val record = InstalledTtsModel(
                presetId = preset.id,
                dirName = preset.id,
                totalDiskBytes = totalBytes,
                sha256 = preset.sha256,
                installedAt = clock(),
            )
            val updated = discoverInstalled().toMutableMap().apply { put(preset.id, record) }
            saveManifest(updated)
            _status.update { cur ->
                cur.copy(
                    state = if (provider.isLoaded) TtsModelLifecycleState.READY else TtsModelLifecycleState.INSTALLED,
                    installed = updated,
                    downloadingPresetId = null,
                    downloadProgress = null,
                    errorMessage = null,
                )
            }
            evaluateFamily(preset.familyId, concurrentHeavyModelReserveMb)
        } catch (e: CancellationException) {
            if (userCancelledDownload.getAndSet(false)) {
                archivePart.delete()
                archiveFile.delete()
            }
            stagingDir.deleteRecursively()
            _status.update { cur ->
                val fallback = when {
                    provider.isLoaded -> TtsModelLifecycleState.READY
                    cur.isInstalled(cur.selectedPreset.id) -> TtsModelLifecycleState.INSTALLED
                    else -> TtsModelLifecycleState.NOT_INSTALLED
                }
                cur.copy(state = fallback, downloadingPresetId = null, downloadProgress = null, errorMessage = null)
            }
            throw e
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            val detail = e.message?.takeIf { it.isNotBlank() }
                ?: "${e::class.java.simpleName}: ${e.cause?.message ?: "network error"}"
            _status.update {
                it.copy(
                    state = TtsModelLifecycleState.ERROR,
                    downloadingPresetId = null,
                    downloadProgress = null,
                    errorMessage = detail,
                )
            }
        } finally {
            activeDownloadJob = null
        }
    }

    private suspend fun downloadHfMirrorFiles(
        preset: TtsModelPreset,
        stagingDir: File,
        finalDir: File,
    ) {
        val files = preset.hfFallbackFiles
        val totalExpectedBytes = files.sumOf { it.bytes.coerceAtLeast(1L) }.coerceAtLeast(1L)
        var completedBytesBeforeCurrent = 0L

        withContext(Dispatchers.IO) {
            if (!stagingDir.exists()) stagingDir.mkdirs()
        }

        for (fileSpec in files) {
            currentCoroutineContext().ensureActive()
            val targetFile = File(stagingDir, fileSpec.relativePath)
            withContext(Dispatchers.IO) { targetFile.parentFile?.mkdirs() }

            val alreadyValid = withContext(Dispatchers.IO) {
                targetFile.isFile &&
                    targetFile.length() == fileSpec.bytes &&
                    (!verifySha256OnDownload || fileSpec.sha256.isBlank() ||
                        ResumableFileDownloader.sha256(targetFile).equals(fileSpec.sha256, ignoreCase = true))
            }

            if (!alreadyValid) {
                downloader.download(
                    urlString = fileSpec.url,
                    target = targetFile,
                    tokenHostSuffix = "huggingface.co",
                ) { done, _ ->
                    val cumulative = (completedBytesBeforeCurrent + done).coerceAtMost(totalExpectedBytes)
                    val frac = (cumulative.toFloat() / totalExpectedBytes.toFloat()).coerceIn(0f, 1f)
                    _status.update { it.copy(downloadProgress = frac) }
                }

                currentCoroutineContext().ensureActive()
                if (verifySha256OnDownload && fileSpec.sha256.isNotBlank()) {
                    val actualSha = withContext(Dispatchers.IO) { ResumableFileDownloader.sha256(targetFile) }
                    if (!actualSha.equals(fileSpec.sha256, ignoreCase = true)) {
                        targetFile.delete()
                        throw IllegalStateException("Mirror checksum verification failed for ${fileSpec.relativePath}")
                    }
                }
            }

            completedBytesBeforeCurrent += fileSpec.bytes.coerceAtLeast(targetFile.length())
            _status.update {
                it.copy(
                    downloadProgress = (completedBytesBeforeCurrent.toFloat() / totalExpectedBytes.toFloat()).coerceIn(0f, 1f),
                )
            }
        }

        currentCoroutineContext().ensureActive()
        _status.update { it.copy(state = TtsModelLifecycleState.VERIFYING, downloadProgress = null) }
        withContext(Dispatchers.IO) {
            if (!isValidModelDir(stagingDir, preset)) {
                stagingDir.deleteRecursively()
                throw IllegalStateException("Mirror files do not form a valid ${preset.backend.displayName} directory")
            }
            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!stagingDir.renameTo(finalDir)) {
                stagingDir.copyRecursively(finalDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
        }
    }

    suspend fun load(
        presetId: String? = null,
        overrideMemoryGuard: Boolean = false,
        concurrentHeavyModelReserveMb: Long = 0L,
        numThreads: Int? = null,
    ) = runtimeLock.withLock {
        val targetPreset = TtsModelCatalog.findById(presetId) ?: _status.value.selectedPreset
        val dir = installedDirFor(targetPreset.id)
            ?: throw TtsModelNotReadyException("${targetPreset.displayName} is not installed locally. Download it first.")

        val hardware = hardwareDetector.inspect()
        val breakdown = TtsMemoryEstimator.estimate(
            preset = targetPreset,
            installedModelDir = dir,
            config = MemoryEstimateConfig(concurrentHeavyModelReserveMb = concurrentHeavyModelReserveMb),
        )
        val effectiveAvail = (hardware.availableSystemRamMb - concurrentHeavyModelReserveMb).coerceAtLeast(0L)
        if (effectiveAvail < breakdown.totalRequiredRamMb && !overrideMemoryGuard) {
            val msg = "Insufficient available RAM to load ${targetPreset.displayName}: requires ~${breakdown.totalRequiredRamMb} MB, only $effectiveAvail MB free."
            _status.update { it.copy(state = TtsModelLifecycleState.ERROR, errorMessage = msg) }
            throw TtsInsufficientMemoryException(msg)
        }

        _status.update {
            it.copy(
                state = TtsModelLifecycleState.LOADING,
                selectedPreset = targetPreset,
                errorMessage = null,
            )
        }
        try {
            val threads = (numThreads ?: hardware.cpuPerformanceCores.coerceIn(2, 4))
            val stats = provider.load(targetPreset, dir, threads)
            _status.update {
                it.copy(
                    state = TtsModelLifecycleState.READY,
                    selectedPreset = targetPreset,
                    loadedPreset = targetPreset,
                    lastLoadStats = stats,
                    errorMessage = null,
                )
            }
            evaluateFamily(targetPreset.familyId, concurrentHeavyModelReserveMb)
        } catch (e: Exception) {
            _status.update {
                it.copy(
                    state = TtsModelLifecycleState.ERROR,
                    loadedPreset = null,
                    errorMessage = "Load failed: ${e.message}",
                )
            }
            throw e
        }
    }

    suspend fun unload(): TtsUnloadStats = runtimeLock.withLock {
        unloadIfLoaded()
    }

    private suspend fun unloadIfLoaded(): TtsUnloadStats {
        if (!provider.isLoaded) {
            val (rss, _) = com.uoai.tts.hardware.AndroidTtsHardwareDetector.readProcessRssAndPeakMb()
            return TtsUnloadStats(rss, rss, 0L, 0L)
        }
        _status.update { it.copy(state = TtsModelLifecycleState.UNLOADING) }
        val stats = provider.unload()
        _status.update { cur ->
            val nextState = if (cur.isInstalled(cur.selectedPreset.id)) {
                TtsModelLifecycleState.INSTALLED
            } else {
                TtsModelLifecycleState.NOT_INSTALLED
            }
            cur.copy(
                state = nextState,
                loadedPreset = null,
                lastUnloadStats = stats,
                errorMessage = null,
            )
        }
        return stats
    }

    suspend fun deleteModel(presetId: String) {
        if (provider.loadedPreset?.id == presetId) {
            unload()
        }
        withContext(Dispatchers.IO) {
            val dir = File(modelsDir, presetId)
            if (dir.exists()) dir.deleteRecursively()
        }
        val updated = discoverInstalled().toMutableMap().apply { remove(presetId) }
        saveManifest(updated)
        _status.update { cur ->
            val nextState = when {
                provider.isLoaded -> TtsModelLifecycleState.READY
                cur.selectedPreset.id == presetId -> TtsModelLifecycleState.NOT_INSTALLED
                updated.containsKey(cur.selectedPreset.id) -> TtsModelLifecycleState.INSTALLED
                else -> TtsModelLifecycleState.NOT_INSTALLED
            }
            cur.copy(state = nextState, installed = updated)
        }
    }

    private fun discoverInstalled(): Map<String, InstalledTtsModel> {
        val manifest = runCatching {
            if (manifestFile.isFile) json.decodeFromString<Manifest>(manifestFile.readText()) else Manifest()
        }.getOrDefault(Manifest())

        val valid = linkedMapOf<String, InstalledTtsModel>()
        TtsModelCatalog.PRESETS.forEach { preset ->
            val dir = File(modelsDir, preset.id)
            if (isValidModelDir(dir, preset)) {
                val existing = manifest.installed[preset.id]
                val diskBytes = existing?.totalDiskBytes ?: dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                valid[preset.id] = InstalledTtsModel(
                    presetId = preset.id,
                    dirName = preset.id,
                    totalDiskBytes = diskBytes,
                    sha256 = preset.sha256,
                    installedAt = existing?.installedAt ?: dir.lastModified(),
                )
            }
        }
        return valid
    }

    private fun saveManifest(map: Map<String, InstalledTtsModel>) {
        runCatching {
            modelsDir.mkdirs()
            manifestFile.writeText(json.encodeToString(Manifest(map)))
        }
    }

    companion object {
        fun isValidModelDir(dir: File, preset: TtsModelPreset?): Boolean {
            if (!dir.isDirectory) return false
            return when (preset?.backend) {
                TtsBackendKind.POCKET_TTS ->
                    File(dir, "vocab.json").isFile &&
                        File(dir, "text_conditioner.onnx").isFile &&
                        dir.listFiles()?.any { it.extension == "onnx" && it.name.startsWith("lm_main") } == true
                TtsBackendKind.KOKORO ->
                    File(dir, "voices.bin").isFile &&
                        File(dir, "tokens.txt").isFile &&
                        dir.listFiles()?.any { it.extension == "onnx" } == true
                TtsBackendKind.VITS, null ->
                    File(dir, "tokens.txt").isFile &&
                        dir.listFiles()?.any { it.extension == "onnx" } == true
            }
        }
    }
}
