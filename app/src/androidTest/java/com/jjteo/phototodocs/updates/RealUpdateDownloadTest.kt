package com.jjteo.phototodocs.updates

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.BuildConfig
import com.jjteo.phototodocs.MainActivity
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Explicit opt-in: uses Android's real service and the public release, never installs it. */
class RealUpdateDownloadTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun publicReleaseDownloadsInAndroidAndIsVerifiedWithoutInstalling() = runBlocking {
        assumeTrue("Enable with -e realUpdateDownload true", InstrumentationRegistry.getArguments().getString("realUpdateDownload") == "true")
        val base = compose.activity.applicationContext
        val id = UUID.randomUUID().toString()
        val privateRoot = File(base.filesDir, "updates/network-test-$id").apply { mkdirs() }
        val externalRoot = File(requireNotNull(base.getExternalFilesDir("updates")), "network-test-$id").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = privateRoot
            override fun getExternalFilesDir(type: String?) = externalRoot
        }
        val (release, newer) = withContext(Dispatchers.IO) { GitHubUpdates().check(BuildConfig.VERSION_NAME) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // Force availability for this integration check; old releases must still fail archive validation.
        val updater = AppUpdates(context, scope, releaseChecker = { release to true }, preferencesName = "network-test-$id")
        try {
            withContext(Dispatchers.Main) { updater.check() }
            withTimeout(15_000) { while (updater.state.value.status != UpdateStatus.AVAILABLE) delay(25) }
            withContext(Dispatchers.Main) { updater.download() }
            withTimeout(45_000) { while (updater.state.value.downloadPhase !in setOf(DownloadPhase.DOWNLOADING, DownloadPhase.ERROR)) delay(50) }
            assertEquals(updater.state.value.message, DownloadPhase.DOWNLOADING, updater.state.value.downloadPhase)
            delay(1500) // Android owns the transfer even without an active UI monitor.
            withContext(Dispatchers.Main) { updater.foreground(compose.activity) }
            withTimeout(180_000) {
                var ticks = 0
                while (updater.state.value.downloadPhase !in setOf(DownloadPhase.READY, DownloadPhase.ERROR)) {
                    if (ticks++ % 10 == 0) println("Real download: ${updater.state.value.downloadedBytes}/${release.apk.size} ${updater.state.value.downloadPhase}")
                    delay(1000)
                }
            }
            if (newer) assertEquals(updater.state.value.message, DownloadPhase.READY, updater.state.value.downloadPhase)
            else {
                assertEquals(DownloadPhase.ERROR, updater.state.value.downloadPhase)
                assertTrue(updater.state.value.message, updater.state.value.message.orEmpty().contains("not a newer matching release"))
            }
            assertEquals(release.apk.size, File(externalRoot, "${release.tag}.apk").length())
            println("Real DownloadManager verified ${release.tag}, ${release.apk.size} bytes; installer never opened.")
        } finally {
            withContext(Dispatchers.Main) { updater.cancel(); updater.background() }
            scope.cancel()
            context.getSharedPreferences("network-test-$id", Context.MODE_PRIVATE).edit().clear().commit()
            check(privateRoot.canonicalPath.startsWith(File(base.filesDir, "updates").canonicalPath + File.separator))
            check(externalRoot.canonicalPath.startsWith(requireNotNull(base.getExternalFilesDir("updates")).canonicalPath + File.separator))
            privateRoot.deleteRecursively(); externalRoot.deleteRecursively()
        }
    }
}
