package com.jjteo.phototodocs.documents

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.ai.FormulaRegion
import com.jjteo.phototodocs.ai.MixedOcrDraft
import com.jjteo.phototodocs.ai.MixedTextLine
import com.jjteo.phototodocs.ai.OcrRect
import com.jjteo.phototodocs.data.CropBounds
import com.jjteo.phototodocs.data.DiagramCandidate
import com.jjteo.phototodocs.data.DiagramFiles
import com.jjteo.phototodocs.data.NoteDocument
import java.io.ByteArrayInputStream
import java.io.File
import java.text.Normalizer
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercises accepted mixed-page source through the actual offline document pipeline, without OCR weights. */
class MixedOcrExportTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val fraction = "E=\\frac{1}{2}mv^2"
    private val matrix = "\\begin{bmatrix}1&2\\\\3&4\\end{bmatrix}"
    private val prose = listOf("English notes: energy and speed.", "Grüße aus München.",
        "Kelajuan dan tenaga.", "中文笔记。", "Literal ${'$'}5, _name_, [label] and C:\\notes")

    @Test fun mixedMultilingualSourcePreservesProseInlineMathAndDisplayMathInAllFormats() = runBlocking {
        val draft = MixedOcrDraft("mixed-export", "unused-by-export.jpg", 1000, 1400,
            textLines = prose.mapIndexed { index, text ->
                MixedTextLine(bounds = OcrRect(.08f, .03f + index * .06f, .92f, .06f + index * .06f), text = text)
            } + listOf(
                MixedTextLine(bounds = OcrRect(.08f, .40f, .32f, .44f), text = "Energy:"),
                MixedTextLine(bounds = OcrRect(.75f, .40f, .92f, .44f), text = "units.")),
            formulas = listOf(
                FormulaRegion("fraction", OcrRect(.35f, .38f, .72f, .46f), inline = true, latex = fraction),
                FormulaRegion("matrix", OcrRect(.25f, .60f, .75f, .76f), latex = matrix)))
        val source = draft.markdown()
        assertEquals(0, draft.unresolved)
        assertTrue(source, source.contains("Energy: \\($fraction\\) units."))
        assertEquals(listOf(fraction, matrix), NoteParser.equations(source))
        val preview = JSONArray(previewPayload(source))
        val plain = StringBuilder()
        val previewMath = mutableListOf<String>()
        for (index in 0 until preview.length()) {
            val block = preview.getJSONObject(index)
            if (block.getString("type") == "equation") previewMath += block.getString("latex")
            else {
                val tokens = block.getJSONArray("tokens")
                for (tokenIndex in 0 until tokens.length()) {
                    val token = tokens.getJSONObject(tokenIndex)
                    if (token.getBoolean("math")) previewMath += token.getString("text")
                    else {
                        assertFalse("OCR prose must not become formatting", token.getBoolean("bold"))
                        assertFalse("OCR prose must not become formatting", token.getBoolean("italic"))
                        plain.append(token.getString("text"))
                    }
                }
                plain.append('\n')
            }
        }
        prose.forEach { assertTrue("Preview lost or altered literal prose: $it\n$plain", plain.contains(it)) }
        assertEquals(listOf(fraction, matrix), previewMath)

        val equations = convertEquations(compose.activity, source)
        assertEquals(setOf(fraction, matrix), equations.keys)
        assertTrue("Fraction must become editable Word math", equations.getValue(fraction).contains("<m:f>"))
        assertTrue("Matrix must become editable Word math", equations.getValue(matrix).contains("<m:m>"))
        val word = DocumentExporter.docx("Mixed OCR export", source, equations)
        val xml = zipEntries(word).getValue("word/document.xml").toString(Charsets.UTF_8)
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        val words = document.getElementsByTagNameNS("http://schemas.openxmlformats.org/wordprocessingml/2006/main", "t")
        val wordText = buildString { for (index in 0 until words.length) append(words.item(index).textContent) }
        prose.forEach { assertTrue("Word lost prose: $it", wordText.contains(it)) }
        assertEquals(2, document.getElementsByTagNameNS("http://schemas.openxmlformats.org/officeDocument/2006/math", "oMath").length)
        assertFalse(xml.contains("Equation needs review:"))
        val latex = DocumentExporter.latex("Mixed OCR export", source)
        assertTrue(latex.contains("{ctexart}"))
        prose.take(4).forEach { assertTrue(latex, latex.contains(it)) }
        assertTrue(latex, latex.contains("\\($fraction\\)"))
        assertTrue(latex, latex.contains(matrix))
        assertTrue("Currency and identifiers must remain literal in TeX", latex.contains("\\${'$'}5, \\_name\\_, [label]"))

        val note = NoteDocument(title = "Mixed OCR export", source = source)
        val pdf = PdfFileExporter.generate(compose.activity, note)
        try {
            assertPdf(pdf, expectedImages = 2) { text ->
                assertTrue(text, text.contains("English notes"))
                assertTrue(text, text.contains("München"))
                assertTrue(text, text.contains("Kelajuan"))
                assertTrue(text, Normalizer.normalize(text, Normalizer.Form.NFKC).contains("中文"))
                assertTrue(text, text.contains("_name_"))
            }
            val evidence = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            pdf.copyTo(File(evidence, "mixed-export.pdf"), overwrite = true)
            File(evidence, "mixed-export.docx").writeBytes(word)
            File(evidence, "mixed-export.tex").writeText(latex, Charsets.UTF_8)
            File(evidence, "mixed-export.md").writeText(source, Charsets.UTF_8)
            assertEquals(source, note.source)
        } finally { pdf.delete(); pdf.parentFile?.delete() }
    }

    @Test fun tinyEquationImageFallbackRemainsAnActualCropInPreviewWordLatexAndPdf() = runBlocking {
        val noteId = UUID.randomUUID().toString()
        val files = DiagramFiles(compose.activity)
        val input = File(compose.activity.cacheDir, "mixed-tiny-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.drawRect(100f, 200f, 105f, 205f, Paint().apply { color = Color.RED })
            input.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
        var pdf: File? = null
        try {
            val bounds = OcrRect(.1f, .2f, .105f, .205f)
            val region = FormulaRegion("tiny-equation", bounds, inline = true, keepAsImage = true)
            val draft = MixedOcrDraft("tiny-page", input.path, 1000, 1000, formulas = listOf(region),
                textLines = listOf(MixedTextLine(bounds = OcrRect(.1f, .05f, .9f, .1f), text = "Retained equation crop.")))
            assertEquals(0, draft.unresolved)
            val diagram = files.create(noteId, DiagramCandidate(region.id, input.path, "Equation",
                CropBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            assertEquals(5, diagram.width)
            assertEquals(5, diagram.height)
            val source = draft.markdown()
            val note = NoteDocument(id = noteId, title = "Tiny equation fallback", source = source, diagrams = listOf(diagram))
            val imageBytes = files.file(noteId, diagram.imageName).readBytes()
            val images = mapOf(region.id to ExportImage(imageBytes, diagram.width, diagram.height))
            val preview = JSONArray(previewPayload(source, noteId, note.diagrams))
            val picture = (0 until preview.length()).map { preview.getJSONObject(it) }.single { it.getString("type") == "image" }
            assertEquals(5, picture.getInt("width"))
            assertEquals(5, picture.getInt("height"))
            assertTrue(picture.getString("url").endsWith("/$noteId/${diagram.imageName}"))
            val word = zipEntries(DocumentExporter.docx(note.title, source, emptyMap(), images))
            assertArrayEquals(imageBytes, word.getValue("word/media/${region.id}.jpg"))
            assertTrue(word.getValue("word/document.xml").toString(Charsets.UTF_8).contains("<w:drawing>"))
            val bundle = DocumentExporter.latexBundle(note.title, source, images)
            val latex = zipEntries(bundle)
            assertArrayEquals(imageBytes, latex.getValue("images/${region.id}.jpg"))
            assertTrue(latex.getValue("main.tex").toString(Charsets.UTF_8).contains("images/${region.id}.jpg"))
            pdf = PdfFileExporter.generate(compose.activity, note)
            assertPdf(pdf, expectedImages = 1)
            var redPixels = 0
            PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                repeat(renderer.pageCount) { index -> renderer.openPage(index).use { page ->
                    val rendered = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
                    try {
                        page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val pixels = IntArray(595 * 842)
                        rendered.getPixels(pixels, 0, 595, 0, 0, 595, 842)
                        redPixels += pixels.count { Color.red(it) > 160 && Color.green(it) < 120 && Color.blue(it) < 120 }
                    } finally { rendered.recycle() }
                } }
            }
            assertTrue("PDF must contain the retained red crop", redPixels > 100)
            val evidence = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            pdf.copyTo(File(evidence, "mixed-small-crop.pdf"), overwrite = true)
            File(evidence, "mixed-small-crop.zip").writeBytes(bundle)
            assertEquals(source, note.source)
        } finally {
            pdf?.delete(); pdf?.parentFile?.delete()
            files.deleteNote(noteId)
            input.delete()
        }
    }

    private fun zipEntries(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
                zip.closeEntry()
            }
        }
    }

    private fun assertPdf(file: File, expectedImages: Int, checkText: (String) -> Unit = {}) {
        val bytes = file.readBytes()
        assertTrue(bytes.size > 1000)
        assertEquals("%PDF-", bytes.copyOfRange(0, 5).toString(Charsets.US_ASCII))
        assertTrue("PDF must embed actual math/crop images", Regex("/Subtype\\s*/Image")
            .findAll(bytes.toString(Charsets.ISO_8859_1)).count() >= expectedImages)
        val text = StringBuilder()
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
            assertTrue(renderer.pageCount >= 1)
            repeat(renderer.pageCount) { index -> renderer.openPage(index).use { page ->
                if (Build.VERSION.SDK_INT >= 35) page.textContents.forEach { text.append(it.text).append('\n') }
                val rendered = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
                try {
                    page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    assertEquals(Color.WHITE, rendered.getPixel(3, 3))
                } finally { rendered.recycle() }
            } }
        }
        if (Build.VERSION.SDK_INT >= 35) checkText(text.toString())
    }
}
