package com.jjteo.phototodocs.data

import org.junit.Assert.*
import org.junit.Test

/** Phase 3b: insert-only proposals follow concurrent note edits; replacing edits stay strict. */
class EditProposalRebaseTest {
    private val base = NoteDocument(id = "n", source = "Intro\n\nBody", revision = 3)
    private fun insert(at: Int, text: String, source: String = base.source) =
        EditProposal("n", base.revision, "", text, at, at, "OCR", baseSource = source)

    @Test fun appendedOcrTextLandsAtTheEndOfTheEditedNote() {
        val edited = base.copy(source = "Intro edited\n\nBody and more", revision = 9)
        val proposal = insert(base.source.length, "\n\nRead text")
        assertNull("The strict check alone would reject it", proposal.applyTo(edited))
        val moved = proposal.rebasedOnto(edited)!!
        assertEquals("Intro edited\n\nBody and more\n\nRead text", moved.applyTo(edited))
        assertEquals(9, moved.baseRevision)
    }

    @Test fun anInsertionPointMovesWithTheTextAroundIt() {
        val at = base.source.indexOf("Body")
        val proposal = insert(at, "Figure\n\n")
        // Typed before the point: it shifts right. Typed after it: it stays.
        val before = base.copy(source = "New intro\n\nBody", revision = 4)
        assertEquals("New intro\n\nFigure\n\nBody", proposal.rebasedOnto(before)!!.applyTo(before))
        val after = base.copy(source = "Intro\n\nBody, longer", revision = 4)
        assertEquals("Intro\n\nFigure\n\nBody, longer", proposal.rebasedOnto(after)!!.applyTo(after))
    }

    @Test fun mapInsertionCases() {
        val map = EditProposal.Companion::mapInsertion
        assertEquals(0, map("abc", "Xabc", 0))
        assertEquals(4, map("abc", "Xabc", 3))
        assertEquals(1, map("abcdef", "aZZZZf", 1))
        // A point inside a replaced part goes after the replacement.
        assertEquals(5, map("abcdef", "aZZZZf", 3))
        assertEquals(5, map("abcdef", "aZZZZf", 5))
        assertEquals(2, map("abc", "ac", 3))
        assertEquals(7, map(null, "current", 2))
        assertEquals(3, map("", "new", 0))
    }

    @Test fun textForAnEmptyNoteGetsAParagraphBreakAfterTypedText() {
        val empty = NoteDocument(id = "n", source = "", revision = 1)
        val proposal = EditProposal("n", 1, "", "Read text", 0, 0, "OCR", baseSource = "")
        val typed = empty.copy(source = "Title", revision = 2)
        assertEquals("Title\n\nRead text", proposal.rebasedOnto(typed)!!.applyTo(typed))
        val unchanged = proposal.rebasedOnto(empty)!!
        assertSame(proposal, unchanged)
        assertEquals("Read text", unchanged.applyTo(empty))
    }

    @Test fun replacingEditsKeepTheStrictRevisionCheck() {
        val replace = EditProposal("n", base.revision, "Body", "Better body", 7, 11, "AI edit", baseSource = base.source)
        assertFalse(replace.insertOnly)
        assertEquals("Intro\n\nBetter body", replace.rebasedOnto(base)!!.applyTo(base))
        val edited = base.copy(source = "Intro\n\nBody!", revision = 4)
        assertNull(replace.rebasedOnto(edited))
        assertNull(replace.applyTo(edited))
        // Same text but a newer revision is still a change.
        assertNull(replace.applyTo(base.copy(revision = 4)))
    }

    @Test fun anotherNoteIsNeverATarget() {
        assertNull(insert(0, "x").rebasedOnto(base.copy(id = "other", revision = 99)))
    }
}
