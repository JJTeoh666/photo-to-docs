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
    val totalBytes: Long = FormulaArtifacts.downloadBytes,
    val working: Boolean = false,
    val message: String? = null,
    /** Installed with the original decoder only: bytes still to download for the faster cached decoder. */
    val updateBytes: Long = 0,
)

/**
 * Official MIT-licensed Pix2Text MFR v1 artifacts. Model files are never bundled in the APK. [files] is the original
 * set; a download now fetches [downloads] instead: the same encoder and vocabulary plus the cached decoder
 * ([Pix2TextKvArtifacts]). The original decoder stays in use on phones that have it until the cached one is added.
 */
object FormulaArtifacts {
    const val folder = "formula-ocr"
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
    /** What a download fetches: encoder, vocabulary and the cached decoder, each in its own folder. */
    internal val downloads: List<FormulaFile> get() = listOf(files[0], files[2]).map { FormulaFile(folder, it) } +
        Pix2TextKvArtifacts.pinned.map { FormulaFile(Pix2TextKvArtifacts.folder, it) }
    val downloadBytes: Long get() = downloads.sumOf { it.spec.size }
}

/** Dedicated equation recognizer: image -> LaTeX. It cannot edit notes or detect diagrams. */
class FormulaOcr(context: Context) : AutoCloseable {
    companion object {
        /** Longest wait for one decoder run before the equation counts as stalled. */
        const val TOKEN_STALL_MS = 20_000L
        /** Benchmarks turn the repetition guard off for a same-sitting control run. */
        @Volatile internal var repetitionGuard: Boolean = true
        /** Benchmarks force a backend; null picks [backend]'s default. */
        @Volatile internal var backendOverride: FormulaBackend? = null
        /** Parsed vocabularies, kept while their files are unchanged (a page used to parse them again). */
        private val pix2TextVocabulary = ParsedFileCache { file -> FormulaTokens(file.readText(Charsets.UTF_8)) }
        private val formulaNetVocabulary = ParsedFileCache { file -> FormulaNetTokens(file.readText(Charsets.UTF_8)) }
    }
    private val filesDirectory: File = context.applicationContext.filesDir
    private val directory = File(filesDirectory, FormulaArtifacts.folder).apply { mkdirs() }
    init {
        VerifiedModelFiles.persistIn(File(context.applicationContext.noBackupFilesDir, VERIFIED_MODELS_FILE))
        OcrSessions.configure(context)
    }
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
    private fun diskState(message: String? = null): FormulaOcrStatus {
        val downloads = FormulaArtifacts.downloads
        val missing = downloads.filter { it.file(filesDirectory).length() != it.spec.size }
        val original = FormulaArtifacts.files.all { File(directory, it.fileName).length() == it.size }
        return FormulaOcrStatus(
            installed = missing.isEmpty() || original,
            downloadedBytes = downloads.sumOf { it.file(filesDirectory).length().coerceAtMost(it.spec.size) },
            totalBytes = FormulaArtifacts.downloadBytes,
            message = message,
            updateBytes = if (missing.isNotEmpty() && original) missing.sumOf { it.spec.size } else 0,
        )
    }
    private val mutableState = MutableStateFlow(diskState())
    val state: StateFlow<FormulaOcrStatus> = mutableState.asStateFlow()

    /** Download is explicit, optional, resumable by already verified component files, and size/hash checked. */
    suspend fun download() = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Formula OCR is closed." }
            downloadCancelled.set(false)
            mutableState.value = diskState().copy(downloading = true)
            try {
                val downloads = FormulaArtifacts.downloads
                val missing = downloads.filter { it.file(filesDirectory).length() != it.spec.size }
                require(StatFs(directory.path).availableBytes >= missing.sumOf { it.spec.size } + 32_000_000L) {
                    "Not enough storage. Free about 150 MB for Formula OCR and try again."
                }
                for (download in downloads) {
                    currentCoroutineContext().ensureActive()
                    if (downloadCancelled.get()) throw CancellationException("Download cancelled")
                    val artifact = download.spec
                    val file = download.file(filesDirectory)
                    file.parentFile?.mkdirs()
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
                    val part = File(file.parentFile, "${artifact.fileName}.part")
                    try {
                        val call = http.newCall(Request.Builder().url(artifact.url).build())
                        activeCall = call
                        call.execute().use { response ->
                            require(response.request.url.isHttps) { "Formula models require a secure download." }
                            val body = response.body ?: throw IOException("The model download was empty.")
                            artifact.checkResponse(response.code, 0, response.header("Content-Range"), body.contentLength())
                            val already = downloads.filter { it != download }.sumOf {
                                it.file(filesDirectory).length().coerceAtMost(it.spec.size)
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
                        VerifiedModelFiles.forget(file)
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
            OcrSessions.evictAll()
            val all = FormulaArtifacts.files.map { FormulaFile(FormulaArtifacts.folder, it) } +
                Pix2TextKvArtifacts.pinned.map { FormulaFile(Pix2TextKvArtifacts.folder, it) }
            for (artifact in all) {
                val model = artifact.file(filesDirectory)
                VerifiedModelFiles.forget(model)
                for (file in listOf(model, File(model.parentFile, "${artifact.spec.fileName}.part"))) {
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
                // A standalone photo may be white chalk on a dark board, so it keeps the dark-background check.
                val reading = recognizer.transcribe(bitmap, onPartial, 90_000L - (SystemClock.elapsedRealtime() - began), pageCrop = false)
                "${'$'}${'$'}\n${reading.latex}\n${'$'}${'$'}"
            } finally { bitmap.recycle() }
        }
    }

    /** Which formula model reads equations: pix2text-mfr with its KV-cache decoder when present, else pix2text-mfr. */
    internal val backend: FormulaBackend get() = backendOverride
        ?: if (FormulaBackend.PIX2TEXT_KV.installedIn(filesDirectory)) FormulaBackend.PIX2TEXT_KV else FormulaBackend.PIX2TEXT

    /**
     * Encoder and decoder sessions for a page's equations, decoded one after another. The sessions come from
     * [OcrSessions], so the next page can reuse them when memory allows.
     */
    internal suspend fun <T> withRecognizer(trace: OcrTrace? = null, block: suspend (Recognizer) -> T): T = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Formula OCR is closed." }
            val backend = backend
            check(backend.installedIn(filesDirectory)) { "Download Formula OCR in Settings first. It needs about 117 MB." }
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
                trace?.note("formula backend", backend.id)
                val files = backend.files
                trace.span("verify") { files.forEach { VerifiedModelFiles.verify(it.spec, it.file(filesDirectory), ::checkSetup) } }
                val env = OrtEnvironment.getEnvironment()
                val vocabulary = files.last().file(filesDirectory)
                suspend fun <R> session(index: Int, use: suspend (OrtSession) -> R): R =
                    OcrSessions.use(files[index].spec, files[index].file(filesDirectory), "formula", trace, memoryArena = true) { checkSetup(); use(it) }
                session(0) { encoder ->
                    session(1) { decoder ->
                        when (backend) {
                            FormulaBackend.PIX2TEXT ->
                                block(Recognizer(Pix2TextModel(env, encoder, decoder, trace.span("formula.vocab") { pix2TextVocabulary.get(vocabulary) }), backend))
                            FormulaBackend.FORMULA_NET ->
                                block(Recognizer(FormulaNetModel(env, encoder, decoder, trace.span("formula.vocab") { formulaNetVocabulary.get(vocabulary) }), backend))
                            FormulaBackend.PIX2TEXT_KV -> session(2) { step ->
                                block(Recognizer(Pix2TextKvModel(env, encoder, decoder, step, trace.span("formula.vocab") { pix2TextVocabulary.get(vocabulary) }), backend))
                            }
                        }
                    }
                }
            } finally { mutableState.value = diskState() }
        }
    }

    internal inner class Recognizer internal constructor(private val model: FormulaModel, val backend: FormulaBackend) {
        /**
         * Caller owns the bitmap. A failed equation leaves the batch sessions usable.
         * [pageCrop]: the crop comes from a page that `mixedPageBitmap` already normalised, so it is never inverted.
         * [onStep] is called after every decoder run; the equation fails after [maxDurationMs] in total, when one
         * decoder run takes longer than [TOKEN_STALL_MS], or with [FormulaRepetitionException] when the decoder
         * starts repeating itself ([formulaRepeatingTail]).
         */
        suspend fun transcribe(
            bitmap: Bitmap, onPartial: (String) -> Unit = {}, maxDurationMs: Long = 90_000L, trace: OcrTrace? = null,
            pageCrop: Boolean = true, onStep: () -> Unit = {},
        ): FormulaReading {
            val job = currentCoroutineContext()[Job]
            val watch = OcrWatchdog(TOKEN_STALL_MS, maxDurationMs.coerceIn(1L, 90_000L),
                stallMessage = "Formula recognition stopped making progress. Adjust this equation's crop and try again.",
                limitMessage = "Formula recognition timed out. Adjust this equation's crop and try again.",
                clock = SystemClock::elapsedRealtime)
            val stopped = java.util.concurrent.atomic.AtomicReference<String?>(null)
            fun checkActive() {
                job?.ensureActive()
                if (cancelled.get()) throw CancellationException("Formula recognition cancelled")
                (stopped.get() ?: watch.problem())?.let { throw IOException(it) }
            }
            checkActive()
            trace?.count("equations read")
            val began = SystemClock.elapsedRealtime()
            var tokensSeen = 0
            OrtSession.RunOptions().use { options ->
                synchronized(cancelLock) { activeRun = options }
                val watcher = scope.launch {
                    while (true) {
                        delay(100)
                        watch.problem()?.let { stopped.compareAndSet(null, it) }
                        if (job?.isActive == false || cancelled.get() || stopped.get() != null) {
                            synchronized(cancelLock) {
                                if (activeRun === options) runCatching { options.setTerminate(true) }
                            }
                            break
                        }
                    }
                }
                var outcome = "failed"
                try {
                    val reading = model.read(bitmap, pageCrop, options, trace) { generated ->
                        watch.beat(); onStep()
                        checkActive()
                        val before = tokensSeen
                        tokensSeen = generated.size
                        if (repetitionGuard && generated.isNotEmpty() && formulaRepeatingTail(generated) > 0) {
                            trace?.count("equations stopped repeating")
                            outcome = "repeating"
                            throw FormulaRepetitionException(generated.size)
                        }
                        if (generated.size / 8 != before / 8) model.partial(generated)?.let(onPartial)
                    }
                    checkActive()
                    outcome = "read"
                    trace?.count("formula tokens", reading.tokens.toLong())
                    return reading
                } catch (failure: Exception) {
                    checkActive()
                    throw failure
                } finally {
                    watcher.cancel()
                    synchronized(cancelLock) { if (activeRun === options) activeRun = null }
                    // One memory sample and one record per equation instead of one per decoded token.
                    trace?.sampleMemory(stage = "formula.equation")
                    trace?.item("equations", mapOf("ms" to (SystemClock.elapsedRealtime() - began), "tokens" to tokensSeen,
                        "outcome" to outcome, "backend" to backend.id))
                }
            }
        }
    }

    override fun close() {
        closed = true
        cancel(); cancelDownload(); scope.cancel()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/** pix2text-mfr (DeiT encoder, TrOCR decoder without a KV cache): every token re-reads all tokens so far. */
internal class Pix2TextModel(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val decoder: OrtSession,
    private val tokens: FormulaTokens,
) : FormulaModel {
    override fun partial(ids: List<Int>): String? = runCatching { tokens.decode(ids) }.getOrNull()

    override fun read(bitmap: Bitmap, pageCrop: Boolean, options: OrtSession.RunOptions, trace: OcrTrace?, onTokens: (List<Int>) -> Unit): FormulaReading {
        val pixels = trace.span("formula.prepare") { formulaPixels(bitmap, invertDark = !pageCrop) }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), longArrayOf(1, 3, 384, 384)).use { imageTensor ->
            trace.span("formula.encode", OcrTrace.Kind.RUN) { encoder.run(mapOf("pixel_values" to imageTensor), options) }.use { encoded ->
                onTokens(emptyList())
                val hidden = encoded[0] as OnnxTensor
                val generated = ArrayList<Int>()
                val row = FloatArray(FormulaTokens.VOCABULARY_SIZE)
                var probabilitySum = 0.0
                repeat(FormulaTokens.MAX_NEW_TOKENS) {
                    val ids = LongArray(generated.size + 1).also { it[0] = FormulaTokens.START.toLong(); for (i in generated.indices) it[i + 1] = generated[i].toLong() }
                    OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong())).use { input ->
                        trace?.count("formula decoder steps")
                        trace?.count("formula decoder token positions", ids.size.toLong())
                        trace.span("formula.decode", OcrTrace.Kind.RUN, detail = false) { decoder.run(mapOf("input_ids" to input, "encoder_hidden_states" to hidden), options) }.use { result ->
                            val logits = (result[0] as OnnxTensor).floatBuffer
                            val offset = (ids.size - 1) * FormulaTokens.VOCABULARY_SIZE
                            require(logits.remaining() == ids.size * FormulaTokens.VOCABULARY_SIZE) { "The formula model returned an unexpected output shape." }
                            logits.position(offset); logits.get(row)
                            var best = 0
                            var score = Float.NEGATIVE_INFINITY
                            for (id in row.indices) {
                                val value = row[id]
                                if (value.isFinite() && value > score) { best = id; score = value }
                            }
                            require(score.isFinite()) { "The formula model did not produce a readable equation." }
                            probabilitySum += softmaxTop(row)
                            generated.add(best)
                        }
                    }
                    if (generated.last() == FormulaTokens.EOS) {
                        return FormulaReading(tokens.completedLatex(generated), generated.size - 1, (probabilitySum / generated.size).toFloat())
                    }
                    onTokens(generated)
                }
                throw IOException("The equation exceeded the 512-token limit. Adjust its crop and try again.")
            }
        }
    }
}

/**
 * DeiT RGB resize + NCHW normalisation. With [invertDark], a crop whose median brightness is dark (white-on-black
 * chalk or slides) is inverted; the median covers the whole crop because ink is only a minority of its pixels.
 */
internal fun formulaPixels(file: File, invertDark: Boolean = true): FloatArray {
    val source = PhotoFiles.readBitmap(file, 1600)
    return try { formulaPixels(source, invertDark) } finally { source.recycle() }
}

/** Caller keeps ownership of the source bitmap. */
internal fun formulaPixels(source: Bitmap, invertDark: Boolean = true): FloatArray {
    val resized = Bitmap.createScaledBitmap(source, 384, 384, true)
    try {
        val argb = IntArray(384 * 384)
        resized.getPixels(argb, 0, 384, 0, 0, 384, 384)
        return formulaPlanes(argb, invertDark)
    } finally { if (resized !== source) resized.recycle() }
}

/** Composites over white, inverts dark crops when asked ([formulaDarkBackground]), and scales to -1..1 per channel. */
internal fun formulaPlanes(argb: IntArray, invertDark: Boolean): FloatArray {
    val invert = invertDark && formulaDarkBackground(argb)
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
}

/** True when the median brightness (transparent pixels count as white) is below 110 of 255. */
internal fun formulaDarkBackground(argb: IntArray): Boolean {
    if (argb.isEmpty()) return false
    val histogram = IntArray(256)
    for (p in argb) {
        val alpha = (p ushr 24 and 255) / 255f
        val luminance = ((p ushr 16 and 255) * 299 + (p ushr 8 and 255) * 587 + (p and 255) * 114) / 1000
        histogram[(luminance * alpha + 255f * (1 - alpha)).toInt().coerceIn(0, 255)]++
    }
    var seen = 0
    for (level in 0..255) {
        seen += histogram[level]
        if (seen * 2 >= argb.size) return level < 110
    }
    return false
}
