package com.jjteo.phototodocs.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.PhotoToDocsApplication
import com.jjteo.phototodocs.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reads the user's queued pages in the app's own foreground service (plan.md Phase 3b), in the main process, so reading
 * continues when the app is in the background or the screen is locked. Started only by [OcrQueue.start] while the app
 * is in front. Types: `mediaProcessing` on Android 15+, `specialUse` on Android 14 (OCR is not a data transfer, so not
 * `dataSync`), none before. A notification shows the page and step, with Cancel.
 */
class OcrService : Service() {
    private val queue get() = (application as PhotoToDocsApplication).ocr
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runner: Job? = null
    private var updates: Job? = null
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            lastStartId = startId
            queue.cancelAll()
            // Started by the notification while not in the foreground: nothing to stop if the runner already ended.
            if (runner?.isActive != true) stopSelf(startId)
            return START_NOT_STICKY
        }
        lastStartId = startId
        clearDone(this)
        // Must come first: Android requires startForeground within a few seconds of startForegroundService.
        try { goForeground(notification(queue.state.value)) }
        catch (refused: Exception) {
            android.util.Log.w("PhotoToDocsOcr", "Offline reading could not run in the foreground", refused)
            queue.scheduleResume(); stopSelf(startId); return START_NOT_STICKY
        }
        if (updates == null) updates = scope.launch {
            queue.state.collectLatest { value ->
                show(notification(value))
                delay(400)
            }
        }
        if (runner?.isActive != true) {
            queue.serviceActive = true
            acquireWakeLock()
            // Safety net: if the process is killed, WorkManager resumes the queue later, one page per run.
            queue.scheduleResume(delayMinutes = 15)
            runner = scope.launch(Dispatchers.Default) {
                try { queue.runAll() }
                finally { scope.launch { finished() } }
            }
        }
        return START_NOT_STICKY
    }

    /** The queue ran empty (or the runner stopped): leave the foreground and stop, unless a newer start arrived. */
    private fun finished() {
        val value = queue.state.value
        if (value.queued > 0 && runner?.isCancelled != true) {
            // Pages were added after the runner's last check.
            runner = scope.launch(Dispatchers.Default) { try { queue.runAll() } finally { scope.launch { finished() } } }
            return
        }
        queue.serviceActive = false
        releaseWakeLock()
        if (value.queued == 0) queue.cancelResume()
        // Stop updating first, so a late state change cannot post the progress notification again.
        updates?.cancel(); updates = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (value.ready > 0 && !(application as PhotoToDocsApplication).visible) showDone(value.ready)
        stopSelf(lastStartId)
    }

    /** Android 15+: the daily `mediaProcessing` limit was reached. Save, stop reading at once and stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) { pauseAndStop() }
    @Deprecated("Android 14 short-service timeout; this service does not use that type")
    override fun onTimeout(startId: Int) { pauseAndStop() }

    private fun pauseAndStop() {
        // The queue is saved after every change; the page being read stays queued and resumes later.
        runner?.cancel()
        queue.mixedOcr.cancel()
        queue.serviceActive = false
        queue.scheduleResume()
        releaseWakeLock()
        updates?.cancel(); updates = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (runner?.isActive == true) {
            runner?.cancel(); queue.mixedOcr.cancel(); queue.scheduleResume()
        }
        queue.serviceActive = false
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun goForeground(notification: Notification) {
        val type = when {
            Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else -> 0
        }
        if (type == 0) { startForeground(NOTIFICATION_ID, notification); return }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            foregroundType = type
        } catch (disabled: RuntimeException) {
            // InvalidForegroundServiceTypeException (API 34+) is not referenced directly, for older devices.
            // Some Android 16 builds report mediaProcessing as disabled by policy ("Starting FGS with type none ...
            // has been prohibited"). specialUse, declared with its subtype, then describes the same on-device OCR.
            if (Build.VERSION.SDK_INT < 35) throw disabled
            android.util.Log.w("PhotoToDocsOcr", "mediaProcessing refused; using specialUse", disabled)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            foregroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        android.util.Log.i("PhotoToDocsOcr", "Offline reading service in the foreground, type 0x${Integer.toHexString(foregroundType)}")
    }
    private var foregroundType = 0

    /** Keeps the CPU running with the screen off while pages are read; released when the queue is done. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoToDocs:offline-ocr").apply {
                setReferenceCounted(false); acquire(WAKE_LIMIT_MS)
            }
    }
    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) runCatching { it.release() } }; wakeLock = null }

    private fun canNotify() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun show(notification: Notification) {
        if (!canNotify()) return
        runCatching { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification) }
    }

    private fun openApp(noteId: String?): PendingIntent = PendingIntent.getActivity(this, 1,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).apply { noteId?.let { putExtra(MainActivity.EXTRA_NOTE_ID, it) } },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(value: OcrQueueState): Notification {
        channel(this)
        val total = value.runTotal.coerceAtLeast(1)
        val index = (value.readInRun + 1).coerceAtMost(total)
        val cancel = PendingIntent.getService(this, 2, Intent(this, OcrService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_document)
            .setContentTitle(if (total > 1) "Reading page $index of $total offline" else "Reading your page offline")
            .setContentText(value.stage.removeSuffix("…").ifBlank { "Preparing" } + " · you can keep using your phone")
            .setProgress(total, index - 1, value.reading == null)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp(value.reading?.noteId))
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun showDone(ready: Int) {
        if (!canNotify()) return
        val noteId = queue.state.value.jobs.firstOrNull { it.state == OcrJobState.READY }?.noteId
        val done = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_document)
            .setContentTitle(if (ready > 1) "$ready pages are ready to review" else "Your page is ready to review")
            .setContentText("Open PhotoToDocs to check the text and add it to your note.")
            .setAutoCancel(true).setSilent(true)
            .setContentIntent(openApp(noteId))
            .build()
        runCatching { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(DONE_ID, done) }
    }

    companion object {
        const val ACTION_CANCEL = "com.jjteo.phototodocs.action.CANCEL_OCR"
        const val CHANNEL = "offline-reading"
        private const val NOTIFICATION_ID = 4200
        private const val DONE_ID = 4201
        /** Backstop for the wake lock; the queue releases it as soon as it is empty. */
        private const val WAKE_LIMIT_MS = 30 * 60_000L

        fun channel(context: Context) {
            val manager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Offline reading", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Progress of pages read on this phone" })
            }
        }

        fun clearDone(context: Context) {
            runCatching { (context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(DONE_ID) }
        }
    }
}
