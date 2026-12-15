package com.jjteo.phototodocs.ai

import java.io.File
import java.io.IOException
import kotlin.math.exp

/**
 * One equation read by a formula backend.
 * - [tokens]: tokens decoded before the end token.
 * - [confidence]: mean probability (softmax) of the chosen tokens, 0–1.
 */
internal data class FormulaReading(val latex: String, val tokens: Int, val confidence: Float)

/** The decoder started repeating itself and was stopped early; the equation needs review. */
internal class FormulaRepetitionException(val tokens: Int) :
    IOException("The equation recogniser started repeating itself and was stopped. Check this equation against the photo, adjust its crop or type it.")

/**
 * Repetition guard (plan.md Phase 2, Step A): the length of the n-gram (1–[maxGram] tokens) that the end of
 * [tokens] repeats back to back, or 0. A repeat counts once it covers at least [minRepeats] copies and [minSpan]
 * tokens, so short legitimate runs (`1 0 0 0 0` or `\quad \quad`) are left alone while a loop such as
 * `\rho_{\mathrm{max}}` written over and over is stopped after a few copies instead of hundreds of tokens.
 */
internal fun formulaRepeatingTail(tokens: List<Int>, maxGram: Int = 12, minRepeats: Int = 4, minSpan: Int = 24): Int {
    val size = tokens.size
    for (gram in 1..maxGram) {
        val needed = maxOf(minRepeats, (minSpan + gram - 1) / gram)
        if (needed * gram > size) continue
        var copies = 1
        while (copies < needed) {
            val start = size - (copies + 1) * gram
            var same = true
            for (i in 0 until gram) if (tokens[start + i] != tokens[size - gram + i]) { same = false; break }
            if (!same) break
            copies++
        }
        if (copies >= needed) return gram
    }
    return 0
}

/**
 * Whether a finished equation is read again from a crop 2.5 times as wide. Never for a long reading (more than
 * [maxTokens] tokens) or a box covering more than [maxArea] of the page: there a wider crop mostly adds neighbouring
 * text and the retry cost 30–60 s on the 13 Dec photos. Otherwise when the LaTeX is unbalanced ([problem]) or, for a
 * backend with a calibrated score, when [confidence] is below [lowConfidence].
 */
internal fun formulaRetryWider(
    problem: String?, tokens: Int, areaFraction: Float, confidence: Float? = null,
    lowConfidence: Float = 0f, maxTokens: Int = 200, maxArea: Float = .25f,
): Boolean {
    if (tokens > maxTokens || areaFraction > maxArea) return false
    return problem != null || (confidence != null && confidence < lowConfidence)
}

/** Probability softmax gives [row]'s largest finite value; 0 when nothing is finite. Allocation-free. */
internal fun softmaxTop(row: FloatArray, size: Int = row.size): Float {
    var best = Float.NEGATIVE_INFINITY
    for (i in 0 until size) { val v = row[i]; if (v > best) best = v }
    if (!best.isFinite()) return 0f
    var sum = 0.0
    for (i in 0 until size) { val v = row[i]; if (v.isFinite()) sum += exp((v - best).toDouble()) }
    return (1.0 / sum).toFloat()
}

/**
 * Keeps the value [parse] made from one file until the file changes (path, size or modification time), so a page
 * does not parse the same vocabulary again. One entry: each cache serves one installed model.
 */
internal class ParsedFileCache<T : Any>(private val parse: (File) -> T) {
    private data class Key(val path: String, val length: Long, val modified: Long)
    private var key: Key? = null
    private var value: T? = null

    @Synchronized fun get(file: File): T {
        val current = Key(file.canonicalPath, file.length(), file.lastModified())
        value?.let { if (key == current) return it }
        return parse(file).also { value = it; key = current }
    }

    @Synchronized fun clear() { value = null; key = null }
}

/** One formula model's encoder and decoder sessions, reading one equation at a time (plan.md Phase 2). */
internal interface FormulaModel {
    /**
     * Reads one equation from [bitmap]. [onTokens] is called after the encoder (with no tokens) and after every
     * decoder run with the tokens so far; it may throw to stop (watchdog, cancellation, repetition guard).
     */
    fun read(bitmap: android.graphics.Bitmap, pageCrop: Boolean, options: ai.onnxruntime.OrtSession.RunOptions, trace: OcrTrace?, onTokens: (List<Int>) -> Unit): FormulaReading

    /** Best-effort LaTeX for tokens so far, for progress text. */
    fun partial(ids: List<Int>): String?
}

/** A model file of a [FormulaBackend] and the folder (under the app's files directory) it is stored in. */
internal data class FormulaFile(val folder: String, val spec: LocalModelSpec) {
    fun file(filesDirectory: File) = File(File(filesDirectory, folder), spec.fileName)
}

/**
 * The formula models the app can use. pix2text-mfr with its KV-cache decoder is the one the offline OCR pack installs;
 * plain pix2text-mfr (original decoder) is the fallback on phones that installed it before. PP-FormulaNet_plus-S is
 * used only when its files are sideloaded for benchmarks. [calibrated]: its confidence is reliable enough to decide
 * retries.
 */
internal enum class FormulaBackend(val id: String, val calibrated: Boolean) {
    PIX2TEXT("pix2text-mfr", false),
    PIX2TEXT_KV("pix2text-mfr-kv", false),
    FORMULA_NET("pp-formulanet-plus-s", true);

    /**
     * In reading order: encoder, decoder model(s), vocabulary. The KV-cache decoder uses the pack's pix2text-mfr
     * encoder and vocabulary; a sideloaded benchmark pack ([Pix2TextKvArtifacts.sideloaded]) may bring its own encoder.
     */
    val files: List<FormulaFile> get() = when (this) {
        PIX2TEXT -> listOf(FormulaArtifacts.encoder, FormulaArtifacts.decoder, FormulaArtifacts.tokens)
        FORMULA_NET -> FormulaNetArtifacts.files.map { FormulaFile(FormulaNetArtifacts.folder, it) }
        PIX2TEXT_KV -> {
            val sideloaded = Pix2TextKvArtifacts.sideloaded?.map { FormulaFile(Pix2TextKvArtifacts.folder, it) }
            if (sideloaded == null) listOf(FormulaArtifacts.encoder) + Pix2TextKvArtifacts.pinned + FormulaArtifacts.tokens
            else listOf(sideloaded.getOrNull(2) ?: FormulaArtifacts.encoder) + sideloaded.take(2) + FormulaArtifacts.tokens
        }
    }

    fun installedIn(filesDirectory: File): Boolean =
        files.all { it.spec.size > 0 && it.file(filesDirectory).length() == it.spec.size }

    companion object {
        fun byId(id: String): FormulaBackend? = entries.firstOrNull { it.id == id || it.name.equals(id, ignoreCase = true) }
    }
}
