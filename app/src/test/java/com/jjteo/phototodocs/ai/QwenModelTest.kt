package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.CropBounds
import com.jjteo.phototodocs.data.PhotoTranscription
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QwenModelTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun eachArtifactResumesOnlyItsOwnExactRange() {
        for (model in ModelCatalog.models) {
            val offset = 17L
            assertTrue(model.checkResponse(206, offset, "bytes $offset-${model.size-1}/${model.size}", model.size-offset))
            assertFalse(model.checkResponse(200, offset, null, model.size))
            assertThrows(IOException::class.java) { model.checkResponse(206, offset, "bytes 0-${model.size-1}/${model.size}", model.size) }
            val other = ModelCatalog.models.first { it.id != model.id }
            assertThrows(IOException::class.java) { model.checkResponse(206, offset, "bytes $offset-${other.size-1}/${other.size}", other.size-offset) }
        }
    }
    @Test fun damagedAndWrongModelImportsCannotPassIntegrityChecks() {
        val bytes = "the model fixture".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val fixture = ModelCatalog.qwenSmall.copy(size = bytes.size.toLong(), sha256 = digest)
        val file = temp.newFile().apply { writeBytes(bytes) }
        fixture.verifyFile(file)
        file.writeBytes(bytes.reversedArray())
        assertThrows(IOException::class.java) { fixture.verifyFile(file) }
        file.writeBytes(bytes + 1)
        assertThrows(IOException::class.java) { fixture.verifyFile(file) }
        // Validation must not remove the input or any already installed artifact.
        assertTrue(file.exists())
    }
    @Test fun paddedPortraitAndLandscapeMapToIdenticalSourceRegions() {
        val expected = CropBounds(.25f, .25f, .75f, .75f)
        val landscape = QwenPhotoGeometry(1000, 500).sourceBounds(listOf(250f, 375f, 750f, 625f))
        val portrait = QwenPhotoGeometry(500, 1000).sourceBounds(listOf(375f, 250f, 625f, 750f))
        for (bounds in listOf(landscape, portrait)) {
            assertEquals(expected.left, bounds.left, .0001f); assertEquals(expected.top, bounds.top, .0001f)
            assertEquals(expected.right, bounds.right, .0001f); assertEquals(expected.bottom, bounds.bottom, .0001f)
        }
        assertEquals(CropBounds(0f, 0f, 1f, 1f), QwenPhotoGeometry(1000, 500).sourceBounds(listOf(0f, 0f, 1000f, 1000f)))
    }
    @Test fun paddingOnlyAndMalformedBoxesAreRejected() {
        val geometry = QwenPhotoGeometry(1000, 500)
        for (box in listOf(listOf(0f, 0f, 100f, 100f), listOf(900f, 300f, 100f, 600f), listOf(0f, Float.NaN, 1000f, 900f), listOf(-1f, 0f, 500f, 900f))) {
            assertThrows(IllegalArgumentException::class.java) { geometry.sourceBounds(box) }
        }
    }
    @Test fun mappedStructuredReplyUsesExistingOrderedReviewAndRegisteredCrops() {
        val raw = """{"blocks":[{"type":"text","markdown":"Before"},{"type":"diagram","caption":"Plot","box":[250,375,750,625]},{"type":"text","markdown":"After"}]}"""
        val result = PhotoTranscription.parse(QwenPhotoGeometry(1000, 500).mapJson(raw), "/original.jpg")
        assertTrue(result.source.startsWith("Before")); assertTrue(result.source.endsWith("After"))
        assertEquals("/original.jpg", result.diagrams.single().sourcePath)
        assertEquals(.25f, result.diagrams.single().bounds.top, .0001f)
        assertThrows(Exception::class.java) { QwenPhotoGeometry(1000, 500).mapJson("{incomplete") }
    }
    @Test fun contextBudgetIncludesUnicodeAndImageTokensWithoutTruncation() {
        assertEquals(2048, QwenBudget.outputTokens("Short request", false))
        val ascii = "x".repeat(2200)
        assertTrue(QwenBudget.outputTokens(ascii, true) < QwenBudget.outputTokens(ascii, false))
        assertThrows(IllegalArgumentException::class.java) { QwenBudget.outputTokens("x".repeat(8000), false) }
        assertThrows(IllegalArgumentException::class.java) { QwenBudget.outputTokens("\u4e2d".repeat(1000), true) }
        assertEquals(2200, ascii.length)
    }
}
