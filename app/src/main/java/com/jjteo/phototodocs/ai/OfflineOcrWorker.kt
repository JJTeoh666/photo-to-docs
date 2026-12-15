package com.jjteo.phototodocs.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.PhotoToDocsApplication
import com.jjteo.phototodocs.R
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/**
 * Downloads one offline OCR pack in the background (plan.md Phase 3, item 3). WorkManager starts it only with a network
 * connection and retries it with back-off after a dropped connection; every retry resumes the `.part` files with a
 * `Range` request. Progress is shown in a notification (a foreground notification while the app may start one) and
 * reported to the app through [setProgress].
 *
 * Files are fetched only from the repositories and commits pinned in the bundled manifest — Hugging Face, never this
 * app's GitHub releases, whose `/releases/latest` the in-app updater reads.
 */
class OfflineOcrWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val packId = inputData.getString(PACK) ?: OfflineOcrManifest.CORE
    private val pack = OfflineOcrManifest.bundled.pack(packId)

    override suspend fun doWork(): Result {
        OfflineOcrFiles.migrateOnce(applicationContext)
        // Allowed while the app is in front (the user just tapped Download); a later retry in the background may not
        // start a foreground service, so it continues with an ordinary notification.
        runCatching { setForeground(foregroundInfo(0, pack.totalBytes, "Starting download…")) }
        val files = OfflineOcrFiles(applicationContext)
        val http = OkHttpRange()
        val job = currentCoroutineContext()[Job]
        val stop = job?.invokeOnCompletion { http.cancel() }
        var lastReport = 0L
        return try {
            OfflineOcrDownloader(files.manifest, files.filesDirectory, http, { StatFs(it.path).availableBytes })
                .download(packId) { done, total, label ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReport >= 500 || done >= total) {
                        lastReport = now
                        setProgressAsync(workDataOf(DONE to done, TOTAL to total, LABEL to label))
                        notify(foregroundInfo(done, total, label))
                    }
                }
            OcrSessions.evictAll()
            // The original formula decoder is obsolete once the KV-cache decoder is in place.
            runCatching { OfflineOcrMigration.run(files.manifest, files.filesDirectory,
                onMoved = { from, to -> VerifiedModelFiles.moved(from, to) }, onRemoved = { VerifiedModelFiles.forget(it) }) }
            if (packId == OfflineOcrManifest.CORE && files.pack(OfflineOcrManifest.CORE).usable) {
                runCatching { (applicationContext as? PhotoToDocsApplication)?.ocr?.releaseWaiting() }
            }
            cancelNotification()
            Result.success()
        } catch (cancel: CancellationException) {
            cancelNotification(); throw cancel
        } catch (failure: OcrDownloadException) {
            cancelNotification()
            if (failure.retry && runAttemptCount < MAX_ATTEMPTS) Result.retry()
            else Result.failure(workDataOf(ERROR to (failure.message ?: "${pack.label} could not be downloaded.")))
        } catch (failure: Exception) {
            cancelNotification()
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry()
            else Result.failure(workDataOf(ERROR to (failure.message ?: "${pack.label} could not be downloaded.")))
        } finally {
            stop?.dispose()
            http.shutdown()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, pack.totalBytes, "Starting download…")

    private fun foregroundInfo(done: Long, total: Long, label: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Model downloads", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Progress of offline recognition model downloads" })
        }
        val open = PendingIntent.getActivity(applicationContext, 0,
            Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Setting up ${pack.label.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }}")
            .setContentText(String.format(Locale.US, "%s · %.0f of %.0f MB", label.removeSuffix("…"), done / 1e6, total / 1e6))
            .setProgress(100, percent, total <= 0)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(open)
            .addAction(0, "Pause", androidx.work.WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        val notificationId = NOTIFICATION_BASE + if (packId == OfflineOcrManifest.CORE) 0 else 1
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else ForegroundInfo(notificationId, notification)
    }

    private fun notify(info: ForegroundInfo) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(applicationContext, android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            (applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(info.notificationId, info.notification)
        }
    }

    private fun cancelNotification() {
        runCatching {
            (applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_BASE + if (packId == OfflineOcrManifest.CORE) 0 else 1)
        }
    }

    companion object {
        const val PACK = "pack"
        const val DONE = "done"
        const val TOTAL = "total"
        const val LABEL = "label"
        const val ERROR = "error"
        const val TAG = "offline-ocr-download"
        const val CHANNEL = "model-downloads"
        private const val NOTIFICATION_BASE = 4100
        /** About an hour of back-off in total before the download is reported as failed. */
        private const val MAX_ATTEMPTS = 8
        fun uniqueName(packId: String) = "offline-ocr-$packId"
    }
}
