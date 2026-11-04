package com.jjteo.phototodocs.documents

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class DiagramExportTest {
    private val source = "Before\n![Circuit & voltage](attachment:figure-1)\nAfter\n\n\$x^2\$"
    private val image = ExportImage(byteArrayOf(1, 2, 3), 1200, 600)
    private fun unzip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; put(entry.name, zip.readBytes()) }
        }
    }
    @Test fun diagramWidthReachesWordAndLatexWithoutChangingImageBytes() {
        val sized = image.copy(widthPercent = 50)
        val tex = DocumentExporter.latex("Study", source, mapOf("figure-1" to sized))
        assertTrue(tex.contains("width=0.5\\linewidth"))
        val full = unzip(DocumentExporter.docx("Study", source, emptyMap(), mapOf("figure-1" to image)))
        val half = unzip(DocumentExporter.docx("Study", source, emptyMap(), mapOf("figure-1" to sized)))
        fun extent(files: Map<String, ByteArray>) = Regex("""<wp:extent cx="(\d+)" cy="(\d+)"""").find(files.getValue("word/document.xml").toString(Charsets.UTF_8))!!.groupValues.drop(1).map(String::toLong)
        assertEquals(extent(full).map { it / 2 }, extent(half))
        assertArrayEquals(image.bytes, half.getValue("word/media/figure-1.jpg"))
    }

    @Test fun imageBlockDoesNotSwallowAdjacentTextOrEquation() {
        val blocks = NoteParser.blocks(source)
        assertEquals(NoteBlock.Paragraph("Before"), blocks[0])
        assertEquals(NoteBlock.Image("figure-1", "Circuit & voltage"), blocks[1])
        assertEquals(listOf("x^2"), NoteParser.equations(source))
    }
    @Test fun wordEmbedsMediaRelationshipsAndValidDrawingXmlInReadingOrder() {
        val files = unzip(DocumentExporter.docx("Study", source, emptyMap(), mapOf("figure-1" to image)))
        assertArrayEquals(image.bytes, files.getValue("word/media/figure-1.jpg"))
        files.filterKeys { it.endsWith(".xml") || it.endsWith(".rels") }.values.forEach {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(ByteArrayInputStream(it))
        }
        val xml = files.getValue("word/document.xml").toString(Charsets.UTF_8)
        assertTrue(xml.indexOf("Before") < xml.indexOf("<w:drawing>"))
        assertTrue(xml.indexOf("<w:drawing>") < xml.indexOf("After"))
        assertTrue(files.getValue("word/_rels/document.xml.rels").toString(Charsets.UTF_8).contains("media/figure-1.jpg"))
    }
    @Test fun latexBundleContainsReferencedImagesAndCompilableAssetPathsOnly() {
        val files = unzip(DocumentExporter.latexBundle("Study", source, mapOf("figure-1" to image, "unused" to image)))
        assertEquals(setOf("main.tex", "images/figure-1.jpg"), files.keys)
        val tex = files.getValue("main.tex").toString(Charsets.UTF_8)
        assertTrue(tex.contains("\\usepackage{graphicx}"))
        assertTrue(tex.contains("{images/figure-1.jpg}"))
        assertTrue(tex.contains("Circuit \\& voltage"))
        assertFalse(tex.contains("attachment:"))
    }
    @Test fun missingImageHasVisiblePlaceholder() {
        assertTrue(DocumentExporter.latex("Study", source).contains("Missing diagram"))
        assertTrue(previewPayload(source).contains("\"url\":\"\""))
    }
}
