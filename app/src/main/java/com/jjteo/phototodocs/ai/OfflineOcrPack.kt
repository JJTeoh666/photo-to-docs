package com.jjteo.phototodocs.ai

import android.content.Context
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One pack as the UI sees it: what is on disk plus the state of its background download. */
data class OcrPackStatus(
    val id: String,
    val label: String,
    val totalBytes: Long,
    val presentBytes: Long = 0,
    val missingBytes: Long = totalBytes,
    val installed: Boolean = false,
    /** A page can be read now, perhaps with the original formula decoder or without page orientation. */
    val usable: Boolean = false,
    /** The download is running. */
    val downloading: Boolean = false,
    /** The download is waiting: for a network connection, or to retry after a dropped connection. */
    val queued: Boolean = false,
    val message: String? = null,
    /** Ids of the pack files still missing. */
    val missing: Set<String> = emptySet(),
) {
    val active: Boolean get() = downloading || queued
    /** Usable already, but some files of the current pack are missing (orientation, the faster formula decoder). */
    val updateAvailable: Boolean get() = usable && !installed
}

data class OfflineOcrStatus(
    val core: OcrPackStatus = OcrPackStatus(OfflineOcrManifest.CORE, "Offline OCR", 0),
    val layout: OcrPackStatus = OcrPackStatus(OfflineOcrManifest.LAYOUT, "Page layout", 0),
    /** The Settings switch; off by default even when the layout pack is installed (plan.md §10 decision (b)). */
    val layoutEnabled: Boolean = false,
    /** Read new pages after Scan by themselves (plan.md §10 #5: on by default once the pack is installed). */
    val autoAfterScan: Boolean = true,
    /** Below the 4 GB device floor (§10 #4): no warm session pool and no layout model. */
    val belowRamFloor: Boolean = false,
    /** Legacy files have been moved into the pack (or there were none); until then nothing is shown as missing. */
    val ready: Boolean = false,
) {
    val layoutActive: Boolean get() = layoutEnabled && layout.installed && !belowRamFloor
}

/** Resolves and checks the files of the installed offline OCR packs. */
class OfflineOcrFiles(context: Context, val manifest: OfflineOcrManifest = OfflineOcrManifest.bundled) {
    val filesDirectory: File = context.applicationContext.filesDir

    init { VerifiedModelFiles.persistIn(File(context.applicationContext.noBackupFilesDir, VERIFIED_MODELS_FILE)) }

    fun spec(id: String): LocalModelSpec = manifest.spec(id)
    fun file(id: String): File = manifest.file(filesDirectory, id)
    fun installed(id: String): Boolean = OfflineOcrDisk.complete(manifest, filesDirectory, id)
    fun pack(packId: String): OcrPackDisk = OfflineOcrDisk.state(manifest, filesDirectory, packId)

    /** Hash-checks [ids] (remembered across restarts, so normally instant). */
    fun verify(ids: List<String>, checkActive: () -> Unit = {}) {
        for (id in ids) VerifiedModelFiles.verify(spec(id), file(id), checkActive)
    }

    companion object {
        /** Files [MixedOcr] reads on every page. */
        val PAGE_MODELS = listOf("mixed-text-detector", "mixed-text-recognizer", "mixed-text-config", "mixed-formula-detector")
        private val migration = Mutex()
        @Volatile private var migrated = false

        /** Moves files of earlier app versions into the pack once per process ([OfflineOcrMigration]). */
        suspend fun migrateOnce(context: Context) = withContext(Dispatchers.IO) {
            migration.withLock {
                if (migrated) return@withLock
                val files = OfflineOcrFiles(context)
                val result = OfflineOcrMigration.run(files.manifest, files.filesDirectory,
                    onMoved = { from, to -> VerifiedModelFiles.moved(from, to) }, onRemoved = { VerifiedModelFiles.forget(it) })
                if (result.moved.isNotEmpty() || result.removed.isNotEmpty()) {
                    android.util.Log.i("PhotoToDocsOcr", "Offline OCR migration: moved ${result.moved}, removed ${result.removed}")
                }
                migrated = true
            }
        }
    }
}

/** The user's offline OCR choices, kept on this phone. */
class OcrPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("offline-ocr", Context.MODE_PRIVATE)
    var layoutEnabled: Boolean
        get() = preferences.getBoolean("layout-enabled", false)
        set(value) { preferences.edit { putBoolean("layout-enabled", value) } }
    var autoAfterScan: Boolean
        get() = preferences.getBoolean("auto-after-scan", true)
        set(value) { preferences.edit { putBoolean("auto-after-scan", value) } }
    /** The last transcription mode chosen for the primary Transcribe button ([TranscribeMode] name). */
    var lastMode: String?
        get() = preferences.getString("last-mode", null)
        set(value) { preferences.edit { putString("last-mode", value) } }
    /** Whether the app already asked for notification permission after the first offline transcription. */
    var notificationsAsked: Boolean
        get() = preferences.getBoolean("notifications-asked", false)
        set(value) { preferences.edit { putBoolean("notifications-asked", value) } }
    /** Whether the one-time Honor/Huawei background-reading settings hint was dismissed or opened. */
    var backgroundHintDismissed: Boolean
        get() = preferences.getBoolean("background-hint-dismissed", false)
        set(value) { preferences.edit { putBoolean("background-hint-dismissed", value) } }
}

/**
 * The offline OCR packs: one required "Offline OCR" pack and the optional page-layout pack, defined by the bundled
 * manifest (plan.md Phase 3a). Downloads run in WorkManager with a network constraint, so they continue in the
 * background and resume after a dropped connection or a restart.
 */
class OfflineOcrPack(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    val files = OfflineOcrFiles(app)
    val manifest: OfflineOcrManifest get() = files.manifest
    private val preferences = OcrPreferences(app)
    private val work = WorkManager.getInstance(app)
    private val belowFloor = ocrBelowRamFloor(app)
    /** Packs whose download was started or observed while this object was alive (to report how it ended). */
    private val watched = mutableSetOf<String>()
    private val mutableState = MutableStateFlow(OfflineOcrStatus(
        core = disk(OfflineOcrManifest.CORE, ready = false), layout = disk(OfflineOcrManifest.LAYOUT, ready = false),
        layoutEnabled = preferences.layoutEnabled, autoAfterScan = preferences.autoAfterScan, belowRamFloor = belowFloor))
    val state: StateFlow<OfflineOcrStatus> = mutableState.asStateFlow()

    init {
        scope.launch {
            runCatching { OfflineOcrFiles.migrateOnce(app) }.onFailure { android.util.Log.w("PhotoToDocsOcr", "Offline OCR migration failed", it) }
            refresh()
            // Read any active WorkManager download before marking ready, so waiting OCR pages are not dropped on restart.
            for (pack in listOf(OfflineOcrManifest.CORE, OfflineOcrManifest.LAYOUT)) {
                runCatching {
                    val info = withContext(Dispatchers.IO) { work.getWorkInfosForUniqueWork(OfflineOcrWorker.uniqueName(pack)).get().firstOrNull() }
                    if (info != null && !info.state.isFinished) observe(pack, info)
                }
            }
            mutableState.update { it.copy(ready = true) }
            for (pack in listOf(OfflineOcrManifest.CORE, OfflineOcrManifest.LAYOUT)) scope.launch {
                work.getWorkInfosForUniqueWorkFlow(OfflineOcrWorker.uniqueName(pack)).collect { infos -> observe(pack, infos.firstOrNull()) }
            }
        }
    }

    private fun disk(packId: String, ready: Boolean = true, message: String? = null): OcrPackStatus {
        val pack = manifest.pack(packId)
        val disk = files.pack(packId)
        // Before migration a v1.7.0 install looks empty; show nothing missing until the files are in place.
        return OcrPackStatus(packId, pack.label, disk.totalBytes, disk.presentBytes, if (ready) disk.missingBytes else 0,
            disk.installed, disk.usable, message = message, missing = disk.missing)
    }

    private fun current(packId: String) = if (packId == OfflineOcrManifest.CORE) state.value.core else state.value.layout
    private fun put(packId: String, status: OcrPackStatus) = mutableState.update {
        if (packId == OfflineOcrManifest.CORE) it.copy(core = status) else it.copy(layout = status)
    }

    /** Re-reads the files on disk, keeping the download state. */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        for (pack in listOf(OfflineOcrManifest.CORE, OfflineOcrManifest.LAYOUT)) {
            val now = current(pack)
            put(pack, disk(pack, message = now.message).copy(downloading = now.downloading, queued = now.queued))
        }
    }

    private suspend fun observe(packId: String, info: WorkInfo?) {
        val pending = info != null && !info.state.isFinished
        if (pending) watched += packId
        val seen = packId in watched
        val base = withContext(Dispatchers.IO) { disk(packId, ready = state.value.ready || !pending) }
        val status = when (info?.state) {
            WorkInfo.State.RUNNING -> {
                val done = info.progress.getLong(OfflineOcrWorker.DONE, base.presentBytes)
                base.copy(downloading = true, presentBytes = done.coerceAtMost(base.totalBytes),
                    message = info.progress.getString(OfflineOcrWorker.LABEL) ?: "Downloading ${base.label}…")
            }
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> base.copy(queued = true,
                message = if (info.runAttemptCount > 0) "Connection lost. The download resumes when the phone is online."
                    else "Waiting for a network connection…")
            WorkInfo.State.SUCCEEDED -> base.copy(message = if (seen) "${base.label} is ready on this phone." else null)
            WorkInfo.State.FAILED -> base.copy(message = if (seen) info.outputData.getString(OfflineOcrWorker.ERROR)
                ?: "${base.label} could not be downloaded. Try again." else null)
            WorkInfo.State.CANCELLED -> base.copy(message = if (seen) "Download paused. Downloaded parts are kept and resume next time." else null)
            null -> base.copy(message = current(packId).message)
        }
        if (info?.state?.isFinished == true) watched -= packId
        put(packId, status)
    }

    /** Starts (or resumes) the background download of [packId]; nothing happens if it is already queued or running. */
    fun download(packId: String) {
        val request = OneTimeWorkRequestBuilder<OfflineOcrWorker>()
            .setInputData(workDataOf(OfflineOcrWorker.PACK to packId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
            .addTag(OfflineOcrWorker.TAG)
            .build()
        watched += packId
        put(packId, current(packId).copy(queued = true, message = "Starting download…"))
        work.enqueueUniqueWork(OfflineOcrWorker.uniqueName(packId), ExistingWorkPolicy.KEEP, request)
    }

    /** Stops the download; the `.part` files stay, so the next download resumes. */
    fun cancel(packId: String) { work.cancelUniqueWork(OfflineOcrWorker.uniqueName(packId)) }

    /** Deletes the pack's files, partial downloads included. Notes and photos are unchanged. */
    suspend fun remove(packId: String) = withContext(Dispatchers.IO) {
        work.cancelUniqueWork(OfflineOcrWorker.uniqueName(packId))
        // Let a running download notice the cancellation before its files go.
        for (attempt in 0 until 30) {
            val running = work.getWorkInfosForUniqueWork(OfflineOcrWorker.uniqueName(packId)).get().any { it.state == WorkInfo.State.RUNNING }
            if (!running) break
            delay(100)
        }
        OcrSessions.evictAll()
        val entries = manifest.pack(packId).files + if (packId == OfflineOcrManifest.CORE) manifest.fallbacks else emptyList()
        for (entry in entries) {
            val file = files.file(entry.id)
            VerifiedModelFiles.forget(file)
            for (item in listOf(file, File(file.parentFile, "${file.name}.part"))) {
                if (item.exists() && !item.delete()) throw IOException("Could not remove ${entry.spec.label}. Please retry.")
            }
            file.parentFile?.takeIf { it.isDirectory && it.list().isNullOrEmpty() }?.delete()
        }
        File(files.filesDirectory, manifest.folder).takeIf { it.isDirectory && it.list().isNullOrEmpty() }?.delete()
        watched -= packId
        put(packId, disk(packId, message = "${manifest.pack(packId).label} removed. Your notes and photos are unchanged."))
    }

    fun setLayoutEnabled(enabled: Boolean) { preferences.layoutEnabled = enabled; mutableState.update { it.copy(layoutEnabled = enabled) } }
    fun setAutoAfterScan(enabled: Boolean) { preferences.autoAfterScan = enabled; mutableState.update { it.copy(autoAfterScan = enabled) } }
}

/** Below the 4 GB device floor (plan.md §10 #4), judged from the phone's total memory. */
internal fun ocrBelowRamFloor(context: Context): Boolean {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
    val info = android.app.ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
    return ocrBelowRamFloor(info.totalMem, manager.isLowRamDevice)
}

/**
 * Honor (MagicOS) and Huawei (EMUI) freeze apps within seconds when the screen locks on battery, even with a
 * foreground service, unless the user turns off "Manage automatically" under Launch settings and keeps "Run in background" on (plan.md Phase 3b).
 */
internal fun needsBackgroundLaunchHint(
    manufacturer: String? = android.os.Build.MANUFACTURER,
    brand: String? = android.os.Build.BRAND,
): Boolean = listOfNotNull(manufacturer, brand).any {
    val value = it.trim()
    value.equals("honor", ignoreCase = true) || value.equals("huawei", ignoreCase = true)
}
