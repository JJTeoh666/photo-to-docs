package com.jjteo.phototodocs.ai

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.jjteo.phototodocs.data.PhotoFiles
import com.jjteo.phototodocs.data.PhotoPage
import com.jjteo.phototodocs.mixedPartialDraft
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the offline OCR queue is doing, for the app's banner and review and for the service notification. */
data class OcrQueueState(
    val loaded: Boolean = false,
    val jobs: List<OcrJob> = emptyList(),
    /** The page being read now, and its current step. */
    val reading: OcrJob? = null,
    val stage: String = "",
    /** Pages read since the queue last ran empty, for "page i of n". */
    val readInRun: Int = 0,
) {
    val queued: Int get() = jobs.count { it.state == OcrJobState.QUEUED }
    val waiting: Int get() = jobs.count { it.state == OcrJobState.WAITING }
    val ready: Int get() = jobs.count { it.state == OcrJobState.READY }
    /** Pages still to read in this run, the one being read included. */
    val runTotal: Int get() = readInRun + queued
}

/**
 * The offline OCR queue (plan.md Phase 3b), shared by the whole app process: the screen, [OcrService] and
 * [OcrResumeWorker] all use this one object, its OCR engine and its sessions.
 *
 * - The user's pages are read in [OcrService], a foreground service started directly from the tap or the Scan result
 *   while the app is in front ([start]); it keeps reading when the app goes to the background.
 * - Each finished page is saved as a JSON draft ([OcrQueueStore]) and waits for review, so the note stays editable while
 *   pages are read and nothing read is lost when the app is killed.
 * - After process death or a service time limit, the queue is resumed on the next app start, or by [OcrResumeWorker]
 *   (WorkManager, not foreground, one page per run). A foreground service is never started from the background.
 * - Cancelling (user, notification, time limit, WorkManager stop) terminates the running ONNX Runtime call at once
 *   through [MixedOcr.cancel], which calls `RunOptions.setTerminate(true)`.
 */
class OcrQueue(context: Context, private val isVisible: () -> Boolean) {
    private val app = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pack = OfflineOcrPack(app, scope)
    private val formulaOcr = FormulaOcr(app)
    /** The page OCR engine; also used by the review's "Update recognition", one page at a time. */
    val mixedOcr = MixedOcr(app, formulaOcr, pack.files) { pack.state.value.layoutActive }
    private val store = OcrQueueStore(File(app.filesDir, "ocr-queue"))
    private val diagnosticsFile = File(app.filesDir, "ocr-last-run.txt")
    private val lock = Mutex()
    private val running = Mutex()
    private val loaded = CompletableDeferred<Unit>()
    private val mutableState = MutableStateFlow(OcrQueueState())
    val state: StateFlow<OcrQueueState> = mutableState.asStateFlow()
    private val mutableDiagnostics = MutableStateFlow<String?>(null)
    /** Stage timings of the last page read, for Settings. */
    val diagnostics: StateFlow<String?> = mutableDiagnostics.asStateFlow()
    /** Called before each page, e.g. to release the local AI model's memory; set by the screen while it exists. */
    @Volatile var beforePage: (suspend () -> Unit)? = null
    /** True while [OcrService] is running pages in this process. */
    @Volatile var serviceActive = false
        internal set

    init {
        scope.launch(Dispatchers.IO) {
            val jobs = runCatching { store.load() }.getOrElse { emptyList() }
            runCatching { store.cleanDrafts(jobs) }
            mutableState.update { it.copy(loaded = true, jobs = jobs) }
            loaded.complete(Unit)
            // In front: the service starts now. Otherwise WorkManager resumes shortly, unless the app comes to the front
            // first (onForeground); in a process WorkManager started for that, this changes nothing.
            if (jobs.any { it.state == OcrJobState.QUEUED }) { if (isVisible()) start(true) else scheduleResume(delayMinutes = 1) }
        }
        scope.launch {
            // Pages that waited for the pack download (also after the app was killed) are read once it is installed.
            pack.state.collect { status ->
                if (!status.ready || !status.core.usable) return@collect
                releaseWaiting()
            }
        }
    }

    suspend fun awaitLoaded() = loaded.await()

    /** Adds pages of [noteId] to the queue. With [waitForPack] they wait for the pack download; otherwise call [start]. */
    suspend fun enqueue(noteId: String, pages: List<PhotoPage>, waitForPack: Boolean) {
        loaded.await()
        change { OcrQueueRules.enqueue(it, noteId, pages.map { page -> page.id to page.path }, waitForPack, System.currentTimeMillis()) }
    }

    /**
     * Starts reading queued pages. While the app is in front ([fromForeground]) this starts [OcrService], which is
     * allowed then; otherwise, or if the system refuses, the pages are left to [OcrResumeWorker] or the next app start.
     */
    fun start(fromForeground: Boolean) {
        if (state.value.queued == 0) return
        if (fromForeground) {
            try {
                ContextCompat.startForegroundService(app, Intent(app, OcrService::class.java))
                return
            } catch (refused: Exception) {
                // ForegroundServiceStartNotAllowedException (Android 12+) or a background start restriction.
                android.util.Log.w("PhotoToDocsOcr", "Offline reading service not allowed now; deferring", refused)
            }
        }
        scheduleResume()
    }

    /** Releases pages waiting for the core offline pack once it is usable, starting reading or scheduling resume. */
    suspend fun releaseWaiting() {
        loaded.await()
        if (state.value.waiting == 0) return
        change { OcrQueueRules.releaseWaiting(it) }
        start(isVisible())
    }

    /** Called when the app comes to the front: clears any "ready" notification and resumes pages left by a kill or limit. */
    fun onForeground() {
        OcrService.clearDone(app)
        scope.launch { loaded.await(); if (!serviceActive) start(true) }
    }

    /** Stops reading: queued pages are dropped, the page being read is stopped at once; read pages stay for review. */
    fun cancelAll() {
        // Saved first, so the reading loop cannot pick the stopped page up again.
        scope.launch { change { OcrQueueRules.cancel(it) }; mixedOcr.cancel() }
        cancelResume()
    }

    /** The pack download stopped: pages waiting for it are dropped (the screen asks again). */
    suspend fun dropWaiting(noteId: String? = null) = change { OcrQueueRules.dropWaiting(it, noteId) }

    /** The review of [pageId] is finished (accepted or skipped); with [discardPhoto] its unused upright copy is deleted. */
    suspend fun finishReview(pageId: String, discardPhoto: Boolean) {
        val ready = withContext(Dispatchers.IO) { store.readDraft(pageId) }
        change { OcrQueueRules.remove(it, pageId) }
        withContext(Dispatchers.IO) {
            if (discardPhoto && ready != null && ready.draft.sourcePath != ready.originalPath) File(ready.draft.sourcePath).delete()
            store.deleteDraft(pageId)
        }
    }

    /** A photo was removed from its note. */
    suspend fun forgetPage(pageId: String) {
        if (state.value.reading?.pageId == pageId) mixedOcr.cancel()
        finishReview(pageId, discardPhoto = true)
    }

    /** A note was deleted: its pages and drafts go too. */
    suspend fun forgetNote(noteId: String) {
        val pages = state.value.jobs.filter { it.noteId == noteId }.map { it.pageId }
        if (state.value.reading?.noteId == noteId) mixedOcr.cancel()
        for (page in pages) finishReview(page, discardPhoto = true)
    }

    suspend fun readDraft(pageId: String): OcrReadyDraft? = withContext(Dispatchers.IO) { store.readDraft(pageId) }

    /**
     * Reads queued pages until none is left ([OcrService]). Returns when the queue is empty; a coroutine cancel
     * (time limit, service stop) leaves the current page queued for later.
     */
    suspend fun runAll() {
        loaded.await()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!runOne()) break
        }
    }

    /** Reads the next queued page ([OcrResumeWorker] reads one per run). Returns false when nothing was queued. */
    suspend fun runOne(): Boolean = running.withLock {
        loaded.await()
        val next = OcrQueueRules.next(state.value.jobs) ?: run { mutableState.update { it.copy(readInRun = 0) }; return false }
        change { OcrQueueRules.begin(it, next.pageId) }
        val job = state.value.jobs.firstOrNull { it.pageId == next.pageId }
        if (job == null || job.state != OcrJobState.QUEUED) return true
        read(job)
        true
    }

    private suspend fun read(job: OcrJob) {
        mutableState.update { it.copy(reading = job, stage = "Preparing page…") }
        var upright: File? = null
        val trace = OcrTrace("Text + formulas · offline")
        try {
            runCatching { beforePage?.invoke() }.onFailure { if (it is CancellationException) throw it }
            val photo = File(job.sourcePath)
            if (!photo.isFile) { change { OcrQueueRules.failed(it, job.pageId, "The photo of this page is no longer available.") }; return }
            var target = photo
            var turned = 0
            if (pack.files.installed("page-orientation")) {
                stage("Checking page orientation…")
                val turn = try { mixedOcr.uprightTurn(photo, trace) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { 0 }
                currentCoroutineContext().ensureActive()
                if (turn != 0) {
                    trace.note("turned", "$turn° clockwise")
                    // An upright copy; the note's photo is replaced only when this page's transcription is accepted.
                    val rotated = withContext(Dispatchers.IO) { trace.span("orient.rotate") { PhotoFiles.rotate(PhotoPage(job.pageId, job.sourcePath), turn) } }
                    upright = File(rotated.path); target = upright; turned = turn
                }
            }
            if (state.value.jobs.none { it.pageId == job.pageId && it.state == OcrJobState.QUEUED }) { upright?.delete(); upright = null; return }
            var partial: MixedOcrDraft? = null
            val read = try {
                mixedOcr.transcribe(job.pageId, target, onProgress = ::stage, onDraft = { partial = it }, trace = trace)
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                // A page that stopped after reading something stays reviewable instead of lost.
                mixedPartialDraft(partial, failure.message) ?: run {
                    change { OcrQueueRules.failed(it, job.pageId, failure.message ?: "This page could not be read offline.") }
                    upright?.delete(); upright = null
                    return
                }
            }
            currentCoroutineContext().ensureActive()
            val result = if (turned == 0) read else read.copy(warnings = listOf("The photo was turned $turned° clockwise to make it upright before reading. Use Rotate in Photos if that was wrong.") + read.warnings)
            withContext(NonCancellable + Dispatchers.IO) {
                store.writeDraft(job.pageId, OcrReadyDraft(job.noteId, job.sourcePath, turned, result))
            }
            upright = null
            val stillQueued = state.value.jobs.any { it.pageId == job.pageId && it.state == OcrJobState.QUEUED }
            if (stillQueued) {
                change { OcrQueueRules.ready(it, job.pageId) }
                mutableState.update { it.copy(readInRun = it.readInRun + 1) }
            } else withContext(NonCancellable + Dispatchers.IO) { finishReview(job.pageId, discardPhoto = true) }
        } catch (cancel: CancellationException) {
            trace.note("result", "cancelled")
            withContext(NonCancellable) {
                upright?.delete()
                // A pause (time limit, service or WorkManager stop) or an engine stop: the page stays queued.
                change { OcrQueueRules.paused(it, job.pageId) }
            }
            // An engine-level stop that was not a coroutine cancel (cancelAll, a removed photo): carry on.
            if (currentCoroutineContext().isActive) return
            throw cancel
        } catch (failure: Throwable) {
            trace.note("result", "failed: ${failure.message ?: failure.javaClass.simpleName}")
            upright?.delete()
            val message = if (failure is OutOfMemoryError) "The phone ran out of memory reading this page. Close other apps or use a tighter crop."
                else failure.message ?: "This page could not be read offline."
            withContext(NonCancellable) { change { OcrQueueRules.failed(it, job.pageId, message) } }
        } finally {
            trace.finish()
            val text = trace.toText()
            android.util.Log.i("PhotoToDocsOcr", trace.toJson().toString())
            mutableDiagnostics.value = text
            withContext(NonCancellable + Dispatchers.IO) { runCatching { diagnosticsFile.writeText(text, Charsets.UTF_8) } }
            mutableState.update { it.copy(reading = null, stage = "") }
        }
    }

    private fun stage(label: String) = mutableState.update { it.copy(stage = label) }

    /** Applies [transform] to the jobs and saves them before anyone sees the change. */
    private suspend fun change(transform: (List<OcrJob>) -> List<OcrJob>) = lock.withLock {
        val before = state.value.jobs
        val after = transform(before)
        if (after == before) return@withLock
        withContext(NonCancellable + Dispatchers.IO) {
            try { store.save(after) } catch (e: Exception) { android.util.Log.w("PhotoToDocsOcr", "Could not save the OCR queue", e) }
        }
        mutableState.update { it.copy(jobs = after) }
    }

    /** Lets [OcrResumeWorker] read the queue later, without a foreground service. */
    fun scheduleResume(delayMinutes: Long = 0, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val request = OneTimeWorkRequestBuilder<OcrResumeWorker>()
            .apply { if (delayMinutes > 0) setInitialDelay(delayMinutes, TimeUnit.MINUTES) }
            .addTag(OcrResumeWorker.NAME)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(OcrResumeWorker.NAME, policy, request)
    }

    fun cancelResume() { WorkManager.getInstance(app).cancelUniqueWork(OcrResumeWorker.NAME) }
}
