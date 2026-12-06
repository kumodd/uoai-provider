package com.uoai.inference

import org.junit.Assert.*
import org.junit.Test

class ModelCatalogTest {
    @Test fun catalogIncludesAllGemma4AndCompactQwenTiersWithAudioFlags() {
        val gemma4 = ModelCatalog.byFamily(ModelFamily.GEMMA_4)
        val qwen = ModelCatalog.byFamily(ModelFamily.QWEN)
        assertEquals(ModelCatalog.ALL_PRESETS.size, gemma4.size + qwen.size)
        assertEquals(setOf("E2B", "E4B", "12B", "26B-A4B", "31B"), gemma4.map { it.tier }.toSet())
        assertEquals(setOf("0.6B", "0.8B"), qwen.map { it.tier }.toSet())
        assertTrue(ModelCatalog.ALL_PRESETS.all { !it.gated })
        assertTrue(ModelCatalog.ALL_PRESETS.all { it.runtime == ModelRuntimeKind.LITERT_LM })
        assertTrue(gemma4.filter { it.tier == "E2B" || it.tier == "E4B" }.all { it.supportsAudioInput })
        assertTrue(qwen.none { it.supportsAudioInput })
        assertFalse(ModelCatalog.requiresHfToken("litert-community/Qwen3-0.6B-int4", "qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm"))
    }

    @Test fun inferModelIdMapsAllGemma4AndQwenVariantsCorrectly() {
        assertEquals("gemma-4-e2b", ModelCatalog.inferModelId("gemma-4-E2B-it.litertlm"))
        assertEquals("gemma-4-e2b", ModelCatalog.inferModelId("gemma-4-E2B-it_Google_Tensor_G5.litertlm"))
        assertEquals("gemma-4-e4b", ModelCatalog.inferModelId("gemma-4-E4B-it-gpu.litertlm"))
        assertEquals("gemma-4-12b", ModelCatalog.inferModelId("gemma-4-12B-it.litertlm"))
        assertEquals("gemma-4-26b-a4b", ModelCatalog.inferModelId("gemma-4-26B-A4B-it-gpu.litertlm"))
        assertEquals("gemma-4-31b", ModelCatalog.inferModelId("gemma-4-31B-it-gpu.litertlm"))
        assertEquals("qwen3-0.6b", ModelCatalog.inferModelId("qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm"))
        assertEquals("qwen3-0.6b", ModelCatalog.inferModelId("Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm"))
        assertEquals("qwen3.5-0.8b", ModelCatalog.inferModelId("Qwen3.5-0.8B_int8_gpu_composite_v0190.litertlm"))
    }
}

