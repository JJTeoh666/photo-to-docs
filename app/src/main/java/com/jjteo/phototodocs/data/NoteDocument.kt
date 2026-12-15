package com.jjteo.phototodocs.data

import java.util.UUID

data class PhotoPage(
    val id: String = UUID.randomUUID().toString(),
    val path: String,
    val originalPath: String = path,
)

data class NoteDocument(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "Untitled note",
    val source: String = "",
    val revision: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val pages: List<PhotoPage> = emptyList(),
    val diagrams: List<NoteDiagram> = emptyList(),
    val fontSizePt: Int = 12,
)

/** A revision is checked even when the user changes text back to its earlier value. */
data class EditProposal(
    val documentId: String,
    val baseRevision: Long,
    val oldText: String,
    val newText: String,
    val start: Int,
    val end: Int,
    val label: String,
    val diagrams: List<DiagramCandidate> = emptyList(),
    /** The note text the proposal was prepared against; lets an insert-only proposal follow later edits. */
    val baseSource: String? = null,
) {
    /** Strict: the note must be unchanged since the proposal was prepared, and the replaced text must still be there. */
    fun applyTo(document: NoteDocument): String? {
        if (document.id != documentId || document.revision != baseRevision) return null
        if (start !in 0..document.source.length || end !in start..document.source.length) return null
        if (document.source.substring(start, end) != oldText) return null
        return document.source.replaceRange(start, end, newText)
    }

    /** Inserts only: nothing in the note is replaced, so edits made since the proposal was prepared cannot conflict. */
    val insertOnly: Boolean get() = oldText.isEmpty() && start == end

    /**
     * This proposal moved onto [document] as it is now (plan.md Phase 3b). An insert-only proposal (OCR text, a
     * formula, a diagram) is not rejected because the user edited the note meanwhile: its insertion point is mapped
     * through those edits ([mapInsertion]) and the result applies with [applyTo]. A proposal that replaces text keeps
     * the strict revision check, so null is returned once the note changed.
     */
    fun rebasedOnto(document: NoteDocument): EditProposal? {
        if (document.id != documentId) return null
        if (document.revision == baseRevision) return this
        if (!insertOnly) return null
        val position = mapInsertion(baseSource, document.source, start)
        // Prepared for an empty note (no separator), now inserted after text: keep the paragraph break.
        val text = if (position > 0 && !newText.startsWith("\n") && document.source[position - 1] != '\n') "\n\n$newText" else newText
        return copy(baseRevision = document.revision, start = position, end = position, newText = text, baseSource = document.source)
    }

    companion object {
        /**
         * Where [position] in [base] lies in [current], the same note after the user's edits. Text before the edited
         * part keeps its place, text after it shifts with it, and a point inside a replaced part goes after the
         * replacement. The end of the note stays the end; without [base], the end of [current] is used.
         */
        fun mapInsertion(base: String?, current: String, position: Int): Int {
            if (base == null || position >= base.length) return current.length
            val at = position.coerceAtLeast(0)
            val shorter = minOf(base.length, current.length)
            var prefix = 0
            while (prefix < shorter && base[prefix] == current[prefix]) prefix++
            var suffix = 0
            while (suffix < shorter - prefix && base[base.length - 1 - suffix] == current[current.length - 1 - suffix]) suffix++
            return when {
                at <= prefix -> at
                at >= base.length - suffix -> current.length - (base.length - at)
                else -> current.length - suffix
            }
        }
    }
}
