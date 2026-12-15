package com.jjteo.phototodocs.ai

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Offline OCR speed work after Phase 1: repetition guard, retry policy, caches, eviction, tracing, PP-FormulaNet helpers. */
class OcrSpeedStepATest {
    // ---- repetition guard

    @Test fun aLoopOfAMultiTokenPhraseIsStoppedAfterFourCopies() {
        val phrase = listOf(11, 12, 13, 14, 15, 16, 17, 18, 19, 20) // like \rho _ { \mathrm { m a x } }
        val tokens = listOf(5, 6, 7) + phrase + phrase + phrase
        assertEquals(0, formulaRepeatingTail(tokens))
        assertEquals(10, formulaRepeatingTail(tokens + phrase))
    }

    @Test fun shortLegitimateRunsAreNotStopped() {
        // 1 000 000 read digit by digit, and a few \quad.
        assertEquals(0, formulaRepeatingTail(listOf(9, 1) + List(6) { 0 }))
        assertEquals(0, formulaRepeatingTail(List(5) { 42 }))
        assertEquals(0, formulaRepeatingTail(List(8) { listOf(3, 4) }.flatten()))
        // A single token repeated 24 times, or a pair 12 times, is a loop.
        assertEquals(1, formulaRepeatingTail(List(24) { 42 }))
        assertEquals(2, formulaRepeatingTail(List(12) { listOf(3, 4) }.flatten()))
    }

    @Test fun onlyTheEndOfTheSequenceCounts() {
        val phrase = listOf(1, 2, 3, 4, 5, 6)
        val looped = List(5) { phrase }.flatten()
        assertEquals(6, formulaRepeatingTail(looped))
        assertEquals(0, formulaRepeatingTail(looped + listOf(7, 8, 9)))
        assertEquals(0, formulaRepeatingTail(emptyList()))
    }

    // ---- wider retry

    @Test fun theWiderRetryIsSkippedForLongReadingsAndLargeBoxes() {
        assertTrue(formulaRetryWider("braces are unbalanced", tokens = 40, areaFraction = .05f))
        assertFalse(formulaRetryWider("braces are unbalanced", tokens = 201, areaFraction = .05f))
        assertFalse(formulaRetryWider("braces are unbalanced", tokens = 40, areaFraction = .26f))
        assertFalse(formulaRetryWider(null, tokens = 40, areaFraction = .05f))
    }

    @Test fun aCalibratedBackendAlsoRetriesLowConfidence() {
        assertTrue(formulaRetryWider(null, 40, .05f, confidence = .4f, lowConfidence = .6f))
        assertFalse(formulaRetryWider(null, 40, .05f, confidence = .9f, lowConfidence = .6f))
        // pix2text-mfr passes no confidence: only LaTeX problems count.
        assertFalse(formulaRetryWider(null, 40, .05f, confidence = null, lowConfidence = .6f))
    }

    @Test fun softmaxTopIsTheLargestProbability() {
        assertEquals(.5f, softmaxTop(floatArrayOf(0f, 0f)), 1e-6f)
        assertEquals(1f / (1f + 2f * kotlin.math.exp(-2f)), softmaxTop(floatArrayOf(2f, 0f, 0f)), 1e-6f)
        assertEquals(1f, softmaxTop(floatArrayOf(Float.NEGATIVE_INFINITY, 3f)), 1e-6f)
        assertEquals(0f, softmaxTop(floatArrayOf(Float.NaN, Float.NEGATIVE_INFINITY)), 0f)
    }

    // ---- vocabulary cache

    @Test fun parsedFilesAreCachedUntilTheFileChanges() {
        val file = File.createTempFile("vocab", ".txt").apply { writeText("a"); deleteOnExit() }
        var parses = 0
        val cache = ParsedFileCache { f -> parses++; f.readText() }
        assertEquals("a", cache.get(file)); assertEquals("a", cache.get(file))
        assertEquals(1, parses)
        file.writeText("bb"); file.setLastModified(file.lastModified() + 2_000)
        assertEquals("bb", cache.get(file))
        assertEquals(2, parses)
    }

    // ---- warm sessions next to the layout model

    private class FakeSession : AutoCloseable { var closed = false; override fun close() { closed = true } }

    @Test fun onABigBudgetTheLayoutModelClosesOnlyWhatItNeeds() {
        var now = 0L
        val pool = SessionPool<FakeSession> { now }.apply { budgetBytes = 256; clearForTransient = false }
        val det = FakeSession(); val rec = FakeSession(); val formula = FakeSession()
        pool.release(pool.acquire("det", 30, true) { det }); now = 1
        pool.release(pool.acquire("rec", 30, true) { rec }); now = 2
        pool.release(pool.acquire("formula", 120, true) { formula }); now = 3
        assertEquals(180, pool.residentBytes())
        val layout = FakeSession()
        val lease = pool.acquire("layout", 130, keep = false) { layout }
        // 180 + 130 > 256: det (least recently used) and rec close; formula stays warm.
        assertTrue(det.closed); assertTrue(rec.closed); assertFalse(formula.closed)
        pool.release(lease)
        assertTrue(layout.closed)
        assertEquals(setOf("formula"), pool.keys())
    }

    @Test fun byDefaultTheLayoutModelClosesEverything() {
        val pool = SessionPool<FakeSession> { 0L }.apply { budgetBytes = 256 }
        val det = FakeSession()
        pool.release(pool.acquire("det", 30, true) { det })
        pool.release(pool.acquire("layout", 130, keep = false) { FakeSession() })
        assertTrue(det.closed)
        assertTrue(OCR_CLEAR_FOR_LAYOUT)
    }

    // ---- tracing

    @Test fun hotSpansAddToTotalsWithoutTimelineOrMemorySamples() {
        var clock = 0L
        var samples = 0
        val trace = OcrTrace("t", clock = { clock }, memory = { samples++; OcrMemorySample(nativeBytes = 1) })
        repeat(1000) { trace.measure("formula.decode", OcrTrace.Kind.RUN, detail = false) { clock += 1_000_000 } }
        trace.measure("det.run", OcrTrace.Kind.RUN) { clock += 5_000_000 }
        assertEquals(1, samples)
        val json = trace.toJson()
        assertEquals(1, json.getJSONArray("spans").length())
        val decode = (0 until json.getJSONArray("stages").length()).map { json.getJSONArray("stages").getJSONObject(it) }.first { it.getString("stage") == "formula.decode" }
        assertEquals(1000, decode.getInt("calls")); assertEquals(1000.0, decode.getDouble("ms"), 1e-6)
    }

    @Test fun itemsAreWrittenPerList() {
        val trace = OcrTrace("t", clock = { 0L }, memory = OcrMemoryProbe.None)
        trace.item("equations", mapOf("tokens" to 12, "outcome" to "read"))
        val list = trace.toJson().getJSONObject("items").getJSONArray("equations")
        assertEquals(12, list.getJSONObject(0).getInt("tokens"))
    }

    @Test fun spinningIsPartOfTheSessionKey() {
        try {
            OrtTuning.spinning = false
            assertTrue(OrtTuning.signature().endsWith("-nospin"))
            OrtTuning.spinning = null
            assertFalse(OrtTuning.signature().contains("spin"))
        } finally { OrtTuning.spinning = null }
    }

    // ---- PP-FormulaNet helpers

    @Test fun formulaNetLatexMatchesUpstreamSpacing() {
        // Expected values from PaddleOCR's UniMERNetDecode.post_process (tools/ocr_bench/formula_export/ppfn.py).
        assertEquals("\\frac{a}{b}+c", formulaNetLatex("\\frac { a } { b } + c"))
        assertEquals("x^{2}\\mathrm{d}x", formulaNetLatex("x ^ { 2 } \\mathrm { d } x"))
        assertEquals("E=m c^2", formulaNetLatex("E = m c ^ 2"))
        assertEquals("\\sum_{i=1}^{n}i", formulaNetLatex("\\sum _ { i = 1 } ^ { n } i"))
        assertEquals("\\alpha\\beta", formulaNetLatex("\\alpha \\beta"))
        assertEquals("速度 =v", formulaNetLatex("\\text { 速度 } = v"))
        assertEquals("x", formulaNetLatex("\"x\""))
    }

    @Test fun formulaNetTokensDecodeByteLevelPiecesAndSkipSpecialTokens() {
        val tokens = MutableList(FormulaNetTokens.VOCABULARY_SIZE) { "t$it" }
        tokens[0] = "<s>"; tokens[1] = "<pad>"; tokens[2] = "</s>"; tokens[3] = "<unk>"
        tokens[10] = "\\frac"; tokens[11] = "Ġ{"; tokens[12] = "x"; tokens[13] = "}"
        val json = JSONObject().put("tokens", JSONArray(tokens)).put("special", JSONArray(listOf(0, 1, 2, 3))).toString()
        val vocabulary = FormulaNetTokens(json)
        assertEquals("\\frac {x}", vocabulary.decode(listOf(0, 10, 11, 12, 13, 2, 12)))
    }

    @Test fun formulaNetTokensRejectAnotherVocabulary() {
        val json = JSONObject().put("tokens", JSONArray(listOf("<s>", "<pad>", "</s>"))).put("special", JSONArray(listOf(0, 1, 2))).toString()
        assertThrows(java.io.IOException::class.java) { FormulaNetTokens(json) }
    }

    @Test fun formulaNetInputIsTheInkCentredOnBlack() {
        // A 100×20 white crop with a dark 40×10 block at (30, 5).
        val white = 0xFFFFFFFF.toInt(); val ink = 0xFF101010.toInt()
        val pixels = IntArray(100 * 20) { i -> val x = i % 100; val y = i / 100; if (x in 30 until 70 && y in 5 until 15) ink else white }
        assertArrayEquals(intArrayOf(30, 5, 40, 10), formulaNetInkBox(pixels, 100, 20))
        val values = formulaNetPlanes(pixels, 100, 20)
        assertEquals(FORMULA_NET_SIZE * FORMULA_NET_SIZE, values.size)
        val black = (0f - .7931f) / .1738f
        // The ink box (4:1) is scaled to 384×96 and centred: rows 0–143 are padding.
        assertEquals(black, values[0], 1e-5f)
        assertEquals(black, values[143 * FORMULA_NET_SIZE + 192], 1e-5f)
        val inside = values[192 * FORMULA_NET_SIZE + 192]
        assertEquals((16f / 255f - .7931f) / .1738f, inside, .02f)
    }

    @Test fun aBlankCropKeepsItsWholeArea() {
        assertArrayEquals(intArrayOf(0, 0, 8, 4), formulaNetInkBox(IntArray(32) { 0xFFFFFFFF.toInt() }, 8, 4))
    }

    // ---- Step C

    @Test fun theLetterboxMatchesDrawingOnAGreyCanvas() {
        val pixels = intArrayOf(0xFF102030.toInt(), 0xFF405060.toInt())
        val values = mixedLetterbox(pixels, 2, 1, size = 4, left = 1, top = 2, fill = 114)
        val area = 16
        assertEquals(114f / 255f, values[0], 0f)
        assertEquals(0x10 / 255f, values[2 * 4 + 1], 0f)
        assertEquals(0x50 / 255f, values[area + 2 * 4 + 2], 0f)
        assertEquals(0x30 / 255f, values[2 * area + 2 * 4 + 1], 0f)
        assertEquals(114f / 255f, values[2 * area + 15], 0f)
    }

    @Test fun ctcSkipsNaNAndStillRejectsUnreadableSteps() {
        val characters = listOf("", "a", "b")
        val logits = java.nio.FloatBuffer.wrap(floatArrayOf(.1f, Float.NaN, .8f, .1f, .9f, .0f))
        assertEquals("ba", mixedCtc(logits, 2, characters).first)
        val broken = java.nio.FloatBuffer.wrap(floatArrayOf(Float.NaN, Float.NaN, Float.NaN))
        assertThrows(IllegalArgumentException::class.java) { mixedCtc(broken, 1, characters) }
    }
}
