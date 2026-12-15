package com.jjteo.phototodocs.ai

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

/** One HTTP response of a (possibly ranged) model download. */
internal interface RangeResponse : AutoCloseable {
    val code: Int
    val contentRange: String?
    val contentLength: Long
    val secure: Boolean
    val body: InputStream
}

/** Opens `GET url` from byte [offset] (no `Range` header when it is 0). [cancel] aborts a blocking read. */
internal interface RangeHttp {
    fun open(url: String, offset: Long): RangeResponse
    fun cancel() {}
}

/**
 * A download failure. [retry]: worth trying again later (network trouble; the `.part` file is kept and resumed),
 * false when only the user can fix it (storage full).
 */
internal class OcrDownloadException(message: String, val retry: Boolean, cause: Throwable? = null) : IOException(message, cause)

/**
 * Downloads the missing files of one offline OCR pack and resumes interrupted ones (plan.md Phase 3, item 3).
 *  - Each file is written to `<name>.part`, which is kept when the download stops.
 *  - The next attempt sends `Range: bytes=<part length>-`; [LocalModelSpec.checkResponse] accepts only a 206 whose
 *    `Content-Range` starts exactly there and ends at the pinned size, or a 200 that restarts the file from zero.
 *  - A finished file is checked against its pinned SHA-256 before it replaces anything; a corrupt one is deleted.
 */
internal class OfflineOcrDownloader(
    private val manifest: OfflineOcrManifest,
    private val filesDirectory: File,
    private val http: RangeHttp,
    private val availableBytes: (File) -> Long,
    private val verify: (LocalModelSpec, File, () -> Unit) -> Unit = { spec, file, check -> VerifiedModelFiles.verify(spec, file, check) },
    private val forget: (File) -> Unit = { VerifiedModelFiles.forget(it) },
    /** Carries a remembered hash check over a rename (size and time are unchanged). */
    private val moved: (File, File) -> Unit = { from, to -> VerifiedModelFiles.moved(from, to) },
) {
    /** [done] counts bytes of the pack on disk (complete files and partial ones), of [total]. */
    fun interface Progress { fun update(done: Long, total: Long, label: String) }

    suspend fun download(packId: String, progress: Progress = Progress { _, _, _ -> }) {
        val pack = manifest.pack(packId)
        val job = currentCoroutineContext()[Job]
        fun checkActive() { job?.ensureActive() }
        val total = pack.totalBytes
        fun onDisk() = OfflineOcrDisk.state(manifest, filesDirectory, packId).presentBytes
        val root = File(filesDirectory, manifest.folder)
        if (!root.isDirectory && !root.mkdirs()) throw OcrDownloadException("Could not open offline OCR storage.", retry = false)
        val missing = OfflineOcrDisk.state(manifest, filesDirectory, packId).missingBytes - pack.files
            .filterNot { OfflineOcrDisk.complete(manifest, filesDirectory, it.id) }
            .sumOf { OfflineOcrDisk.partial(manifest, filesDirectory, it.id).length().coerceIn(0, it.spec.size) }
        if (availableBytes(root) < missing + RESERVE_BYTES) throw OcrDownloadException(
            "Not enough storage. Free about ${(missing + RESERVE_BYTES + 999_999) / 1_000_000} MB for ${pack.label} and try again.", retry = false)
        for (entry in pack.files) {
            checkActive()
            val spec = entry.spec
            val target = manifest.file(filesDirectory, entry.id)
            val folder = target.parentFile!!
            if (!folder.isDirectory && !folder.mkdirs()) throw OcrDownloadException("Could not open offline OCR storage.", retry = false)
            if (target.isFile && target.length() == spec.size) {
                try { verify(spec, target, ::checkActive); continue }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: IOException) { forget(target); target.delete() }
            } else if (target.exists()) target.delete()
            val part = File(folder, "${target.name}.part")
            if (part.length() > spec.size) part.delete()
            if (part.length() < spec.size) fetch(spec, part, total, ::onDisk, progress, ::checkActive)
            progress.update(onDisk(), total, "Checking ${spec.label}…")
            try { verify(spec, part, ::checkActive) }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: IOException) {
                part.delete()
                throw OcrDownloadException("${spec.label} did not match its pinned checksum and was discarded. It will download again.", retry = true, failure)
            }
            checkActive()
            forget(target)
            if (!part.renameTo(target)) throw OcrDownloadException("Could not save the verified ${spec.label}.", retry = true)
            moved(part, target)
        }
        progress.update(onDisk(), total, "${pack.label} is ready.")
    }

    private fun fetch(spec: LocalModelSpec, part: File, total: Long, onDisk: () -> Long, progress: Progress, checkActive: () -> Unit) {
        val offset = part.length()
        progress.update(onDisk(), total, "Downloading ${spec.label}…")
        val response = try { http.open(spec.url, offset) }
            catch (failure: IOException) { throw OcrDownloadException("Download interrupted: ${failure.message ?: "no connection"}. It resumes automatically.", retry = true, failure) }
        response.use {
            if (!it.secure) throw OcrDownloadException("OCR model downloads require HTTPS.", retry = false)
            if (it.code == 416) {
                // The server cannot continue this partial file (it changed or is complete): start it again.
                part.delete()
                throw OcrDownloadException("The server could not resume ${spec.label}. It restarts from the beginning.", retry = true)
            }
            val append = try { spec.checkResponse(it.code, offset, it.contentRange, it.contentLength) }
                catch (failure: IOException) { throw OcrDownloadException(failure.message ?: "Model download failed.", retry = true, failure) }
            var written = if (append) offset else 0L
            try {
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var reported = 0L
                    while (true) {
                        checkActive()
                        val read = it.body.read(buffer)
                        if (read < 0) break
                        if (written + read > spec.size) { part.delete(); throw OcrDownloadException("The ${spec.label} download is larger than expected.", retry = true) }
                        output.write(buffer, 0, read)
                        written += read
                        if (written - reported >= PROGRESS_STEP) { reported = written; progress.update(onDisk(), total, "Downloading ${spec.label}…") }
                    }
                    output.fd.sync()
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: OcrDownloadException) { throw failure }
            catch (failure: IOException) {
                throw OcrDownloadException("Download interrupted: ${failure.message ?: "connection lost"}. It resumes automatically.", retry = true, failure)
            }
            if (written != spec.size) throw OcrDownloadException("The ${spec.label} download stopped early. It resumes automatically.", retry = true)
        }
    }

    companion object {
        /** Kept free beyond the download so the phone and the app still work. */
        const val RESERVE_BYTES = 32_000_000L
        private const val PROGRESS_STEP = 256L * 1024
    }
}

/** [RangeHttp] over OkHttp: HTTPS only, no compression (byte ranges must match the file), redirects followed. */
internal class OkHttpRange(
    private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(true).followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build(),
) : RangeHttp {
    @Volatile private var active: okhttp3.Call? = null

    override fun open(url: String, offset: Long): RangeResponse {
        require(url.startsWith("https://")) { "OCR model downloads require HTTPS." }
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
        val call = client.newCall(request)
        active = call
        if (offset > 0) runCatching { android.util.Log.i("PhotoToDocsOcr", "Resuming ${url.substringAfterLast('/')} from byte $offset") }
        val response = call.execute()
        runCatching { android.util.Log.i("PhotoToDocsOcr", "Download ${url.substringAfterLast('/')}: HTTP ${response.code} ${response.header("Content-Range").orEmpty()}") }
        val body = response.body ?: run { response.close(); throw IOException("The OCR model download was empty.") }
        return object : RangeResponse {
            override val code = response.code
            override val contentRange: String? = response.header("Content-Range")
            override val contentLength = body.contentLength()
            override val secure = response.request.url.isHttps
            override val body: InputStream = body.byteStream()
            override fun close() { response.close(); if (active === call) active = null }
        }
    }

    override fun cancel() { active?.cancel() }

    fun shutdown() { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
}
