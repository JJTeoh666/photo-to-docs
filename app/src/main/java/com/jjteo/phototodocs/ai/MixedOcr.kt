package com.jjteo.phototodocs.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.jjteo.phototodocs.data.PhotoFiles
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A local segmentation/OCR pipeline. No chat provider or general language model is called. */
class MixedOcr(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val formulaOcr: FormulaOcr,
    private val models: MixedOcrModels,
    /** Optional page-layout and orientation models; null or not installed keeps the geometry-only pipeline. */
    private val layout: MixedOcrModels? = null,
) : AutoCloseable {
    private val owner = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelled = AtomicBoolean(false)
    private val runLock = Any()
    private var activeRun: OrtSession.RunOptions? = null
    @Volatile private var closed = false

    suspend fun transcribe(
        pageId: String, image: File, onProgress: (String) -> Unit = {},
        onDraft: (MixedOcrDraft) -> Unit = {},
    ): MixedOcrDraft = operate(null, pageId, image, null, onProgress, onDraft)

    suspend fun revise(
        draft: MixedOcrDraft, regions: List<FormulaRegion>, onProgress: (String) -> Unit = {},
        onDraft: (MixedOcrDraft) -> Unit = {},
    ): MixedOcrDraft = operate(draft, draft.pageId, File(draft.sourcePath), regions, onProgress, onDraft)

    private suspend fun operate(
        previous: MixedOcrDraft?, pageId: String, image: File, edited: List<FormulaRegion>?,
        onProgress: (String) -> Unit, onDraft: (MixedOcrDraft) -> Unit,
    ): MixedOcrDraft = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Page OCR is closed." }
            cancelled.set(false)
            val task = currentCoroutineContext()[Job]
            val began = SystemClock.elapsedRealtime()
            fun checkActive() {
                task?.ensureActive()
                if (cancelled.get()) throw CancellationException("Page recognition cancelled")
                if (SystemClock.elapsedRealtime() - began >= PAGE_TIMEOUT_MS) throw IOException("Page OCR reached its time limit. Review the completed regions, or recognise a smaller page crop.")
            }
            checkActive()
            onProgress("Checking local page models…")
            models.verify(::checkActive)
            checkActive()
            val source = PhotoFiles.readBitmap(image, 2800)
            val page = mixedPageBitmap(source)
            source.recycle()
            try {
                // Keep the last completed review visible until this retry produces new results.
                var draft = previous?.copy(formulas = edited ?: previous.formulas)
                    ?: MixedOcrDraft(pageId, image.absolutePath, page.width, page.height)
                onDraft(draft)
                val warnings = mutableListOf<String>()
                val useLayout = edited == null && layout?.state?.value?.installed == true
                if (useLayout) {
                    onProgress("Finding page layout…")
                    layout!!.verify(::checkActive)
                    val blocks = try { detectLayout(page, ::checkActive) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) {
                            task?.ensureActive()
                            if (cancelled.get()) throw CancellationException("Page recognition cancelled")
                            warnings += "Page layout could not be read (${failure.message.orEmpty().take(120)}). Paragraphs and order use line positions instead."
                            emptyList()
                        }
                    draft = draft.copy(layout = blocks)
                }
                val regions = if (edited == null) {
                    onProgress("Finding equations…")
                    val pictures = draft.layout.filter { it.picture }.map { block ->
                        FormulaRegion(bounds = block.bounds, keepAsImage = true, score = block.score, kind = FormulaRegion.pictureKind(block.label))
                    }
                    // Equations inside a figure or table belong to that picture, not to the text.
                    // Judged by area, and a box straddling a figure edge is clipped to the outside so the two never overlap.
                    val equations = detectFormulas(page, ::checkActive).mapNotNull { formula ->
                        formulaOutsidePictures(formula.bounds, pictures.map { it.bounds })?.let { formula.copy(bounds = it) }
                    }
                    (equations + pictures).sortedWith(compareBy<FormulaRegion> { it.bounds.top }.thenBy { it.bounds.left })
                } else {
                    require(edited.map { it.id }.distinct().size == edited.size) { "Each equation needs a unique region." }
                    edited.map { candidate ->
                        val old = previous?.formulas?.find { it.id == candidate.id }
                        // The screen clears latex when the crop changes; also enforce it here.
                        if (old != null && old.bounds != candidate.bounds && candidate.latex == old.latex) {
                            candidate.copy(latex = null, error = null)
                        } else candidate
                    }
                }
                draft = draft.copy(formulas = regions)
                onDraft(draft)
                checkActive()
                onProgress("Finding text lines…")
                try {
                    val lines = readText(page, regions, ::checkActive,
                        onProgress = { done, total -> onProgress("Reading text $done of $total…") },
                        onLines = { partial -> draft = draft.copy(textLines = partial); onDraft(draft) })
                    draft = draft.copy(textLines = lines)
                    val unsure = lines.count { it.uncertain }
                    if (unsure > 0) warnings += "$unsure text line${if (unsure == 1) " is" else "s are"} uncertain and outlined in amber. Compare ${if (unsure == 1) "it" else "them"} with the photo."
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) {
                    task?.ensureActive()
                    if (cancelled.get()) throw CancellationException("Page recognition cancelled")
                    warnings += failure.message ?: "Some text could not be recognised. Review the original photo."
                    // A previous draft is never used here: changed masks can invalidate its prose.
                }
                draft = draft.copy(warnings = warnings.toList())
                onDraft(draft)
                val pending = draft.formulas.filter { it.latex.isNullOrBlank() && !it.keepAsImage }
                if (pending.isNotEmpty()) {
                    onProgress("Opening equation recogniser…")
                    try {
                        checkActive()
                        // Text detector and recognizer sessions are already closed here.
                        formulaOcr.withRecognizer { recognizer ->
                            for ((index, region) in pending.withIndex()) {
                                checkActive()
                                onProgress("Reading equation ${index + 1} of ${pending.size}…")
                                suspend fun read(scale: Float): String {
                                    val crop = mixedPaddedCrop(page, region.bounds, scale)
                                    try {
                                        return recognizer.transcribe(crop,
                                            onPartial = { onProgress("Reading equation ${index + 1} of ${pending.size}…") },
                                            maxDurationMs = PAGE_TIMEOUT_MS - (SystemClock.elapsedRealtime() - began))
                                    } finally { crop.recycle() }
                                }
                                val recognised = try {
                                    var latex = read(1f)
                                    // Unbalanced braces or \left/\right usually mean a clipped symbol: retry once wider.
                                    val problem = latexProblem(latex)
                                    if (problem != null) {
                                        checkActive()
                                        val retry = try { read(2.5f) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
                                        if (retry != null && latexProblem(retry) == null) latex = retry
                                        else warnings += "Equation ${index + 1} may be incomplete: $problem. Check its LaTeX against the photo."
                                    }
                                    region.copy(latex = latex, error = null)
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (failure: Exception) {
                                    task?.ensureActive()
                                    if (cancelled.get()) throw CancellationException("Page recognition cancelled")
                                    region.copy(latex = null, error = failure.message ?: "This equation needs review.")
                                }
                                draft = draft.copy(formulas = draft.formulas.map { if (it.id == region.id) recognised else it })
                                onDraft(draft)
                            }
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        task?.ensureActive()
                        if (cancelled.get()) throw CancellationException("Page recognition cancelled")
                        val message = failure.message ?: "The equation recogniser could not finish."
                        draft = draft.copy(formulas = draft.formulas.map { if (!it.resolved) it.copy(error = message) else it })
                        warnings += message
                    }
                }
                draft = draft.copy(warnings = warnings.distinct())
                onDraft(draft)
                onProgress("Ready to review")
                draft
            } finally { page.recycle() }
        }
    }

    private suspend fun detectFormulas(page: Bitmap, checkActive: () -> Unit): List<FormulaRegion> {
        val env = OrtEnvironment.getEnvironment()
        val size = 768
        val scale = min(size.toFloat() / page.width, size.toFloat() / page.height)
        val width = (page.width * scale).roundToInt().coerceAtLeast(1)
        val height = (page.height * scale).roundToInt().coerceAtLeast(1)
        val left = (size - width) / 2
        val top = (size - height) / 2
        // Antialiased (triangle-filter) shrinking: createScaledBitmap skipped thin strokes at 3-4x reduction and
        // the detector then missed whole rows of equations (recall 95.0% -> 97.4% on rendered 2800 px pages).
        val smooth = mixedSmoothScale(page.width, page.height, width, height) { y, into -> page.getPixels(into, 0, page.width, 0, y, page.width, 1) }
        val resized = Bitmap.createBitmap(smooth, width, height, Bitmap.Config.ARGB_8888)
        val input = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val values = try {
            Canvas(input).apply { drawColor(Color.rgb(114, 114, 114)); drawBitmap(resized, left.toFloat(), top.toFloat(), null) }
            mixedPixels(input, rgb = true, normalise = false)
        } finally { input.recycle(); resized.recycle() }
        checkActive()
        return sessionOptions().use { config ->
            env.createSession(models.file("mixed-formula-detector").path, config).use { session ->
                checkActive()
                OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
                    run(session, mapOf("images" to tensor), checkActive).use { result ->
                        val output = result[0] as OnnxTensor
                        val shape = output.info.shape
                        require(shape.size == 3 && shape[0] == 1L && shape[1] == 6L) { "The equation detector returned an unexpected shape." }
                        val count = shape[2].toInt()
                        val logits = output.floatBuffer
                        val found = mutableListOf<FormulaRegion>()
                        for (i in 0 until count) {
                            if (i % 1024 == 0) checkActive()
                            val inline = logits.get(4 * count + i)
                            val display = logits.get(5 * count + i)
                            val score = max(inline, display)
                            if (!score.isFinite() || score < .25f) continue
                            val x = logits.get(i); val y = logits.get(count + i)
                            val w = logits.get(2 * count + i); val h = logits.get(3 * count + i)
                            if (!listOf(x, y, w, h).all { it.isFinite() } || w <= 0 || h <= 0) continue
                            val x1 = ((x - w / 2 - left) / scale).coerceIn(0f, page.width.toFloat())
                            val y1 = ((y - h / 2 - top) / scale).coerceIn(0f, page.height.toFloat())
                            val x2 = ((x + w / 2 - left) / scale).coerceIn(0f, page.width.toFloat())
                            val y2 = ((y + h / 2 - top) / scale).coerceIn(0f, page.height.toFloat())
                            if (x2 - x1 < 2 || y2 - y1 < 2) continue
                            found += FormulaRegion(bounds = OcrRect(x1 / page.width, y1 / page.height, x2 / page.width, y2 / page.height), inline = inline > display, score = score)
                        }
                        checkActive()
                        // IoU alone keeps nested and split boxes, which were read twice as overlapping equations.
                        val kept = resolveFormulaOverlaps(found, tighten = { band -> inkWithin(page, band) })
                        require(kept.size <= 100) { "Too many equation regions were found. Crop one page or review a smaller section." }
                        kept
                    }
                }
            }
        }
    }

    private suspend fun readText(
        page: Bitmap, formulas: List<FormulaRegion>, checkActive: () -> Unit,
        onProgress: (Int, Int) -> Unit,
        onLines: (List<MixedTextLine>) -> Unit,
    ): List<MixedTextLine> {
        // Mask only a working copy. This prevents formula symbols being duplicated as prose.
        val prose = page.copy(Bitmap.Config.ARGB_8888, true)
        try {
            val canvas = Canvas(prose)
            // Paint each region with the surrounding paper colour; pure white on grey paper makes edges
            // that the text detector can read as extra lines.
            val colours = formulas.map { mixedPaperAround(page, it.bounds) }
            formulas.forEachIndexed { index, region ->
                val box = region.bounds
                canvas.drawRect(box.left * page.width, box.top * page.height, box.right * page.width, box.bottom * page.height,
                    Paint().apply { color = colours[index] })
            }
            val boxes = detectText(prose, checkActive).flatMap { quad ->
                // Splitting around equations and very wide lines applies to horizontal lines only.
                if (quad.rotated) listOf(quad)
                else splitAroundFormulas(quad.bounds, formulas.map { region -> region.bounds })
                    .flatMap { splitWideLine(prose, it) }.map { TextQuad.of(it) }
            }
            if (boxes.isEmpty()) return emptyList()
            val characters = mixedCharacters(models.file("mixed-text-config").readText(Charsets.UTF_8))
            val env = OrtEnvironment.getEnvironment()
            // Detection sessions have been closed, so only the line recognizer is resident now.
            return sessionOptions().use { config ->
                env.createSession(models.file("mixed-text-recognizer").path, config).use { session ->
                    checkActive()
                    val found = arrayOfNulls<MixedTextLine>(boxes.size)
                    var done = 0
                    // Like PaddleOCR, lines of similar shape are recognised together (up to 6 per run), padded
                    // to the widest line of the batch; this cuts per-run overhead on pages with many lines.
                    for (batch in mixedRecognitionBatches(boxes.map { mixedLineWidth(it, prose.width, prose.height) })) {
                        checkActive()
                        val crops = batch.map { mixedQuadCrop(prose, boxes[it]) }
                        try {
                            val height = 48
                            val widths = crops.map { ceil(it.width.toDouble() * height / it.height).toInt().coerceIn(1, 3200) }
                            val width = max(160, widths.max())
                            val area = 3 * height * width
                            val values = FloatArray(batch.size * area)
                            crops.forEachIndexed { slot, crop ->
                                val actualWidth = widths[slot]
                                val resized = Bitmap.createScaledBitmap(crop, actualWidth, height, true)
                                try {
                                    val one = mixedPixels(resized, rgb = false, normalise = true)
                                    // Reference RecResizeImg pads with exact zero after normalisation.
                                    for (channel in 0..2) for (y in 0 until height) {
                                        System.arraycopy(one, channel * actualWidth * height + y * actualWidth,
                                            values, slot * area + channel * width * height + y * width, actualWidth)
                                    }
                                } finally { if (resized !== crop) resized.recycle() }
                            }
                            OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(batch.size.toLong(), 3, height.toLong(), width.toLong())).use { tensor ->
                                run(session, mapOf("x" to tensor), checkActive).use { result ->
                                    val output = result[0] as OnnxTensor
                                    val shape = output.info.shape
                                    require(shape.size == 3 && shape[0] == batch.size.toLong() && shape[2] == characters.size.toLong()) { "The text model and vocabulary do not match." }
                                    val steps = shape[1].toInt()
                                    val all = output.floatBuffer
                                    batch.forEachIndexed { slot, index ->
                                        val slice = all.duplicate().apply { position(slot * steps * characters.size); limit((slot + 1) * steps * characters.size) }.slice()
                                        val text = mixedCtc(slice, steps, characters)
                                        found[index] = MixedTextLine(bounds = boxes[index].bounds,
                                            text = text.first.ifBlank { "[Text needs review]" }, confidence = if (text.first.isBlank()) 0f else text.second)
                                    }
                                }
                            }
                        } finally { crops.forEach { it.recycle() } }
                        done += batch.size
                        onProgress(done, boxes.size)
                        onLines(found.filterNotNull())
                    }
                    found.filterNotNull()
                }
            }
        } finally { prose.recycle() }
    }

    /** PP-DocLayoutV3: an 800×800 RGB input scaled to 0–1, with the page size passed for box scaling. */
    private suspend fun detectLayout(page: Bitmap, checkActive: () -> Unit): List<LayoutBlock> {
        val models = requireNotNull(layout)
        val input = Bitmap.createScaledBitmap(page, 800, 800, true)
        val values = try { mixedPixels(input, rgb = true, normalise = false) } finally { if (input !== page) input.recycle() }
        checkActive()
        val env = OrtEnvironment.getEnvironment()
        return sessionOptions().use { config ->
            env.createSession(models.file("layout-detector").path, config).use { session ->
                checkActive()
                OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(800f, 800f)), longArrayOf(1, 2)).use { shape ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, 800, 800)).use { image ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(800f / page.height, 800f / page.width)), longArrayOf(1, 2)).use { factor ->
                            run(session, mapOf("im_shape" to shape, "image" to image, "scale_factor" to factor), checkActive).use { result ->
                                val output = result[0] as OnnxTensor
                                val dims = output.info.shape
                                require(dims.size == 2 && dims[1] == 7L) { "The layout model returned an unexpected shape." }
                                mixedLayoutBlocks(output.floatBuffer, dims[0].toInt(), page.width, page.height)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Clockwise turn (0, 90, 180 or 270) that makes the photo upright, from the page-orientation model.
     * Returns 0 when the layout models are not installed or the model is unsure.
     */
    suspend fun uprightTurn(image: File): Int = withContext(Dispatchers.IO) {
        val models = layout ?: return@withContext 0
        if (!models.state.value.installed) return@withContext 0
        owner.withLock {
            check(!closed) { "Page OCR is closed." }
            cancelled.set(false)
            val job = currentCoroutineContext()[Job]
            fun checkActive() { job?.ensureActive(); if (cancelled.get()) throw CancellationException("Page recognition cancelled") }
            models.verify(::checkActive)
            val source = PhotoFiles.readBitmap(image, 1024)
            // resize_short 256, centre crop 224, ImageNet normalisation, BGR channel order like PaddleX.
            val values = try {
                val scale = 256f / min(source.width, source.height)
                val resized = Bitmap.createScaledBitmap(source, max(224, (source.width * scale).roundToInt()), max(224, (source.height * scale).roundToInt()), true)
                try {
                    val crop = Bitmap.createBitmap(resized, (resized.width - 224) / 2, (resized.height - 224) / 2, 224, 224)
                    try {
                        val raw = mixedPixels(crop, rgb = false, normalise = false)
                        // PaddleX applies the listed mean/std in the BGR channel order it reads images in.
                        val means = floatArrayOf(.485f, .456f, .406f); val stds = floatArrayOf(.229f, .224f, .225f)
                        val area = 224 * 224
                        for (i in raw.indices) raw[i] = (raw[i] - means[i / area]) / stds[i / area]
                        raw
                    } finally { if (crop !== resized) crop.recycle() }
                } finally { if (resized !== source) resized.recycle() }
            } finally { source.recycle() }
            val env = OrtEnvironment.getEnvironment()
            sessionOptions().use { config ->
                env.createSession(models.file("page-orientation").path, config).use { session ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, 224, 224)).use { tensor ->
                        run(session, mapOf("x" to tensor), ::checkActive).use { result ->
                            val output = result[0] as OnnxTensor
                            require(output.info.shape.contentEquals(longArrayOf(1, 4))) { "The orientation model returned an unexpected shape." }
                            val probabilities = FloatArray(4).also { output.floatBuffer.get(it) }
                            uprightClockwiseTurn(probabilities)
                        }
                    }
                }
            }
        }
    }

    private suspend fun detectText(page: Bitmap, checkActive: () -> Unit): List<TextQuad> {
        val scale = min(1f, 1536f / max(page.width, page.height))
        val width = max(32, (page.width * scale / 32).roundToInt() * 32)
        val height = max(32, (page.height * scale / 32).roundToInt() * 32)
        val input = Bitmap.createScaledBitmap(page, width, height, true)
        val values = try { mixedDetectorPixels(input) } finally { if (input !== page) input.recycle() }
        checkActive()
        val env = OrtEnvironment.getEnvironment()
        return sessionOptions().use { config ->
            env.createSession(models.file("mixed-text-detector").path, config).use { session ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, height.toLong(), width.toLong())).use { tensor ->
                    run(session, mapOf("x" to tensor), checkActive).use { result ->
                        val output = result[0] as OnnxTensor
                        val shape = output.info.shape
                        require(shape.size == 4 && shape[0] == 1L && shape[1] == 1L) { "The text detector returned an unexpected shape." }
                        mixedTextQuads(output.floatBuffer, shape[3].toInt(), shape[2].toInt(), checkActive)
                    }
                }
            }
        }
    }

    private suspend fun run(session: OrtSession, inputs: Map<String, OnnxTensor>, checkActive: () -> Unit): OrtSession.Result {
        checkActive()
        val job = currentCoroutineContext()[Job]
        val began = SystemClock.elapsedRealtime()
        val expired = AtomicBoolean(false)
        OrtSession.RunOptions().use { options ->
            synchronized(runLock) { activeRun = options }
            val watch = scope.launch {
                while (true) {
                    delay(100)
                    if (SystemClock.elapsedRealtime() - began >= STAGE_TIMEOUT_MS) expired.set(true)
                    if (job?.isActive == false || cancelled.get() || expired.get()) {
                        synchronized(runLock) { if (activeRun === options) runCatching { options.setTerminate(true) } }
                        break
                    }
                }
            }
            try {
                val result = session.run(inputs, options)
                try {
                    checkActive()
                    if (expired.get()) throw IOException("A page OCR step timed out. Review the completed regions and retry a smaller crop.")
                    return result
                } catch (failure: Throwable) { result.close(); throw failure }
            } catch (failure: Exception) {
                checkActive()
                if (expired.get()) throw IOException("A page OCR step timed out. Review the completed regions and retry a smaller crop.", failure)
                throw failure
            } finally {
                watch.cancel()
                synchronized(runLock) { if (activeRun === options) activeRun = null }
            }
        }
    }

    fun cancel() {
        cancelled.set(true)
        formulaOcr.cancel()
        synchronized(runLock) { activeRun?.let { runCatching { it.setTerminate(true) } } }
    }

    override fun close() { closed = true; cancel(); scope.cancel() }

    private fun sessionOptions() = OrtTuning.options()

    companion object {
        private const val PAGE_TIMEOUT_MS = 180_000L
        private const val STAGE_TIMEOUT_MS = 45_000L
    }
}

/** RGB compositing and dark-page handling preserve the source file and coordinates. */
/** [band] shrunk to the ink inside it on [page], or null when it holds only paper. */
private fun inkWithin(page: Bitmap, band: OcrRect): OcrRect? {
    val left = (band.left * page.width).toInt().coerceIn(0, page.width - 1)
    val top = (band.top * page.height).toInt().coerceIn(0, page.height - 1)
    val width = ((band.right * page.width).roundToInt() - left).coerceIn(1, page.width - left)
    val height = ((band.bottom * page.height).roundToInt() - top).coerceIn(1, page.height - top)
    val pixels = IntArray(width * height)
    page.getPixels(pixels, 0, width, left, top, width, height)
    val ink = mixedInkBox(pixels, width, height) ?: return null
    return OcrRect((left + ink[0]).toFloat() / page.width, (top + ink[1]).toFloat() / page.height,
        (left + ink[2]).toFloat() / page.width, (top + ink[3]).toFloat() / page.height)
}

internal fun mixedPageBitmap(source: Bitmap): Bitmap {
    val pixels = IntArray(source.width * source.height)
    source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
    PagePixels.composite(pixels)
    // Decide from the middle of the page, not its edge: a dark desk around white paper must not invert it.
    if (PagePixels.darkPaper(pixels, source.width, source.height)) PagePixels.invert(pixels)
    PagePixels.evenOutLighting(pixels, source.width, source.height)
    return Bitmap.createBitmap(pixels, source.width, source.height, Bitmap.Config.ARGB_8888)
}

/** Crop of a text line: an exact axis-aligned crop, or a straightened copy of a slanted line. */
internal fun mixedQuadCrop(page: Bitmap, quad: TextQuad): Bitmap {
    if (!quad.rotated) return mixedCrop(page, quad.bounds)
    val x = FloatArray(4) { quad.xs[it] * page.width }; val y = FloatArray(4) { quad.ys[it] * page.height }
    fun distance(a: Int, b: Int) = kotlin.math.hypot((x[a] - x[b]).toDouble(), (y[a] - y[b]).toDouble()).toFloat()
    val width = max(distance(0, 1), distance(3, 2)).roundToInt().coerceIn(2, 8000)
    val height = max(distance(0, 3), distance(1, 2)).roundToInt().coerceIn(2, 2000)
    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val matrix = android.graphics.Matrix()
    check(matrix.setPolyToPoly(floatArrayOf(x[0], y[0], x[1], y[1], x[2], y[2], x[3], y[3]), 0,
        floatArrayOf(0f, 0f, width.toFloat(), 0f, width.toFloat(), height.toFloat(), 0f, height.toFloat()), 0, 4)) { "Could not straighten a text line." }
    Canvas(result).apply { drawColor(Color.WHITE); drawBitmap(page, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)) }
    return result
}

/** Formula crops get a small margin (6–12 px) so symbols touching the detector box are not clipped. */
internal fun mixedPaddedCrop(page: Bitmap, rect: OcrRect, scale: Float = 1f): Bitmap {
    val pad = (rect.height * page.height * .08f).coerceIn(6f, 12f) * scale
    val dx = pad / page.width; val dy = pad / page.height
    return mixedCrop(page, OcrRect((rect.left - dx).coerceAtLeast(0f), (rect.top - dy).coerceAtLeast(0f),
        (rect.right + dx).coerceAtMost(1f), (rect.bottom + dy).coerceAtMost(1f)))
}

/** Median colour of a thin ring just outside [rect], used to hide a formula with matching paper colour. */
internal fun mixedPaperAround(page: Bitmap, rect: OcrRect): Int {
    val l = floor(rect.left * page.width).toInt(); val t = floor(rect.top * page.height).toInt()
    val r = ceil(rect.right * page.width).toInt(); val b = ceil(rect.bottom * page.height).toInt()
    val samples = mutableListOf<Int>()
    fun take(x: Int, y: Int) { if (x in 0 until page.width && y in 0 until page.height) samples += page.getPixel(x, y) }
    val step = max(1, (r - l + b - t) / 200)
    for (gap in 2..4) {
        var x = l; while (x <= r) { take(x, t - gap); take(x, b + gap); x += step }
        var y = t; while (y <= b) { take(l - gap, y); take(r + gap, y); y += step }
    }
    if (samples.isEmpty()) return Color.WHITE
    fun median(shift: Int) = samples.map { it ushr shift and 255 }.sorted()[samples.size / 2]
    // Use the brighter half's median so ink crossing the ring does not darken the patch.
    val bright = samples.sortedByDescending { PagePixels.luminance(it) }.take(max(1, samples.size / 2))
    fun brightMedian(shift: Int) = bright.map { it ushr shift and 255 }.sorted()[bright.size / 2]
    return if (bright.size >= 4) Color.rgb(brightMedian(16), brightMedian(8), brightMedian(0)) else Color.rgb(median(16), median(8), median(0))
}

internal fun mixedCrop(bitmap: Bitmap, rect: OcrRect): Bitmap {
    val x = floor(rect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
    val y = floor(rect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
    val right = ceil(rect.right * bitmap.width).toInt().coerceIn(x + 1, bitmap.width)
    val bottom = ceil(rect.bottom * bitmap.height).toInt().coerceIn(y + 1, bitmap.height)
    val result = Bitmap.createBitmap(bitmap, x, y, right - x, bottom - y)
    // A whole-page equation must not transfer ownership of the shared page bitmap.
    return if (result === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else result
}

private fun mixedPixels(bitmap: Bitmap, rgb: Boolean, normalise: Boolean): FloatArray {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return FloatArray(pixels.size * 3) { index ->
        val channel = index / pixels.size
        val shift = if (rgb) 16 - channel * 8 else channel * 8
        val value = (pixels[index % pixels.size] ushr shift and 255) / 255f
        if (normalise) (value - .5f) / .5f else value
    }
}

private fun mixedDetectorPixels(bitmap: Bitmap): FloatArray {
    val values = mixedPixels(bitmap, rgb = false, normalise = false)
    val means = floatArrayOf(.485f, .456f, .406f)
    val stds = floatArrayOf(.229f, .224f, .225f)
    val area = bitmap.width * bitmap.height
    for (i in values.indices) values[i] = (values[i] - means[i / area]) / stds[i / area]
    return values
}

/** Narrow parser for the pinned YAML's character list, preserving quoted and Unicode whitespace. */
internal fun mixedCharacters(yaml: String): List<String> {
    val characters = mutableListOf<String>()
    var dictionary = false
    for (line in yaml.lineSequence()) {
        if (line == "  character_dict:") { dictionary = true; continue }
        if (!dictionary) continue
        if (!line.startsWith("  - ")) break
        val raw = line.removePrefix("  - ")
        val value = if (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2) raw.substring(1, raw.length - 1).replace("''", "'") else raw
        require(value.isNotEmpty() && value.codePointCount(0, value.length) == 1) { "The text vocabulary has an unsupported character entry." }
        characters += value
    }
    require(characters.size == 18708 && characters.distinct().size == characters.size) { "The text vocabulary does not match the installed model." }
    return listOf("") + characters + " "
}

/** Greedy CTC collapse; all timesteps are consumed, including repeated labels separated by blanks. */
internal fun mixedCtc(logits: FloatBuffer, steps: Int, characters: List<String>): Pair<String, Float> {
    require(logits.remaining() == steps * characters.size) { "The text recognizer returned an unexpected output size." }
    val text = StringBuilder(); var previous = -1; var sum = 0f; var count = 0
    for (step in 0 until steps) {
        var best = 0; var score = Float.NEGATIVE_INFINITY
        for (id in characters.indices) {
            val value = logits.get(step * characters.size + id)
            if (value.isFinite() && value > score) { best = id; score = value }
        }
        require(score.isFinite()) { "The text recognizer returned unreadable values." }
        if (best != 0 && best != previous) { text.append(characters[best]); sum += score; count++ }
        previous = best
    }
    return text.toString() to if (count == 0) 0f else (sum / count).coerceIn(0f, 1f)
}

internal fun splitAroundFormulas(line: OcrRect, formulas: List<OcrRect>): List<OcrRect> {
    var parts = listOf(line)
    for (formula in formulas) {
        if (!line.intersects(formula) || line.verticalOverlap(formula) < min(line.height, formula.height) * .35f) continue
        parts = parts.flatMap { part ->
            if (!part.intersects(formula)) listOf(part) else buildList {
                if (formula.left - part.left > .001f) add(OcrRect(part.left, part.top, min(part.right, formula.left), part.bottom))
                if (part.right - formula.right > .001f) add(OcrRect(max(part.left, formula.right), part.top, part.right, part.bottom))
            }
        }
    }
    return parts
}

private fun splitWideLine(page: Bitmap, line: OcrRect): List<OcrRect> {
    val pixelHeight = max(1f, line.height * page.height)
    val maxWidth = max(16, floor(pixelHeight * 3200 / 48).toInt())
    val start = floor(line.left * page.width).toInt()
    val end = ceil(line.right * page.width).toInt().coerceAtMost(page.width)
    if (end - start <= maxWidth) return listOf(line)
    val top = floor(line.top * page.height).toInt().coerceIn(0, page.height - 1)
    val height = ceil(line.height * page.height).toInt().coerceIn(1, page.height - top)
    val parts = mutableListOf<OcrRect>(); var left = start
    while (left < end) {
        var right = min(end, left + maxWidth)
        if (right < end) {
            var bestInk = Int.MAX_VALUE
            val pixels = IntArray(height)
            for (x in max(left + 1, right - maxWidth / 4) until right) {
                page.getPixels(pixels, 0, 1, x, top, 1, height)
                val ink = pixels.count { (Color.red(it) + Color.green(it) + Color.blue(it)) / 3 < 210 }
                if (ink <= bestInk) { bestInk = ink; right = x }
            }
        }
        parts += OcrRect(left.toFloat() / page.width, line.top, right.toFloat() / page.width, line.bottom)
        left = right
    }
    return parts
}
