package com.jjteo.phototodocs.ai

import org.junit.Assert.*
import org.junit.Test

class MixedOcrArtifactsTest {
    private val page = OfflineOcrFiles.PAGE_MODELS.map { OfflineOcrManifest.bundled.spec(it) }

    @Test fun officialMixedModelsHavePinnedHashesAndImmutableDownloadUrls() {
        assertEquals(4, page.size)
        assertEquals(75_763_693L, page.sumOf { it.size })
        assertEquals(4, page.map { it.id }.toSet().size)
        page.forEach { spec ->
            assertTrue(spec.revision.matches(Regex("[0-9a-f]{40}")))
            assertTrue(spec.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(spec.url.startsWith("https://huggingface.co/"))
            assertFalse(spec.url.contains("/resolve/main/"))
            assertTrue(spec.size in 1..45_000_000)
            assertFalse(spec.qwen)
        }
    }

    @Test fun smallTextModelsUseTheSameRecognizerRevisionAndRetainOfficialDictionary() {
        val rec = page.single { it.id == "mixed-text-recognizer" }
        val dictionary = page.single { it.id == "mixed-text-config" }
        assertEquals(rec.repository, dictionary.repository)
        assertEquals(rec.revision, dictionary.revision)
        assertEquals("inference.yml", dictionary.fileName)
        assertEquals(150_579L, dictionary.size)
        assertEquals("inference.onnx", rec.fileName)
        assertEquals("PaddlePaddle/PP-OCRv6_small_rec_onnx", rec.repository)
    }
}
