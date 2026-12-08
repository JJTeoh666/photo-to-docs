package com.jjteo.phototodocs.ai

import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class MixedOcrGeometryTest {
    private fun grey(v: Int) = PagePixels.rgb(v, v, v)

    @Test fun minAreaRectFindsTheAngleOfASlantedLineAndKeepsAxisAlignedBoxesFlat() {
        val flat = minAreaRect(floatArrayOf(0f, 100f, 100f, 0f), floatArrayOf(0f, 0f, 20f, 20f))
        assertEquals(0f, flat.angle, .01f); assertEquals(100f, flat.width, .01f); assertEquals(20f, flat.height, .01f)
        val angle = Math.toRadians(10.0)
        val xs = FloatArray(4); val ys = FloatArray(4)
        listOf(0f to 0f, 100f to 0f, 100f to 20f, 0f to 20f).forEachIndexed { i, (x, y) ->
            xs[i] = (x * cos(angle) - y * sin(angle)).toFloat(); ys[i] = (x * sin(angle) + y * cos(angle)).toFloat()
        }
        val slanted = minAreaRect(xs, ys)
        assertEquals(10f, slanted.angle, .1f); assertEquals(100f, slanted.width, .1f); assertEquals(20f, slanted.height, .1f)
        // A tall rectangle is reported along its long side, pointing right.
        val tall = minAreaRect(floatArrayOf(0f, 10f, 10f, 0f), floatArrayOf(0f, 0f, 80f, 80f))
        assertEquals(80f, tall.width, .01f); assertTrue(tall.ux >= 0f)
    }

    @Test fun slantedHeatmapLinesBecomeRotatedQuadsAndCloseLinesStaySeparate() {
        val width = 200; val height = 120
        val scores = FloatArray(width * height)
        // Two close horizontal lines with a weak 0.25 bridge between them: 0.3 binarisation keeps them apart.
        for (y in 10 until 18) for (x in 10 until 150) scores[y * width + x] = .9f
        for (y in 18 until 20) for (x in 10 until 150) scores[y * width + x] = .25f
        for (y in 20 until 28) for (x in 10 until 150) scores[y * width + x] = .9f
        // A line rising 8° to the right.
        for (x in 20 until 180) { val cy = 90 - ((x - 20) * kotlin.math.tan(Math.toRadians(8.0))).toInt(); for (y in cy - 4 until cy + 4) scores[y * width + x] = .9f }
        val quads = mixedTextQuads(FloatBuffer.wrap(scores), width, height)
        assertEquals(3, quads.size)
        assertEquals(2, quads.count { !it.rotated })
        val slanted = quads.single { it.rotated }
        assertEquals(-8f, slanted.angle, 1f)
        assertTrue(slanted.bounds.left < .12f && slanted.bounds.right > .88f)
        assertTrue(mixedTextQuads(FloatBuffer.wrap(FloatArray(16)), 4, 4).isEmpty())
    }

    @Test fun recognitionBatchesGroupSimilarWidthsUpToSix() {
        val widths = listOf(200, 210, 1000, 205, 220, 215, 230, 225, 1100)
        val batches = mixedRecognitionBatches(widths)
        assertEquals((0 until widths.size).toSet(), batches.flatten().toSet())
        assertTrue(batches.all { it.size <= 6 })
        for (batch in batches) assertTrue(batch.maxOf { widths[it] } <= batch.minOf { maxOf(160, widths[it]) } * 1.5f)
        assertEquals(listOf(2, 8), batches.last())
    }

    @Test fun darkDeskAroundWhitePaperDoesNotInvertButABlackboardDoes() {
        val w = 100; val h = 100
        val paperOnDesk = IntArray(w * h) { i -> val x = i % w; val y = i / w; if (x in 15..85 && y in 15..85) grey(235) else grey(20) }
        assertFalse(PagePixels.darkPaper(paperOnDesk, w, h))
        val board = IntArray(w * h) { i -> if ((i / w) % 10 == 0) grey(240) else grey(30) }
        assertTrue(PagePixels.darkPaper(board, w, h))
    }

    @Test fun unevenLightingIsEvenedOutButEvenPagesAreUntouched() {
        val w = 480; val h = 480
        // Paper fades from 240 on the left to 120 on the right; a dark text stroke runs across.
        val shaded = IntArray(w * h) { i -> val x = i % w; val y = i / w; if (y in 200..204) grey(40) else grey(240 - x / 4) }
        assertTrue(PagePixels.evenOutLighting(shaded, w, h))
        val leftPaper = PagePixels.luminance(shaded[100 * w + 20]); val rightPaper = PagePixels.luminance(shaded[100 * w + 460])
        assertTrue("left $leftPaper right $rightPaper", abs(leftPaper - rightPaper) < 25 && rightPaper > 200)
        assertTrue(PagePixels.luminance(shaded[202 * w + 460]) < 120)
        val even = IntArray(w * h) { i -> if ((i / w) % 40 == 0) grey(30) else grey(235) }
        val copy = even.copyOf()
        assertFalse(PagePixels.evenOutLighting(even, w, h))
        assertArrayEquals(copy, even)
    }

    @Test fun latexChecksCatchUnbalancedBracesDelimitersAndEnvironments() {
        assertNull(latexProblem("\\frac{a}{b}+\\left(x\\right)+\\{1\\}"))
        assertNull(latexProblem("\\begin{pmatrix}1&2\\\\3&4\\end{pmatrix}"))
        assertEquals("braces are unbalanced", latexProblem("\\frac{a}{b"))
        assertEquals("a closing brace has no opening brace", latexProblem("a}+{b"))
        assertEquals("\\left and \\right do not match", latexProblem("\\left(x+1"))
        assertNotNull(latexProblem("\\begin{matrix}1\\end{array}"))
        assertNotNull(latexProblem("\\begin{cases}x"))
        assertNull(latexProblem("\\leftarrow \\rightarrow"))
    }

    @Test fun layoutRowsAreFilteredScaledAndOrderedByTheModelsReadingOrder() {
        fun row(label: String, score: Float, x1: Float, y1: Float, x2: Float, y2: Float, order: Float) =
            floatArrayOf(LAYOUT_LABELS.indexOf(label).toFloat(), score, x1, y1, x2, y2, order)
        val rows = listOf(
            row("text", .88f, 55f, 672f, 763f, 720f, 277f), row("paragraph_title", .63f, 56f, 52f, 462f, 107f, 30f),
            row("image", .9f, 500f, 300f, 800f, 500f, 150f), row("text", .3f, 0f, 0f, 10f, 10f, 1f),
            row("text", .86f, 56f, 673f, 762f, 719f, 278f), // duplicate of the first text block
        )
        val blocks = mixedLayoutBlocks(FloatBuffer.wrap(rows.flatMap { it.toList() }.toFloatArray()), rows.size, 900, 1200)
        assertEquals(listOf("paragraph_title", "image", "text"), blocks.map { it.label })
        assertEquals(listOf(0, 1, 2), blocks.map { it.order })
        assertEquals(2, blocks[0].heading); assertTrue(blocks[1].picture); assertTrue(blocks[2].flowsAsText)
        assertEquals(500f / 900, blocks[1].bounds.left, 1e-4f)
        assertThrows(IllegalArgumentException::class.java) { mixedLayoutBlocks(FloatBuffer.wrap(FloatArray(6)), 1, 900, 1200) }
    }

    @Test fun orientationLabelsTurnThePageBackClockwiseOnlyWhenConfident() {
        assertEquals(0, uprightClockwiseTurn(floatArrayOf(.92f, .03f, .03f, .02f)))
        assertEquals(90, uprightClockwiseTurn(floatArrayOf(.03f, .02f, .03f, .92f)))
        assertEquals(270, uprightClockwiseTurn(floatArrayOf(.03f, .92f, .03f, .02f)))
        assertEquals(180, uprightClockwiseTurn(floatArrayOf(.03f, .03f, .92f, .02f)))
        assertEquals(0, uprightClockwiseTurn(floatArrayOf(.3f, .5f, .1f, .1f)))
    }

    @Test fun rememberedVerificationSkipsRehashingUntilTheFileChanges() {
        val file = File.createTempFile("model", ".bin").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val spec = LocalModelSpec("t", "Test", file.name, "r", 3, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81", "x/y")
        VerifiedModelFiles.forgetAll()
        VerifiedModelFiles.verify(spec, file)
        assertTrue(VerifiedModelFiles.isRemembered(spec, file))
        file.writeBytes(byteArrayOf(9, 9, 9)); file.setLastModified(file.lastModified() + 5_000)
        assertFalse(VerifiedModelFiles.isRemembered(spec, file))
        assertThrows(java.io.IOException::class.java) { VerifiedModelFiles.verify(spec, file) }
        file.delete()
    }

    private fun eq(l: Float, t: Float, r: Float, b: Float, score: Float, inline: Boolean = false) =
        FormulaRegion(bounds = OcrRect(l, t, r, b), score = score, inline = inline)

    private fun assertNoOverlap(regions: List<FormulaRegion>) {
        for (i in regions.indices) for (j in i + 1 until regions.size)
            assertFalse("${regions[i].bounds} overlaps ${regions[j].bounds}", regions[i].bounds.intersects(regions[j].bounds))
    }

    @Test fun aFragmentInsideAWholeEquationIsDroppedEvenThoughIouIsSmall() {
        val whole = eq(.1f, .40f, .9f, .50f, .9f)
        val fragment = eq(.5f, .41f, .7f, .49f, .6f)
        assertTrue(whole.bounds.iou(fragment.bounds) < .45f)
        val kept = resolveFormulaOverlaps(listOf(fragment, whole))
        assertEquals(listOf(whole.id), kept.map { it.id })
        // The other way round, a confident fragment still suppresses the looser enclosing box.
        val swapped = resolveFormulaOverlaps(listOf(fragment.copy(score = .95f), whole))
        assertEquals(listOf(fragment.id), swapped.map { it.id })
    }

    @Test fun twoOverlappingHalvesOfOneLineBecomeOneEquation() {
        val left = eq(.10f, .30f, .45f, .36f, .8f, inline = true)
        val right = eq(.40f, .30f, .80f, .37f, .7f, inline = false)
        val kept = resolveFormulaOverlaps(listOf(left, right))
        assertEquals(1, kept.size)
        assertEquals(OcrRect(.10f, .30f, .80f, .37f), kept[0].bounds)
        assertFalse("a merge with a display box stays display", kept[0].inline)
        assertEquals(.8f, kept[0].score, 0f)
    }

    @Test fun neighbouringRowsThatBleedIntoEachOtherAreTrimmedApart() {
        val upper = eq(.1f, .20f, .9f, .30f, .9f)
        val lower = eq(.1f, .28f, .9f, .38f, .8f)
        val kept = resolveFormulaOverlaps(listOf(lower, upper))
        assertEquals(2, kept.size)
        assertNoOverlap(kept)
        assertEquals(.29f, kept[0].bounds.bottom, 1e-5f); assertEquals(.29f, kept[1].bounds.top, 1e-5f)
    }

    @Test fun separateEquationsAreKeptUntouchedAndChainsResolveCompletely() {
        val a = eq(.1f, .1f, .3f, .15f, .9f); val b = eq(.5f, .1f, .7f, .15f, .9f); val c = eq(.1f, .5f, .9f, .6f, .9f)
        assertEquals(listOf(a, b, c), resolveFormulaOverlaps(listOf(c, b, a)))
        // A pile of jittered detections around three equations collapses without any overlap left.
        val noisy = buildList {
            for ((row, top) in listOf(.1f, .16f, .4f).withIndex()) for (k in 0 until 6) {
                val shift = k * .012f
                add(eq(.1f + shift, top + shift / 4, .6f + shift * 2, top + .07f + shift / 3, .9f - k * .1f - row * .01f, inline = k % 2 == 0))
            }
        }
        val kept = resolveFormulaOverlaps(noisy)
        assertNoOverlap(kept)
        assertTrue(kept.size in 1..3)
    }

    @Test fun equationsInsideAFigureBelongToItAndStraddlingOnesAreClippedOutside() {
        val figure = OcrRect(.1f, .1f, .5f, .5f)
        assertNull(formulaOutsidePictures(OcrRect(.2f, .2f, .4f, .3f), listOf(figure)))
        assertNull(formulaOutsidePictures(OcrRect(.3f, .42f, .4f, .53f), listOf(figure)))
        // Mostly to the right of the figure: only the part outside it is kept.
        assertEquals(OcrRect(.5f, .2f, .9f, .3f), formulaOutsidePictures(OcrRect(.45f, .2f, .9f, .3f), listOf(figure)))
        // Hanging below the figure.
        assertEquals(OcrRect(.2f, .5f, .4f, .58f), formulaOutsidePictures(OcrRect(.2f, .47f, .4f, .58f), listOf(figure)))
        val clear = OcrRect(.6f, .6f, .9f, .7f)
        assertSame(clear, formulaOutsidePictures(clear, listOf(figure)))
    }

    @Test fun linesOfAStackOnlyTheLooseOuterBoxFoundComeBackAsTheirOwnRegions() {
        // Strong boxes for lines 1 and 4 of a four-line stack, plus a weaker box around the whole stack.
        val first = eq(.3f, .10f, .7f, .14f, .9f); val last = eq(.3f, .25f, .7f, .29f, .85f)
        val stack = eq(.25f, .09f, .75f, .30f, .5f)
        val kept = resolveFormulaOverlaps(listOf(first, last, stack))
        assertNoOverlap(kept)
        assertEquals(3, kept.size)
        val band = kept[1]
        assertEquals(.14f, band.bounds.top, 1e-5f); assertEquals(.25f, band.bounds.bottom, 1e-5f)
        assertFalse(band.inline)
        assertNotEquals(stack.id, band.id)
        // Blank paper between the lines is never turned into an equation.
        assertEquals(listOf(first.id, last.id), resolveFormulaOverlaps(listOf(first, last, stack), tighten = { null }).map { it.id })
        // A box around one row of two equations is just dropped, never split into slivers.
        val pair = listOf(eq(.1f, .5f, .3f, .55f, .9f), eq(.4f, .5f, .6f, .55f, .9f))
        assertEquals(pair.map { it.id }, resolveFormulaOverlaps(pair + eq(.08f, .49f, .62f, .56f, .4f)).map { it.id })
    }

    @Test fun inkBoxFindsTheStrokesOnGreyPaperAndRejectsBlankPaper() {
        val width = 60; val height = 30
        val paper = IntArray(width * height) { grey(200) }
        assertNull(mixedInkBox(paper, width, height))
        val page = paper.copyOf()
        for (y in 10..19) for (x in 20..39) if ((x + y) % 2 == 0) page[y * width + x] = grey(40)
        assertArrayEquals(intArrayOf(17, 7, 43, 23), mixedInkBox(page, width, height))
        // A faint smudge only slightly darker than the paper is not ink.
        val smudge = paper.copyOf().also { for (i in 0 until 300) it[i] = grey(170) }
        assertNull(mixedInkBox(smudge, width, height))
    }

    @Test fun tentWeightsAreNormalisedAndCoverTheWholeShrinkWindow() {
        val quarter = mixedTentWeights(2800, 700)
        for (o in 0 until 700) {
            assertEquals(1f, quarter.weights[o].sum(), 1e-4f)
            assertTrue(quarter.start[o] >= 0 && quarter.start[o] + quarter.weights[o].size <= 2800)
        }
        // Each output pixel of a 4x shrink reads about 8 source pixels, not the 2 that bilinear sampling reads.
        assertTrue(quarter.weights[350].count { it > 0f } >= 7)
        // Enlarging falls back to ordinary bilinear interpolation between 2 neighbours.
        assertEquals(2, mixedTentWeights(100, 300).weights[150].count { it > 0f })
    }

    @Test fun smoothShrinkKeepsAThinLineThatBilinearSamplingSkips() {
        val width = 400; val height = 40
        val page = IntArray(width * height) { grey(255) }
        // A 1 px dark vertical stroke on a column a 4x bilinear sample never reads: it reads columns 4o+1 and 4o+2 only.
        for (y in 0 until height) page[y * width + 203] = grey(0)
        val small = mixedSmoothScale(width, height, 100, 10) { y, into -> System.arraycopy(page, y * width, into, 0, width) }
        assertEquals(1000, small.size)
        val darkest = (0 until 100).minOf { PagePixels.luminance(small[5 * 100 + it]) }
        assertTrue("stroke should still darken the small image: $darkest", darkest < 230)
        // Flat paper stays exactly flat, and the image is never shifted.
        assertEquals(255, PagePixels.luminance(small[5 * 100 + 10]))
        assertTrue((0 until 100).filter { PagePixels.luminance(small[5 * 100 + it]) < 250 }.all { it in 49..51 })
    }
}
