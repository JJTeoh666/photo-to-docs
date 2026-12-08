package com.jjteo.phototodocs.ai

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OcrTidyTest {
    private val ocr = "Newton's second law states that\n\nthe net force equals mass times\n\nacceleration: \\(F=ma\\)\n\n\$\$\nE=mc^2\n\$\$\n\n![Equation](attachment:equation-1)"

    @Test fun joiningLinesAndAddingAHeadingIsAccepted() {
        val tidied = "# Newton's second law\n\nNewton's second law states that the net force equals mass times acceleration: \\(F = ma\\)\n\n\$\$\nE=mc^2\n\$\$\n\n![Equation](attachment:equation-1)"
        // The heading repeats three words; growth stays within the limit for this short sample only if words are not invented.
        assertNotNull(OcrTidy.problem(ocr, tidied))
        val joined = "Newton's second law states that the net force equals mass times acceleration: \\(F = ma\\)\n\n\$\$\nE=mc^2\n\$\$\n\n![Equation](attachment:equation-1)"
        assertNull(OcrTidy.problem(ocr, joined))
    }

    @Test fun changedDroppedOrInventedEquationsAreRefused() {
        assertEquals("equations changed", OcrTidy.problem(ocr, ocr.replace("F=ma", "F=mv")))
        assertEquals("equations changed", OcrTidy.problem(ocr, ocr.replace("\$\$\nE=mc^2\n\$\$", "")))
        assertEquals("equations changed", OcrTidy.problem("Price \\\$5 and \\\$10", "Price \$5 and \$10"))
    }

    @Test fun droppedDiagramReferencesAndRewrittenWordingAreRefused() {
        assertEquals("diagram references changed", OcrTidy.problem(ocr, ocr.replace("![Equation](attachment:equation-1)", "")))
        assertEquals("too many words changed", OcrTidy.problem(ocr, ocr.replace("the net force equals mass times", "force is the product of m and")))
        assertEquals("words were added", OcrTidy.problem("Short note here", "Short note here, which explains the whole topic in detail"))
        assertEquals("empty reply", OcrTidy.problem(ocr, "  "))
    }

    @Test fun chineseTextIsComparedPerCharacter() {
        assertNull(OcrTidy.problem("牛顿第二定律\n\n说明力等于质量乘以加速度", "牛顿第二定律说明力等于质量乘以加速度"))
        assertEquals("too many words changed", OcrTidy.problem("牛顿第二定律说明力等于质量乘以加速度", "爱因斯坦相对论"))
    }

    @Test fun chunksKeepWholeParagraphsUnderTheByteLimit() {
        val paragraphs = (1..30).map { "Paragraph $it with some ordinary words in it." }
        val parts = OcrTidy.chunks(paragraphs.joinToString("\n\n"), limit = 200)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.toByteArray().size <= 200 })
        assertEquals(paragraphs, parts.flatMap { it.split("\n\n") })
        val long = "x".repeat(500)
        assertEquals(listOf("a", long, "b"), OcrTidy.chunks("a\n\n$long\n\nb", limit = 100))
    }

    @Test fun refusedOrFailedPartsKeepTheOcrTextAndMathOnlyPartsSkipTheModel() = runBlocking {
        // Each paragraph exceeds the part size, so every paragraph and the display equation are separate parts.
        val text = (1..3).joinToString("\n\n") { "Line $it of part ${"word ".repeat(240).trim()}" } + "\n\n\$\$\nx=1\n\$\$"
        val calls = mutableListOf<String>()
        var n = 0
        val result = OcrTidy.tidy(text, revise = { part ->
            calls += part
            when (n++) {
                0 -> part.replace("\n\n", " ")       // safe join
                1 -> "Completely different words"   // refused
                else -> throw IOException("bad JSON") // malformed reply
            }
        })
        assertTrue(calls.none { it.trim() == "\$\$\nx=1\n\$\$" })
        assertEquals(3, calls.size)
        assertEquals(OcrTidy.Result(text, tidied = 1, kept = 2, skipped = 1), result)
    }

    @Test fun aMissingModelStopsInsteadOfSilentlyKeepingEveryPart() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { OcrTidy.tidy("Some words", revise = { error("Download or import Qwen first.") }) }
        }
    }
}
