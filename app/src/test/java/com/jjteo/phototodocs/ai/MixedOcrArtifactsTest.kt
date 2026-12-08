package com.jjteo.phototodocs.ai

import org.junit.Assert.*
import org.junit.Test

class MixedOcrArtifactsTest {
    @Test fun officialMixedModelsHavePinnedHashesAndImmutableDownloadUrls() {
        assertEquals(4, MixedOcrArtifacts.files.size)
        assertEquals(75_763_693L, MixedOcrArtifacts.totalBytes)
        assertEquals(4, MixedOcrArtifacts.files.map { it.id }.toSet().size)
        MixedOcrArtifacts.files.forEach { spec ->
            assertTrue(spec.revision.matches(Regex("[0-9a-f]{40}")))
            assertTrue(spec.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(spec.url.startsWith("https://huggingface.co/"))
            assertFalse(spec.url.contains("/resolve/main/"))
            assertTrue(spec.size in 1..45_000_000)
            assertFalse(spec.qwen)
        }
    }

    @Test fun smallTextModelsUseTheSameRecognizerRevisionAndRetainOfficialDictionary() {
        val rec = MixedOcrArtifacts.files.single { it.id == "mixed-text-recognizer" }
        val dictionary = MixedOcrArtifacts.files.single { it.id == "mixed-text-config" }
        assertEquals(rec.repository, dictionary.repository)
        assertEquals(rec.revision, dictionary.revision)
        assertEquals("inference.yml", dictionary.fileName)
        assertEquals(150_579L, dictionary.size)
        assertEquals("inference.onnx", rec.fileName)
        assertEquals("PaddlePaddle/PP-OCRv6_small_rec_onnx", rec.repository)
    }
}
