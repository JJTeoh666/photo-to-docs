package com.jjteo.phototodocs.updates

import android.app.DownloadManager
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.MainActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AppUpdatesTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private class Transfers(private val bytes: ByteArray) : UpdateTransfers {
        var enqueues = 0
        var removed = 0
        var row = UpdateTransfer(DownloadManager.STATUS_RUNNING)
        override fun enqueue(release: LatestRelease, destination: File): Long { enqueues++; destination.writeBytes(bytes); return enqueues.toLong() }
        override fun query(id: Long) = row
        override fun remove(id: Long) { removed++ }
    }
    private suspend fun waitFor(predicate: () -> Boolean) { withTimeout(15_000) { while (!predicate()) delay(25) } }
    private fun release(size: Long) = LatestRelease("v1.7.1", AppVersion(1, 7, 1), "https://github.com/JJTeoh666/photo-to-docs/releases/tag/v1.7.1",
        ReleaseAsset("PhotoToDocs-debug.apk", "https://github.com/JJTeoh666/photo-to-docs/releases/download/v1.7.1/PhotoToDocs-debug.apk", size),
        ReleaseAsset("SHA256SUMS.txt", "https://github.com/JJTeoh666/photo-to-docs/releases/download/v1.7.1/SHA256SUMS.txt", 179))

    private class Storage(base: Context) : ContextWrapper(base) {
        val id = UUID.randomUUID().toString()
        val root = File(base.cacheDir, "update-test-$id").apply { mkdirs() }
        private val privateRoot = File(base.filesDir, "updates/test-$id").apply { mkdirs() }
        override fun getFilesDir() = privateRoot
        override fun getExternalFilesDir(type: String?) = File(root, "external/${type.orEmpty()}").apply { mkdirs() }
        fun cleanup() {
            check(root.canonicalPath.startsWith(baseContext.cacheDir.canonicalPath + File.separator)); root.deleteRecursively()
            check(privateRoot.canonicalPath.startsWith(File(baseContext.filesDir, "updates").canonicalPath + File.separator)); privateRoot.deleteRecursively()
        }
    }

    @Test fun resumesTheSameDownloadAfterRecreationAndCancellationRemovesIt() = runBlocking {
        val storage = Storage(compose.activity.applicationContext)
        val bytes = "synthetic download".toByteArray()
        val file = File(storage.root, "checksum").apply { writeBytes(bytes) }
        val hash = UpdateValidation.hash(file)
        val transfers = Transfers(bytes)
        var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        fun controller(owner: CoroutineScope) = AppUpdates(storage, owner, transfers, { release(bytes.size.toLong()) to true }, { hash },
            { _, staging, ready, expected ->
                assertEquals(expected, UpdateValidation.hash(staging)); ready.parentFile!!.mkdirs(); staging.copyTo(ready, true)
            }, "update-test-${storage.id}")
        try {
            var updater = controller(scope)
            withContext(Dispatchers.Main) { updater.check() }
            waitFor { updater.state.value.status == UpdateStatus.AVAILABLE }
            withContext(Dispatchers.Main) { updater.foreground(compose.activity); updater.download(); updater.download() }
            waitFor { transfers.enqueues == 1 && updater.state.value.downloadPhase == DownloadPhase.DOWNLOADING }
            transfers.row = UpdateTransfer(DownloadManager.STATUS_RUNNING, 5)
            waitFor { updater.state.value.downloadedBytes == 5L }
            withContext(Dispatchers.Main) { updater.background(); scope.cancel() }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            updater = controller(scope)
            transfers.row = UpdateTransfer(DownloadManager.STATUS_SUCCESSFUL, bytes.size.toLong())
            withContext(Dispatchers.Main) { updater.foreground(compose.activity) }
            waitFor { updater.state.value.downloadPhase == DownloadPhase.READY }
            assertEquals(1, transfers.enqueues)
            withContext(Dispatchers.Main) { updater.cancel() }
            assertEquals(DownloadPhase.NONE, updater.state.value.downloadPhase)
            assertTrue(transfers.removed >= 1)
            assertFalse(File(storage.filesDir, "updates/v1.7.1.apk").exists())
        } finally { scope.cancel(); storage.getSharedPreferences("update-test-${storage.id}", Context.MODE_PRIVATE).edit().clear().commit(); storage.cleanup() }
    }

    @Test fun realApkVerificationAcceptsNewerSignerRejectsForeignAndInstallerCanBeCancelled() = runBlocking {
        for (fixture in listOf("newer.apk", "foreign.apk")) {
            val storage = Storage(compose.activity.applicationContext)
            val bytes = instrumentation.context.assets.open("updates/$fixture").use { it.readBytes() }
            val input = File(storage.root, fixture).apply { writeBytes(bytes) }
            val transfers = Transfers(bytes).apply { row = UpdateTransfer(DownloadManager.STATUS_SUCCESSFUL, bytes.size.toLong()) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            var permissionAllowed = false
            val updater = AppUpdates(storage, scope, transfers, { release(bytes.size.toLong()) to true }, { UpdateValidation.hash(input) },
                preferencesName = "update-test-${storage.id}", canInstall = { permissionAllowed })
            val captured = AtomicReference<Intent?>()
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action == Intent.ACTION_VIEW && intent.type == AppUpdates.APK_MIME) {
                        captured.set(intent); return Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
                    }
                    if (intent.action == android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES) {
                        captured.set(intent); return Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
                    }
                    return null
                }
            }
            try {
                withContext(Dispatchers.Main) { updater.check() }
                waitFor { updater.state.value.status == UpdateStatus.AVAILABLE }
                withContext(Dispatchers.Main) { updater.foreground(compose.activity); updater.download() }
                waitFor { updater.state.value.downloadPhase in setOf(DownloadPhase.READY, DownloadPhase.ERROR) }
                if (fixture == "foreign.apk") {
                    assertEquals(DownloadPhase.ERROR, updater.state.value.downloadPhase)
                    assertTrue(updater.state.value.message.orEmpty().contains("signature"))
                } else {
                    assertEquals(DownloadPhase.READY, updater.state.value.downloadPhase)
                    instrumentation.addMonitor(monitor)
                    withContext(Dispatchers.Main) { updater.install(compose.activity) }
                    waitFor { captured.get() != null }
                    assertEquals(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, captured.get()!!.action)
                    withContext(Dispatchers.Main) { updater.foreground(compose.activity) }
                    assertTrue(updater.state.value.message.orEmpty().contains("Allow PhotoToDocs"))
                    captured.set(null)
                    // A real permission change can kill the process: persist and recover this action.
                    withContext(Dispatchers.Main) { updater.install(compose.activity) }
                    waitFor { captured.get()?.action == android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES }
                    withContext(Dispatchers.Main) { updater.background() }
                    captured.set(null)
                    permissionAllowed = true
                    val recovered = AppUpdates(storage, scope, transfers, preferencesName = "update-test-${storage.id}", canInstall = { permissionAllowed })
                    withContext(Dispatchers.Main) { recovered.foreground(compose.activity) }
                    waitFor { captured.get()?.action == Intent.ACTION_VIEW }
                    val intent = captured.get()!!
                    assertEquals("content", intent.data!!.scheme)
                    assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                    assertEquals(DownloadPhase.READY, updater.state.value.downloadPhase)
                    withContext(Dispatchers.Main) { recovered.cancel() }
                }
                withContext(Dispatchers.Main) { updater.cancel() }
            } finally { instrumentation.removeMonitor(monitor); scope.cancel(); storage.getSharedPreferences("update-test-${storage.id}", Context.MODE_PRIVATE).edit().clear().commit(); storage.cleanup() }
        }
    }

    @Test fun failedTransferCanRetryWithoutDuplicatingAnActiveDownload() = runBlocking {
        val storage = Storage(compose.activity.applicationContext)
        val transfers = Transfers(byteArrayOf(1))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val updater = AppUpdates(storage, scope, transfers, { release(1) to true }, { "0".repeat(64) }, preferencesName = "update-test-${storage.id}")
        try {
            withContext(Dispatchers.Main) { updater.check() }
            waitFor { updater.state.value.status == UpdateStatus.AVAILABLE }
            withContext(Dispatchers.Main) { updater.foreground(compose.activity); updater.download() }
            waitFor { transfers.enqueues == 1 }
            transfers.row = UpdateTransfer(DownloadManager.STATUS_FAILED, reason = DownloadManager.ERROR_INSUFFICIENT_SPACE)
            waitFor { updater.state.value.downloadPhase == DownloadPhase.ERROR }
            assertTrue(updater.state.value.message.orEmpty().contains("storage"))
            transfers.row = UpdateTransfer(DownloadManager.STATUS_RUNNING)
            withContext(Dispatchers.Main) { updater.download() }
            waitFor { transfers.enqueues == 2 && updater.state.value.downloadPhase == DownloadPhase.DOWNLOADING }
            transfers.row = UpdateTransfer(DownloadManager.STATUS_SUCCESSFUL, 1)
            waitFor { updater.state.value.downloadPhase == DownloadPhase.ERROR }
            assertTrue(updater.state.value.message.orEmpty().contains("checksum"))
            withContext(Dispatchers.Main) { updater.cancel() }
        } finally { scope.cancel(); storage.getSharedPreferences("update-test-${storage.id}", Context.MODE_PRIVATE).edit().clear().commit(); storage.cleanup() }
    }
}
