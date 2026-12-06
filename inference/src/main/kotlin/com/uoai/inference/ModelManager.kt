package com.uoai.inference

import com.uoai.inference.runtime.InferenceRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the lifecycle of the single shared model instance (FR-01).
 * All state transitions happen under [lock], which also prevents duplicate loads.
 */
class ModelManager(
    private val repository: ModelRepository,
    private val runtime: InferenceRuntime,
    private val downloader: ModelDownloader = ModelDownloader(),
    private val settingsRepository: InferenceSettingsRepository? = null,
) {
    private val lock = Mutex()
    private val _status = MutableStateFlow(initialStatus())
    val status: StateFlow<ModelStatus> = _status.asStateFlow()
    @Volatile private var activeDownloadJob: Job? = null
    private val userCancelledDownload = AtomicBoolean(false)

    /**
     * The spec's state set has no "installed but not loaded" state, so that condition is represented as
     * NOT_INSTALLED with a non-null [ModelStatus.model]. Use [isInstalled] for the distinction.
     */
    private fun initialStatus(): ModelStatus {
        val installedFile = repository.installedFile()
        val caps = installedFile?.let { runCatching { runtime.inspectCapabilities(it.absolutePath) }.getOrNull() }
            ?: ModelCapabilities()
        return ModelStatus(
            state = ModelState.NOT_INSTALLED,
            model = repository.installed(),
            supportsAudioInput = false,
            capabilities = caps,
        )
    }

    val isInstalled: Boolean get() = repository.installedFile() != null
    fun installedInfo(): ModelInfo? = repository.installed()
    fun listLocalModels(): List<ModelInfo> = repository.listLocalModels()

    fun inspectCapabilitiesForFile(fileNameOrPath: String): ModelCapabilities {
        val candidate = File(fileNameOrPath).takeIf { it.isFile }
            ?: File(repository.modelsDir(), fileNameOrPath).takeIf { it.isFile }
            ?: return ModelCapabilities()
        return runCatching { runtime.inspectCapabilities(candidate.absolutePath) }.getOrDefault(ModelCapabilities())
    }

    private fun resolveCapabilities(): ModelCapabilities = when {
        runtime.isLoaded -> runtime.activeCapabilities
        else -> repository.installedFile()?.let { runCatching { runtime.inspectCapabilities(it.absolutePath) }.getOrNull() }
            ?: ModelCapabilities()
    }

    private fun idleOrReadyState(): ModelState =
        if (runtime.isLoaded) ModelState.READY else ModelState.NOT_INSTALLED

    private fun set(
        state: ModelState,
        error: String? = null,
        progress: Float? = null,
        downloadingFile: String? = if (state == ModelState.DOWNLOADING) _status.value.downloadingFileName else null,
    ) {
        val caps = resolveCapabilities()
        _status.update {
            it.copy(
                state = state,
                errorMessage = error,
                loadProgress = progress,
                model = repository.installed() ?: it.model,
                loadedConfig = runtime.loadedConfig,
                supportsAudioInput = runtime.supportsAudioInput,
                capabilities = caps,
                downloadingFileName = downloadingFile,
            )
        }
    }

    /** Cancels any active model download or local import before completion. */
    fun cancelDownload(): Boolean {
        val job = activeDownloadJob ?: return false
        userCancelledDownload.set(true)
        job.cancel(CancellationException("Model download cancelled by user"))
        return true
    }

    suspend fun downloadFromHuggingFace(source: HuggingFaceSource, token: String?, expectedSha256: String? = null) = lock.withLock {
        guardIdle()
        val target = File(repository.modelsDir(), source.fileName)
        val part = File(target.parentFile, "${target.name}.part")
        userCancelledDownload.set(false)
        activeDownloadJob = currentCoroutineContext()[Job]
        try {
            set(ModelState.DOWNLOADING, progress = 0f, downloadingFile = source.fileName)
            downloader.download(source, token, target) { d, t ->
                _status.update {
                    it.copy(loadProgress = t?.takeIf { total -> total > 0 }?.let { total -> (d.toFloat() / total).coerceIn(0f, 1f) })
                }
            }
            finishInstall(target, source.fileName, expectedSha256)
        } catch (e: CancellationException) {
            if (userCancelledDownload.getAndSet(false)) {
                part.delete()
            }
            set(idleOrReadyState(), error = null, progress = null, downloadingFile = null)
            throw e
        } catch (e: Exception) {
            set(ModelState.ERROR, e.message ?: "Download failed", downloadingFile = null)
        } finally {
            activeDownloadJob = null
        }
    }

    suspend fun importModel(name: String, input: InputStream) = lock.withLock {
        guardIdle()
        val target = File(repository.modelsDir(), name)
        userCancelledDownload.set(false)
        activeDownloadJob = currentCoroutineContext()[Job]
        try {
            set(ModelState.DOWNLOADING, progress = null, downloadingFile = name)
            input.use { src ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            finishInstall(target, name, null)
        } catch (e: CancellationException) {
            target.delete()
            set(idleOrReadyState(), error = null, progress = null, downloadingFile = null)
            throw e
        } catch (e: Exception) {
            target.delete(); set(ModelState.ERROR, e.message ?: "Import failed", downloadingFile = null)
        } finally {
            userCancelledDownload.set(false)
            activeDownloadJob = null
        }
    }

    private fun finishInstall(file: File, name: String, expectedSha: String?) {
        set(ModelState.VERIFYING, downloadingFile = name)
        if (!ModelIntegrity.looksLikeModel(file)) { file.delete(); set(ModelState.ERROR, "File is not a valid model bundle"); return }
        if (expectedSha != null && !ModelIntegrity.sha256(file).equals(expectedSha, ignoreCase = true)) {
            file.delete(); set(ModelState.ERROR, "Checksum mismatch; file deleted"); return
        }
        val info = FileModelRepository.buildInfo(file)
        repository.save(info, file)
        set(idleOrReadyState()) // installed (or keeps loaded model ready)
    }

    /** Switches the active installed model (unloading the previous runtime first if loaded). */
    suspend fun selectModel(nameOrFile: String) = lock.withLock {
        guardIdle()
        if (runtime.isLoaded) {
            set(ModelState.UNLOADING)
            runCatching { runtime.unload() }.onFailure {
                set(ModelState.ERROR, "Unload failed: ${it.message}")
                return@withLock
            }
        }
        val selected = repository.selectInstalled(nameOrFile)
            ?: return@withLock set(ModelState.ERROR, "Model '$nameOrFile' not found in local storage")
        val caps = repository.installedFile()?.let { runCatching { runtime.inspectCapabilities(it.absolutePath) }.getOrNull() }
            ?: ModelCapabilities()
        _status.value = ModelStatus(
            state = ModelState.NOT_INSTALLED,
            model = selected,
            loadedConfig = null,
            supportsAudioInput = false,
            capabilities = caps,
        )
    }

    suspend fun load(config: RuntimeLoadConfig? = null) = lock.withLock {
        if (runtime.isLoaded) return@withLock // never load twice
        loadInternal(config)
    }

    /** Unloads if loaded, then loads again using [config] or the latest saved settings. */
    suspend fun reload(config: RuntimeLoadConfig? = null) = lock.withLock {
        guardIdle()
        if (runtime.isLoaded) {
            set(ModelState.UNLOADING)
            runCatching { runtime.unload() }.onFailure {
                set(ModelState.ERROR, "Unload failed: ${it.message}")
                return@withLock
            }
        }
        loadInternal(config)
    }

    private suspend fun loadInternal(config: RuntimeLoadConfig?) {
        val file = repository.installedFile() ?: return set(ModelState.ERROR, "No model installed")
        val effective = config ?: settingsRepository?.settings?.value?.toLoadConfig() ?: RuntimeLoadConfig()
        try {
            set(ModelState.VERIFYING)
            if (!ModelIntegrity.looksLikeModel(file)) error("Model file missing or truncated")
            set(ModelState.LOADING, progress = null)
            runtime.load(file.absolutePath, effective)
            set(ModelState.READY)
        } catch (e: OutOfMemoryError) {
            set(ModelState.ERROR, "Not enough memory to load the model (${effective.contextWindowTokens} context tokens)")
        } catch (e: Throwable) {
            set(ModelState.ERROR, "Load failed: ${e.message}")
        }
    }

    suspend fun unload() = lock.withLock {
        if (!runtime.isLoaded) { set(ModelState.NOT_INSTALLED); return@withLock }
        set(ModelState.UNLOADING)
        runCatching { runtime.unload() }.onFailure { set(ModelState.ERROR, "Unload failed: ${it.message}"); return@withLock }
        set(ModelState.NOT_INSTALLED)
    }

    suspend fun delete() = lock.withLock {
        if (runtime.isLoaded) runtime.unload()
        repository.clear(); _status.value = ModelStatus()
    }

    /** Used by the engine to flip READY <-> GENERATING. */
    internal fun markGenerating(active: Boolean) =
        _status.update { if (it.state == ModelState.READY && active) it.copy(state = ModelState.GENERATING)
            else if (it.state == ModelState.GENERATING && !active) it.copy(state = ModelState.READY) else it }

    private fun guardIdle() {
        val s = _status.value.state
        check(s != ModelState.DOWNLOADING && s != ModelState.LOADING && s != ModelState.GENERATING) { "Busy: $s" }
    }
}
