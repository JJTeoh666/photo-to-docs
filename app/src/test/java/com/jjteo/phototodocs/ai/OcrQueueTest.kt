package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.NoteDocument
import com.jjteo.phototodocs.data.PhotoPage
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Phase 3b: the saved offline OCR queue, its drafts, and how a read page finds its place in an edited note. */
class OcrQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val box = OcrRect(.1f, .2f, .6f, .3f)
    private val draft = MixedOcrDraft("page-1", "/photos/page-1-up.jpg", 1200, 1600,
        formulas = listOf(
            FormulaRegion("f1", OcrRect(.123456f, .5f, .9f, .61f), inline = true, score = .87f, latex = "x^2+\\frac{a}{b}"),
            FormulaRegion("f2", box, latex = null, error = "Could not read", keepAsImage = false),
            FormulaRegion("pic", OcrRect(0f, 0f, 1f, .1f), keepAsImage = true, kind = "Figure")),
        textLines = listOf(MixedTextLine("l1", box, "Hello “world” — α", .62f)),
        warnings = listOf("The photo was turned 90° clockwise"),
        layout = listOf(LayoutBlock("text", box, 0, .9f)))

    private fun jobs(vararg states: Pair<String, OcrJobState>) =
        states.mapIndexed { i, (id, state) -> OcrJob(id, "note", "/photos/$id.jpg", state, i.toLong()) }

    @Test fun draftsSurviveSavingExactly() {
        val store = OcrQueueStore(temp.newFolder())
        val ready = OcrReadyDraft("note-1", "/photos/page-1.jpg", 90, draft)
        store.writeDraft("page-1", ready)
        assertEquals(ready, store.readDraft("page-1"))
        assertEquals(ready, OcrQueueStore.decodeDraft(OcrQueueStore.encodeDraft(ready)))
        assertEquals(draft.markdown(), store.readDraft("page-1")!!.draft.markdown())
        store.deleteDraft("page-1")
        assertNull(store.readDraft("page-1"))
    }

    @Test fun queueSurvivesAKillAndDropsReadPagesWithoutDrafts() {
        val dir = temp.newFolder()
        val saved = jobs("a" to OcrJobState.WAITING, "b" to OcrJobState.QUEUED, "c" to OcrJobState.READY, "d" to OcrJobState.FAILED)
            .map { if (it.pageId == "d") it.copy(error = "Stopped") else it }
        OcrQueueStore(dir).apply { save(saved); writeDraft("c", OcrReadyDraft("note", "/photos/c.jpg", 0, draft)) }
        // A new process reads the same queue.
        assertEquals(saved, OcrQueueStore(dir).load())
        File(dir, "drafts/c.json").delete()
        assertEquals(saved.filterNot { it.pageId == "c" }, OcrQueueStore(dir).load())
        assertFalse(File(dir, "queue.json.tmp").exists())
    }

    @Test fun aDamagedQueueOrDraftIsIgnoredNotFatal() {
        val dir = temp.newFolder()
        File(dir, "queue.json").writeText("{not json")
        assertTrue(OcrQueueStore(dir).load().isEmpty())
        File(dir, "queue.json").writeText("""{"version":1,"jobs":[{"pageId":"../x","noteId":"n","sourcePath":"/p","state":"QUEUED"},
            {"pageId":"ok","noteId":"n","sourcePath":"/p","state":"NOPE"},{"pageId":"good","noteId":"n","sourcePath":"/p","state":"QUEUED"}]}""")
        assertEquals(listOf("good"), OcrQueueStore(dir).load().map { it.pageId })
        File(dir, "drafts").mkdirs(); File(dir, "drafts/x.json").writeText("[]")
        assertNull(OcrQueueStore(dir).readDraft("x"))
        assertThrows(IllegalArgumentException::class.java) { OcrQueueStore(dir).readDraft("../escape") }
    }

    @Test fun orphanDraftsAreCleaned() {
        val dir = temp.newFolder()
        val store = OcrQueueStore(dir)
        store.writeDraft("keep", OcrReadyDraft("note", "/p", 0, draft))
        store.writeDraft("orphan", OcrReadyDraft("note", "/p", 0, draft))
        store.cleanDrafts(jobs("keep" to OcrJobState.READY))
        assertNotNull(store.readDraft("keep")); assertNull(store.readDraft("orphan"))
    }

    @Test fun enqueueKeepsOrderAndDoesNotDuplicatePages() {
        var queue = OcrQueueRules.enqueue(emptyList(), "note", listOf("a" to "/a", "b" to "/b"), waiting = true, now = 1)
        assertEquals(listOf(OcrJobState.WAITING, OcrJobState.WAITING), queue.map { it.state })
        // Tapping Transcribe again on a waiting page once the pack is usable queues it now; others stay waiting.
        queue = OcrQueueRules.enqueue(queue, "note", listOf("a" to "/a2", "c" to "/c"), waiting = false, now = 2)
        assertEquals(listOf("a" to OcrJobState.QUEUED, "b" to OcrJobState.WAITING, "c" to OcrJobState.QUEUED), queue.map { it.pageId to it.state })
        assertEquals("/a2", queue.first().sourcePath)
        queue = OcrQueueRules.releaseWaiting(queue)
        assertTrue(queue.all { it.state == OcrJobState.QUEUED })
        assertEquals("a", OcrQueueRules.next(queue)!!.pageId)
        // A read page is not read again; a failed page is.
        queue = OcrQueueRules.failed(OcrQueueRules.ready(queue, "a"), "b", "No text")
        queue = OcrQueueRules.enqueue(queue, "note", listOf("a" to "/a", "b" to "/b"), waiting = false, now = 3)
        assertEquals(listOf("a" to OcrJobState.READY, "c" to OcrJobState.QUEUED, "b" to OcrJobState.QUEUED), queue.map { it.pageId to it.state })
    }

    @Test fun aPageThatKeepsKillingTheAppIsGivenUp() {
        var queue = jobs("a" to OcrJobState.QUEUED, "b" to OcrJobState.QUEUED)
        repeat(OcrJob.MAX_ATTEMPTS) { queue = OcrQueueRules.begin(queue, "a") }
        assertEquals(OcrJobState.QUEUED, queue[0].state)
        // The next start after the last allowed attempt fails it, and the queue moves on.
        queue = OcrQueueRules.begin(queue, "a")
        assertEquals(OcrJobState.FAILED, queue[0].state)
        assertNotNull(queue[0].error)
        assertEquals("b", OcrQueueRules.next(queue)!!.pageId)
    }

    @Test fun aPausedAttemptDoesNotCount() {
        var queue = OcrQueueRules.begin(jobs("a" to OcrJobState.QUEUED), "a")
        assertEquals(1, queue[0].attempts)
        queue = OcrQueueRules.paused(queue, "a")
        assertEquals(0, queue[0].attempts)
        assertEquals(0, OcrQueueRules.paused(queue, "a")[0].attempts)
    }

    @Test fun cancelKeepsReadPagesForReview() {
        val queue = jobs("a" to OcrJobState.READY, "b" to OcrJobState.QUEUED, "c" to OcrJobState.WAITING, "d" to OcrJobState.FAILED)
        assertEquals(listOf("a", "d"), OcrQueueRules.cancel(queue).map { it.pageId })
        assertEquals(listOf("a", "b", "d"), OcrQueueRules.dropWaiting(queue).map { it.pageId })
        assertEquals(queue, OcrQueueRules.dropWaiting(queue, noteId = "other"))
        assertTrue(OcrQueueRules.removeNote(queue, "note").isEmpty())
        assertEquals("a", OcrQueueRules.reviewable(queue, "note")!!.pageId)
        assertEquals("d", OcrQueueRules.reviewable(OcrQueueRules.remove(queue, "a"), "note")!!.pageId)
        assertNull(OcrQueueRules.reviewable(queue, "other"))
    }

    @Test fun aReadPageAcceptsIntoAnEditedNoteWhileItsPhotoIsUnchanged() {
        val original = PhotoPage("page-1", "/photos/page-1.jpg")
        val note = NoteDocument(id = "note-1", source = "typed while reading", revision = 7, pages = listOf(original))
        val upright = OcrReadyDraft("note-1", original.path, 90, draft)
        assertEquals(OcrDraftTarget.UPRIGHT, OcrQueueRules.target(note, upright))
        val same = OcrReadyDraft("note-1", original.path, 0, draft.copy(sourcePath = original.path))
        assertEquals(OcrDraftTarget.SAME, OcrQueueRules.target(note, same))
        assertEquals(OcrDraftTarget.SAME, OcrQueueRules.target(note.copy(pages = listOf(original.copy(path = draft.sourcePath))), upright))
        assertEquals(OcrDraftTarget.PHOTO_CHANGED, OcrQueueRules.target(note.copy(pages = listOf(original.copy(path = "/photos/cropped.jpg"))), upright))
        assertEquals(OcrDraftTarget.GONE, OcrQueueRules.target(note.copy(pages = emptyList()), upright))
        assertEquals(OcrDraftTarget.GONE, OcrQueueRules.target(note.copy(id = "other"), upright))
        assertEquals(OcrDraftTarget.GONE, OcrQueueRules.target(null, upright))
    }
}
