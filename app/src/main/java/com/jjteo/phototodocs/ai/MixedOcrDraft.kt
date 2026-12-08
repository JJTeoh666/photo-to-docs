package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.DiagramReferences
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/** Coordinates always refer to the current upright working photo, never the detector input. */
data class OcrRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(listOf(left, top, right, bottom).all { it.isFinite() && it in 0f..1f } && right > left && bottom > top) {
            "Select a non-empty region inside the photo."
        }
    }
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    fun intersects(other: OcrRect) = left < other.right && right > other.left && top < other.bottom && bottom > other.top
    fun verticalOverlap(other: OcrRect) = (min(bottom, other.bottom) - max(top, other.top)).coerceAtLeast(0f)
    fun horizontalOverlap(other: OcrRect) = (min(right, other.right) - max(left, other.left)).coerceAtLeast(0f)
    val area get() = width * height
    fun intersection(other: OcrRect) = horizontalOverlap(other) * verticalOverlap(other)
    fun iou(other: OcrRect): Float {
        val intersection = intersection(other)
        return intersection / (area + other.area - intersection)
    }
    /** Intersection over the smaller box: 1 when one box lies inside the other, however different their sizes. */
    fun overlapOfSmaller(other: OcrRect) = intersection(other) / min(area, other.area)
    fun union(other: OcrRect) = OcrRect(min(left, other.left), min(top, other.top), max(right, other.right), max(bottom, other.bottom))
}

data class FormulaRegion(
    val id: String = UUID.randomUUID().toString(), val bounds: OcrRect,
    val inline: Boolean = false, val score: Float = 1f, val latex: String? = null,
    val error: String? = null, val keepAsImage: Boolean = false,
    /** "Equation", or "Figure", "Chart" or "Table" for picture regions found by the layout model. */
    val kind: String = EQUATION,
) {
    val resolved get() = keepAsImage || !latex.isNullOrBlank()
    /** Figures, charts and tables are always kept as image crops; they have no LaTeX. */
    val picture: Boolean get() = kind != EQUATION
    companion object {
        const val EQUATION = "Equation"
        fun pictureKind(layoutLabel: String) = when (layoutLabel) { "table" -> "Table"; "chart" -> "Chart"; else -> "Figure" }
    }
}

data class MixedTextLine(val id: String = UUID.randomUUID().toString(), val bounds: OcrRect,
                         val text: String, val confidence: Float = 1f) {
    /** Lines the recogniser was unsure about are outlined in amber in the review. */
    val uncertain: Boolean get() = confidence < UNCERTAIN
    companion object { const val UNCERTAIN = .75f }
}

data class MixedOcrDraft(
    val pageId: String, val sourcePath: String, val sourceWidth: Int, val sourceHeight: Int,
    val formulas: List<FormulaRegion> = emptyList(), val textLines: List<MixedTextLine> = emptyList(),
    val warnings: List<String> = emptyList(),
    /** Page-layout regions in reading order; empty when the optional layout model is not installed. */
    val layout: List<LayoutBlock> = emptyList(),
) {
    val unresolved get() = formulas.count { !it.resolved }
    fun markdown(): String = MixedOcrText.merge(this)
}

/** Geometry supplies placement; no language model rewrites, infers or completes page content. */
object MixedOcrText {
    private data class Part(val bounds: OcrRect, val text: String, val display: Boolean, val listLike: Boolean = false)
    private class Row(val anchor: OcrRect, val parts: MutableList<Part>, val prose: Boolean) {
        val left get() = parts.minOf { it.bounds.left }
        val right get() = parts.maxOf { it.bounds.right }
        val top get() = parts.minOf { it.bounds.top }
        val bottom get() = parts.maxOf { it.bounds.bottom }
        /** The layout region holding most of this row, when layout is available. */
        var block: LayoutBlock? = null
    }
    private val listStart = Regex("^(?:[-+*•·▪◦]|\\(?[0-9a-zA-Z]{1,3}[.)])\\s")
    fun escapeProse(text: String): String = buildString {
        for (c in text) {
            if (c in "\\*_{}[]#$|") append('\\')
            append(c)
        }
    }.replace(Regex("(?m)^([-+]|[0-9]+[.)])(?=\\s)")) { match ->
        val marker = match.value
        marker.dropLast(1) + "\\" + marker.last()
    }
    fun merge(draft: MixedOcrDraft): String {
        val parts = draft.textLines.filter { it.text.isNotBlank() }
            .map { Part(it.bounds, escapeProse(it.text.trim()), false, listStart.containsMatchIn(it.text.trim())) }.toMutableList()
        parts += draft.formulas.map { formula ->
            val text = when {
                formula.keepAsImage -> DiagramReferences.markdown(formula.id, formula.kind)
                !formula.latex.isNullOrBlank() -> if (formula.inline) "\\(${formula.latex.trim()}\\)" else "${'$'}${'$'}\n${formula.latex.trim()}\n${'$'}${'$'}"
                else -> "[Equation needs review]"
            }
            Part(formula.bounds, text, !formula.inline || formula.keepAsImage)
        }
        val rows = mutableListOf<Row>()
        // With layout, a row never spans two regions, so side-by-side columns stay separate.
        fun blockOf(rect: OcrRect): LayoutBlock? = draft.layout.maxByOrNull { overlap(it.bounds, rect) }
            ?.takeIf { overlap(it.bounds, rect) >= rect.width * rect.height * .5f }
        // Establish prose baselines before adding tall fractions, which can overlap two lines.
        val prose = parts.take(draft.textLines.count { it.text.isNotBlank() })
        for (part in prose.sortedBy { it.bounds.centerY }) {
            val partBlock = blockOf(part.bounds)
            val row = rows.filter {
                it.block === partBlock &&
                it.anchor.verticalOverlap(part.bounds) >= min(it.anchor.height, part.bounds.height) * .5f &&
                    kotlin.math.abs(it.anchor.centerY - part.bounds.centerY) <= min(it.anchor.height, part.bounds.height) * .5f
            }.minByOrNull { kotlin.math.abs(it.anchor.centerY - part.bounds.centerY) }
            if (row == null) rows += Row(part.bounds, mutableListOf(part), prose = true).also { it.block = partBlock } else row.parts += part
        }
        for (part in parts.drop(prose.size)) {
            val partBlock = blockOf(part.bounds)
            val row = if (part.display) null else rows.filter { candidate ->
                candidate.block === partBlock &&
                candidate.parts.none { it.display } && candidate.anchor.verticalOverlap(part.bounds) > 0f
            }.maxWithOrNull(compareBy<Row> {
                it.anchor.verticalOverlap(part.bounds) / min(it.anchor.height, part.bounds.height)
            }.thenBy { -kotlin.math.abs(it.anchor.centerY - part.bounds.centerY) })
            if (row == null) rows += Row(part.bounds, mutableListOf(part), prose = false).also { it.block = partBlock } else row.parts += part
        }
        val ordered = if (draft.layout.isEmpty()) rows.sortedWith(compareBy<Row> { it.anchor.centerY }.thenBy { it.anchor.left })
            else orderByLayout(rows, draft.layout)
        val blockRight = ordered.filter { it.prose }.maxOfOrNull { it.right } ?: 1f
        return buildString {
            var previous: Row? = null
            var previousText = ""
            for (row in ordered) {
                val text = row.parts.sortedBy { it.bounds.left }.joinToString(" ") { it.text }
                val joins = previous != null && if (previous.block != null || row.block != null) sameTextBlock(previous, row)
                    else continuesParagraph(previous, previousText, row, blockRight, draft)
                if (previous != null) append(if (joins) " " else "\n\n")
                // A row that opens a title region becomes a Markdown heading.
                val heading = row.block?.heading ?: 0
                if (!joins && row.prose && heading > 0 && row.parts.none { it.display }) append("#".repeat(heading)).append(' ')
                append(text)
                previous = row; previousText = text
            }
        }.trim()
    }

    /**
     * Reading order from the layout model: each row takes the order of the region that holds it, so columns are
     * read one after another. Rows outside every region follow the nearest region above them.
     */
    private fun orderByLayout(rows: List<Row>, layout: List<LayoutBlock>): List<Row> {
        fun key(row: Row): Float = row.block?.order?.toFloat() ?: run {
            val above = layout.filter { it.bounds.bottom <= row.anchor.centerY }
            val sameColumn = above.filter { it.bounds.left < row.right && it.bounds.right > row.left }
            ((sameColumn.ifEmpty { above }).maxByOrNull { it.bounds.bottom }?.order ?: -1) + .5f
        }
        return rows.sortedWith(compareBy<Row>({ key(it) }, { it.anchor.centerY }, { it.anchor.left }))
    }

    private fun overlap(box: OcrRect, rect: OcrRect): Float =
        (min(box.right, rect.right) - max(box.left, rect.left)).coerceAtLeast(0f) * (min(box.bottom, rect.bottom) - max(box.top, rect.top)).coerceAtLeast(0f)

    /** With layout, lines join only inside the same running-text or title region, and never into a list item. */
    private fun sameTextBlock(previous: Row, next: Row): Boolean {
        val block = previous.block ?: return false
        if (next.block !== block || !block.flowsAsText || !previous.prose || !next.prose) return false
        if (previous.parts.any { it.display } || next.parts.any { it.display }) return false
        return next.parts.minByOrNull { it.bounds.left }?.listLike != true
    }

    /**
     * Wrapped lines of one paragraph become one Markdown paragraph. Only geometry decides: the previous line
     * reaches the right margin, the next line follows closely at a similar size and left edge, and neither is
     * an equation, list item or a line ending with a colon. Anything uncertain stays a separate paragraph.
     */
    private fun continuesParagraph(previous: Row, previousText: String, next: Row, blockRight: Float, draft: MixedOcrDraft): Boolean {
        if (!previous.prose || !next.prose) return false
        if (previous.parts.any { it.display } || next.parts.any { it.display }) return false
        if (next.parts.minByOrNull { it.bounds.left }?.listLike == true) return false
        if (previousText.trimEnd().endsWith(":")) return false
        val px = draft.sourceWidth.toFloat()
        val py = draft.sourceHeight.toFloat()
        val a = previous.anchor.height * py
        val b = next.anchor.height * py
        val h = min(a, b)
        if (h <= 0f || max(a, b) / h > 1.5f) return false
        val gap = (next.anchor.top - previous.anchor.bottom) * py
        if (gap < -.2f * h || gap > .75f * h) return false
        val indent = (next.left - previous.left) * px
        if (indent < -4f * h || indent > 1.5f * h) return false
        return (blockRight - previous.right) * px <= 3f * h
    }
}
