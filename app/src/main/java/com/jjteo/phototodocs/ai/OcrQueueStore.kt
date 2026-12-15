package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.NoteDocument
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where one page of the offline OCR queue stands (plan.md Phase 3b). The queue is saved after every change, so pages
 * survive the app being killed: waiting pages are read when the pack download finishes, queued pages are read on the
 * next start, and read pages keep their draft until the user reviews them.
 */
enum class OcrJobState {
    /** Waiting for the Offline OCR pack download to finish. */
    WAITING,
    /** To be read (or being read) on this phone. */
    QUEUED,
    /** Read; the draft is saved and waits for review. */
    READY,
    /** Could not be read; [OcrJob.error] says why. */
    FAILED,
}

/** One page of the offline OCR queue. [sourcePath] is the page's photo when the job was added. */
data class OcrJob(
    val pageId: String,
    val noteId: String,
    val sourcePath: String,
    val state: OcrJobState,
    val addedAt: Long,
    /** Reading attempts that started; a page that keeps stopping the app is given up after [MAX_ATTEMPTS]. */
    val attempts: Int = 0,
    val error: String? = null,
) {
    companion object { const val MAX_ATTEMPTS = 3 }
}

/** A read page waiting for review: the draft, and the photo it was queued with (the draft may use an upright copy). */
data class OcrReadyDraft(val noteId: String, val originalPath: String, val turned: Int, val draft: MixedOcrDraft)

/** See [OcrQueueRules.target]. */
enum class OcrDraftTarget {
    /** The page still has the photo that was read. */
    SAME,
    /** The page still has the photo that was queued; the draft read an upright copy, which replaces it on Accept. */
    UPRIGHT,
    /** The photo was cropped, rotated or replaced after it was queued: the draft no longer matches it. */
    PHOTO_CHANGED,
    /** The note or the page is gone. */
    GONE,
}

/** Queue changes, kept free of Android so they can be unit tested. Every function returns the new job list. */
object OcrQueueRules {
    /**
     * Adds [pages] (page id to photo path) of [noteId]. A page already waiting, queued or read is kept as it is; a
     * failed page is tried again. [waiting] holds new pages until the pack is installed.
     */
    fun enqueue(jobs: List<OcrJob>, noteId: String, pages: List<Pair<String, String>>, waiting: Boolean, now: Long): List<OcrJob> {
        val result = jobs.toMutableList()
        for ((pageId, path) in pages) {
            val index = result.indexOfFirst { it.pageId == pageId }
            val fresh = OcrJob(pageId, noteId, path, if (waiting) OcrJobState.WAITING else OcrJobState.QUEUED, now)
            when {
                index < 0 -> result += fresh
                result[index].state == OcrJobState.FAILED -> { result.removeAt(index); result += fresh }
                // Asked again after the pack became usable: read it now instead of waiting.
                result[index].state == OcrJobState.WAITING && !waiting -> result[index] = result[index].copy(state = OcrJobState.QUEUED, sourcePath = path)
            }
        }
        return result
    }

    /** The pack is installed: every waiting page is queued. */
    fun releaseWaiting(jobs: List<OcrJob>): List<OcrJob> =
        jobs.map { if (it.state == OcrJobState.WAITING) it.copy(state = OcrJobState.QUEUED) else it }

    /** The next page to read. */
    fun next(jobs: List<OcrJob>): OcrJob? = jobs.firstOrNull { it.state == OcrJobState.QUEUED }

    /**
     * Counts a reading attempt before it starts, so a page whose reading kills the app is not retried forever: after
     * [OcrJob.MAX_ATTEMPTS] started attempts it fails instead.
     */
    fun begin(jobs: List<OcrJob>, pageId: String): List<OcrJob> = jobs.map { job ->
        if (job.pageId != pageId || job.state != OcrJobState.QUEUED) job
        else if (job.attempts >= OcrJob.MAX_ATTEMPTS) job.copy(state = OcrJobState.FAILED,
            error = "This page stopped offline reading ${job.attempts} times. Try a tighter crop, or read it with AI or Basic text.")
        else job.copy(attempts = job.attempts + 1)
    }

    /** A paused attempt (service time limit, system stop) does not count against the page. */
    fun paused(jobs: List<OcrJob>, pageId: String): List<OcrJob> = jobs.map {
        if (it.pageId == pageId && it.state == OcrJobState.QUEUED) it.copy(attempts = (it.attempts - 1).coerceAtLeast(0)) else it
    }

    fun ready(jobs: List<OcrJob>, pageId: String): List<OcrJob> = jobs.map {
        if (it.pageId == pageId && it.state == OcrJobState.QUEUED) it.copy(state = OcrJobState.READY, error = null) else it
    }

    fun failed(jobs: List<OcrJob>, pageId: String, error: String): List<OcrJob> = jobs.map {
        if (it.pageId == pageId && it.state == OcrJobState.QUEUED) it.copy(state = OcrJobState.FAILED, error = error) else it
    }

    /** Stops reading: pages not read yet are dropped; read pages stay for review. */
    fun cancel(jobs: List<OcrJob>): List<OcrJob> = jobs.filter { it.state == OcrJobState.READY || it.state == OcrJobState.FAILED }

    /** The pack download was paused or failed: pages waiting for it are dropped (the setup question asks again). */
    fun dropWaiting(jobs: List<OcrJob>, noteId: String? = null): List<OcrJob> =
        jobs.filterNot { it.state == OcrJobState.WAITING && (noteId == null || it.noteId == noteId) }

    fun remove(jobs: List<OcrJob>, pageId: String): List<OcrJob> = jobs.filterNot { it.pageId == pageId }
    fun removeNote(jobs: List<OcrJob>, noteId: String): List<OcrJob> = jobs.filterNot { it.noteId == noteId }

    /**
     * Where a read page goes in its note at review time. The note may have changed while the page was read; only the
     * page itself must still be there with the photo it was read from (or the photo the draft's upright copy replaces).
     */
    fun target(note: NoteDocument?, ready: OcrReadyDraft): OcrDraftTarget {
        if (note == null || note.id != ready.noteId) return OcrDraftTarget.GONE
        val page = note.pages.find { it.id == ready.draft.pageId } ?: return OcrDraftTarget.GONE
        return when (page.path) {
            ready.draft.sourcePath -> OcrDraftTarget.SAME
            ready.originalPath -> OcrDraftTarget.UPRIGHT
            else -> OcrDraftTarget.PHOTO_CHANGED
        }
    }

    /** The first read (or failed) page of [noteId], in queue order, for review. */
    fun reviewable(jobs: List<OcrJob>, noteId: String): OcrJob? =
        jobs.firstOrNull { it.noteId == noteId && (it.state == OcrJobState.READY || it.state == OcrJobState.FAILED) }
}

/**
 * Saves the offline OCR queue in `files/ocr-queue/`: `queue.json` for the pages and one `drafts/<page>.json` per read
 * page. Writes are atomic (temporary file, sync, rename), so a kill during a write keeps the previous version.
 */
class OcrQueueStore(private val directory: File) {
    private val queueFile get() = File(directory, "queue.json")
    private val drafts get() = File(directory, "drafts")

    /** The saved queue; empty when there is none or it cannot be read. Read pages whose draft is missing are dropped. */
    @Synchronized fun load(): List<OcrJob> {
        val file = queueFile
        if (!file.isFile) return emptyList()
        val jobs = runCatching { decodeJobs(file.readText(Charsets.UTF_8)) }.getOrElse { emptyList() }
        return jobs.filter { it.state != OcrJobState.READY || draftFile(it.pageId).isFile }
    }

    @Synchronized fun save(jobs: List<OcrJob>) = write(queueFile, encodeJobs(jobs))

    @Synchronized fun writeDraft(pageId: String, ready: OcrReadyDraft) = write(draftFile(pageId), encodeDraft(ready))

    @Synchronized fun readDraft(pageId: String): OcrReadyDraft? =
        draftFile(pageId).takeIf { it.isFile }?.let { runCatching { decodeDraft(it.readText(Charsets.UTF_8)) }.getOrNull() }

    @Synchronized fun deleteDraft(pageId: String) { draftFile(pageId).delete() }

    /** Removes drafts that no saved page refers to (left by a kill between two writes). */
    @Synchronized fun cleanDrafts(jobs: List<OcrJob>) {
        val keep = jobs.map { "${it.pageId}.json" }.toSet()
        drafts.listFiles().orEmpty().filter { it.name !in keep }.forEach { it.delete() }
    }

    private fun draftFile(pageId: String): File {
        require(pageId.matches(SAFE_ID)) { "Invalid page identifier" }
        return File(drafts, "$pageId.json")
    }

    private fun write(target: File, text: String) {
        val folder = target.parentFile!!
        check(folder.mkdirs() || folder.isDirectory) { "Could not open the offline reading queue" }
        val temporary = File(folder, target.name + ".tmp")
        FileOutputStream(temporary).use { stream -> stream.write(text.toByteArray(Charsets.UTF_8)); stream.fd.sync() }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private val SAFE_ID = Regex("[a-zA-Z0-9-]{1,80}")

        fun encodeJobs(jobs: List<OcrJob>): String = JSONObject().apply {
            put("version", 1)
            put("jobs", JSONArray().apply {
                jobs.forEach { job -> put(JSONObject().apply {
                    put("pageId", job.pageId); put("noteId", job.noteId); put("sourcePath", job.sourcePath)
                    put("state", job.state.name); put("addedAt", job.addedAt); put("attempts", job.attempts)
                    job.error?.let { put("error", it) }
                }) }
            })
        }.toString()

        fun decodeJobs(json: String): List<OcrJob> {
            val items = JSONObject(json).getJSONArray("jobs")
            return (0 until items.length()).mapNotNull { index ->
                runCatching {
                    val item = items.getJSONObject(index)
                    OcrJob(item.getString("pageId").also { require(it.matches(SAFE_ID)) }, item.getString("noteId"),
                        item.getString("sourcePath"), OcrJobState.valueOf(item.getString("state")), item.optLong("addedAt"),
                        item.optInt("attempts"), if (item.has("error")) item.getString("error") else null)
                }.getOrNull()
            }.distinctBy { it.pageId }
        }

        fun encodeDraft(ready: OcrReadyDraft): String = JSONObject().apply {
            put("version", 1)
            put("noteId", ready.noteId); put("originalPath", ready.originalPath); put("turned", ready.turned)
            put("draft", encodeDraft(ready.draft))
        }.toString()

        fun decodeDraft(json: String): OcrReadyDraft {
            val item = JSONObject(json)
            return OcrReadyDraft(item.getString("noteId"), item.getString("originalPath"), item.optInt("turned"),
                decodeMixedDraft(item.getJSONObject("draft")))
        }

        private fun rect(bounds: OcrRect) = JSONArray().apply {
            put(bounds.left.toDouble()); put(bounds.top.toDouble()); put(bounds.right.toDouble()); put(bounds.bottom.toDouble())
        }
        private fun rect(array: JSONArray) = OcrRect(array.getDouble(0).toFloat(), array.getDouble(1).toFloat(),
            array.getDouble(2).toFloat(), array.getDouble(3).toFloat())
        private fun JSONObject.optText(name: String): String? = if (has(name) && !isNull(name)) getString(name) else null

        fun encodeDraft(draft: MixedOcrDraft): JSONObject = JSONObject().apply {
            put("pageId", draft.pageId); put("sourcePath", draft.sourcePath)
            put("sourceWidth", draft.sourceWidth); put("sourceHeight", draft.sourceHeight)
            put("formulas", JSONArray().apply {
                draft.formulas.forEach { f -> put(JSONObject().apply {
                    put("id", f.id); put("bounds", rect(f.bounds)); put("inline", f.inline); put("score", f.score.toDouble())
                    f.latex?.let { put("latex", it) }; f.error?.let { put("error", it) }
                    put("keepAsImage", f.keepAsImage); put("kind", f.kind)
                }) }
            })
            put("textLines", JSONArray().apply {
                draft.textLines.forEach { line -> put(JSONObject().apply {
                    put("id", line.id); put("bounds", rect(line.bounds)); put("text", line.text); put("confidence", line.confidence.toDouble())
                }) }
            })
            put("warnings", JSONArray(draft.warnings))
            put("layout", JSONArray().apply {
                draft.layout.forEach { block -> put(JSONObject().apply {
                    put("label", block.label); put("bounds", rect(block.bounds)); put("order", block.order); put("score", block.score.toDouble())
                }) }
            })
        }

        fun decodeMixedDraft(item: JSONObject): MixedOcrDraft {
            val formulas = item.optJSONArray("formulas") ?: JSONArray()
            val lines = item.optJSONArray("textLines") ?: JSONArray()
            val warnings = item.optJSONArray("warnings") ?: JSONArray()
            val layout = item.optJSONArray("layout") ?: JSONArray()
            return MixedOcrDraft(
                pageId = item.getString("pageId"), sourcePath = item.getString("sourcePath"),
                sourceWidth = item.getInt("sourceWidth"), sourceHeight = item.getInt("sourceHeight"),
                formulas = (0 until formulas.length()).map { index ->
                    val f = formulas.getJSONObject(index)
                    FormulaRegion(f.getString("id"), rect(f.getJSONArray("bounds")), f.optBoolean("inline"),
                        f.optDouble("score", 1.0).toFloat(), f.optText("latex"), f.optText("error"), f.optBoolean("keepAsImage"),
                        f.optString("kind", FormulaRegion.EQUATION))
                },
                textLines = (0 until lines.length()).map { index ->
                    val line = lines.getJSONObject(index)
                    MixedTextLine(line.getString("id"), rect(line.getJSONArray("bounds")), line.getString("text"),
                        line.optDouble("confidence", 1.0).toFloat())
                },
                warnings = (0 until warnings.length()).map { warnings.getString(it) },
                layout = (0 until layout.length()).map { index ->
                    val block = layout.getJSONObject(index)
                    LayoutBlock(block.getString("label"), rect(block.getJSONArray("bounds")), block.getInt("order"),
                        block.optDouble("score", 1.0).toFloat())
                },
            )
        }
    }
}
