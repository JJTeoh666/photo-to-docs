package com.jjteo.phototodocs.ai

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkerParameters
import com.jjteo.phototodocs.PhotoToDocsApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/**
 * Resumes an interrupted offline OCR queue (plan.md Phase 3b) after process death or a service time limit, when the
 * app is not in front: WorkManager, never a foreground service, one page per run. Each run queues the next one while
 * pages remain. If [OcrService] is already reading in this process, the run does nothing.
 */
class OcrResumeWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val queue = (applicationContext as PhotoToDocsApplication).ocr
        queue.awaitLoaded()
        if (queue.serviceActive) return Result.success()
        OfflineOcrFiles.migrateOnce(applicationContext)
        // A WorkManager stop (constraints, quota, cancel) ends the ONNX Runtime run at once, not at its next check.
        val stop = currentCoroutineContext()[Job]?.invokeOnCompletion { cause -> if (cause is CancellationException) queue.mixedOcr.cancel() }
        try {
            if (!queue.pack.files.pack(OfflineOcrManifest.CORE).usable) return Result.success()
            queue.runOne()
        } finally { stop?.dispose() }
        if (queue.state.value.queued > 0 && !queue.serviceActive) queue.scheduleResume(policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    companion object { const val NAME = "offline-ocr-resume" }
}
