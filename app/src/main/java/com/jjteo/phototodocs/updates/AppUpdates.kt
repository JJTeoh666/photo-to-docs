package com.jjteo.phototodocs.updates

import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.jjteo.phototodocs.BuildConfig
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** Android owns the transfer. This class only monitors while Settings is visible. */
internal class AppUpdates(private val context: Context, private val scope: CoroutineScope,
    private val transfers: UpdateTransfers = AndroidUpdateTransfers(context),
    private val releaseChecker: (() -> Pair<LatestRelease, Boolean>)? = null,
    private val checksumReader: ((String) -> String)? = null,
    private val archiveVerifier: (suspend (LatestRelease, File, File, String) -> File)? = null,
    preferencesName: String = "app-update-download",
    private val canInstall: () -> Boolean = { context.packageManager.canRequestPackageInstalls() },
) {
    private val prefs = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(UpdateUiState(BuildConfig.VERSION_NAME))
    val state = mutable.asStateFlow()
    private var downloadId = -1L
    private var expectedHash: String? = null
    private var verifiedId = -1L
    private var operation: Job? = null
    private var monitor: Job? = null
    private var visible = false
    private var pendingPermission = prefs.getBoolean("pending_install", false)
    private var activity = java.lang.ref.WeakReference<Activity>(null)

    init {
        try {
            val release = prefs.getString("release", null)?.let(GitHubUpdates::parseRelease)
            val hash = prefs.getString("sha256", null)
            val id = prefs.getLong("id", -1)
            if (release != null && id > 0 && hash?.matches(Regex("[a-f0-9]{64}")) == true) {
                downloadId = id; expectedHash = hash
                if (release.version > AppVersion.parse(BuildConfig.VERSION_NAME)!!) {
                    mutable.value = available(release).copy(downloadPhase = DownloadPhase.DOWNLOADING)
                } else clearFiles(release)
            }
        } catch (_: Exception) { pendingPermission = false; prefs.edit().clear().apply() }
    }

    private fun available(release: LatestRelease) = UpdateUiState(BuildConfig.VERSION_NAME,
        status = UpdateStatus.AVAILABLE, latestVersion = release.tag, releaseUrl = release.url,
        release = release, totalBytes = release.apk.size, message = "Version ${release.tag} is available.")
    private fun working() = mutable.value.downloadPhase in setOf(DownloadPhase.PREPARING, DownloadPhase.DOWNLOADING, DownloadPhase.VERIFYING)

    fun check() {
        if (working() || operation?.isActive == true) return
        mutable.update { it.copy(status = UpdateStatus.CHECKING, message = null) }
        operation = scope.launch {
            try {
                val (release, newer) = withContext(Dispatchers.IO) { releaseChecker?.invoke() ?: GitHubUpdates().check(BuildConfig.VERSION_NAME) }
                if (mutable.value.release?.tag != release.tag) { mutable.value.release?.let(::clearFiles) }
                mutable.update { old ->
                    if (newer) available(release).copy(downloadPhase = if (verifiedId > 0) DownloadPhase.READY else DownloadPhase.NONE)
                    else old.copy(status = UpdateStatus.CURRENT, latestVersion = release.tag, releaseUrl = release.url,
                        release = null, downloadPhase = DownloadPhase.NONE, message = if (release.version == AppVersion.parse(BuildConfig.VERSION_NAME))
                            "You're up to date." else "Your installed build is newer than the latest published release.")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(status = UpdateStatus.ERROR, message = error.message ?: "Could not check for updates.") } }
        }
    }

    fun download() {
        val release = mutable.value.release ?: return
        if (working() || operation?.isActive == true) return
        mutable.update { it.copy(downloadPhase = DownloadPhase.PREPARING, message = "Preparing download…") }
        operation = scope.launch {
            try {
                val hash = withContext(Dispatchers.IO) { checksumReader?.invoke(release.checksums.url) ?: fetchChecksum(release.checksums.url) }
                clearFiles(release)
                val target = staging(release)
                target.parentFile!!.let { check(it.mkdirs() || it.isDirectory) { "Update storage is unavailable." } }
                downloadId = transfers.enqueue(release, target)
                expectedHash = hash
                check(prefs.edit().putString("release", serialize(release)).putString("sha256", hash).putLong("id", downloadId).commit()) {
                    "Could not remember the update download. Try again."
                }
                mutable.update { it.copy(downloadPhase = DownloadPhase.DOWNLOADING, downloadedBytes = 0,
                    totalBytes = release.apk.size, message = "Downloading update…") }
                startMonitor()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                clearFiles(release)
                fail(error.message ?: "The update could not download. Check your connection and retry.")
            }
        }
    }

    fun cancel() {
        operation?.cancel(); monitor?.cancel(); monitor = null
        mutable.value.release?.let(::clearFiles)
        mutable.update { it.copy(downloadPhase = DownloadPhase.NONE, downloadedBytes = 0, message = "Download cancelled.") }
    }

    fun foreground(activity: Activity) {
        visible = true
        this.activity = java.lang.ref.WeakReference(activity)
        startMonitor()
        continueInstallation()
    }
    fun background() { visible = false; activity.clear(); monitor?.cancel(); monitor = null }
    private fun continueInstallation() {
        if (!visible || !pendingPermission) return
        if (!canInstall()) {
            pendingPermission = false; prefs.edit().putBoolean("pending_install", false).apply()
            mutable.update { it.copy(message = "Allow PhotoToDocs to install updates, then tap Install update again.") }
        } else if (mutable.value.downloadPhase == DownloadPhase.READY) {
            activity.get()?.let {
                pendingPermission = false; prefs.edit().putBoolean("pending_install", false).apply()
                install(it)
            }
        }
    }
    private fun startMonitor() {
        if (!visible || monitor?.isActive == true || downloadId <= 0) return
        monitor = scope.launch {
            while (isActive && visible && downloadId > 0) {
                try { refresh() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { fail(error.message ?: "Could not read the update download. Retry or view GitHub releases.") }
                if (mutable.value.downloadPhase in setOf(DownloadPhase.ERROR, DownloadPhase.READY)) break
                delay(750)
            }
        }
    }
    private suspend fun refresh() {
        val release = mutable.value.release ?: return
        if (verifiedId == downloadId && ready(release).isFile) return
        val row = withContext(Dispatchers.IO) {
            transfers.query(downloadId)
        }
        when (row?.status) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                mutable.update { it.copy(downloadPhase = DownloadPhase.VERIFYING, message = "Verifying update…") }
                withContext(Dispatchers.IO) { verify(release) }
                verifiedId = downloadId
                mutable.update { it.copy(downloadPhase = DownloadPhase.READY, downloadedBytes = release.apk.size, message = "Update downloaded and verified. Ready to install.") }
                continueInstallation()
            }
            DownloadManager.STATUS_FAILED -> fail(when (row.reason) {
                DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage for the update. Free some space and retry."
                else -> "The update download failed. Check your connection and retry."
            })
            null -> fail("The downloaded update was removed. Tap Retry to download it again.")
            else -> mutable.update { it.copy(downloadPhase = DownloadPhase.DOWNLOADING, downloadedBytes = row.bytes.coerceAtLeast(0),
                message = if (row.status == DownloadManager.STATUS_PAUSED) "Download paused by Android; waiting for a connection." else "Downloading update…") }
        }
    }

    fun install(activity: Activity) {
        if (mutable.value.downloadPhase != DownloadPhase.READY || operation?.isActive == true) return
        if (!canInstall()) {
            try {
                pendingPermission = true
                check(prefs.edit().putBoolean("pending_install", true).commit()) { "Could not remember the installation request. Try again." }
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            } catch (_: Exception) {
                pendingPermission = false; prefs.edit().putBoolean("pending_install", false).apply()
                mutable.update { it.copy(message = "Android's installation settings could not open. View GitHub releases instead.") }
            }
            return
        }
        val release = mutable.value.release ?: return
        operation = scope.launch {
            var validated = false
            try {
                val file = withContext(Dispatchers.IO) { verify(release) }
                validated = true
                check(!activity.isFinishing && !activity.isDestroyed) { "Return to Settings and tap Install update again." }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, APK_MIME)
                    clipData = ClipData.newRawUri("App update", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val message = error.message ?: "Android's installer could not open. View GitHub releases instead."
                if (validated) mutable.update { it.copy(downloadPhase = DownloadPhase.READY, message = message) } else fail(message)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun identity(info: PackageInfo): ApkIdentity {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        val hashes = signatures.orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
        return ApkIdentity(info.packageName, info.versionName.orEmpty(), if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong(),
            info.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE, hashes)
    }
    @Suppress("DEPRECATION")
    private suspend fun verify(release: LatestRelease): File {
        val target = ready(release)
        archiveVerifier?.let { return it(release, staging(release), target, requireNotNull(expectedHash)) }
        target.parentFile!!.let { check(it.mkdirs() || it.isDirectory) { "Update storage is unavailable." } }
        val part = File(target.parentFile, target.name + ".partial")
        try {
            val input = staging(release).takeIf { it.isFile } ?: target
            check(input.isFile && input.length() == release.apk.size) { "The update download is incomplete. Tap Retry." }
            // Install only a verified private copy, never a mutable external-storage file.
            if (input != target) input.copyTo(part, overwrite = true)
            val candidate = if (input == target) target else part
            check(UpdateValidation.hash(candidate) == expectedHash) { "Update checksum verification failed. Tap Retry to download a fresh copy." }
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val apk = context.packageManager.getPackageArchiveInfo(candidate.path, flags) ?: error("The update is not a readable APK. Tap Retry.")
            val installed = context.packageManager.getPackageInfo(context.packageName, flags)
            UpdateValidation.identity(identity(apk), identity(installed), release.version, Build.VERSION.SDK_INT)
            currentCoroutineContext().ensureActive()
            if (candidate == part) java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally { part.delete() }
    }
    private fun fail(message: String) { mutable.update { it.copy(downloadPhase = DownloadPhase.ERROR, message = message) } }
    private fun staging(release: LatestRelease) = File(requireNotNull(context.getExternalFilesDir("updates")) { "Update storage is unavailable." }, "${release.tag}.apk")
    private fun ready(release: LatestRelease) = File(context.filesDir, "updates/${release.tag}.apk")
    private fun clearFiles(release: LatestRelease) {
        if (downloadId > 0) transfers.remove(downloadId)
        downloadId = -1; verifiedId = -1; expectedHash = null
        pendingPermission = false
        prefs.edit().clear().apply()
        runCatching { staging(release).delete() }
        ready(release).delete(); File(ready(release).path + ".partial").delete()
    }
    private fun fetchChecksum(url: String): String {
        val client = OkHttpClient.Builder().followSslRedirects(false).connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            check(response.isSuccessful) { "Could not download the release checksum. Retry or view GitHub releases." }
            val text = response.body?.byteStream()?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (output.size() <= 65_536) {
                    val count = input.read(buffer, 0, minOf(buffer.size, 65_537 - output.size()))
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                val bytes = output.toByteArray()
                check(bytes.size <= 65_536) { "The release checksum file is too large." }
                bytes.toString(Charsets.UTF_8)
            } ?: error("The release checksum is missing.")
            return UpdateValidation.checksum(text)
        }
    }
    private fun serialize(release: LatestRelease): String {
        fun asset(value: ReleaseAsset) = JSONObject().put("name", value.name).put("state", "uploaded").put("size", value.size).put("browser_download_url", value.url)
        return JSONObject().put("tag_name", release.tag).put("html_url", release.url).put("draft", false).put("prerelease", false)
            .put("assets", JSONArray().put(asset(release.apk)).put(asset(release.checksums))).toString()
    }
    companion object { const val APK_MIME = "application/vnd.android.package-archive" }
}

internal data class UpdateTransfer(val status: Int, val bytes: Long = 0, val reason: Int = 0)
internal interface UpdateTransfers {
    fun enqueue(release: LatestRelease, destination: File): Long
    fun query(id: Long): UpdateTransfer?
    fun remove(id: Long)
}
private class AndroidUpdateTransfers(context: Context) : UpdateTransfers {
    private val manager = context.getSystemService(DownloadManager::class.java)
    override fun enqueue(release: LatestRelease, destination: File): Long {
        val request = DownloadManager.Request(Uri.parse(release.apk.url)).setTitle("PhotoToDocs ${release.tag}").setDescription("App update")
            .setMimeType(AppUpdates.APK_MIME).setDestinationUri(Uri.fromFile(destination))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setAllowedOverMetered(true).setAllowedOverRoaming(false)
        return requireNotNull(manager) { "Android's download service is unavailable." }.enqueue(request)
    }
    override fun query(id: Long): UpdateTransfer? = manager?.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
        if (!cursor.moveToFirst()) null else UpdateTransfer(cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
            cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
            cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)))
    }
    override fun remove(id: Long) { manager?.remove(id) }
}
