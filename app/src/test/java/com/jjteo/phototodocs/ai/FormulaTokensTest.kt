package com.jjteo.phototodocs.ai

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FormulaTokensTest {
    private fun json(vararg pieces: String): String {
        val vocab = JSONObject()
        (listOf("<pad>", "<s>", "</s>", "<unk>", "<mask>") + pieces).forEachIndexed { id, piece -> vocab.put(piece, id) }
        return JSONObject().put("model", JSONObject().put("type", "BPE").put("vocab", vocab))
            .put("decoder", JSONObject().put("type", "ByteLevel")).toString()
    }

    @Test fun formulaPiecesBecomeReviewableDisplayMathOnlyAfterEos() {
        val tokens = FormulaTokens(json("e", "Ġ=", "Ġ\\", "frac", "{1}{6}", "s"))
        val equation = listOf(5, 6, 7, 8, 9, 10)
        assertEquals("e = \\frac{1}{6}s", tokens.decode(equation))
        assertEquals("${'$'}${'$'}\ne = \\frac{1}{6}s\n${'$'}${'$'}", tokens.completedMarkdown(equation + FormulaTokens.EOS))
        assertThrows(IOException::class.java) { tokens.completedMarkdown(equation) }
        assertThrows(IOException::class.java) { tokens.completedMarkdown(equation + listOf(2, 5)) }
        assertThrows(IOException::class.java) { tokens.completedMarkdown(equation + listOf(2, 2)) }
    }

    @Test fun byteLevelDecodingPreservesUnicodeAcrossPiecesAndWhitespace() {
        val tokens = FormulaTokens(json("Ġ", "Ã", "©", "æ", "¼", "¢", "Ċ"))
        assertEquals(" é 漢\n", tokens.decode(listOf(5, 6, 7, 5, 8, 9, 10, 11)))
        assertEquals("é", tokens.decode(listOf(0, 1, 6, 7, 2, 4)))
        assertThrows(IOException::class.java) { tokens.decode(listOf(6)) }
    }

    @Test fun unknownTokensAndMalformedVocabularyCannotSilentlyBecomeText() {
        val tokens = FormulaTokens(json("x"))
        assertThrows(IOException::class.java) { tokens.decode(listOf(3)) }
        assertThrows(IOException::class.java) { tokens.decode(listOf(42)) }
        assertThrows(IOException::class.java) { tokens.decode(listOf(-1)) }
        assertThrows(IOException::class.java) { FormulaTokens(json("x").replace("ByteLevel", "WordPiece")) }
        assertThrows(IOException::class.java) { FormulaTokens("not JSON") }
        assertThrows(IOException::class.java) { FormulaTokens(json("x").replace("\"<pad>\":0", "\"<pad>\":1200")) }
    }

    @Test fun blankOutputAndTokenLimitAreRejected() {
        val tokens = FormulaTokens(json("Ġ", "x"))
        assertThrows(IOException::class.java) { tokens.completedMarkdown(emptyList()) }
        assertThrows(IOException::class.java) { tokens.completedMarkdown(listOf(2)) }
        assertThrows(IOException::class.java) { tokens.completedMarkdown(listOf(5, 2)) }
        assertThrows(IOException::class.java) { tokens.completedMarkdown(List(512) { 6 } + 2) }
        assertTrue(tokens.completedMarkdown(List(511) { 6 } + 2).contains("x".repeat(511)))
    }
}
