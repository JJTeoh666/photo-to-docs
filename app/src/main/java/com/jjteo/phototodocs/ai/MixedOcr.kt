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
import androidx.core.graphics.scale
import com.jjteo.phototodocs.data.PhotoFiles
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    context: Context,
    private val formulaOcr: FormulaOcr,
    /** The installed offline OCR pack ([OfflineOcrPack]). */
    private val models: OfflineOcrFiles,
    /**
     * Whether to run the optional PP-DocLayoutV3 layout model when it is installed: the Settings switch, off by default
     * and always off below the device floor. Page orientation (part of the main pack) runs whenever it is installed.
     */
    private val useLayout: () -> Boolean = { false },
) : AutoCloseable {
    private val owner = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelled = AtomicBoolean(false)
    private val runLock = Any()
    private var activeRun: OrtSession.RunOptions? = null
    @Volatile private var closed = false
    /** The photo [uprightTurn] decoded, handed to the next [operate] on the same file so it is decoded once. */
    private var decoded: DecodedPhoto? = null
    private class DecodedPhoto(val path: String, val length: Long, val modified: Long, val bitmap: Bitmap)

    init { OcrSessions.configure(context) }

    suspend fun transcribe(
        pageId: String, image: File, onProgress: (String) -> Unit = {},
        onDraft: (MixedOcrDraft) -> Unit = {}, trace: OcrTrace? = null,
    ): MixedOcrDraft = operate(null, pageId, image, null, onProgress, onDraft, trace)

    suspend fun revise(
        draft: MixedOcrDraft, regions: List<FormulaRegion>, onProgress: (String) -> Unit = {},
        onDraft: (MixedOcrDraft) -> Unit = {}, trace: OcrTrace? = null,
    ): MixedOcrDraft = operate(draft, draft.pageId, File(draft.sourcePath), regions, onProgress, onDraft, trace)

    private suspend fun operate(
        previous: MixedOcrDraft?, pageId: String, image: File, edited: List<FormulaRegion>?,
        onProgress: (String) -> Unit, onDraft: (MixedOcrDraft) -> Unit, trace: OcrTrace?,
    ): MixedOcrDraft = withContext(Dispatchers.IO) {
        owner.withLock {
            check(!closed) { "Page OCR is closed." }
            cancelled.set(false)
            val task = currentCoroutineContext()[Job]
            val watch = OcrWatchdog(STALL_MS, PAGE_LIMIT_MS,
                stallMessage = "Page OCR stopped making progress. Review the completed regions, or recognise a smaller page crop.",
                limitMessage = "Page OCR reached its 10-minute limit. Review the completed regions, or recognise a smaller page crop.",
                clock = SystemClock::elapsedRealtime)
            fun checkCancelled() {
                task?.ensureActive()
                if (cancelled.get()) throw CancellationException("Page recognition cancelled")
            }
            fun checkActive() {
                checkCancelled()
                watch.problem()?.let { throw IOException(it) }
            }
            val early = takeDecoded(image)
            checkActive()
            onProgress("Checking local page models…")
            trace.span("verify") { models.verify(OfflineOcrFiles.PAGE_MODELS, ::checkActive) }
            checkActive()
            val source = early?.also { trace?.count("photo decodes saved") } ?: trace.span("decode") { PhotoFiles.readBitmap(image, 2800) }
            val page = trace.span("preprocess") { mixedPageBitmap(source) }
            source.recycle()
            trace?.sampleMemory(full = true)
            try {
                // Keep the last completed review visible until this retry produces new results.
                var draft = previous?.copy(formulas = edited ?: previous.formulas)
                    ?: MixedOcrDraft(pageId, image.absolutePath, page.width, page.height)
                onDraft(draft)
                val warnings = mutableListOf<String>()
                val withLayout = edited == null && useLayout() && models.installed(LAYOUT_MODEL)
                if (withLayout) {
                    onProgress("Finding page layout…")
                    trace.span("verify") { models.verify(listOf(LAYOUT_MODEL), ::checkActive) }
                    val blocks = try { detectLayout(page, ::checkActive, trace, watch) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) {
                            task?.ensureActive()
                            if (cancelled.get()) throw CancellationException("Page recognition cancelled")
                            warnings += "Page layout could not be read (${failure.message.orEmpty().take(120)}). Paragraphs and order use line positions instead."
                            emptyList()
                        }
                    draft = draft.copy(layout = blocks)
                    trace?.sampleMemory(full = true)
                }
                val regions = if (edited == null) {
                    onProgress("Finding equations…")
                    val pictures = draft.layout.filter { it.picture }.map { block ->
                        FormulaRegion(bounds = block.bounds, keepAsImage = true, score = block.score, kind = FormulaRegion.pictureKind(block.label))
                    }
                    // Equations inside a figure or table belong to that picture, not to the text.
                    // Judged by area, and a box straddling a figure edge is clipped to the outside so the two never overlap.
                    val equations = detectFormulas(page, ::checkActive, trace, watch).mapNotNull { formula ->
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
                trace?.sampleMemory(full = true)
                // From here on a timeout keeps what was read: each stage below turns its own failure into a warning,
                // so the review opens with the finished regions instead of a locked, half-filled draft.
                checkCancelled()
                onProgress("Finding text lines…")
                try {
                    watch.beat()
                    val lines = readText(page, regions, ::checkActive,
                        onProgress = { done, total -> onProgress("Reading text $done of $total…") },
                        onLines = { partial -> draft = draft.copy(textLines = partial); onDraft(draft) }, trace = trace, watch = watch)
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
                trace?.sampleMemory(full = true)
                val pending = draft.formulas.filter { it.latex.isNullOrBlank() && !it.keepAsImage }
                if (pending.isNotEmpty()) {
                    onProgress("Opening equation recogniser…")
                    try {
                        watch.beat()
                        checkActive()
                        // Text detector and recognizer sessions are already closed here.
                        formulaOcr.withRecognizer(trace) { recognizer ->
                            for ((index, region) in pending.withIndex()) {
                                watch.beat()
                                checkActive()
                                onProgress("Reading equation ${index + 1} of ${pending.size}…")
                                suspend fun read(scale: Float): FormulaReading {
                                    val crop = trace.span("formula.crop") { mixedPaddedCrop(page, region.bounds, scale) }
                                    cropSink?.invoke(pageId, index, scale, crop)
                                    try {
                                        return recognizer.transcribe(crop,
                                            onPartial = { onProgress("Reading equation ${index + 1} of ${pending.size}…") },
                                            maxDurationMs = min(EQUATION_LIMIT_MS, watch.remainingMs()), trace = trace,
                                            pageCrop = true, onStep = watch::beat)
                                    } finally { crop.recycle() }
                                }
                                val recognised = try {
                                    val first = read(1f)
                                    var latex = first.latex
                                    // Unbalanced braces or \left/\right usually mean a clipped symbol: retry once wider,
                                    // unless the reading is long or the box large (formulaRetryWider), where a wider crop
                                    // only adds neighbouring text. A calibrated backend also retries a low-confidence read.
                                    val problem = latexProblem(latex)
                                    val lowConfidence = recognizer.backend.calibrated && first.confidence < LOW_CONFIDENCE
                                    val retry = if (limitRetries) formulaRetryWider(problem, first.tokens, region.bounds.area,
                                            first.confidence.takeIf { recognizer.backend.calibrated }, LOW_CONFIDENCE) else problem != null
                                    if (retry) {
                                        checkActive()
                                        trace?.count("equation retries")
                                        val wider = try { read(2.5f) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
                                        val better = wider != null && latexProblem(wider.latex) == null &&
                                            (problem != null || wider.confidence > first.confidence)
                                        if (better) latex = wider!!.latex
                                        else if (problem != null) warnings += "Equation ${index + 1} may be incomplete: $problem. Check its LaTeX against the photo."
                                        else warnings += "Equation ${index + 1} was read with low confidence. Check its LaTeX against the photo."
                                    } else if (problem != null) {
                                        trace?.count("equation retries skipped")
                                        warnings += "Equation ${index + 1} may be incomplete: $problem. Check its LaTeX against the photo."
                                    } else if (lowConfidence) {
                                        warnings += "Equation ${index + 1} was read with low confidence. Check its LaTeX against the photo."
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
                trace?.sampleMemory(full = true)
                trace?.countDraft(draft)
                onProgress("Ready to review")
                draft
            } finally { page.recycle() }
        }
    }

    private suspend fun detectFormulas(page: Bitmap, checkActive: () -> Unit, trace: OcrTrace? = null, watch: OcrWatchdog? = null): List<FormulaRegion> {
        val env = OrtEnvironment.getEnvironment()
        val size = 768
        val scale = min(size.toFloat() / page.width, size.toFloat() / page.height)
        val width = (page.width * scale).roundToInt().coerceAtLeast(1)
        val height = (page.height * scale).roundToInt().coerceAtLeast(1)
        val left = (size - width) / 2
        val top = (size - height) / 2
        val values = trace.span("mfd.prepare") {
            // Antialiased (triangle-filter) shrinking: createScaledBitmap skipped thin strokes at 3-4x reduction and
            // the detector then missed whole rows of equations (recall 95.0% -> 97.4% on rendered 2800 px pages).
            val smooth = mixedSmoothScale(page.width, page.height, width, height) { y, into -> page.getPixels(into, 0, page.width, 0, y, page.width, 1) }
            // Written straight into the grey (114) letterbox, RGB planes scaled to 0–1: no bitmaps or canvas.
            if (stepC) mixedLetterbox(smooth, width, height, size, left, top, 114) else {
                val resized = Bitmap.createBitmap(smooth, width, height, Bitmap.Config.ARGB_8888)
                val input = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(input).apply { drawColor(Color.rgb(114, 114, 114)); drawBitmap(resized, left.toFloat(), top.toFloat(), null) }
                    mixedPixels(input, rgb = true, normalise = false)
                } finally { input.recycle(); resized.recycle() }
            }
        }
        checkActive()
        return OcrSessions.use(models.spec("mixed-formula-detector"), models.file("mixed-formula-detector"), "mfd", trace) { session ->
            checkActive()
            OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, size.toLong(), size.toLong())).use { tensor ->
                run(session, mapOf("images" to tensor), checkActive, trace, "mfd.run", watch).use { result -> trace.span("mfd.post") {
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
                    trace?.set("detector boxes before overlap resolution", found.size.toLong())
                    kept
                } }
            }
        }
    }

    private suspend fun readText(
        page: Bitmap, formulas: List<FormulaRegion>, checkActive: () -> Unit,
        onProgress: (Int, Int) -> Unit,
        onLines: (List<MixedTextLine>) -> Unit,
        trace: OcrTrace? = null,
        watch: OcrWatchdog? = null,
    ): List<MixedTextLine> {
        // Mask only a working copy. This prevents formula symbols being duplicated as prose.
        val prose = trace.span("text.mask") { page.copy(Bitmap.Config.ARGB_8888, true) }
        try {
            trace.span("text.mask") {
                val canvas = Canvas(prose)
                // Paint each region with the surrounding paper colour; pure white on grey paper makes edges
                // that the text detector can read as extra lines.
                val colours = formulas.map { mixedPaperAround(page, it.bounds) }
                formulas.forEachIndexed { index, region ->
                    val box = region.bounds
                    canvas.drawRect(box.left * page.width, box.top * page.height, box.right * page.width, box.bottom * page.height,
                        Paint().apply { color = colours[index] })
                }
            }
            val quads = detectText(prose, checkActive, trace, watch)
            val boxes = trace.span("det.split") {
                quads.flatMap { quad ->
                    // Splitting around equations and very wide lines applies to horizontal lines only.
                    if (quad.rotated) listOf(quad)
                    else splitAroundFormulas(quad.bounds, formulas.map { region -> region.bounds })
                        .flatMap { splitWideLine(prose, it) }.map { TextQuad.of(it) }
                }
            }
            trace?.set("detected text boxes", quads.size.toLong())
            if (boxes.isEmpty()) return emptyList()
            val characters = trace.span("rec.vocab") { textVocabulary.get(models.file("mixed-text-config")) }
            val env = OrtEnvironment.getEnvironment()
            return OcrSessions.use(models.spec("mixed-text-recognizer"), models.file("mixed-text-recognizer"), "rec", trace) { session ->
                checkActive()
                val found = arrayOfNulls<MixedTextLine>(boxes.size)
                var done = 0
                val outputName = session.outputNames.first()
                // ORT writes the [batch, steps, classes] scores straight into this reused buffer (a pinned output), so
                // they are never copied onto the Java heap. Null until the first batch confirms the step count.
                var scores: FloatBuffer? = null
                var pinned: Boolean? = null
                val row = FloatArray(characters.size)
                // Like PaddleOCR, lines of similar shape are recognised together (up to 6 per run), padded to the
                // widest line of the batch, and a batch never holds more than one maximum-width line's worth of pixels.
                for (batch in mixedRecognitionBatches(boxes.map { mixedLineWidth(it, prose.width, prose.height) })) {
                    checkActive()
                    val crops = trace.span("rec.prepare") { batch.map { mixedQuadCrop(prose, boxes[it]) } }
                    try {
                        val height = 48
                        val widths = crops.map { ceil(it.width.toDouble() * height / it.height).toInt().coerceIn(1, 3200) }
                        val width = max(160, widths.max())
                        val area = 3 * height * width
                        val values = FloatArray(batch.size * area)
                        trace?.count("rec batches")
                        trace?.count("rec padded width px", batch.size.toLong() * width)
                        trace.span("rec.prepare") { crops.forEachIndexed { slot, crop ->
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
                        } }
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(batch.size.toLong(), 3, height.toLong(), width.toLong())).use { tensor ->
                            val steps = mixedRecognizerSteps(width)
                            val needed = batch.size * steps * characters.size
                            trace?.max("rec largest output MB", needed.toLong() * 4 / 1_000_000)
                            suspend fun runPinned(): FloatBuffer? {
                                val buffer = scores?.takeIf { it.capacity() >= needed }
                                    ?: ByteBuffer.allocateDirect(needed * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().also { scores = it }
                                val view = buffer.duplicate().apply { position(0); limit(needed) }.slice()
                                try {
                                    OnnxTensor.createTensor(env, view, longArrayOf(batch.size.toLong(), steps.toLong(), characters.size.toLong())).use { target ->
                                        run(session, mapOf("x" to tensor), checkActive, trace, "rec.run", watch, pinned = mapOf(outputName to target)).close()
                                    }
                                } catch (refused: ai.onnxruntime.OrtException) {
                                    // A model whose output length differs for this width: fall back to copying.
                                    pinned = false
                                    trace?.note("rec pinned output", "off after ${refused.message.orEmpty().take(120)}")
                                    return null
                                }
                                trace?.count("rec pinned batches")
                                return view
                            }
                            val all: FloatBuffer = (if (pinned == true) runPinned() else null)
                                ?: run(session, mapOf("x" to tensor), checkActive, trace, "rec.run", watch).use { result ->
                                    val output = result[0] as OnnxTensor
                                    val shape = output.info.shape
                                    require(shape.size == 3 && shape[0] == batch.size.toLong() && shape[2] == characters.size.toLong()) { "The text model and vocabulary do not match." }
                                    // The first (narrowest) batch is read the old way to confirm the output length; the
                                    // rest use the pinned buffer only if it matches.
                                    if (pinned == null) {
                                        pinned = shape[1].toInt() == steps
                                        if (pinned == false) trace?.note("rec pinned output", "off: ${shape[1]} steps for width $width, expected $steps")
                                    }
                                    // getFloatBuffer() copies the whole output onto the Java heap; timed separately.
                                    trace.span("rec.copy") { output.floatBuffer }
                                }
                            val runSteps = all.remaining() / batch.size / characters.size
                            trace?.sampleMemory()
                            // The lines of a batch are decoded in parallel; ONNX Runtime's threads are idle meanwhile.
                            if (!stepC) trace.span("rec.ctc") { batch.forEachIndexed { slot, index ->
                                val slice = all.duplicate().apply { position(slot * runSteps * characters.size); limit((slot + 1) * runSteps * characters.size) }.slice()
                                val text = mixedCtc(slice, runSteps, characters, row, checkEach = true)
                                found[index] = MixedTextLine(bounds = boxes[index].bounds,
                                    text = text.first.ifBlank { "[Text needs review]" }, confidence = if (text.first.isBlank()) 0f else text.second)
                            } } else trace.span("rec.ctc") { coroutineScope {
                                batch.mapIndexed { slot, index ->
                                    async(Dispatchers.Default) {
                                        val slice = all.duplicate().apply { position(slot * runSteps * characters.size); limit((slot + 1) * runSteps * characters.size) }.slice()
                                        val text = mixedCtc(slice, runSteps, characters, if (slot == 0) row else FloatArray(characters.size))
                                        found[index] = MixedTextLine(bounds = boxes[index].bounds,
                                            text = text.first.ifBlank { "[Text needs review]" }, confidence = if (text.first.isBlank()) 0f else text.second)
                                    }
                                }.awaitAll()
                            } }
                        }
                    } finally { crops.forEach { it.recycle() } }
                    done += batch.size
                    watch?.beat()
                    onProgress(done, boxes.size)
                    onLines(found.filterNotNull())
                }
                found.filterNotNull()
            }
        } finally { prose.recycle() }
    }

    /** PP-DocLayoutV3: an 800×800 RGB input scaled to 0–1, with the page size passed for box scaling. */
    private suspend fun detectLayout(page: Bitmap, checkActive: () -> Unit, trace: OcrTrace? = null, watch: OcrWatchdog? = null): List<LayoutBlock> {
        val values = trace.span("layout.prepare") {
            val input = Bitmap.createScaledBitmap(page, 800, 800, true)
            try { mixedPixels(input, rgb = true, normalise = false) } finally { if (input !== page) input.recycle() }
        }
        checkActive()
        val env = OrtEnvironment.getEnvironment()
        // The 130 MB layout model is closed straight after use, so it never holds memory between pages.
        return OcrSessions.use(models.spec("layout-detector"), models.file("layout-detector"), "layout", trace, keep = false) { session ->
            checkActive()
            OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(800f, 800f)), longArrayOf(1, 2)).use { shape ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, 800, 800)).use { image ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(800f / page.height, 800f / page.width)), longArrayOf(1, 2)).use { factor ->
                        run(session, mapOf("im_shape" to shape, "image" to image, "scale_factor" to factor), checkActive, trace, "layout.run", watch).use { result ->
                            val output = result[0] as OnnxTensor
                            val dims = output.info.shape
                            require(dims.size == 2 && dims[1] == 7L) { "The layout model returned an unexpected shape." }
                            trace.span("layout.post") { mixedLayoutBlocks(output.floatBuffer, dims[0].toInt(), page.width, page.height) }
                        }
                    }
                }
            }
        }
    }

    /**
     * Clockwise turn (0, 90, 180 or 270) that makes the photo upright, from the page-orientation model.
     * Returns 0 when the orientation model is not installed or the model is unsure. The photo is decoded at the page
     * size and kept for the following [transcribe] of the same file, so a page is decoded only once.
     */
    suspend fun uprightTurn(image: File, trace: OcrTrace? = null): Int = withContext(Dispatchers.IO) {
        if (!models.installed(ORIENTATION_MODEL)) return@withContext 0
        owner.withLock {
            check(!closed) { "Page OCR is closed." }
            cancelled.set(false)
            val job = currentCoroutineContext()[Job]
            fun checkActive() { job?.ensureActive(); if (cancelled.get()) throw CancellationException("Page recognition cancelled") }
            trace.span("verify") { models.verify(listOf(ORIENTATION_MODEL), ::checkActive) }
            dropDecoded()
            val source = trace.span("orient.decode") { PhotoFiles.readBitmap(image, 2800) }
            var kept = false
            try {
                // resize_short 256, centre crop 224, ImageNet normalisation, BGR channel order like PaddleX.
                val values = trace.span("orient.prepare") {
                    // Two steps (to about 1024 px, then 256) like the former 1024 px decode, so thin strokes stay visible.
                    val step = min(1f, 1024f / max(source.width, source.height))
                    val small = if (step < 1f) source.scale(max(1, (source.width * step).roundToInt()), max(1, (source.height * step).roundToInt())) else source
                    try {
                        val scale = 256f / min(small.width, small.height)
                        val resized = Bitmap.createScaledBitmap(small, max(224, (small.width * scale).roundToInt()), max(224, (small.height * scale).roundToInt()), true)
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
                        } finally { if (resized !== small) resized.recycle() }
                    } finally { if (small !== source) small.recycle() }
                }
                val env = OrtEnvironment.getEnvironment()
                val turn = OcrSessions.use(models.spec("page-orientation"), models.file("page-orientation"), "orient", trace) { session ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, 224, 224)).use { tensor ->
                        run(session, mapOf("x" to tensor), ::checkActive, trace, "orient.run").use { result ->
                            val output = result[0] as OnnxTensor
                            require(output.info.shape.contentEquals(longArrayOf(1, 4))) { "The orientation model returned an unexpected shape." }
                            val probabilities = FloatArray(4).also { output.floatBuffer.get(it) }
                            uprightClockwiseTurn(probabilities)
                        }
                    }
                }
                // A turned photo is saved again and read from the new file, so only an upright one is kept.
                if (turn == 0) { decoded = DecodedPhoto(image.absolutePath, image.length(), image.lastModified(), source); kept = true }
                turn
            } finally { if (!kept) source.recycle() }
        }
    }

    /** The bitmap [uprightTurn] decoded from [image], if the file is unchanged; any other kept bitmap is freed. */
    private fun takeDecoded(image: File): Bitmap? {
        val photo = decoded ?: return null
        decoded = null
        if (photo.path == image.absolutePath && photo.length == image.length() && photo.modified == image.lastModified()) return photo.bitmap
        photo.bitmap.recycle()
        return null
    }

    private fun dropDecoded() { decoded?.bitmap?.recycle(); decoded = null }

    private suspend fun detectText(page: Bitmap, checkActive: () -> Unit, trace: OcrTrace? = null, watch: OcrWatchdog? = null): List<TextQuad> {
        val scale = min(1f, detMaxSide.toFloat() / max(page.width, page.height))
        val width = max(32, (page.width * scale / 32).roundToInt() * 32)
        val height = max(32, (page.height * scale / 32).roundToInt() * 32)
        val values = trace.span("det.prepare") {
            val input = Bitmap.createScaledBitmap(page, width, height, true)
            try { mixedDetectorPixels(input) } finally { if (input !== page) input.recycle() }
        }
        checkActive()
        val env = OrtEnvironment.getEnvironment()
        return OcrSessions.use(models.spec("mixed-text-detector"), models.file("mixed-text-detector"), "det", trace) { session ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 3, height.toLong(), width.toLong())).use { tensor ->
                run(session, mapOf("x" to tensor), checkActive, trace, "det.run", watch).use { result ->
                    val output = result[0] as OnnxTensor
                    val shape = output.info.shape
                    require(shape.size == 4 && shape[0] == 1L && shape[1] == 1L) { "The text detector returned an unexpected shape." }
                    trace.span("det.post") { mixedTextQuads(output.floatBuffer, shape[3].toInt(), shape[2].toInt(), checkActive) }
                }
            }
        }
    }

    /**
     * One model run that stops when the page is cancelled or [watch] (or, without one, a run on its own) has made no
     * progress for [STALL_MS]. With [pinned], ONNX Runtime writes those outputs into the given tensors.
     */
    private suspend fun run(
        session: OrtSession, inputs: Map<String, OnnxTensor>, checkActive: () -> Unit,
        trace: OcrTrace? = null, stage: String = "run", watch: OcrWatchdog? = null,
        pinned: Map<String, OnnxTensor>? = null,
    ): OrtSession.Result {
        checkActive()
        val job = currentCoroutineContext()[Job]
        val guard = watch ?: OcrWatchdog(STALL_MS, STALL_MS, STEP_TIMEOUT, STEP_TIMEOUT, SystemClock::elapsedRealtime)
        guard.beat()
        val stopped = AtomicReference<String?>(null)
        OrtSession.RunOptions().use { options ->
            synchronized(runLock) { activeRun = options }
            val watcher = scope.launch {
                while (true) {
                    delay(100)
                    // Native memory peaks inside a run; sample it while the model works.
                    trace?.sampleMemory(stage = stage)
                    guard.problem()?.let { stopped.compareAndSet(null, it) }
                    if (job?.isActive == false || cancelled.get() || stopped.get() != null) {
                        synchronized(runLock) { if (activeRun === options) runCatching { options.setTerminate(true) } }
                        break
                    }
                }
            }
            try {
                val result = trace.span(stage, OcrTrace.Kind.RUN) {
                    if (pinned == null) session.run(inputs, options) else session.run(inputs, emptySet(), pinned, options)
                }
                trace?.sampleMemory(stage = stage)
                try {
                    checkActive()
                    stopped.get()?.let { throw IOException(it) }
                    guard.beat()
                    return result
                } catch (failure: Throwable) { result.close(); throw failure }
            } catch (failure: Exception) {
                checkActive()
                stopped.get()?.let { throw IOException(it, failure) }
                throw failure
            } finally {
                watcher.cancel()
                synchronized(runLock) { if (activeRun === options) activeRun = null }
            }
        }
    }

    fun cancel() {
        cancelled.set(true)
        formulaOcr.cancel()
        synchronized(runLock) { activeRun?.let { runCatching { it.setTerminate(true) } } }
    }

    override fun close() {
        closed = true; cancel(); scope.cancel()
        // Normally free: close() runs once no page is being read.
        if (owner.tryLock()) try { dropDecoded() } finally { owner.unlock() }
    }

    companion object {
        private const val LAYOUT_MODEL = "layout-detector"
        private const val ORIENTATION_MODEL = "page-orientation"
        /** No finished model run, text batch, equation or token for this long stops the page (was 45 s per run). */
        private const val STALL_MS = 45_000L
        /** Backstop for the whole page; progress, not this, normally decides (the old fixed limit was 180 s). */
        private const val PAGE_LIMIT_MS = 600_000L
        /** Most time one equation may take, including its decoding. */
        private const val EQUATION_LIMIT_MS = 60_000L
        private const val STEP_TIMEOUT = "A page OCR step timed out. Review the completed regions and retry a smaller crop."
        /** Benchmarks turn the Step C changes (parallel CTC scan, direct letterbox) off for a control run. */
        @Volatile internal var stepC: Boolean = true
        /** Longest side of the text detector's input (PaddleOCR's limit_side_len); benchmarks try smaller ones. */
        @Volatile internal var detMaxSide: Int = 1536
        /** Benchmarks turn the retry limits ([formulaRetryWider]) off for a same-sitting control run. */
        @Volatile internal var limitRetries: Boolean = true
        /** Benchmarks receive each equation crop exactly as the recogniser gets it (page id, index, scale). */
        @Volatile internal var cropSink: ((String, Int, Float, Bitmap) -> Unit)? = null
        /** Mean token probability below which a calibrated formula backend reads the equation again, wider. */
        internal const val LOW_CONFIDENCE = .75f
        /** The recogniser's 18,710-character list, parsed once while inference.yml is unchanged. */
        private val textVocabulary = ParsedFileCache { file -> mixedCharacters(file.readText(Charsets.UTF_8)) }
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
    return mixedPlanes(pixels, rgb, normalise)
}

/**
 * ARGB pixels to three planes (RGB or BGR order), each value / 255, or scaled to -1..1 with [normalise].
 * One pass over the pixels; the former per-element lambda did a division and a modulo three times per pixel.
 */
internal fun mixedPlanes(pixels: IntArray, rgb: Boolean, normalise: Boolean): FloatArray {
    val area = pixels.size
    val values = FloatArray(area * 3)
    val first = if (rgb) 16 else 0
    val last = if (rgb) 0 else 16
    for (i in 0 until area) {
        val p = pixels[i]
        var a = (p ushr first and 255) / 255f
        var b = (p ushr 8 and 255) / 255f
        var c = (p ushr last and 255) / 255f
        if (normalise) { a = (a - .5f) / .5f; b = (b - .5f) / .5f; c = (c - .5f) / .5f }
        values[i] = a; values[area + i] = b; values[2 * area + i] = c
    }
    return values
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
internal fun mixedCtc(logits: FloatBuffer, steps: Int, characters: List<String>, row: FloatArray = FloatArray(characters.size), checkEach: Boolean = false): Pair<String, Float> {
    require(logits.remaining() == steps * characters.size) { "The text recognizer returned an unexpected output size." }
    require(row.size >= characters.size)
    // Reads one time step at a time in bulk instead of one float per call.
    val view = logits.duplicate()
    val text = StringBuilder(); var previous = -1; var sum = 0f; var count = 0
    for (step in 0 until steps) {
        view.get(row, 0, characters.size)
        var best = 0; var score = Float.NEGATIVE_INFINITY
        // NaN never compares greater, so one finiteness check per time step is enough (it was one per value).
        val classes = characters.size
        var id = 0
        if (checkEach) {
            // Phase 1 scan, kept for same-sitting control runs (MixedOcr.stepC = false).
            while (id < classes) { val value = row[id]; if (value.isFinite() && value > score) { best = id; score = value }; id++ }
        } else while (id < classes) {
            val value = row[id]
            if (value > score) { best = id; score = value }
            id++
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
