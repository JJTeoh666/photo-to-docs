package com.jjteo.phototodocs.ai

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

data class MixedOcrModelStatus(
    val installed: Boolean = false,
    val downloading: Boolean = false,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = MixedOcrArtifacts.totalBytes,
    val message: String? = null,
)

/** Immutable upstream artifacts; equation-recognition weights remain in the existing Formula OCR store. */
object MixedOcrArtifacts {
    val files = listOf(
        LocalModelSpec("mixed-formula-detector", "Equation detector", "mfd-v20240618.onnx",
            "fc3797af79391c32ed0d56f8b5f437b5a49271be", 44_573_224L,
            "51a8854743b17ae654729af8db82a630c1ccfa06debf4856c8b28055f87d02c1", "breezedeus/pix2text-mfd"),
        LocalModelSpec("mixed-text-detector", "PP-OCRv6 Small text detector", "inference.onnx",
            "28fe5895c24fd108c19eb3e8479f4ab385fbfc62", 9_880_512L,
            "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e", "PaddlePaddle/PP-OCRv6_small_det_onnx"),
        LocalModelSpec("mixed-text-recognizer", "PP-OCRv6 Small text recogniser", "inference.onnx",
            "b8f84f0b80c529de40b4fbb3544b84fa7233a513", 21_159_378L,
            "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634", "PaddlePaddle/PP-OCRv6_small_rec_onnx"),
        LocalModelSpec("mixed-text-config", "PP-OCRv6 Small character dictionary", "inference.yml",
            "b8f84f0b80c529de40b4fbb3544b84fa7233a513", 150_579L,
            "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1", "PaddlePaddle/PP-OCRv6_small_rec_onnx"),
    )
    val totalBytes: Long = files.sumOf { it.size }
}

/**
 * Optional page-layout models (Apache-2.0, official PaddlePaddle ONNX exports): PP-DocLayoutV3 finds titles,
 * text, equations, figures and tables in reading order; PP-LCNet doc_ori detects pages turned 90/180/270°.
 */
object LayoutArtifacts {
    val files = listOf(
        LocalModelSpec("layout-detector", "PP-DocLayoutV3 page layout", "inference.onnx",
            "46bbdf188bb0a772c08aed74882ce7e51a8f1ea6", 130_502_049L,
            "45bf71750b00739a41fc209f132eb104a4d6b5bb29483c9078164d8b87cf28ba", "PaddlePaddle/PP-DocLayoutV3_onnx"),
        LocalModelSpec("page-orientation", "PP-LCNet page orientation", "inference.onnx",
            "7330ab7039123e46af2dc03154b9969aa412c61d", 6_788_069L,
            "af9a0a4f317ff0709ce752067807f819cb15d883f8ecad89f28df1c6ee2d9c92", "PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx"),
    )
    val totalBytes: Long = files.sumOf { it.size }
}

/** Downloads only on an explicit Settings action. No recognition request performs network work. */
class MixedOcrModels(
    context: Context,
    private val artifacts: List<LocalModelSpec> = MixedOcrArtifacts.files,
    /** Shown in download, storage and removal messages. */
    private val name: String = "Mixed-page OCR",
    private val readyMessage: String = "Mixed-page OCR is ready. It also needs the Formula OCR model for equations.",
) : AutoCloseable {
    private val directory = File(context.applicationContext.filesDir, "mixed-page-ocr")
    private val owner = Mutex()
    private val cancelled = AtomicBoolean(false)
    @Volatile private var activeCall: Call? = null
    @Volatile private var closed = false
    private val http = OkHttpClient.Builder().followRedirects(true).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES).build()

    init {
        require(artifacts.isNotEmpty() && artifacts.map { it.id }.distinct().size == artifacts.size)
        require(artifacts.all { it.id.matches(Regex("[a-zA-Z0-9-]+")) &&
            it.fileName.matches(Regex("[a-zA-Z0-9_.-]+")) && it.fileName != "." && it.fileName != ".." })
        VerifiedModelFiles.persistIn(File(context.applicationContext.noBackupFilesDir, VERIFIED_MODELS_FILE))
    }

    fun spec(id: String): LocalModelSpec = artifacts.find { it.id == id } ?: throw IllegalArgumentException("Unknown mixed-page OCR component.")

    /** Separate id directories retain the upstream names without colliding on inference.onnx. */
    fun file(id: String): File {
        val spec = artifacts.find { it.id == id } ?: throw IllegalArgumentException("Unknown mixed-page OCR component.")
        return File(File(directory, spec.id), spec.fileName)
    }

    private fun diskState(message: String? = null) = MixedOcrModelStatus(
        installed = artifacts.all { file(it.id).isFile && file(it.id).length() == it.size },
        downloadedBytes = artifacts.sumOf { file(it.id).length().coerceIn(0, it.size) },
        totalBytes = artifacts.sumOf { it.size }, message = message,
    )
    private val mutableState = MutableStateFlow(diskState())
    val state: StateFlow<MixedOcrModelStatus> = mutableState.asStateFlow()

    suspend fun verify(checkActive: () -> Unit = {}) = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Mixed-page OCR is closed." }
            val job = currentCoroutineContext()
            artifacts.forEach { spec ->
                VerifiedModelFiles.verify(spec, file(spec.id)) { job.ensureActive(); checkActive() }
            }
        }
    }

    suspend fun download() = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Mixed-page OCR is closed." }
            cancelled.set(false)
            mutableState.value = diskState().copy(downloading = true)
            val job = currentCoroutineContext()
            fun checkActive() {
                job.ensureActive()
                if (cancelled.get() || closed) throw CancellationException("Mixed-page OCR download cancelled")
            }
            try {
                check(directory.mkdirs() || directory.isDirectory) { "Could not open mixed-page OCR storage." }
                val verified = mutableSetOf<String>()
                artifacts.forEach { spec ->
                    checkActive()
                    val target = file(spec.id)
                    if (target.isFile) try {
                        spec.verifyFile(target, ::checkActive)
                        verified += spec.id
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: IOException) {
                        if (!target.delete()) throw IOException("Could not replace the damaged ${spec.label} file.")
                    }
                }
                val missingBytes = artifacts.filter { it.id !in verified }.sumOf { it.size }
                require(StatFs(directory.path).availableBytes >= missingBytes + 32_000_000L) {
                    "Not enough storage. Free about ${(missingBytes + 32_000_000L) / 1_000_000} MB for $name and try again."
                }
                for (spec in artifacts.filter { it.id !in verified }) {
                    checkActive()
                    val target = file(spec.id)
                    check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory) { "Could not open model storage." }
                    val partial = File(target.parentFile, "${target.name}.part")
                    try {
                        val call = http.newCall(Request.Builder().url(spec.url).build())
                        activeCall = call
                        if (cancelled.get() || closed) call.cancel()
                        call.execute().use { response ->
                            if (!response.request.url.isHttps) throw IOException("OCR model downloads require HTTPS.")
                            val body = response.body ?: throw IOException("The OCR model download was empty.")
                            spec.checkResponse(response.code, 0, response.header("Content-Range"), body.contentLength())
                            val completed = artifacts.filter { it.id in verified }.sumOf { it.size }
                            body.byteStream().use { input ->
                                partial.outputStream().buffered().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var bytes = 0L
                                    while (true) {
                                        checkActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        bytes += read
                                        if (bytes > spec.size) throw IOException("The OCR model download is larger than expected.")
                                        output.write(buffer, 0, read)
                                        mutableState.update { it.copy(downloadedBytes = completed + bytes,
                                            message = "Downloading ${spec.label}…") }
                                    }
                                }
                            }
                        }
                        spec.verifyFile(partial, ::checkActive)
                        checkActive()
                        VerifiedModelFiles.forget(target)
                        if (!partial.renameTo(target)) throw IOException("Could not save the verified ${spec.label} file.")
                        verified += spec.id
                    } finally { activeCall = null; partial.delete() }
                }
                checkActive()
                mutableState.value = diskState(readyMessage)
            } catch (cancel: CancellationException) {
                mutableState.value = diskState("Download cancelled. Completed, verified components are kept.")
                throw cancel
            } catch (failure: Exception) {
                if (cancelled.get() || closed) {
                    mutableState.value = diskState("Download cancelled. Completed, verified components are kept.")
                    throw CancellationException("Mixed-page OCR download cancelled", failure)
                }
                mutableState.value = diskState(failure.message ?: "$name could not be downloaded. Please retry.")
            }
        }
    }

    fun cancelDownload() { cancelled.set(true); activeCall?.cancel() }

    suspend fun remove() = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Mixed-page OCR is closed." }
            OcrSessions.evictAll()
            for (spec in artifacts) {
                val target = file(spec.id)
                VerifiedModelFiles.forget(target)
                for (item in listOf(target, File(target.parentFile, "${target.name}.part"))) {
                    if (item.exists() && !item.delete()) throw IOException("Could not remove ${spec.label}. Please retry.")
                }
                target.parentFile?.let { folder -> if (folder.listFiles().isNullOrEmpty()) folder.delete() }
            }
            if (directory.listFiles().isNullOrEmpty()) directory.delete()
            mutableState.value = diskState("$name removed. Other recognition models and your notes are unchanged.")
        }
    }

    override fun close() {
        closed = true
        cancelDownload()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/** App-private (not backed up) record of model files whose SHA-256 was already checked; see [VerifiedModelFiles]. */
internal const val VERIFIED_MODELS_FILE = "verified-models.tsv"
