package com.jjteo.phototodocs

import com.jjteo.phototodocs.ai.FormulaRegion
import com.jjteo.phototodocs.ai.MixedOcrDraft
import com.jjteo.phototodocs.ai.MixedTextLine
import com.jjteo.phototodocs.ai.OcrRect
import org.junit.Assert.*
import org.junit.Test

class MixedPartialDraftTest {
    private val empty = MixedOcrDraft("p", "/x.jpg", 100, 100)
    private val box = OcrRect(.1f, .1f, .5f, .2f)

    @Test fun aPageThatReadNothingStillReportsTheFailure() {
        assertNull(mixedPartialDraft(null, "timed out"))
        assertNull(mixedPartialDraft(empty, "timed out"))
        // Found equation boxes without any reading are not a usable review.
        assertNull(mixedPartialDraft(empty.copy(formulas = listOf(FormulaRegion(bounds = box))), "timed out"))
    }

    @Test fun aPageThatReadSomethingStaysReviewableWithAWarning() {
        val read = empty.copy(textLines = listOf(MixedTextLine(bounds = box, text = "Hello")), warnings = listOf("old"))
        val kept = mixedPartialDraft(read, "Page OCR stopped making progress.")!!
        assertEquals(read.textLines, kept.textLines)
        assertEquals("old", kept.warnings.first())
        assertTrue(kept.warnings.last().startsWith("Recognition stopped early: Page OCR stopped making progress."))
        val equation = empty.copy(formulas = listOf(FormulaRegion(bounds = box, latex = "x^2")))
        assertNotNull(mixedPartialDraft(equation, null))
    }
}
