package com.uoai.providerapi

import com.uoai.clients.ClientRegistry
import com.uoai.providerapi.dto.TtsCompatRowDto
import com.uoai.providerapi.dto.TtsHardwareSummaryDto
import com.uoai.providerapi.dto.TtsModelControlRequestDto
import com.uoai.providerapi.dto.TtsModelControlResponseDto
import com.uoai.providerapi.dto.TtsModelsResponseDto
import com.uoai.providerapi.dto.TtsPresetSummaryDto
import com.uoai.providerapi.dto.TtsRecommendationResponseDto
import com.uoai.providerapi.dto.TtsSpeechRequestDto
import com.uoai.tts.TtsEngine
import com.uoai.tts.TtsModelCatalog
import com.uoai.tts.TtsModelManager
import com.uoai.tts.TtsStreamEvent
import com.uoai.tts.TtsSynthesisRequest
import com.uoai.tts.audio.TtsAudioFormat
import com.uoai.tts.audio.TtsAudioUtils
import com.uoai.tts.hardware.CompatibilityStatus
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.writeFully
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun Route.ttsRoutes(
    ttsEngine: TtsEngine,
    ttsModelManager: TtsModelManager,
    registry: ClientRegistry,
    config: ApiConfig,
    owners: ConcurrentHashMap<String, String>,
) {
    route("/audio") {
        get("/tts/models") {
            val client = call.authenticateClient(registry)
            if (!client.permissions.textToSpeech) throw permissionDenied("text_to_speech")

            val hw = ttsModelManager.inspectHardware()
            val status = ttsModelManager.status.value
            val recs = TtsModelCatalog.FAMILIES.associate { fam ->
                fam.id to ttsModelManager.evaluateFamily(fam.id)
            }
            val models = TtsModelCatalog.PRESETS.map { preset ->
                val rec = recs[preset.familyId]
                val row = rec?.configurations?.firstOrNull { it.preset.id == preset.id }
                TtsPresetSummaryDto(
                    id = preset.id,
                    familyId = preset.familyId,
                    name = preset.displayName,
                    precision = preset.precision.apiId,
                    backend = preset.backend.apiId,
                    nativeSampleRateHz = preset.nativeSampleRateHz,
                    supportsStreaming = preset.supportsStreaming,
                    supportsVoiceCloning = preset.supportsVoiceCloning,
                    languages = preset.languages.map { it.code },
                    voices = preset.voices.map { it.name },
                    installed = status.isInstalled(preset.id),
                    loaded = status.loadedPreset?.id == preset.id,
                    recommended = rec?.recommendedPresetId == preset.id,
                    estimatedRamMb = row?.breakdown?.totalRequiredRamMb ?: preset.estimatedWeightRamMb,
                    compatibilityStatus = (row?.status ?: CompatibilityStatus.COMPATIBLE).label,
                )
            }
            call.respond(
                TtsModelsResponseDto(
                    hardware = TtsHardwareSummaryDto(
                        totalRamMb = hw.totalSystemRamMb,
                        availableRamMb = hw.availableSystemRamMb,
                        usedRamMb = hw.usedSystemRamMb,
                        gpuAvailable = hw.gpuAvailable,
                        gpuName = hw.gpuName,
                        dedicatedVramAvailableMb = hw.dedicatedVramAvailableMb,
                        cpuArchitecture = hw.cpuArchitecture,
                        os = hw.osDescription,
                        executionBackend = hw.activeExecutionBackend,
                    ),
                    loadedModelId = status.loadedPreset?.id,
                    data = models,
                ),
            )
        }

        get("/tts/recommend") {
            val client = call.authenticateClient(registry)
            if (!client.permissions.textToSpeech) throw permissionDenied("text_to_speech")

            val familyId = call.request.queryParameters["family"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: ttsModelManager.status.value.selectedPreset.familyId
            val rec = ttsModelManager.evaluateFamily(familyId)
            val hw = rec.hardware
            call.respond(
                TtsRecommendationResponseDto(
                    familyId = rec.family.id,
                    familyName = rec.family.displayName,
                    hardware = TtsHardwareSummaryDto(
                        totalRamMb = hw.totalSystemRamMb,
                        availableRamMb = hw.availableSystemRamMb,
                        usedRamMb = hw.usedSystemRamMb,
                        gpuAvailable = hw.gpuAvailable,
                        gpuName = hw.gpuName,
                        dedicatedVramAvailableMb = hw.dedicatedVramAvailableMb,
                        cpuArchitecture = hw.cpuArchitecture,
                        os = hw.osDescription,
                        executionBackend = hw.activeExecutionBackend,
                    ),
                    recommendedPresetId = rec.recommendedPresetId,
                    reason = rec.recommendationReason,
                    executionNote = rec.executionNote,
                    configurations = rec.configurations.map { row ->
                        TtsCompatRowDto(
                            presetId = row.preset.id,
                            precision = row.preset.precision.apiId,
                            estimatedRamMb = row.breakdown.totalRequiredRamMb,
                            availableRamMb = row.availableSystemRamMb,
                            status = row.status.label,
                            reason = row.reason,
                        )
                    },
                ),
            )
        }

        post("/speech") {
            val client = call.authenticateClient(registry)
            if (!client.permissions.textToSpeech) throw permissionDenied("text_to_speech")

            val req = call.readJson<TtsSpeechRequestDto>(config.maxRequestBytes)
            if (req.stream && !client.permissions.streaming) throw permissionDenied("streaming")
            if (req.input.isBlank()) {
                throw ApiException(HttpStatusCode.BadRequest, "invalid_request_error", "missing_input", "input text must not be blank")
            }

            val format = TtsAudioFormat.parseOrNull(req.responseFormat)
                ?: throw ApiException(
                    HttpStatusCode.BadRequest,
                    "invalid_request_error",
                    "unsupported_format",
                    "Unsupported response_format '${req.responseFormat}'. Supported: wav, pcm, f32le",
                )

            val refAudio: Pair<FloatArray, Int>? = req.referenceAudioBase64?.takeIf { it.isNotBlank() }?.let { b64 ->
                val raw = runCatching { Base64.getDecoder().decode(b64) }.getOrElse {
                    throw ApiException(HttpStatusCode.BadRequest, "invalid_request_error", "invalid_reference_audio", "reference_audio_base64 is not valid base64")
                }
                TtsAudioUtils.decodeWavBytes(raw)
            }

            val loaded = ttsModelManager.status.value.loadedPreset
            if (req.model != null && loaded != null && req.model != "auto" && !req.model.equals(loaded.id, ignoreCase = true)) {
                throw ApiException(
                    HttpStatusCode.Conflict,
                    "conflict_error",
                    "model_mismatch",
                    "Requested TTS model '${req.model}' does not match loaded model '${loaded.id}'. Load it via /v1/audio/tts/models/load first.",
                )
            }

            val rid = "tts-${UUID.randomUUID()}"
            owners[rid] = client.id
            val synthRequest = TtsSynthesisRequest(
                requestId = rid,
                text = req.input,
                presetId = req.model ?: loaded?.id,
                voiceName = req.voice,
                languageCode = req.language,
                speed = req.speed,
                outputSampleRateHz = req.sampleRate,
                outputFormat = format,
                referenceAudio = refAudio?.first,
                referenceSampleRate = req.referenceSampleRate ?: refAudio?.second,
                priority = client.permissions.priority,
            )

            try {
                if (!req.stream) {
                    val result = ttsEngine.synthesize(synthRequest)
                    call.response.header("X-UOAI-Request-Id", rid)
                    call.response.header("X-UOAI-TTS-Model", result.metrics.presetId)
                    call.response.header("X-UOAI-TTS-Precision", result.metrics.precision.apiId)
                    call.response.header("X-UOAI-TTS-Sample-Rate", result.sampleRateHz.toString())
                    call.response.header("X-UOAI-TTS-TTFA-Ms", result.metrics.timeToFirstAudioMs.toString())
                    call.response.header("X-UOAI-TTS-Total-Ms", result.metrics.totalGenerationTimeMs.toString())
                    call.response.header("X-UOAI-TTS-Peak-RSS-Mb", result.metrics.peakSystemRssMb.toString())
                    call.respondBytes(result.encodedBytes, ContentType.parse(format.contentType))
                } else {
                    val activePreset = loaded
                        ?: throw com.uoai.tts.TtsModelNotReadyException("No TTS model loaded. Load a TTS model first.")
                    val outRate = req.sampleRate ?: activePreset.nativeSampleRateHz
                    call.response.header("X-UOAI-Request-Id", rid)
                    call.response.header("X-UOAI-TTS-Model", activePreset.id)
                    call.response.header("X-UOAI-TTS-Sample-Rate", outRate.toString())
                    call.respondBytesWriter(contentType = ContentType.parse(format.contentType)) {
                        var headerSent = false
                        ttsEngine.synthesizeStream(synthRequest).collect { evt ->
                            when (evt) {
                                is TtsStreamEvent.Started -> {
                                    if (format == TtsAudioFormat.WAV && !headerSent) {
                                        val hdr = TtsAudioUtils.wavHeader(sampleRateHz = evt.sampleRateHz)
                                        writeFully(hdr, 0, hdr.size)
                                        headerSent = true
                                    }
                                }
                                is TtsStreamEvent.AudioChunk -> {
                                    if (format == TtsAudioFormat.WAV && !headerSent) {
                                        val hdr = TtsAudioUtils.wavHeader(sampleRateHz = evt.sampleRateHz)
                                        writeFully(hdr, 0, hdr.size)
                                        headerSent = true
                                    }
                                    val encodedChunk = when (format) {
                                        TtsAudioFormat.WAV, TtsAudioFormat.PCM_S16LE -> TtsAudioUtils.encodePcm16Le(evt.samples)
                                        TtsAudioFormat.FLOAT32_LE -> TtsAudioUtils.encodeFloat32Le(evt.samples)
                                    }
                                    writeFully(encodedChunk, 0, encodedChunk.size)
                                    flush()
                                }
                                is TtsStreamEvent.Error -> throw evt.error
                                is TtsStreamEvent.Cancelled -> throw com.uoai.tts.TtsRequestCancelledException("TTS stream cancelled")
                                is TtsStreamEvent.Completed -> flush()
                            }
                        }
                    }
                }
            } finally {
                owners.remove(rid)
            }
        }

        post("/tts/models/load") {
            val client = call.authenticateClient(registry)
            if (!client.permissions.ttsModelControl) throw permissionDenied("tts_model_control")
            val body = call.readJson<TtsModelControlRequestDto>(config.maxRequestBytes)
            ttsModelManager.load(
                presetId = body.modelId,
                overrideMemoryGuard = body.overrideMemoryGuard,
            )
            val stats = ttsModelManager.status.value.lastLoadStats
            call.respond(
                TtsModelControlResponseDto(
                    status = "loaded",
                    modelId = ttsModelManager.status.value.loadedPreset?.id,
                    rssBeforeMb = stats?.rssBeforeMb,
                    rssAfterMb = stats?.rssAfterMb,
                ),
            )
        }

        post("/tts/models/unload") {
            val client = call.authenticateClient(registry)
            if (!client.permissions.ttsModelControl) throw permissionDenied("tts_model_control")
            val stats = ttsModelManager.unload()
            call.respond(
                TtsModelControlResponseDto(
                    status = "unloaded",
                    modelId = null,
                    rssBeforeMb = stats.rssBeforeMb,
                    rssAfterMb = stats.rssAfterMb,
                ),
            )
        }
    }
}
