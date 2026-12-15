package com.jjteo.phototodocs.ai

import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Pure page-geometry helpers for offline OCR. They use only arrays and numbers, so the JVM tests cover them
 * without Android bitmaps. Pixel arrays are packed 0xAARRGGBB ints, as returned by Bitmap.getPixels.
 */

/** A text line found by the detector. Corners are normalised page coordinates in reading direction. */
internal class TextQuad(
    /** x/y of top-left, top-right, bottom-right, bottom-left. */
    val xs: FloatArray, val ys: FloatArray,
    /** Angle of the text baseline in degrees, measured on the detector heatmap (y grows downwards). */
    val angle: Float,
) {
    init { require(xs.size == 4 && ys.size == 4) }
    /** Lines within a few degrees of horizontal keep the original axis-aligned crop exactly. */
    val rotated: Boolean get() = abs(angle) >= ROTATION_LIMIT
    val bounds: OcrRect get() {
        val left = xs.min().coerceIn(0f, 1f); val right = xs.max().coerceIn(0f, 1f)
        val top = ys.min().coerceIn(0f, 1f); val bottom = ys.max().coerceIn(0f, 1f)
        return OcrRect(left, top, max(right, min(1f, left + 1e-4f)), max(bottom, min(1f, top + 1e-4f)))
    }
    companion object {
        const val ROTATION_LIMIT = 2.5f
        fun of(rect: OcrRect) = TextQuad(floatArrayOf(rect.left, rect.right, rect.right, rect.left),
            floatArrayOf(rect.top, rect.top, rect.bottom, rect.bottom), 0f)
    }
}

/** A rotated rectangle: centre, size along its unit direction (ux, uy) and across it. */
internal data class RotatedRect(val cx: Float, val cy: Float, val width: Float, val height: Float, val ux: Float, val uy: Float) {
    val angle: Float get() = Math.toDegrees(atan2(uy.toDouble(), ux.toDouble())).toFloat()
    /** TL, TR, BR, BL with the normal (−uy, ux) pointing "down" the text. */
    fun corners(grow: Float = 0f): Pair<FloatArray, FloatArray> {
        val hw = width / 2 + grow; val hh = height / 2 + grow
        val vx = -uy; val vy = ux
        val xs = floatArrayOf(cx - ux * hw - vx * hh, cx + ux * hw - vx * hh, cx + ux * hw + vx * hh, cx - ux * hw + vx * hh)
        val ys = floatArrayOf(cy - uy * hw - vy * hh, cy + uy * hw - vy * hh, cy + uy * hw + vy * hh, cy - uy * hw + vy * hh)
        return xs to ys
    }
}

/** Andrew's monotone chain; returns the hull counter-clockwise without repeating the first point. */
internal fun convexHull(xs: FloatArray, ys: FloatArray): List<Pair<Float, Float>> {
    val points = xs.indices.map { xs[it] to ys[it] }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
    if (points.size < 3) return points
    fun cross(o: Pair<Float, Float>, a: Pair<Float, Float>, b: Pair<Float, Float>) =
        (a.first - o.first) * (b.second - o.second) - (a.second - o.second) * (b.first - o.first)
    val lower = mutableListOf<Pair<Float, Float>>()
    for (p in points) { while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0) lower.removeAt(lower.size - 1); lower += p }
    val upper = mutableListOf<Pair<Float, Float>>()
    for (p in points.asReversed()) { while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0) upper.removeAt(upper.size - 1); upper += p }
    return lower.dropLast(1) + upper.dropLast(1)
}

/**
 * Minimum-area enclosing rectangle by rotating calipers over the convex hull. The result is oriented like
 * text: its width is the longer side and its direction points right (ux >= 0).
 */
internal fun minAreaRect(xs: FloatArray, ys: FloatArray): RotatedRect {
    require(xs.isNotEmpty() && xs.size == ys.size)
    val hull = convexHull(xs, ys)
    fun axisAligned(): RotatedRect {
        val l = xs.min(); val r = xs.max(); val t = ys.min(); val b = ys.max()
        return orient(RotatedRect((l + r) / 2, (t + b) / 2, r - l, b - t, 1f, 0f))
    }
    if (hull.size < 3) return axisAligned()
    var best: RotatedRect? = null; var bestArea = Float.MAX_VALUE
    for (i in hull.indices) {
        val a = hull[i]; val b = hull[(i + 1) % hull.size]
        val length = hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble()).toFloat()
        if (length < 1e-6f) continue
        val ex = (b.first - a.first) / length; val ey = (b.second - a.second) / length
        val nx = -ey; val ny = ex
        var minE = Float.MAX_VALUE; var maxE = -Float.MAX_VALUE; var minN = Float.MAX_VALUE; var maxN = -Float.MAX_VALUE
        for (p in hull) {
            val e = p.first * ex + p.second * ey; val n = p.first * nx + p.second * ny
            minE = min(minE, e); maxE = max(maxE, e); minN = min(minN, n); maxN = max(maxN, n)
        }
        val area = (maxE - minE) * (maxN - minN)
        val midE = (minE + maxE) / 2; val midN = (minN + maxN) / 2
        val candidate = orient(RotatedRect(ex * midE + nx * midN, ey * midE + ny * midN, maxE - minE, maxN - minN, ex, ey))
        // Prefer the flatter rectangle on near ties so axis-aligned text stays exactly axis-aligned.
        if (area < bestArea * .999f || (area <= bestArea * 1.001f && best != null && abs(candidate.angle) < abs(best.angle))) {
            bestArea = min(area, bestArea); best = candidate
        }
    }
    return best ?: axisAligned()
}

private fun orient(rect: RotatedRect): RotatedRect {
    var r = rect
    if (r.height > r.width) r = RotatedRect(r.cx, r.cy, r.height, r.width, -r.uy, r.ux)
    if (r.ux < 0 || (r.ux == 0f && r.uy < 0)) r = r.copy(ux = -r.ux, uy = -r.uy)
    return r
}

/**
 * DB text-detector post-processing: binarise at [threshold], keep connected regions whose mean probability is at
 * least [boxThreshold], fit a minimum-area rectangle and grow it by area × [unclip] / perimeter (PaddleOCR's
 * unclip distance). Nearly horizontal lines use the exact axis-aligned box as before.
 */
internal fun mixedTextQuads(
    probability: FloatBuffer, width: Int, height: Int, checkActive: () -> Unit = {},
    threshold: Float = DB_THRESHOLD, boxThreshold: Float = DB_BOX_THRESHOLD, unclip: Float = DB_UNCLIP,
): List<TextQuad> {
    require(width > 0 && height > 0 && width.toLong() * height <= 4_000_000 && probability.remaining() == width * height) { "The text detector returned an invalid heatmap." }
    val seen = BooleanArray(width * height)
    val queue = IntArray(width * height)
    val quads = mutableListOf<TextQuad>()
    for (start in seen.indices) {
        if (start % 16384 == 0) checkActive()
        if (seen[start] || !probability.get(start).isFinite() || probability.get(start) < threshold) continue
        var head = 0; var tail = 1; queue[0] = start; seen[start] = true
        var left = start % width; var right = left; var top = start / width; var bottom = top; var score = 0.0
        while (head < tail) {
            if (head % 16384 == 0) checkActive()
            val index = queue[head++]; val x = index % width; val y = index / width
            left = min(left, x); right = max(right, x); top = min(top, y); bottom = max(bottom, y)
            score += probability.get(index)
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = x + dx; val ny = y + dy
                if (nx !in 0 until width || ny !in 0 until height) continue
                val next = ny * width + nx
                if (!seen[next] && probability.get(next).isFinite() && probability.get(next) >= threshold) { seen[next] = true; queue[tail++] = next }
            }
        }
        if (tail < 3 || right - left < 2 || bottom - top < 2 || score / tail < boxThreshold) continue
        // Pixel-corner extremes per row describe the region's outline for the hull.
        val rows = bottom - top + 1
        val rowMin = IntArray(rows) { Int.MAX_VALUE }; val rowMax = IntArray(rows) { -1 }
        for (i in 0 until tail) {
            val index = queue[i]; val r = index / width - top; val x = index % width
            if (x < rowMin[r]) rowMin[r] = x
            if (x > rowMax[r]) rowMax[r] = x
        }
        val px = FloatArray(rows * 4); val py = FloatArray(rows * 4); var n = 0
        for (r in 0 until rows) if (rowMax[r] >= 0) {
            val y = (top + r).toFloat()
            px[n] = rowMin[r].toFloat(); py[n++] = y; px[n] = rowMax[r] + 1f; py[n++] = y
            px[n] = rowMin[r].toFloat(); py[n++] = y + 1; px[n] = rowMax[r] + 1f; py[n++] = y + 1
        }
        val rect = minAreaRect(px.copyOf(n), py.copyOf(n))
        if (abs(rect.angle) < TextQuad.ROTATION_LIMIT) {
            val w = right - left + 1f; val h = bottom - top + 1f
            val expand = w * h * unclip / (2 * (w + h))
            quads += TextQuad.of(OcrRect(((left - expand) / width).coerceAtLeast(0f), ((top - expand) / height).coerceAtLeast(0f),
                ((right + 1 + expand) / width).coerceAtMost(1f), ((bottom + 1 + expand) / height).coerceAtMost(1f)))
        } else {
            val expand = rect.width * rect.height * unclip / (2 * (rect.width + rect.height))
            val (cx, cy) = rect.corners(expand)
            quads += TextQuad(FloatArray(4) { (cx[it] / width).coerceIn(0f, 1f) }, FloatArray(4) { (cy[it] / height).coerceIn(0f, 1f) }, rect.angle)
        }
        require(quads.size <= 3000) { "This page contains too many text regions. Crop a smaller section." }
    }
    val kept = mutableListOf<TextQuad>()
    for (quad in quads.sortedByDescending { it.bounds.width * it.bounds.height }) if (kept.none { it.bounds.iou(quad.bounds) > .7f }) kept += quad
    return kept.sortedWith(compareBy<TextQuad> { it.bounds.top }.thenBy { it.bounds.left })
}

/** Axis-aligned view of [mixedTextQuads], kept for callers and tests that only need bounds. */
internal fun mixedTextBoxes(probability: FloatBuffer, width: Int, height: Int, checkActive: () -> Unit = {}): List<OcrRect> =
    mixedTextQuads(probability, width, height, checkActive).map { it.bounds }

/** Width of a line after resizing to the recogniser's 48 px height. */
internal fun mixedLineWidth(quad: TextQuad, pageWidth: Int, pageHeight: Int): Int {
    fun d(a: Int, b: Int) = hypot(((quad.xs[a] - quad.xs[b]) * pageWidth).toDouble(), ((quad.ys[a] - quad.ys[b]) * pageHeight).toDouble())
    val w = max(d(0, 1), d(3, 2)); val h = max(1.0, max(d(0, 3), d(1, 2)))
    return ceil(w * 48 / h).toInt().coerceIn(1, 3200)
}

/**
 * Groups line indices for batched recognition: sorted by resized width, at most [size] per batch, a batch never pads
 * a line to more than 1.5 times its own width (or 160 px, the minimum input width), and a batch's padded width
 * (lines × widest line) stays within [maxPaddedWidth]. The recogniser's [batch, steps, 18,710] output grows with that
 * padded width, so the cap bounds it at one maximum-width line (about 30 MB) instead of six (about 180 MB).
 */
internal fun mixedRecognitionBatches(widths: List<Int>, size: Int = 6, maxPaddedWidth: Int = MAX_REC_PADDED_WIDTH): List<List<Int>> {
    val batches = mutableListOf<MutableList<Int>>()
    for (index in widths.indices.sortedBy { widths[it] }) {
        val current = batches.lastOrNull()
        val narrowest = current?.let { max(160, widths[it.first()]) }
        val padded = max(160, widths[index])
        if (current != null && current.size < size && padded <= narrowest!! * 1.5f && (current.size + 1) * padded <= maxPaddedWidth) current += index
        else batches += mutableListOf(index)
    }
    return batches
}

/** Widest input of one recogniser run, summed over its lines: one line at the 3,200 px maximum. */
internal const val MAX_REC_PADDED_WIDTH = 3200

/**
 * Time steps the PP-OCRv6 recogniser outputs for an input [width]: ceil(width / 4) halved and rounded down, that is
 * (width + 3) / 8. Measured on the phone: 160 px -> 20, 169 -> 21, 175 -> 22, 209 -> 26, 212 -> 26, 231 -> 29,
 * 690 -> 86. The first batch of every page still checks this before the pinned output is used.
 */
internal fun mixedRecognizerSteps(width: Int): Int = (width + 3) / 8

/** PaddleOCR's DB defaults; 0.3 keeps tightly spaced handwritten lines from merging into one region. */
internal const val DB_THRESHOLD = .3f
internal const val DB_BOX_THRESHOLD = .5f
internal const val DB_UNCLIP = 1.5f

/** Page pixel preparation: alpha compositing, dark-paper inversion and uneven-lighting correction. */
internal object PagePixels {
    fun luminance(p: Int): Int = ((p ushr 16 and 255) * 299 + (p ushr 8 and 255) * 587 + (p and 255) * 114) / 1000
    fun rgb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    /** Composites over white so transparent PNG areas become paper, not black. */
    fun composite(pixels: IntArray) {
        for (i in pixels.indices) {
            val p = pixels[i]; val a = p ushr 24 and 255
            if (a == 255) continue
            fun c(shift: Int) = ((p ushr shift and 255) * a + 255 * (255 - a)) / 255
            pixels[i] = rgb(c(16), c(8), c(0))
        }
    }

    /**
     * True for light writing on dark paper (a blackboard or dark-mode screenshot). The median of the central
     * 60% of the page decides, so a dark desk or shadow around a white page no longer inverts the page.
     */
    fun darkPaper(pixels: IntArray, width: Int, height: Int): Boolean {
        val x0 = (width * .2f).toInt(); val x1 = max(x0 + 1, (width * .8f).toInt())
        val y0 = (height * .2f).toInt(); val y1 = max(y0 + 1, (height * .8f).toInt())
        val step = max(1, ((x1 - x0).toLong() * (y1 - y0) / 40_000L).toInt().let { kotlin.math.sqrt(it.toDouble()).toInt() })
        val histogram = IntArray(256); var count = 0
        var y = y0
        while (y < min(y1, height)) {
            var x = x0
            while (x < min(x1, width)) { histogram[luminance(pixels[y * width + x])]++; count++; x += step }
            y += step
        }
        return count > 0 && percentile(histogram, count, .5f) < 110
    }

    fun invert(pixels: IntArray) {
        for (i in pixels.indices) { val p = pixels[i]; pixels[i] = rgb(255 - (p ushr 16 and 255), 255 - (p ushr 8 and 255), 255 - (p and 255)) }
    }

    /**
     * Divides out a smooth paper-brightness estimate when lighting varies across the page (shadows, a dim
     * corner). Paper brightness per block is the 90th luminance percentile, so text strokes are ignored.
     * Returns false and leaves evenly lit pages, such as scanner output, untouched.
     */
    fun evenOutLighting(pixels: IntArray, width: Int, height: Int): Boolean {
        val block = max(8, max(width, height) / 48)
        val gw = ceil(width / block.toDouble()).toInt(); val gh = ceil(height / block.toDouble()).toInt()
        val grid = FloatArray(gw * gh)
        val histogram = IntArray(256)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            histogram.fill(0); var count = 0
            val xe = min(width, (gx + 1) * block); val ye = min(height, (gy + 1) * block)
            var y = gy * block
            while (y < ye) { var x = gx * block; while (x < xe) { histogram[luminance(pixels[y * width + x])]++; count++; x += 2 }; y += 2 }
            grid[gy * gw + gx] = if (count == 0) 255f else percentile(histogram, count, .9f).toFloat()
        }
        val sorted = grid.sortedArray()
        val paper = sorted[sorted.size / 2]
        val spread = sorted[(sorted.size * 9) / 10] - sorted[sorted.size / 10]
        if (spread < LIGHTING_SPREAD || paper < 40f) return false
        // Large dark figures must not be stretched to white: never assume paper darker than half the median.
        val floor = max(40f, paper * .5f)
        val smooth = FloatArray(grid.size)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            var sum = 0f; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val x = gx + dx; val y = gy + dy
                if (x in 0 until gw && y in 0 until gh) { sum += max(grid[y * gw + x], floor); n++ }
            }
            smooth[gy * gw + gx] = sum / n
        }
        for (y in 0 until height) {
            val fy = ((y + .5f) / block - .5f).coerceIn(0f, gh - 1f)
            val y0 = fy.toInt(); val y1 = min(gh - 1, y0 + 1); val ty = fy - y0
            for (x in 0 until width) {
                val fx = ((x + .5f) / block - .5f).coerceIn(0f, gw - 1f)
                val x0 = fx.toInt(); val x1 = min(gw - 1, x0 + 1); val tx = fx - x0
                val top = smooth[y0 * gw + x0] * (1 - tx) + smooth[y0 * gw + x1] * tx
                val bottom = smooth[y1 * gw + x0] * (1 - tx) + smooth[y1 * gw + x1] * tx
                val factor = TARGET_PAPER / (top * (1 - ty) + bottom * ty)
                val p = pixels[y * width + x]
                pixels[y * width + x] = rgb(((p ushr 16 and 255) * factor).roundToInt(), ((p ushr 8 and 255) * factor).roundToInt(), ((p and 255) * factor).roundToInt())
            }
        }
        return true
    }

    private fun percentile(histogram: IntArray, count: Int, fraction: Float): Int {
        val target = (count * fraction).toInt().coerceIn(0, count - 1); var seen = 0
        for (value in histogram.indices) { seen += histogram[value]; if (seen > target) return value }
        return 255
    }

    const val LIGHTING_SPREAD = 28f
    const val TARGET_PAPER = 245f
}

/** Cheap structural checks for recognised LaTeX; null when the expression is balanced. */
internal fun latexProblem(latex: String): String? {
    var depth = 0; var i = 0
    while (i < latex.length) {
        when (latex[i]) {
            '\\' -> i++ // skip the escaped character, e.g. \{ or \\
            '{' -> depth++
            '}' -> { depth--; if (depth < 0) return "a closing brace has no opening brace" }
        }
        i++
    }
    if (depth != 0) return "braces are unbalanced"
    val lefts = Regex("\\\\left(?![a-zA-Z])").findAll(latex).count()
    val rights = Regex("\\\\right(?![a-zA-Z])").findAll(latex).count()
    if (lefts != rights) return "\\left and \\right do not match"
    val stack = ArrayDeque<String>()
    for (match in Regex("\\\\(begin|end)\\{([^}]*)\\}").findAll(latex)) {
        val (kind, name) = match.destructured
        if (kind == "begin") stack.addLast(name)
        else if (stack.removeLastOrNull() != name) return "\\begin{$name} and \\end{$name} do not match"
    }
    if (stack.isNotEmpty()) return "\\begin{${stack.last()}} is not closed"
    return null
}

/** A region reported by the page-layout model, in reading order. */
data class LayoutBlock(val label: String, val bounds: OcrRect, val order: Int, val score: Float) {
    val heading: Int get() = when (label) { "doc_title" -> 1; "paragraph_title" -> 2; else -> 0 }
    /** Lines inside these blocks form running text and may be joined into one paragraph. */
    val flowsAsText: Boolean get() = label in FLOWING
    /** Pictures and tables: kept as image crops instead of being read as prose. */
    val picture: Boolean get() = label in PICTURES
    companion object {
        val FLOWING = setOf("text", "abstract", "content", "reference_content", "footnote", "aside_text",
            "vision_footnote", "paragraph_title", "doc_title", "figure_title", "algorithm")
        val PICTURES = setOf("image", "chart", "table")
    }
}

/** PP-DocLayoutV3 label order, from its pinned inference.yml. */
internal val LAYOUT_LABELS = listOf("abstract", "algorithm", "aside_text", "chart", "content", "display_formula", "doc_title",
    "figure_title", "footer", "footer_image", "footnote", "formula_number", "header", "header_image", "image", "inline_formula",
    "number", "paragraph_title", "reference", "reference_content", "seal", "table", "text", "vertical_text", "vision_footnote")

/**
 * Parses PP-DocLayoutV3 rows of [class, score, x1, y1, x2, y2, order] in page pixels. Low scores and duplicate
 * boxes of the same label are dropped; the remaining blocks are numbered by the model's reading order.
 */
internal fun mixedLayoutBlocks(rows: FloatBuffer, count: Int, pageWidth: Int, pageHeight: Int, threshold: Float = .5f): List<LayoutBlock> {
    require(count in 0..1000 && rows.remaining() == count * 7 && pageWidth > 0 && pageHeight > 0) { "The layout model returned an unexpected result." }
    data class Raw(val label: String, val score: Float, val rect: OcrRect, val order: Float)
    val found = mutableListOf<Raw>()
    for (i in 0 until count) {
        val v = FloatArray(7) { rows.get(i * 7 + it) }
        if (!v.all { it.isFinite() } || v[1] < threshold) continue
        val label = LAYOUT_LABELS.getOrNull(v[0].toInt()) ?: continue
        val l = (v[2] / pageWidth).coerceIn(0f, 1f); val t = (v[3] / pageHeight).coerceIn(0f, 1f)
        val r = (v[4] / pageWidth).coerceIn(0f, 1f); val b = (v[5] / pageHeight).coerceIn(0f, 1f)
        if (r - l < 1e-3f || b - t < 1e-3f) continue
        found += Raw(label, v[1], OcrRect(l, t, r, b), v[6])
    }
    val kept = mutableListOf<Raw>()
    for (raw in found.sortedByDescending { it.score }) if (kept.none { it.label == raw.label && it.rect.iou(raw.rect) > .8f }) kept += raw
    return kept.sortedWith(compareBy<Raw> { it.order }.thenBy { it.rect.top }.thenBy { it.rect.left })
        .mapIndexed { index, raw -> LayoutBlock(raw.label, raw.rect, index, raw.score) }
}

/**
 * PP-LCNet document-orientation output (labels 0, 90, 180, 270: the page content is turned that many degrees
 * clockwise, checked against rotated copies of the test page). Returns the clockwise turn that makes the page
 * upright, or 0 below [confidence].
 */
internal fun uprightClockwiseTurn(probabilities: FloatArray, confidence: Float = .85f): Int {
    require(probabilities.size == 4 && probabilities.all { it.isFinite() })
    val best = probabilities.indices.maxBy { probabilities[it] }
    if (best == 0 || probabilities[best] < confidence) return 0
    return (360 - best * 90) % 360
}

/*
 * Equation boxes from the detector often overlap in ways plain IoU suppression misses: a whole display
 * equation and a fragment of it (IoU is small because the sizes differ), one equation split into two
 * overlapping halves on the same line, or neighbouring rows whose boxes bleed into each other. Each
 * overlap would make the same symbols be read twice and show as stacked boxes in the review, so the
 * detector output goes through three passes:
 *  1. Greedy suppression by score, using IoU *and* intersection over the smaller box (containment).
 *     When a tall box around a stack of equations loses to stronger boxes for some of its lines, its rows
 *     that no kept box covers come back as their own regions, so the other lines of the stack are not lost.
 *     [tighten] shrinks such a recovered band to its ink, or returns null when the band is blank paper.
 *  2. Boxes that still overlap on the same row are merged into one equation.
 *  3. Boxes that still overlap across rows are trimmed at the middle of the shared band.
 * The result never contains two intersecting equations.
 */
internal fun resolveFormulaOverlaps(
    found: List<FormulaRegion>, iouLimit: Float = .45f, containLimit: Float = .6f, sameRow: Float = .5f,
    tighten: (OcrRect) -> OcrRect? = { it },
): List<FormulaRegion> {
    val kept = mutableListOf<FormulaRegion>()
    for (region in found.sortedByDescending { it.score }) {
        val box = region.bounds
        val blockers = kept.filter { it.bounds.iou(box) > iouLimit || it.bounds.overlapOfSmaller(box) > containLimit }
        if (blockers.isEmpty()) { kept += region; continue }
        val inside = kept.filter { it.bounds.intersects(box) }.map { it.bounds }
        val tallest = inside.maxOf { it.height }
        // Only a box clearly taller than the lines inside it is a stack; a same-row enclosure is just dropped.
        if (blockers.any { it.bounds.area >= box.area } || box.height < tallest * 1.5f) continue
        // Ink trimming rejects blank gaps, so even a short line between tall ones is recovered.
        val lineHeight = inside.minOf { it.height }
        var top = box.top
        val covered = inside.map { max(it.top, box.top) to min(it.bottom, box.bottom) }.sortedBy { it.first }
        val gaps = buildList {
            for ((start, end) in covered) { if (start > top) add(top to start); top = max(top, end) }
            if (box.bottom > top) add(top to box.bottom)
        }
        for ((start, end) in gaps) {
            if (end - start < lineHeight * .4f) continue
            val band = tighten(OcrRect(box.left, start, box.right, end)) ?: continue
            if (kept.none { it.bounds.intersects(band) }) kept += region.copy(id = java.util.UUID.randomUUID().toString(), bounds = band, inline = false)
        }
    }
    fun sharesRow(a: OcrRect, b: OcrRect) = a.verticalOverlap(b) >= min(a.height, b.height) * sameRow
    // Merge until stable: a union can reach a third box that neither half touched.
    var merged = true
    while (merged) {
        merged = false
        loop@ for (i in kept.indices) for (j in i + 1 until kept.size) {
            val a = kept[i]; val b = kept[j]
            if (!a.bounds.intersects(b.bounds) || !sharesRow(a.bounds, b.bounds)) continue
            val best = if (a.score >= b.score) a else b
            kept[i] = best.copy(bounds = a.bounds.union(b.bounds), inline = a.inline && b.inline, score = max(a.score, b.score))
            kept.removeAt(j)
            merged = true
            break@loop
        }
    }
    // Remaining overlaps are between different rows; boxes only shrink here, so no new overlap appears.
    val sorted = kept.sortedWith(compareBy<FormulaRegion> { it.bounds.top }.thenBy { it.bounds.left }).toMutableList()
    for (i in sorted.indices) for (j in i + 1 until sorted.size) {
        val upper = sorted[i].bounds; val lower = sorted[j].bounds
        if (!upper.intersects(lower)) continue
        val (top, bottom) = if (upper.centerY <= lower.centerY) i to j else j to i
        val a = sorted[top].bounds; val b = sorted[bottom].bounds
        val cut = (max(a.top, b.top) + min(a.bottom, b.bottom)) / 2
        if (cut <= a.top || cut >= b.bottom) continue
        sorted[top] = sorted[top].copy(bounds = OcrRect(a.left, a.top, a.right, min(a.bottom, cut)))
        sorted[bottom] = sorted[bottom].copy(bounds = OcrRect(b.left, max(b.top, cut), b.right, b.bottom))
    }
    return sorted.sortedWith(compareBy<FormulaRegion> { it.bounds.top }.thenBy { it.bounds.left })
}

/**
 * Places an equation relative to the figures, charts and tables on the page. It returns null when most of
 * the equation lies inside a picture (it belongs to that picture), otherwise the equation box clipped to the
 * largest part outside every picture, so an equation straddling a figure edge no longer overlaps it.
 */
internal fun formulaOutsidePictures(formula: OcrRect, pictures: List<OcrRect>, share: Float = .5f): OcrRect? {
    var box = formula
    for (picture in pictures) {
        if (!box.intersects(picture)) continue
        if (box.intersection(picture) >= box.area * share) return null
        val sides = listOf(
            Triple(box.left, box.top, min(box.right, picture.left)) to box.bottom,
            Triple(max(box.left, picture.right), box.top, box.right) to box.bottom,
            Triple(box.left, box.top, box.right) to min(box.bottom, picture.top),
            Triple(box.left, max(box.top, picture.bottom), box.right) to box.bottom,
        ).mapNotNull { (ltr, b) ->
            val (l, t, r) = ltr
            if (r - l > 1e-4f && b - t > 1e-4f) OcrRect(l, t, r, b) else null
        }
        box = sides.maxByOrNull { it.area } ?: return null
    }
    return box
}

/**
 * The ink inside a region as [left, top, right, bottom) pixel offsets, padded by [pad], or null for blank paper.
 * Ink is anything clearly darker than the region's own median (its paper), so grey paper is not ink.
 */
internal fun mixedInkBox(pixels: IntArray, width: Int, height: Int, pad: Int = 3, minDark: Int = 2): IntArray? {
    if (width <= 0 || height <= 0) return null
    val luma = IntArray(pixels.size) { PagePixels.luminance(pixels[it]) }
    val paper = luma.copyOf().apply { sort() }[luma.size / 2]
    val limit = paper - 60
    if (limit <= 0) return null
    val rows = IntArray(height); val columns = IntArray(width)
    for (y in 0 until height) for (x in 0 until width) if (luma[y * width + x] < limit) { rows[y]++; columns[x]++ }
    val top = rows.indexOfFirst { it >= minDark }; val bottom = rows.indexOfLast { it >= minDark }
    val left = columns.indexOfFirst { it >= minDark }; val right = columns.indexOfLast { it >= minDark }
    if (top < 0 || left < 0 || bottom - top < 3 || right - left < 3) return null
    return intArrayOf(max(0, left - pad), max(0, top - pad), min(width, right + 1 + pad), min(height, bottom + 1 + pad))
}

/** For each output pixel: the first source pixel it reads and the normalised weights from there on. */
internal class TentWeights(val start: IntArray, val weights: Array<FloatArray>)

/**
 * Triangle-filter resampling weights, as PIL's antialiased bilinear resize uses. When shrinking, each output
 * pixel averages a window as wide as the shrink ratio, so thin strokes are not skipped; plain bilinear
 * sampling (Bitmap.createScaledBitmap) reads only 2 source pixels and loses them at 3-4x reduction.
 */
internal fun mixedTentWeights(source: Int, target: Int): TentWeights {
    require(source > 0 && target > 0)
    val ratio = source.toDouble() / target
    val support = max(1.0, ratio)
    val start = IntArray(target)
    val weights = Array(target) { o ->
        val centre = (o + .5) * ratio
        val low = max(0, kotlin.math.floor(centre - support).toInt())
        val high = min(source - 1, ceil(centre + support).toInt())
        start[o] = low
        val raw = DoubleArray(high - low + 1) { k -> max(0.0, 1 - abs((low + k + .5 - centre) / support)) }
        val total = raw.sum()
        FloatArray(raw.size) { (raw[it] / total).toFloat() }
    }
    return TentWeights(start, weights)
}

/**
 * Planar RGB (0–1) letterbox of [size]×[size]: [pixels] ([width]×[height], packed RGB) placed at ([left], [top]) on a
 * [fill] grey background. Same values as drawing the image on a grey canvas and reading the planes back.
 */
internal fun mixedLetterbox(pixels: IntArray, width: Int, height: Int, size: Int, left: Int, top: Int, fill: Int): FloatArray {
    require(pixels.size == width * height && left >= 0 && top >= 0 && left + width <= size && top + height <= size)
    val area = size * size
    val values = FloatArray(3 * area)
    val grey = fill / 255f
    java.util.Arrays.fill(values, grey)
    for (y in 0 until height) {
        val from = y * width
        val to = (top + y) * size + left
        for (x in 0 until width) {
            val p = pixels[from + x]
            values[to + x] = (p ushr 16 and 255) / 255f
            values[area + to + x] = (p ushr 8 and 255) / 255f
            values[2 * area + to + x] = (p and 255) / 255f
        }
    }
    return values
}

/**
 * Resizes an opaque image with the triangle filter, horizontally then vertically (rounding to 8 bits in
 * between, like PIL). [row] fills one source row of packed pixels, so the whole page is never copied.
 */
internal fun mixedSmoothScale(width: Int, height: Int, newWidth: Int, newHeight: Int, row: (y: Int, into: IntArray) -> Unit): IntArray {
    val across = mixedTentWeights(width, newWidth); val down = mixedTentWeights(height, newHeight)
    val narrow = IntArray(height * newWidth)
    val line = IntArray(width)
    fun pack(r: Float, g: Float, b: Float) = PagePixels.rgb(r.roundToInt(), g.roundToInt(), b.roundToInt())
    for (y in 0 until height) {
        row(y, line)
        for (o in 0 until newWidth) {
            val from = across.start[o]; val weight = across.weights[o]
            var r = 0f; var g = 0f; var b = 0f
            for (k in weight.indices) { val p = line[from + k]; val w = weight[k]; r += (p ushr 16 and 255) * w; g += (p ushr 8 and 255) * w; b += (p and 255) * w }
            narrow[y * newWidth + o] = pack(r, g, b)
        }
    }
    val result = IntArray(newWidth * newHeight)
    for (o in 0 until newHeight) {
        val from = down.start[o]; val weight = down.weights[o]
        for (x in 0 until newWidth) {
            var r = 0f; var g = 0f; var b = 0f
            for (k in weight.indices) { val p = narrow[(from + k) * newWidth + x]; val w = weight[k]; r += (p ushr 16 and 255) * w; g += (p ushr 8 and 255) * w; b += (p and 255) * w }
            result[o * newWidth + x] = pack(r, g, b)
        }
    }
    return result
}
