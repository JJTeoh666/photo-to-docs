package com.jjteo.phototodocs.ai

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.data.EditProposal
import com.jjteo.phototodocs.data.NoteDocument
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Model data and source fixtures live only in a task-owned, disposable test directory. */
class FormulaOcrDeviceTest {
    private class Storage(base: Context) : ContextWrapper(base) {
        val root = File(base.cacheDir, "formula-device-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        fun clean() {
            check(root.name.startsWith("formula-device-") && root.parentFile?.canonicalFile == baseContext.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun platformTokenizerCreatesPendingMathProposalWithoutChangingSource() {
        val vocab = JSONObject()
        (listOf("<pad>", "<s>", "</s>", "<unk>", "<mask>") + listOf("e", "Ġ=", "Ġ\\", "frac", "{1}{6}", "s"))
            .forEachIndexed { id, piece -> vocab.put(piece, id) }
        val json = JSONObject().put("model", JSONObject().put("type", "BPE").put("vocab", vocab))
            .put("decoder", JSONObject().put("type", "ByteLevel")).toString()
        val tokens = FormulaTokens(json)
        val output = tokens.completedMarkdown(listOf(5, 6, 7, 8, 9, 10, FormulaTokens.EOS))
        val before = NoteDocument(source = "Existing note")
        val proposal = EditProposal(before.id, before.revision, "", "\n\n$output", before.source.length, before.source.length, "Formula OCR")
        assertEquals("Existing note", before.source)
        assertEquals("Existing note\n\n${'$'}${'$'}\ne = \\frac{1}{6}s\n${'$'}${'$'}", proposal.applyTo(before))
        assertNull(proposal.applyTo(before.copy(revision = before.revision + 1)))
        assertThrows(IOException::class.java) { tokens.completedMarkdown(listOf(5, 6, 7, 8, 9, 10)) }
    }

    @Test fun darkPortraitAndTransparentPhotosBecomeWhiteBackgroundWithoutChangingOriginals() {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            for (transparent in listOf(false, true)) {
                val file = File(context.cacheDir, if (transparent) "transparent.png" else "dark-portrait.png")
                val bitmap = Bitmap.createBitmap(72, 216, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).apply {
                    drawColor(if (transparent) Color.TRANSPARENT else Color.BLACK)
                    drawRect(24f, 80f, 48f, 136f, Paint().apply { color = if (transparent) Color.BLACK else Color.WHITE })
                }
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
                val original = file.readBytes()
                val values = formulaPixels(file)
                assertEquals(3 * 384 * 384, values.size)
                assertTrue(values.all { it.isFinite() && it in -1f..1f })
                for (channel in 0..2) {
                    val plane = channel * 384 * 384
                    assertEquals("White OCR background for transparent=$transparent", 1f, values[plane], .01f)
                    assertEquals("Black equation strokes for transparent=$transparent", -1f, values[plane + 192 * 384 + 192], .01f)
                }
                assertArrayEquals(original, file.readBytes())
            }
        } finally { context.clean() }
    }

    @Test fun missingWeightsFailSafelyAndRemovalPreservesOtherModelsAndSource() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val ai = FormulaOcr(context)
        try {
            val photo = File(context.cacheDir, "fraction.png")
            drawFraction(photo)
            val original = photo.readBytes()
            val note = NoteDocument(source = "Keep existing note")
            val failure = runCatching { ai.transcribe(photo) }.exceptionOrNull()
            assertTrue("Missing weights must request download before native inference: $failure", failure is IllegalStateException && failure.message.orEmpty().contains("Download Formula OCR"))
            assertEquals("Keep existing note", note.source)
            assertArrayEquals(original, photo.readBytes())
            assertFalse(ai.state.value.working)

            val otherModels = File(context.filesDir, "models").apply { mkdirs() }
            val gemma = File(otherModels, "${ModelCatalog.gemma.fileName}.part").apply { writeText("keep Gemma") }
            val qwen = File(otherModels, ModelCatalog.qwenSmall.fileName).apply { writeText("keep Qwen") }
            val formulaModels = File(context.filesDir, "formula-ocr")
            val partials = FormulaArtifacts.files.map { File(formulaModels, "${it.fileName}.part").apply { writeText("partial formula") } }
            ai.remove()
            assertTrue(partials.none { it.exists() })
            assertEquals("keep Gemma", gemma.readText())
            assertEquals("keep Qwen", qwen.readText())
            assertArrayEquals(original, photo.readBytes())
            assertFalse(ai.state.value.installed)
        } finally { ai.close(); context.clean() }
    }

    /** Run with -e nativeFormula true after staging the pinned artifacts in cache/formula-ocr-test. */
    @Test fun installedOnnxWeightsReadPrintedEquationLocally() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nativeFormula") == "true")
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = Storage(base)
        var owned: FormulaOcr? = null
        try {
            val staged = File(base.cacheDir, "formula-ocr-test")
            val models = File(context.filesDir, "formula-ocr").apply { mkdirs() }
            for (name in listOf("encoder_model.onnx", "decoder_model.onnx", "tokenizer.json")) {
                val source = File(staged, name)
                assertTrue("Stage the pinned $name in target cache/formula-ocr-test before this opt-in check", source.isFile)
                source.copyTo(File(models, name))
            }
            val ai = FormulaOcr(context).also { owned = it }
            val fixture = File(staged, "formula-fixture.png")
            assertTrue("Stage the verified x = 2 image alongside the opt-in model weights", fixture.isFile)
            val image = fixture.copyTo(File(context.cacheDir, "formula-fixture.png"))
            val original = image.readBytes()
            val markdown = ai.transcribe(image) { }
            assertTrue("Expected display math; got $markdown", markdown.startsWith("${'$'}${'$'}\n") && markdown.endsWith("\n${'$'}${'$'}"))
            val normalized = markdown.removePrefix("${'$'}${'$'}").removeSuffix("${'$'}${'$'}")
                .replace(Regex("\\s+"), "").replace("\\mathbf", "").replace("\\bf", "")
                .replace("{", "").replace("}", "")
            assertEquals("Expected the staged x = 2 equation; got $markdown", "x=2", normalized)
            assertArrayEquals("Recognition must preserve the source photo", original, image.readBytes())
        } finally { owned?.close(); context.clean() }
    }

    private fun drawFraction(file: File) {
        val bitmap = Bitmap.createBitmap(640, 240, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 94f; typeface = Typeface.create("serif", Typeface.NORMAL) }
            drawText("e =", 50f, 153f, pen)
            pen.textSize = 76f
            drawText("1", 285f, 95f, pen)
            drawText("6", 285f, 200f, pen)
            pen.strokeWidth = 4f
            drawLine(265f, 116f, 355f, 116f, pen)
            pen.textSize = 94f
            drawText("s", 395f, 153f, pen)
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
