package com.jjteo.phototodocs.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.StatFs
import android.os.SystemClock
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.jjteo.phototodocs.data.PhotoFiles
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class FormulaOcrStatus(
    val installed: Boolean = false,
    val downloading: Boolean = false,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = FormulaArtifacts.totalBytes,
    val working: Boolean = false,
    val message: String? = null,
)

/** Official MIT-licensed Pix2Text MFR v1 artifacts. Model files are never bundled in the APK. */
object FormulaArtifacts {
    const val revision = "bea257edb2653f2ae413b084f2ac0e8299d08df0"
    const val repository = "breezedeus/pix2text-mfr"
    val files = listOf(
        LocalModelSpec("formula-encoder", "Formula OCR encoder", "encoder_model.onnx", revision,
            87_496_990L, "bd8d5c322792e9ec45793af5569e9748f82a3d728a9e00213dbfc56c1486f37d", repository),
        LocalModelSpec("formula-decoder", "Formula OCR decoder", "decoder_model.onnx", revision,
            30_114_937L, "fd0f92d7a012f3dae41e1ac79421aea0ea888b5a66cb3f9a004e424f82f3daed", repository),
        LocalModelSpec("formula-tokens", "Formula OCR vocabulary", "tokenizer.json", revision,
            39_161L, "3e2ab757277d22639bec28c9d7972e352d3d1dba223051fa674002dc5ab64df3", repository),
    )
    val totalBytes: Long = files.sumOf { it.size }
}

/** Dedicated equation recognizer: image -> LaTeX. It cannot edit notes or detect diagrams. */
class FormulaOcr(context: Context) : AutoCloseable {
    private val directory = File(context.applicationContext.filesDir, "formula-ocr").apply { mkdirs() }
    private val owner = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelled = AtomicBoolean(false)
    private val downloadCancelled = AtomicBoolean(false)
    private val cancelLock = Any()
    private var activeRun: OrtSession.RunOptions? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var closed = false
    private val http = OkHttpClient.Builder()
        .followRedirects(true).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES).build()
    private fun diskState(message: String? = null) = FormulaOcrStatus(
        installed = FormulaArtifacts.files.all { File(directory, it.fileName).length() == it.size },
        downloadedBytes = FormulaArtifacts.files.sumOf {
            File(directory, it.fileName).length().coerceAtMost(it.size)
        }, message = message,
    )
    private val mutableState = MutableStateFlow(diskState())
    val state: StateFlow<FormulaOcrStatus> = mutableState.asStateFlow()

    /** Download is explicit, optional, resumable by already verified component files, and size/hash checked. */
    suspend fun download() = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Formula OCR is closed." }
            downloadCancelled.set(false)
            mutableState.value = diskState().copy(downloading = true)
            try {
                val missing = FormulaArtifacts.files.filter { File(directory, it.fileName).length() != it.size }
                require(StatFs(directory.path).availableBytes >= missing.sumOf { it.size } + 32_000_000L) {
                    "Not enough storage. Free about 150 MB for Formula OCR and try again."
                }
                for (artifact in FormulaArtifacts.files) {
                    currentCoroutineContext().ensureActive()
                    if (downloadCancelled.get()) throw CancellationException("Download cancelled")
                    val file = File(directory, artifact.fileName)
                    val job = currentCoroutineContext()[Job]
                    fun checkActive() {
                        job?.ensureActive()
                        if (downloadCancelled.get()) throw CancellationException("Download cancelled")
                    }
                    if (file.exists()) {
                        try { artifact.verifyFile(file, ::checkActive); continue }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: IOException) { file.delete() }
                    }
                    val part = File(directory, "${artifact.fileName}.part")
                    try {
                        val call = http.newCall(Request.Builder().url(artifact.url).build())
                        activeCall = call
                        call.execute().use { response ->
                            require(response.request.url.isHttps) { "Formula models require a secure download." }
                            val body = response.body ?: throw IOException("The model download was empty.")
                            artifact.checkResponse(response.code, 0, response.header("Content-Range"), body.contentLength())
                            val already = FormulaArtifacts.files.filter { it != artifact }.sumOf {
                                File(directory, it.fileName).length().coerceAtMost(it.size)
                            }
                            body.byteStream().use { input ->
                                part.outputStream().buffered().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var count = 0L
                                    while (true) {
                                        checkActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        count += read
                                        if (count > artifact.size) throw IOException("The model download is larger than expected.")
                                        output.write(buffer, 0, read)
                                        mutableState.update { it.copy(downloadedBytes = already + count) }
                                    }
                                }
                            }
                        }
                        artifact.verifyFile(part, ::checkActive)
                        checkActive()
                        if (!part.renameTo(file)) throw IOException("Could not save the verified formula model.")
                    } finally { activeCall = null; part.delete() }
                }
                mutableState.value = diskState("Formula OCR is ready. Crop one equation, then choose Formula to LaTeX.")
            } catch (cancel: CancellationException) {
                mutableState.value = diskState("Download cancelled. Verified model components are kept.")
                throw cancel
            } catch (failure: Exception) {
                if (downloadCancelled.get()) {
                    mutableState.value = diskState("Download cancelled. Verified model components are kept.")
                    throw CancellationException("Download cancelled", failure)
                }
                mutableState.value = diskState(failure.message ?: "Formula OCR could not be downloaded. Please retry.")
            }
        }
    }

    fun cancelDownload() { downloadCancelled.set(true); activeCall?.cancel() }
    fun cancel() {
        cancelled.set(true)
        synchronized(cancelLock) { activeRun?.let { runCatching { it.setTerminate(true) } } }
    }

    suspend fun remove() = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Formula OCR is closed." }
            for (artifact in FormulaArtifacts.files) {
                for (file in listOf(File(directory, artifact.fileName), File(directory, "${artifact.fileName}.part"))) {
                    if (file.exists() && !file.delete()) throw IOException("Could not remove the formula model. Please retry.")
                }
            }
            mutableState.value = diskState("Formula OCR removed. Your notes and other models are unchanged.")
        }
    }

    /** Returns review-ready display math; the original single-equation action remains available. */
    suspend fun transcribe(image: File, onPartial: (String) -> Unit = {}): String {
        val began = SystemClock.elapsedRealtime()
        return withRecognizer { recognizer ->
            val bitmap = PhotoFiles.readBitmap(image, 1600)
            try {
                val latex = recognizer.transcribe(bitmap, onPartial, 90_000L - (SystemClock.elapsedRealtime() - began))
                "${'$'}${'$'}\n$latex\n${'$'}${'$'}"
            } finally { bitmap.recycle() }
        }
    }

    /** One verified model load per page, while equations are decoded sequentially. */
    internal suspend fun <T> withRecognizer(block: suspend (Recognizer) -> T): T = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Formula OCR is closed." }
            check(diskState().installed) { "Download Formula OCR in Settings first. It needs about 118 MB." }
            cancelled.set(false)
            val job = currentCoroutineContext()[Job]
            val began = SystemClock.elapsedRealtime()
            fun checkSetup() {
                job?.ensureActive()
                if (cancelled.get()) throw CancellationException("Formula recognition cancelled")
                if (SystemClock.elapsedRealtime() - began >= 90_000) throw IOException("The formula model took too long to open. Please retry.")
            }
            mutableState.update { it.copy(working = true, message = "Reading equation on this phone…") }
            try {
                FormulaArtifacts.files.forEach { VerifiedModelFiles.verify(it, File(directory, it.fileName), ::checkSetup) }
                val tokens = FormulaTokens(File(directory, "tokenizer.json").readText(Charsets.UTF_8))
                val env = OrtEnvironment.getEnvironment()
                sessionOptions().use { config ->
                    env.createSession(File(directory, "encoder_model.onnx").path, config).use { encoder ->
                        checkSetup()
                        env.createSession(File(directory, "decoder_model.onnx").path, config).use { decoder ->
                            checkSetup()
                            block(Recognizer(env, encoder, decoder, tokens))
                        }
                    }
                }
            } finally { mutableState.value = diskState() }
        }
    }

    internal inner class Recognizer internal constructor(
        private val env: OrtEnvironment,
        private val encoder: OrtSession,
        private val decoder: OrtSession,
        private val tokens: FormulaTokens,
    ) {
        /** Caller owns the bitmap. A failed equation leaves the batch sessions usable. */
        suspend fun transcribe(bitmap: Bitmap, onPartial: (String) -> Unit = {}, maxDurationMs: Long = 90_000L): String {
            val job = currentCoroutineContext()[Job]
            val began = SystemClock.elapsedRealtime()
            val expired = AtomicBoolean(false)
            val limit = maxDurationMs.coerceIn(1L, 90_000L)
            fun checkActive() {
                job?.ensureActive()
                if (cancelled.get()) throw CancellationException("Formula recognition cancelled")
                if (expired.get() || SystemClock.elapsedRealtime() - began >= limit) {
                    throw IOException("Formula recognition timed out. Adjust this equation's crop and try again.")
                }
            }
            checkActive()
            val pixels = formulaPixels(bitmap)
            checkActive()
            OrtSession.RunOptions().use { options ->
                synchronized(cancelLock) { activeRun = options }
                val watch = scope.launch {
                    while (true) {
                        delay(100)
                        if (SystemClock.elapsedRealtime() - began >= limit) expired.set(true)
                        if (job?.isActive == false || cancelled.get() || expired.get()) {
                            synchronized(cancelLock) {
                                if (activeRun === options) runCatching { options.setTerminate(true) }
                            }
                            break
                        }
                    }
                }
                try {
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), longArrayOf(1, 3, 384, 384)).use { imageTensor ->
                        encoder.run(mapOf("pixel_values" to imageTensor), options).use { encoded ->
                            val hidden = encoded[0] as OnnxTensor
                            val generated = ArrayList<Int>()
                            repeat(FormulaTokens.MAX_NEW_TOKENS) {
                                checkActive()
                                val ids = longArrayOf(FormulaTokens.START.toLong()) + generated.map { it.toLong() }
                                OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong())).use { input ->
                                    decoder.run(mapOf("input_ids" to input, "encoder_hidden_states" to hidden), options).use { result ->
                                        val logits = (result[0] as OnnxTensor).floatBuffer
                                        val offset = (ids.size - 1) * FormulaTokens.VOCABULARY_SIZE
                                        require(logits.remaining() == ids.size * FormulaTokens.VOCABULARY_SIZE) { "The formula model returned an unexpected output shape." }
                                        var best = 0
                                        var score = Float.NEGATIVE_INFINITY
                                        for (id in 0 until FormulaTokens.VOCABULARY_SIZE) {
                                            val value = logits.get(offset + id)
                                            if (value.isFinite() && value > score) { best = id; score = value }
                                        }
                                        require(score.isFinite()) { "The formula model did not produce a readable equation." }
                                        generated.add(best)
                                    }
                                }
                                if (generated.last() == FormulaTokens.EOS) {
                                    checkActive()
                                    return tokens.completedLatex(generated)
                                }
                                if (generated.size % 8 == 0) runCatching { tokens.decode(generated) }.getOrNull()?.let(onPartial)
                            }
                            throw IOException("The equation exceeded the 512-token limit. Adjust its crop and try again.")
                        }
                    }
                } catch (failure: Exception) {
                    checkActive()
                    throw failure
                } finally {
                    watch.cancel()
                    synchronized(cancelLock) { if (activeRun === options) activeRun = null }
                }
            }
        }
    }

    private fun sessionOptions() = OrtTuning.options()

    override fun close() {
        closed = true
        cancel(); cancelDownload(); scope.cancel()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/** DeiT RGB resize + NCHW normalization. Invert predominantly dark borders for white-on-black equations. */
internal fun formulaPixels(file: File): FloatArray {
    val source = PhotoFiles.readBitmap(file, 1600)
    return try { formulaPixels(source) } finally { source.recycle() }
}

/** Caller keeps ownership of the source bitmap. */
internal fun formulaPixels(source: Bitmap): FloatArray {
    val resized = Bitmap.createScaledBitmap(source, 384, 384, true)
    try {
        val argb = IntArray(384 * 384)
        resized.getPixels(argb, 0, 384, 0, 0, 384, 384)
        var border = 0L
        for (i in 0 until 384) {
            for (index in intArrayOf(i, 383 * 384 + i, i * 384, i * 384 + 383)) {
                val p = argb[index]
                val alpha = (p ushr 24 and 255) / 255f
                val luminance = ((p ushr 16 and 255) * 299 + (p ushr 8 and 255) * 587 + (p and 255) * 114) / 1000
                border += (luminance * alpha + 255f * (1 - alpha)).toLong()
            }
        }
        val invert = border / (384 * 4) < 110
        val result = FloatArray(3 * argb.size)
        for (i in argb.indices) {
            val p = argb[i]
            val alpha = (p ushr 24 and 255) / 255f
            for (channel in 0..2) {
                val raw = (p ushr (16 - channel * 8) and 255) * alpha + 255f * (1 - alpha)
                val value = if (invert) 255f - raw else raw
                result[channel * argb.size + i] = value / 127.5f - 1f
            }
        }
        return result
    } finally { if (resized !== source) resized.recycle() }
}
