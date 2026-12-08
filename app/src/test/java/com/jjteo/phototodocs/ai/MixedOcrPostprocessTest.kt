package com.jjteo.phototodocs.ai

import java.nio.FloatBuffer
import org.junit.Assert.*
import org.junit.Test

class MixedOcrPostprocessTest {
    @Test fun ctcCollapsesRepeatsButPreservesLabelsSeparatedByBlankAndUnicode() {
        val characters = listOf("", "a", "b", "é", " ")
        val ids = listOf(1, 1, 0, 1, 4, 4, 3, 3, 2, 0)
        val probabilities = FloatArray(ids.size * characters.size) { .01f }
        ids.forEachIndexed { step, id -> probabilities[step * characters.size + id] = .96f }
        val result = mixedCtc(FloatBuffer.wrap(probabilities), ids.size, characters)
        assertEquals("aa éb", result.first)
        assertEquals(.96f, result.second, .001f)
        assertThrows(IllegalArgumentException::class.java) { mixedCtc(FloatBuffer.wrap(floatArrayOf()), 1, characters) }
    }

    @Test fun pinnedYamlDictionaryPreservesQuotedApostropheUnicodeSpaceAndEmoji() {
        val entries = (0 until 18705).map { (0x4000 + it).toChar().toString() } + listOf("'", "　", "🛅")
        val yaml = "Global:\n  model_name: test\nPostProcess:\n  name: CTCLabelDecode\n  character_dict:\n" + entries.joinToString("\n") {
            "  - " + if (it == "'") "''''" else it
        } + "\n"
        val characters = mixedCharacters(yaml)
        assertEquals(18710, characters.size)
        assertEquals("", characters.first())
        assertEquals(listOf("'", "　", "🛅", " "), characters.takeLast(4))
        assertThrows(IllegalArgumentException::class.java) { mixedCharacters(yaml.replace("  - 🛅", "  - ab")) }
        assertThrows(IllegalArgumentException::class.java) { mixedCharacters(yaml.replace("  - 🛅", "  - '　'")) }
    }

    @Test fun dbRegionsExpandClampAndRejectNoiseWithoutInventingBoxes() {
        val width = 100; val height = 60
        val scores = FloatArray(width * height)
        for (y in 0 until 5) for (x in 0 until 40) scores[y * width + x] = .95f
        for (y in 35 until 43) for (x in 50 until 90) scores[y * width + x] = .8f
        scores[55 * width + 95] = .99f
        val boxes = mixedTextBoxes(FloatBuffer.wrap(scores), width, height)
        assertEquals(2, boxes.size)
        assertEquals(0f, boxes.first().top, 0f)
        assertEquals(0f, boxes.first().left, 0f)
        assertTrue(boxes[1].left < .5f && boxes[1].right > .9f)
        assertTrue(mixedTextBoxes(FloatBuffer.wrap(FloatArray(16)), 4, 4).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { mixedTextBoxes(FloatBuffer.wrap(floatArrayOf(1f)), 20, 20) }
    }

    @Test fun inlineFormulaSplitsProseOnBothSidesAndDisplayFormulaRemovesDuplicatedLine() {
        val line = OcrRect(.1f, .2f, .9f, .3f)
        val equation = OcrRect(.4f, .19f, .6f, .31f)
        val parts = splitAroundFormulas(line, listOf(equation))
        assertEquals(listOf(OcrRect(.1f, .2f, .4f, .3f), OcrRect(.6f, .2f, .9f, .3f)), parts)
        assertTrue(parts.none { it.intersects(equation) })
        assertTrue(splitAroundFormulas(line, listOf(OcrRect(.05f, .18f, .95f, .32f))).isEmpty())
        assertEquals(listOf(line), splitAroundFormulas(line, listOf(OcrRect(.4f, .7f, .6f, .8f))))
    }
}
