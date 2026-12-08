package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.CropBounds
import com.jjteo.phototodocs.data.EditProposal
import com.jjteo.phototodocs.data.NoteDocument
import com.jjteo.phototodocs.documents.DocumentExporter
import com.jjteo.phototodocs.documents.NoteBlock
import com.jjteo.phototodocs.documents.NoteParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class MixedOcrDraftTest {
    private fun box(l: Float, t: Float, r: Float, b: Float) = OcrRect(l, t, r, b)
    private fun draft(lines: List<MixedTextLine> = emptyList(), formulas: List<FormulaRegion> = emptyList()) =
        MixedOcrDraft("page", "/private/page.jpg", 1600, 2400, formulas, lines)

    @Test fun proseOnBothSidesOfAnInlineFractionIsKeptInReadingOrder() {
        val result = draft(listOf(
            MixedTextLine(bounds = box(.65f, .1f, .9f, .15f), text = "is the answer."),
            MixedTextLine(bounds = box(.05f, .1f, .3f, .15f), text = "Then")),
            listOf(FormulaRegion(bounds = box(.32f, .09f, .63f, .17f), inline = true, latex = "e=\\frac{1}{6}s")))
        assertEquals("Then \\(e=\\frac{1}{6}s\\) is the answer.", result.markdown())
        assertEquals(listOf("e=\\frac{1}{6}s"), NoteParser.equations(result.markdown()))
    }

    @Test fun adjacentEquationsAndStandaloneMatricesKeepTheirPlacement() {
        val result = draft(listOf(MixedTextLine(bounds = box(.1f, .5f, .8f, .55f), text = "Next line")), listOf(
            FormulaRegion(bounds = box(.6f, .1f, .8f, .15f), inline = true, latex = "y=3"),
            FormulaRegion(bounds = box(.1f, .1f, .4f, .15f), inline = true, latex = "x=2"),
            FormulaRegion(bounds = box(.15f, .25f, .85f, .4f), latex = "\\begin{pmatrix}1&2\\\\3&4\\end{pmatrix}")))
        assertEquals(listOf("x=2", "y=3", "\\begin{pmatrix}1&2\\\\3&4\\end{pmatrix}"), NoteParser.equations(result.markdown()))
        assertTrue(result.markdown().startsWith("\\(x=2\\) \\(y=3\\)"))
        assertTrue(result.markdown().endsWith("Next line"))
    }

    @Test fun aTallInlineFractionCannotJoinTwoSeparateProseRows() {
        val result = draft(listOf(
            MixedTextLine(bounds = box(.05f, .2f, .3f, .25f), text = "Use"),
            MixedTextLine(bounds = box(.05f, .29f, .9f, .34f), text = "Then continue")),
            listOf(FormulaRegion(bounds = box(.32f, .17f, .48f, .31f), inline = true, latex = "\\frac{1}{2}")))
        assertEquals("Use \\(\\frac{1}{2}\\)\n\nThen continue", result.markdown())
    }

    @Test fun wrappedLinesOfOneParagraphAreJoinedButParagraphBreaksStay() {
        // 1600×2400 page, 0.02 line height (48 px), 0.01 gaps (24 px) inside a paragraph, 0.05 before the next one.
        val result = draft(listOf(
            MixedTextLine(bounds = box(.1f, .10f, .9f, .12f), text = "Newton's second law states that the"),
            MixedTextLine(bounds = box(.1f, .13f, .89f, .15f), text = "net force equals mass times"),
            MixedTextLine(bounds = box(.1f, .16f, .5f, .18f), text = "acceleration."),
            MixedTextLine(bounds = box(.1f, .23f, .9f, .25f), text = "A new paragraph begins after a"),
            MixedTextLine(bounds = box(.1f, .26f, .6f, .28f), text = "larger gap."),
        ))
        assertEquals("Newton's second law states that the net force equals mass times acceleration.\n\n" +
            "A new paragraph begins after a larger gap.", result.markdown())
    }

    @Test fun listItemsHeadingColonsAndDisplayEquationsAreNeverJoined() {
        val result = draft(listOf(
            MixedTextLine(bounds = box(.1f, .10f, .9f, .12f), text = "The steps below are applied in order:"),
            MixedTextLine(bounds = box(.1f, .13f, .9f, .15f), text = "1. Measure the mass of the trolley using"),
            MixedTextLine(bounds = box(.1f, .16f, .9f, .18f), text = "- release it from rest at the top of"),
            MixedTextLine(bounds = box(.1f, .19f, .9f, .21f), text = "the ramp and time it"),
            MixedTextLine(bounds = box(.1f, .30f, .9f, .32f), text = "after the equation the text resumes here"),
        ), listOf(FormulaRegion(bounds = box(.3f, .22f, .7f, .28f), latex = "v=u+at")))
        val paragraphs = result.markdown().split("\n\n")
        assertEquals("The steps below are applied in order:", paragraphs[0])
        assertEquals("1\\. Measure the mass of the trolley using", paragraphs[1])
        assertEquals("\\- release it from rest at the top of the ramp and time it", paragraphs[2])
        assertEquals("\$\$\nv=u+at\n\$\$", paragraphs[3])
        assertEquals("after the equation the text resumes here", paragraphs[4])
    }

    @Test fun layoutGivesHeadingsColumnOrderAndFigureCrops() {
        val layout = listOf(
            LayoutBlock("doc_title", box(.1f, .02f, .9f, .06f), 0, .9f),
            LayoutBlock("text", box(.05f, .1f, .45f, .3f), 1, .9f),   // left column
            LayoutBlock("text", box(.55f, .1f, .95f, .3f), 2, .9f),   // right column
            LayoutBlock("image", box(.2f, .4f, .8f, .6f), 3, .9f),
        )
        val lines = listOf(
            MixedTextLine(bounds = box(.1f, .03f, .9f, .05f), text = "Kinematics"),
            MixedTextLine(bounds = box(.05f, .11f, .45f, .13f), text = "Left column first"),
            MixedTextLine(bounds = box(.55f, .11f, .95f, .13f), text = "Right column first"),
            MixedTextLine(bounds = box(.05f, .14f, .45f, .16f), text = "left continues"),
            MixedTextLine(bounds = box(.55f, .14f, .95f, .16f), text = "right continues"),
        )
        val figure = FormulaRegion(id = "figure-1", bounds = box(.2f, .4f, .8f, .6f), keepAsImage = true, kind = "Figure")
        val text = MixedOcrDraft("page", "/private/page.jpg", 1600, 2400, listOf(figure), lines, layout = layout).markdown()
        assertEquals("# Kinematics\n\nLeft column first left continues\n\nRight column first right continues\n\n![Figure](attachment:figure-1)", text)
    }

    @Test fun plainOcrPunctuationCurrencyUnicodeAndListMarkersStayLiteral() {
        for (text in listOf("Price ${'$'}5 and ${'$'}10; ä ö ü ß 中文 Bahasa Melayu", "# Literal heading", "* literal * text", "- Literal dash", "2) Literal numbering", "a < b > c ~ d ` x", "\\(literal\\) | [a] {b}")) {
            val source = MixedOcrText.escapeProse(text)
            val block = NoteParser.blocks(source).single()
            assertTrue("$text should remain prose", block is NoteBlock.Paragraph)
            val spans = NoteParser.inlines((block as NoteBlock.Paragraph).text)
            assertEquals(text, spans.joinToString("") { it.text })
            assertTrue(spans.none { it.math || it.bold || it.italic })
        }
    }

    @Test fun failedFormulasRequireAnExplicitResolutionAndImageReferencesStayStable() {
        val failed = FormulaRegion(id = "equation-1", bounds = box(.2f, .2f, .4f, .3f), error = "Try again")
        assertEquals(1, draft(formulas = listOf(failed)).unresolved)
        assertTrue(draft(formulas = listOf(failed)).markdown().contains("needs review"))
        val image = draft(formulas = listOf(failed.copy(keepAsImage = true)))
        assertEquals(0, image.unresolved)
        assertEquals("![Equation](attachment:equation-1)", image.markdown())
        assertEquals(0, draft(formulas = listOf(failed.copy(latex = "x=1", error = null))).unresolved)
    }

    @Test fun tinyInlineRegionsHaveNonEmptyBoundsWithoutDiagramPercentMinimums() {
        val small = box(.2f, .3f, .201f, .301f)
        assertEquals(1f, small.iou(small), .001f)
        assertEquals(0f, small.iou(box(.5f, .5f, .6f, .6f)), 0f)
        CropBounds(small.left, small.top, small.right, small.bottom)
        assertThrows(IllegalArgumentException::class.java) { box(.3f, .1f, .2f, .5f) }
        assertThrows(IllegalArgumentException::class.java) { box(Float.NaN, .1f, .2f, .5f) }
    }

    @Test fun transcriptionStaysPendingAndRefusesAStaleRevision() {
        val before = NoteDocument(source = "My notes")
        val proposal = EditProposal(before.id, before.revision, "", "\n\nWords \\(x=2\\)", 8, 8, "Offline mixed-page transcription")
        assertEquals("My notes", before.source)
        assertEquals("My notes\n\nWords \\(x=2\\)", proposal.applyTo(before))
        assertNull(proposal.applyTo(before.copy(revision = 1)))
    }

    @Test fun mergedInlineAndDisplayMathUseTheSharedWordAndLatexExportParser() {
        val result = draft(listOf(MixedTextLine(bounds = box(.05f, .1f, .4f, .15f), text = "Größe 中文")), listOf(
            FormulaRegion(bounds = box(.45f, .1f, .7f, .15f), inline = true, latex = "x=2"),
            FormulaRegion(bounds = box(.1f, .3f, .9f, .5f), latex = "\\frac{a}{b}"))).markdown()
        val math = NoteParser.equations(result)
        assertEquals(listOf("x=2", "\\frac{a}{b}"), math)
        val latex = DocumentExporter.latex("Notes", result)
        assertTrue(latex.contains("Größe 中文")); assertTrue(latex.contains("x=2")); assertTrue(latex.contains("\\frac{a}{b}"))
        assertTrue(latex.contains("{ctexart}")); assertTrue(latex.contains("XeLaTeX"))
        assertTrue(DocumentExporter.latex("Notes", "German Größe and Malay").contains("{article}"))
        val xml = ZipInputStream(ByteArrayInputStream(DocumentExporter.docx("Notes", result, math.associateWith {
            "<m:oMath xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\"><m:r><m:t>math</m:t></m:r></m:oMath>"
        }))).use { zip ->
            var document = ""
            while (true) { val entry = zip.nextEntry ?: break; if (entry.name == "word/document.xml") document = zip.readBytes().toString(Charsets.UTF_8) }
            document
        }
        assertTrue(xml.contains("Größe 中文")); assertTrue(xml.contains("<m:oMath"))
    }
}
