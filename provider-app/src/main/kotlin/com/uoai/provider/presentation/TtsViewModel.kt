package com.uoai.provider.presentation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uoai.inference.ModelManager
import com.uoai.inference.ModelState
import com.uoai.tts.TtsBenchmarkReport
import com.uoai.tts.TtsEngine
import com.uoai.tts.TtsFamily
import com.uoai.tts.TtsInferenceMetrics
import com.uoai.tts.TtsModelCatalog
import com.uoai.tts.TtsModelManager
import com.uoai.tts.TtsModelPreset
import com.uoai.tts.TtsPrecision
import com.uoai.tts.TtsStatus
import com.uoai.tts.TtsStreamEvent
import com.uoai.tts.TtsSynthesisRequest
import com.uoai.tts.TtsSynthesisResult
import com.uoai.tts.audio.TtsAudioFormat
import com.uoai.tts.audio.TtsAudioPlayer
import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.audio.TtsSampleRateOption
import com.uoai.tts.audio.TtsVoiceRecorder
import com.uoai.tts.hardware.TtsHardwareSnapshot
import com.uoai.tts.hardware.TtsRecommendationReport
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

data class TtsUiState(
    val status: TtsStatus = TtsStatus(),
    val hardware: TtsHardwareSnapshot? = null,
    val selectedFamily: TtsFamily = TtsModelCatalog.FAMILIES.first(),
    val recommendation: TtsRecommendationReport? = null,
    val overrideMemoryGuard: Boolean = false,
    val selectedLanguageCode: String = TtsModelCatalog.defaultPreset().defaultLanguageCode,
    val selectedVoiceId: Int = TtsModelCatalog.defaultPreset().voices.first().id,
    val speed: Float = 1.0f,
    val sampleRateOption: TtsSampleRateOption = TtsSampleRateOption.NATIVE,
    val outputFormat: TtsAudioFormat = TtsAudioFormat.WAV,
    val inputText: String = "नमस्ते, यूनिवर्सल ऑफलाइन एआई में आपका स्वागत है।",
    val recordPromptText: String = "Hello, I am recording my voice directly from written text.",
    val recordingVoice: Boolean = false,
    val recordingDurationMs: Long = 0L,
    val recordingLevel: Float = 0f,
    val hasRecordedVoiceClip: Boolean = false,
    val recordedVoiceDurationMs: Long = 0L,
    val referenceAudioName: String? = null,
    val referenceSampleRate: Int? = null,
    val hasReferenceAudio: Boolean = false,
    val synthesizing: Boolean = false,
    val playingAudio: Boolean = false,
    val playingSampleFamilyId: String? = null,
    val benchmarking: Boolean = false,
    val lastMetrics: TtsInferenceMetrics? = null,
    val lastBenchmark: TtsBenchmarkReport? = null,
    val hasGeneratedAudio: Boolean = false,
    val lastAudioDurationMs: Long = 0L,
    val lastEncodedSizeBytes: Int = 0,
    val actionMessage: String? = null,
    val errorBanner: String? = null,
) {
    val activeFamilyPresets: List<TtsModelPreset>
        get() = TtsModelCatalog.presetsForFamily(selectedFamily.id)
}

@HiltViewModel
class TtsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val ttsModelManager: TtsModelManager,
    private val ttsEngine: TtsEngine,
    private val audioPlayer: TtsAudioPlayer,
    private val voiceRecorder: TtsVoiceRecorder,
    private val llmModelManager: ModelManager,
) : ViewModel() {
    private val _state = MutableStateFlow(TtsUiState())
    val state: StateFlow<TtsUiState> = _state.asStateFlow()

    @Volatile private var downloadJob: Job? = null
    @Volatile private var synthJob: Job? = null
    @Volatile private var recordJob: Job? = null
    @Volatile private var referenceAudioSamples: FloatArray? = null
    @Volatile private var referenceAudioSr: Int? = null
    @Volatile private var lastResult: TtsSynthesisResult? = null
    @Volatile private var lastRequestSignature: String? = null

    init {
        refreshHardwareAndRecommendation()
        viewModelScope.launch {
            combine(
                ttsModelManager.status,
                ttsEngine.lastMetrics,
                audioPlayer.isPlaying,
                audioPlayer.playingSamplePath,
            ) { st, metrics, playing, samplePath ->
                val sampleFamilyId = samplePath?.let { path ->
                    TtsModelCatalog.FAMILIES.firstOrNull { it.sampleAssetPath == path }?.id
                }
                Quadruple(st, metrics, playing, sampleFamilyId)
            }.collect { (st, metrics, playing, sampleFamilyId) ->
                _state.update { cur ->
                    cur.copy(
                        status = st,
                        lastMetrics = metrics ?: cur.lastMetrics,
                        playingAudio = playing,
                        playingSampleFamilyId = sampleFamilyId,
                    )
                }
            }
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun concurrentLlmReserveMb(): Long {
        val llm = llmModelManager.status.value
        return if (llm.state == ModelState.READY || llm.state == ModelState.GENERATING) {
            ((llm.model?.fileSizeBytes ?: 0L) / 1_048_576L).coerceAtLeast(256L)
        } else {
            0L
        }
    }

    fun refreshHardwareAndRecommendation() {
        val hw = ttsModelManager.inspectHardware()
        val fam = _state.value.selectedFamily
        val rec = ttsModelManager.evaluateFamily(fam.id, concurrentLlmReserveMb())
        _state.update { it.copy(hardware = hw, recommendation = rec) }
    }

    fun selectFamily(familyId: String) {
        val family = TtsModelCatalog.findFamily(familyId) ?: return
        val rec = ttsModelManager.evaluateFamily(family.id, concurrentLlmReserveMb())
        val recommendedPreset = rec.recommendedPresetId?.let { TtsModelCatalog.findById(it) }
        val presets = TtsModelCatalog.presetsForFamily(family.id)
        val chosen = recommendedPreset ?: presets.firstOrNull { it.precision == TtsPrecision.INT8 } ?: presets.first()
        applySelectedPreset(chosen, family, rec)
    }

    fun selectPrecision(precision: TtsPrecision) {
        val fam = _state.value.selectedFamily
        val preset = TtsModelCatalog.findByFamilyAndPrecision(fam.id, precision) ?: return
        val rec = ttsModelManager.evaluateFamily(fam.id, concurrentLlmReserveMb())
        applySelectedPreset(preset, fam, rec)
    }

    private fun applySelectedPreset(
        preset: TtsModelPreset,
        family: TtsFamily,
        rec: TtsRecommendationReport,
    ) {
        ttsModelManager.selectPreset(preset.id)
        val defaultText = when (preset.defaultLanguageCode) {
            "hi" -> "नमस्ते, यूनिवर्सल ऑफलाइन एआई में आपका स्वागत है।"
            "ml" -> "നമസ്കാരം, ഓഫ്‌ലൈൻ ടെക്സ്റ്റ് ടു സ്പീച്ച് തയ്യാറാണ്."
            else -> "Hello! Offline neural speech synthesis is ready on your device."
        }
        val curText = _state.value.inputText
        val shouldSwitchSampleText = curText.isBlank() ||
            curText.startsWith("नमस्ते, यूनिवर्सल") ||
            curText.startsWith("Hello! Offline neural") ||
            curText.startsWith("നമസ്കാരം")
        _state.update {
            it.copy(
                selectedFamily = family,
                recommendation = rec,
                selectedLanguageCode = preset.defaultLanguageCode,
                selectedVoiceId = preset.voices.first().id,
                inputText = if (shouldSwitchSampleText) defaultText else curText,
                errorBanner = null,
                actionMessage = null,
            )
        }
    }

    fun toggleSamplePreview(familyId: String) {
        val currentPlayingId = _state.value.playingSampleFamilyId
        if (currentPlayingId == familyId) {
            audioPlayer.stop()
            return
        }
        val family = TtsModelCatalog.findFamily(familyId) ?: return
        if (family.sampleAssetPath.isBlank()) {
            _state.update { it.copy(errorBanner = "No preview sample attached for ${family.displayName}.") }
            return
        }
        _state.update { it.copy(errorBanner = null) }
        viewModelScope.launch(Dispatchers.IO) {
            audioPlayer.playAssetSample(
                context = context,
                assetPath = family.sampleAssetPath,
                onError = { err -> _state.update { it.copy(errorBanner = err) } },
            )
        }
    }

    fun setMemoryOverride(enabled: Boolean) {
        _state.update { it.copy(overrideMemoryGuard = enabled, errorBanner = null) }
    }

    fun downloadSelected() {
        if (downloadJob?.isActive == true) return
        val s = _state.value
        val presetId = s.status.selectedPreset.id
        downloadJob = viewModelScope.launch {
            _state.update { it.copy(errorBanner = null, actionMessage = null) }
            try {
                ttsModelManager.download(
                    presetId = presetId,
                    overrideMemoryGuard = s.overrideMemoryGuard,
                    concurrentHeavyModelReserveMb = concurrentLlmReserveMb(),
                )
                refreshHardwareAndRecommendation()
            } catch (_: CancellationException) {
                _state.update { it.copy(actionMessage = "TTS model download cancelled.") }
            } catch (e: Exception) {
                _state.update { it.copy(errorBanner = e.message ?: "Download failed") }
            } finally {
                downloadJob = null
            }
        }
    }

    fun cancelDownload() {
        ttsModelManager.cancelDownload()
        downloadJob?.cancel(CancellationException("Cancelled by user"))
    }

    fun loadSelected() {
        val s = _state.value
        val presetId = s.status.selectedPreset.id
        viewModelScope.launch {
            _state.update { it.copy(errorBanner = null, actionMessage = null) }
            try {
                ttsModelManager.load(
                    presetId = presetId,
                    overrideMemoryGuard = s.overrideMemoryGuard,
                    concurrentHeavyModelReserveMb = concurrentLlmReserveMb(),
                )
                refreshHardwareAndRecommendation()
                val ls = ttsModelManager.status.value.lastLoadStats
                _state.update {
                    it.copy(
                        actionMessage = ls?.let { stats ->
                            "Loaded in ${stats.loadDurationMs} ms · RSS ${stats.rssBeforeMb} -> ${stats.rssAfterMb} MB"
                        } ?: "Model loaded",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(errorBanner = e.message ?: "Load failed") }
            }
        }
    }

    fun unload() {
        viewModelScope.launch {
            audioPlayer.stop()
            val stats = ttsModelManager.unload()
            refreshHardwareAndRecommendation()
            _state.update {
                it.copy(
                    actionMessage = "Unloaded · RSS ${stats.rssBeforeMb} -> ${stats.rssAfterMb} MB (Native heap ${stats.nativeHeapBeforeMb} -> ${stats.nativeHeapAfterMb} MB)",
                    errorBanner = null,
                )
            }
        }
    }

    fun deleteSelected() {
        val presetId = _state.value.status.selectedPreset.id
        viewModelScope.launch {
            audioPlayer.stop()
            ttsModelManager.deleteModel(presetId)
            refreshHardwareAndRecommendation()
            _state.update { it.copy(actionMessage = "Deleted cached files for $presetId.") }
        }
    }

    fun selectLanguage(code: String) {
        val preset = _state.value.status.loadedPreset ?: _state.value.status.selectedPreset
        val matchingVoice = preset.voices.firstOrNull { it.languageCode.equals(code, ignoreCase = true) }
            ?: preset.voices.first()
        _state.update { it.copy(selectedLanguageCode = code, selectedVoiceId = matchingVoice.id) }
    }

    fun selectVoice(id: Int) {
        val preset = _state.value.status.loadedPreset ?: _state.value.status.selectedPreset
        val voice = preset.voices.firstOrNull { it.id == id }
        _state.update {
            it.copy(
                selectedVoiceId = id,
                selectedLanguageCode = voice?.languageCode ?: it.selectedLanguageCode,
            )
        }
    }

    fun updateSpeed(speed: Float) = _state.update { it.copy(speed = speed.coerceIn(0.5f, 2.0f)) }
    fun updateSampleRate(opt: TtsSampleRateOption) = _state.update { it.copy(sampleRateOption = opt) }
    fun updateOutputFormat(fmt: TtsAudioFormat) = _state.update { it.copy(outputFormat = fmt) }
    fun updateInputText(text: String) = _state.update { it.copy(inputText = text) }
    fun updateRecordPromptText(text: String) = _state.update { it.copy(recordPromptText = text) }

    fun syncRecordPromptWithSpeakText() {
        val txt = _state.value.inputText.trim()
        if (txt.isNotEmpty()) {
            _state.update { it.copy(recordPromptText = txt) }
        }
    }

    fun startVoiceRecording() {
        if (recordJob?.isActive == true || voiceRecorder.isRecording) return
        audioPlayer.stop()
        recordJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    recordingVoice = true,
                    recordingDurationMs = 0L,
                    recordingLevel = 0f,
                    errorBanner = null,
                    actionMessage = null,
                )
            }
            try {
                val clip = voiceRecorder.recordUntilStopped(maxDurationMs = 45_000L) { level, durMs ->
                    _state.update { it.copy(recordingLevel = level, recordingDurationMs = durMs) }
                }
                if (clip.samples.isEmpty() || clip.durationMs < 500L) {
                    _state.update {
                        it.copy(
                            recordingVoice = false,
                            recordingLevel = 0f,
                            errorBanner = "Recording too short (<0.5s). Hold steady and read the written prompt.",
                        )
                    }
                    return@launch
                }
                referenceAudioSamples = clip.samples
                referenceAudioSr = clip.sampleRateHz
                val durStr = "%.1f".format(clip.durationMs / 1000.0)
                _state.update {
                    it.copy(
                        recordingVoice = false,
                        recordingLevel = 0f,
                        recordingDurationMs = clip.durationMs,
                        recordedVoiceDurationMs = clip.durationMs,
                        hasRecordedVoiceClip = true,
                        referenceAudioName = "Recorded clip (${durStr}s · ${clip.sampleRateHz / 1000} kHz)",
                        referenceSampleRate = clip.sampleRateHz,
                        hasReferenceAudio = true,
                        errorBanner = null,
                        actionMessage = "Recorded ${durStr}s voice clip cleanly.",
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(recordingVoice = false, recordingLevel = 0f, actionMessage = "Voice recording cancelled.") }
            } catch (e: Exception) {
                _state.update {
                    it.copy(recordingVoice = false, recordingLevel = 0f, errorBanner = "Mic recording failed: ${e.message}")
                }
            } finally {
                recordJob = null
            }
        }
    }

    fun stopVoiceRecording() {
        voiceRecorder.stop()
    }

    fun replayRecordedVoice() {
        val samples = referenceAudioSamples ?: return
        val sr = referenceAudioSr ?: return
        viewModelScope.launch(Dispatchers.IO) {
            audioPlayer.playAll(samples, sr)
        }
    }

    fun reportMicPermissionDenied() {
        _state.update { it.copy(errorBanner = "Microphone permission is required to record your voice directly.") }
    }

    fun exportRecordedVoiceToUri(uri: Uri) {
        val samples = referenceAudioSamples
        val sr = referenceAudioSr
        if (samples == null || sr == null) {
            _state.update { it.copy(errorBanner = "Record or select a voice clip first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val wavBytes = TtsAudioUtils.encodeWavPcm16(samples, sr)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(wavBytes)
                    out.flush()
                } ?: error("Cannot open destination URI")
                _state.update { it.copy(actionMessage = "Saved recorded voice WAV (${wavBytes.size / 1024} KB)") }
            } catch (e: Exception) {
                _state.update { it.copy(errorBanner = "Failed to save recorded clip: ${e.message}") }
            }
        }
    }

    fun loadReferenceWavUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Cannot read selected WAV file")
                val (samples, sr) = TtsAudioUtils.decodeWavBytes(bytes)
                require(samples.size >= sr / 2) { "Reference audio should be at least 0.5 seconds (3-10s ideal)." }
                referenceAudioSamples = samples
                referenceAudioSr = sr
                _state.update {
                    it.copy(
                        referenceAudioName = uri.lastPathSegment ?: "reference.wav",
                        referenceSampleRate = sr,
                        hasReferenceAudio = true,
                        errorBanner = null,
                        actionMessage = "Loaded cloning reference (${samples.size / sr}s @ ${sr}Hz)",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(errorBanner = "Reference audio error: ${e.message}") }
            }
        }
    }

    fun clearReferenceAudio() {
        referenceAudioSamples = null
        referenceAudioSr = null
        _state.update {
            it.copy(
                referenceAudioName = null,
                referenceSampleRate = null,
                hasReferenceAudio = false,
                hasRecordedVoiceClip = false,
                recordedVoiceDurationMs = 0L,
            )
        }
    }

    fun synthesizeAndPlay(streamPlayback: Boolean = true) {
        if (synthJob?.isActive == true) return
        val s = _state.value
        val active = s.status.loadedPreset
        if (active == null) {
            _state.update { it.copy(errorBanner = "Load a TTS model before synthesizing.") }
            return
        }
        val rid = "ui-tts-${UUID.randomUUID()}"
        val request = TtsSynthesisRequest(
            requestId = rid,
            text = s.inputText,
            presetId = active.id,
            voiceId = s.selectedVoiceId,
            languageCode = s.selectedLanguageCode,
            speed = s.speed,
            outputSampleRateHz = s.sampleRateOption.sampleRateHz,
            outputFormat = s.outputFormat,
            referenceAudio = referenceAudioSamples,
            referenceSampleRate = referenceAudioSr,
        )

        synthJob = viewModelScope.launch {
            _state.update { it.copy(synthesizing = true, errorBanner = null, actionMessage = null) }
            var startedStream = false
            try {
                if (streamPlayback) {
                    ttsEngine.synthesizeStream(request).collect { evt ->
                        when (evt) {
                            is TtsStreamEvent.Started -> {
                                withContext(Dispatchers.IO) {
                                    audioPlayer.beginStream(evt.sampleRateHz)
                                }
                                startedStream = true
                            }
                            is TtsStreamEvent.AudioChunk -> {
                                withContext(Dispatchers.IO) {
                                    audioPlayer.writeChunk(evt.samples)
                                }
                            }
                            is TtsStreamEvent.Completed -> {
                                val res = evt.result
                                lastResult = res
                                lastRequestSignature = buildRequestSignature(s, active.id)
                                val validation = TtsAudioUtils.validateAudio(res.samples, res.sampleRateHz)
                                _state.update {
                                    it.copy(
                                        synthesizing = false,
                                        lastMetrics = res.metrics,
                                        hasGeneratedAudio = true,
                                        lastAudioDurationMs = validation.durationMs,
                                        lastEncodedSizeBytes = res.encodedBytes.size,
                                        actionMessage = if (validation.valid) {
                                            "Generated ${validation.durationMs} ms audio · TTFA ${res.metrics.timeToFirstAudioMs} ms · RTF ${"%.2f".format(res.metrics.realTimeFactor)}"
                                        } else {
                                            "Warning: ${validation.issue}"
                                        },
                                    )
                                }
                            }
                            is TtsStreamEvent.Cancelled -> {
                                _state.update { it.copy(synthesizing = false, actionMessage = "TTS generation cancelled.") }
                            }
                            is TtsStreamEvent.Error -> throw evt.error
                        }
                    }
                } else {
                    val res = ttsEngine.synthesize(request)
                    lastResult = res
                    lastRequestSignature = buildRequestSignature(s, active.id)
                    val validation = TtsAudioUtils.validateAudio(res.samples, res.sampleRateHz)
                    _state.update {
                        it.copy(
                            synthesizing = false,
                            lastMetrics = res.metrics,
                            hasGeneratedAudio = true,
                            lastAudioDurationMs = validation.durationMs,
                            lastEncodedSizeBytes = res.encodedBytes.size,
                            actionMessage = "Generated ${validation.durationMs} ms (${res.encodedBytes.size / 1024} KB ${res.format.apiId})",
                        )
                    }
                }
            } catch (c: CancellationException) {
                _state.update { it.copy(synthesizing = false, actionMessage = "TTS generation cancelled.") }
            } catch (e: Exception) {
                _state.update { it.copy(synthesizing = false, errorBanner = e.message ?: "Synthesis failed") }
            } finally {
                if (startedStream) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        audioPlayer.finishStream()
                    }
                }
                synthJob = null
            }
        }
    }

    fun cancelSynthesisOrPlayback() {
        ttsEngine.cancel()
        audioPlayer.stop()
        synthJob?.cancel(CancellationException("Cancelled"))
        _state.update { it.copy(synthesizing = false) }
    }

    fun replayLastAudio() {
        val res = lastResult ?: return
        viewModelScope.launch(Dispatchers.IO) {
            audioPlayer.playAll(res.samples, res.sampleRateHz)
        }
    }

    fun exportToUri(uri: Uri) {
        val s = _state.value
        val active = s.status.loadedPreset
        val currentSig = active?.let { buildRequestSignature(s, it.id) }
        val cached = lastResult?.takeIf { currentSig == lastRequestSignature }

        if (cached != null) {
            writeResultToUri(cached, uri)
            return
        }
        if (active == null) {
            _state.update { it.copy(errorBanner = "Load a TTS model first before saving audio.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(synthesizing = true, errorBanner = null, actionMessage = "Generating audio file for written text…") }
            try {
                val res = ttsEngine.synthesize(
                    TtsSynthesisRequest(
                        requestId = "ui-export-${UUID.randomUUID()}",
                        text = s.inputText,
                        presetId = active.id,
                        voiceId = s.selectedVoiceId,
                        languageCode = s.selectedLanguageCode,
                        speed = s.speed,
                        outputSampleRateHz = s.sampleRateOption.sampleRateHz,
                        outputFormat = s.outputFormat,
                        referenceAudio = referenceAudioSamples,
                        referenceSampleRate = referenceAudioSr,
                    ),
                )
                lastResult = res
                lastRequestSignature = buildRequestSignature(s, active.id)
                val validation = TtsAudioUtils.validateAudio(res.samples, res.sampleRateHz)
                _state.update {
                    it.copy(
                        synthesizing = false,
                        lastMetrics = res.metrics,
                        hasGeneratedAudio = true,
                        lastAudioDurationMs = validation.durationMs,
                        lastEncodedSizeBytes = res.encodedBytes.size,
                    )
                }
                writeResultToUri(res, uri)
            } catch (e: Exception) {
                _state.update { it.copy(synthesizing = false, errorBanner = "Save failed: ${e.message}") }
            }
        }
    }

    private fun writeResultToUri(res: TtsSynthesisResult, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(res.encodedBytes)
                    out.flush()
                } ?: error("Cannot open destination URI")
                _state.update {
                    it.copy(actionMessage = "Saved ${res.encodedBytes.size / 1024} KB (${res.format.label})")
                }
            } catch (e: Exception) {
                _state.update { it.copy(errorBanner = "Export failed: ${e.message}") }
            }
        }
    }

    private fun buildRequestSignature(s: TtsUiState, presetId: String): String =
        "$presetId|${s.selectedVoiceId}|${s.selectedLanguageCode}|${s.speed}|${s.sampleRateOption}|${s.outputFormat}|${s.inputText}|${s.referenceAudioName}|${s.recordedVoiceDurationMs}"

    fun runBenchmarks() {
        val s = _state.value
        val preset = s.status.loadedPreset ?: s.status.selectedPreset
        if (!s.status.isInstalled(preset.id)) {
            _state.update { it.copy(errorBanner = "Install ${preset.displayName} first to run benchmarks.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(benchmarking = true, errorBanner = null, actionMessage = "Running short & long synthesis benchmark…") }
            try {
                val (shortTxt, longTxt) = when (s.selectedLanguageCode) {
                    "hi" -> "नमस्ते भारत।" to "आज का मौसम बहुत सुहावना है और ऑफलाइन आवाज़ संश्लेषण बिना इंटरनेट के तेज़ी से काम कर रहा है।"
                    "ml" -> "നമസ്കാരം." to "ഓഫ്‌ലൈൻ ടെക്സ്റ്റ് ടു സ്പീച്ച് ഇപ്പോൾ ഉപകരണത്തിൽ വേഗത്തിൽ പ്രവർത്തിക്കുന്നു."
                    else -> "Hello world." to "Universal Offline AI synthesizes clear, streaming neural speech directly on this device without cloud latency."
                }
                val report = ttsEngine.runBenchmarkSuite(
                    presetId = preset.id,
                    shortText = shortTxt,
                    longText = longTxt,
                    languageCode = s.selectedLanguageCode,
                )
                refreshHardwareAndRecommendation()
                _state.update {
                    it.copy(
                        benchmarking = false,
                        lastBenchmark = report,
                        actionMessage = "Benchmark finished & model unloaded (${report.rssBeforeUnloadMb} -> ${report.rssAfterUnloadMb} MB RSS).",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(benchmarking = false, errorBanner = "Benchmark failed: ${e.message}") }
            }
        }
    }

    override fun onCleared() {
        voiceRecorder.stop()
        audioPlayer.stop()
        super.onCleared()
    }
}
