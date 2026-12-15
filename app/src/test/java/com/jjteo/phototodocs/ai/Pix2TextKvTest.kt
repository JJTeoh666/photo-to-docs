package com.jjteo.phototodocs.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Pix2TextKvTest {
    @get:Rule val temp = TemporaryFolder()

    @After fun reset() { Pix2TextKvArtifacts.sideloaded = null }

    private fun manifest(folder: File, vararg files: Pair<String, Long>) {
        folder.mkdirs()
        val entries = JSONArray()
        for ((name, size) in files) entries.put(JSONObject().put("name", name).put("size", size).put("sha256", "AB".repeat(32)))
        File(folder, "p2t-manifest.json").writeText(entries.toString())
    }

    @Test fun manifestGivesCrossAndStepAndAnOptionalEncoder() {
        val folder = File(temp.root, "kv")
        manifest(folder, "p2t-cross.onnx" to 10L, "p2t-step.onnx" to 20L)
        assertEquals(listOf("p2t-cross.onnx" to 10L, "p2t-step.onnx" to 20L), Pix2TextKvArtifacts.readManifest(folder).map { it.fileName to it.size })
        assertEquals("ab".repeat(32), Pix2TextKvArtifacts.readManifest(folder).first().sha256)
        manifest(folder, "p2t-encoder.onnx" to 30L, "p2t-step.onnx" to 20L, "p2t-cross.onnx" to 10L)
        assertEquals(listOf("p2t-cross.onnx", "p2t-step.onnx", "p2t-encoder.onnx"), Pix2TextKvArtifacts.readManifest(folder).map { it.fileName })
    }

    @Test fun manifestWithoutTheStepModelIsRejected() {
        val folder = File(temp.root, "kv")
        manifest(folder, "p2t-cross.onnx" to 10L)
        assertThrows(IllegalArgumentException::class.java) { Pix2TextKvArtifacts.readManifest(folder) }
    }

    @Test fun kvBackendUsesThePackEncoderAndVocabularyUnlessASideloadedPackHasAnEncoder() {
        val pack = FormulaBackend.PIX2TEXT_KV.files.map { it.folder to it.spec.fileName }
        assertEquals(listOf(
            "offline-ocr/formula-encoder" to "encoder_model.onnx", "offline-ocr/formula-kv-cross" to "p2t-cross.onnx",
            "offline-ocr/formula-kv-step" to "p2t-step.onnx", "offline-ocr/formula-tokens" to "tokenizer.json",
        ), pack)
        val folder = File(temp.root, Pix2TextKvArtifacts.folder)
        manifest(folder, "p2t-cross.onnx" to 10L, "p2t-step.onnx" to 20L)
        Pix2TextKvArtifacts.sideloaded = Pix2TextKvArtifacts.readManifest(folder)
        val plain = FormulaBackend.PIX2TEXT_KV.files.map { it.folder to it.spec.fileName }
        assertEquals(listOf(
            FormulaArtifacts.encoder.folder to "encoder_model.onnx", Pix2TextKvArtifacts.folder to "p2t-cross.onnx",
            Pix2TextKvArtifacts.folder to "p2t-step.onnx", FormulaArtifacts.tokens.folder to "tokenizer.json",
        ), plain)
        manifest(folder, "p2t-cross.onnx" to 10L, "p2t-step.onnx" to 20L, "p2t-encoder.onnx" to 30L)
        Pix2TextKvArtifacts.sideloaded = Pix2TextKvArtifacts.readManifest(folder)
        assertEquals(Pix2TextKvArtifacts.folder to "p2t-encoder.onnx", FormulaBackend.PIX2TEXT_KV.files.first().let { it.folder to it.spec.fileName })
    }

    @Test fun kvBackendIsInstalledOnlyWithEveryFileAtItsSize() {
        val kv = File(temp.root, Pix2TextKvArtifacts.folder)
        manifest(kv, "p2t-cross.onnx" to 3L, "p2t-step.onnx" to 4L)
        Pix2TextKvArtifacts.sideloaded = Pix2TextKvArtifacts.readManifest(kv)
        File(kv, "p2t-cross.onnx").writeBytes(ByteArray(3)); File(kv, "p2t-step.onnx").writeBytes(ByteArray(4))
        assertFalse("the pix2text-mfr encoder and vocabulary are not downloaded", FormulaBackend.PIX2TEXT_KV.installedIn(temp.root))
        for (file in listOf(FormulaArtifacts.encoder, FormulaArtifacts.tokens)) {
            file.file(temp.root).apply { parentFile!!.mkdirs() }.let { java.io.RandomAccessFile(it, "rw").use { raf -> raf.setLength(file.spec.size) } }
        }
        assertTrue(FormulaBackend.PIX2TEXT_KV.installedIn(temp.root))
        Pix2TextKvArtifacts.sideloaded = null
        assertFalse("the published files have other sizes", FormulaBackend.PIX2TEXT_KV.installedIn(temp.root))
    }

    @Test fun thePackHoldsTheCachedDecoderAndOnlyAFallbackKeepsTheOldOne() {
        val core = OfflineOcrManifest.bundled.core.files.map { it.id }
        assertTrue(core.containsAll(listOf("formula-encoder", "formula-tokens", "formula-kv-cross", "formula-kv-step")))
        assertFalse("the original decoder is never downloaded", "formula-decoder" in core)
        assertEquals(listOf("formula-decoder"), OfflineOcrManifest.bundled.fallbacks.map { it.id })
        assertEquals(117_410_927L, FormulaBackend.PIX2TEXT_KV.files.sumOf { it.spec.size })
        assertEquals(listOf("encoder_model.onnx", "decoder_model.onnx", "tokenizer.json"), FormulaArtifacts.files.map { it.fileName })
        for (spec in Pix2TextKvArtifacts.pinned.map { it.spec }) {
            assertTrue(spec.sha256.matches(Regex("[0-9a-f]{64}")) && spec.size > 0)
            assertTrue(spec.url, spec.url.startsWith("https://huggingface.co/jjteoh01/pix2text-mfr-kv/resolve/f6614b5735d55977cfe2388a2380193cf8565ff1/"))
            assertEquals(Pix2TextKvArtifacts.revision, spec.revision)
        }
    }

    @Test fun backendIdsResolve() {
        assertEquals(FormulaBackend.PIX2TEXT_KV, FormulaBackend.byId("pix2text-mfr-kv"))
        assertEquals(FormulaBackend.PIX2TEXT, FormulaBackend.byId("pix2text-mfr"))
    }
}
