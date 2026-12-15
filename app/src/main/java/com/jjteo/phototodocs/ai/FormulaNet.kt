package com.jjteo.phototodocs.ai

import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.regex.Pattern
import org.json.JSONObject

/**
 * PP-FormulaNet_plus-S (PaddleOCR, Apache-2.0), plan.md Phase 2: an image-to-LaTeX model with a KV-cached decoder
 * that predicts three tokens per step. The PaddlePaddle model was exported with paddle2onnx and split into
 *  - `encoder`: a 384×384 greyscale image to the decoder's first state and the image features, and
 *  - `step`: one decoding step (the exported decoding loop's body, unchanged), state in, next state out, plus the
 *    three new tokens and each one's probability,
 * so the app decodes step by step with a repetition guard, a confidence score, progress and cancellation
 * (tools/ocr_bench/formula_export). Weights are int8 (dynamic quantisation).
 *
 * Not downloadable yet: where the exported files are hosted is undecided (plan.md §10 #2). Benchmarks copy them
 * into the app's `formula-net` folder.
 */
object FormulaNetArtifacts {
    const val folder = "formula-net"
    const val revision = "local-export-1"
    const val repository = "local/pp-formulanet-plus-s"
    private val pinned = listOf(
        LocalModelSpec("formula-net-encoder", "Formula OCR encoder (PP-FormulaNet)", "ppfn-encoder.onnx", revision,
            ENCODER_SIZE, ENCODER_SHA256, repository),
        LocalModelSpec("formula-net-step", "Formula OCR decoder (PP-FormulaNet)", "ppfn-step.onnx", revision,
            STEP_SIZE, STEP_SHA256, repository),
        LocalModelSpec("formula-net-tokens", "Formula OCR vocabulary (PP-FormulaNet)", "ppfn-tokens.json", revision,
            TOKENS_SIZE, TOKENS_SHA256, repository),
    )
    /** Benchmarks only: specs read from a sideloaded `ppfn-manifest.json` ([readManifest]) instead of the pinned ones. */
    @Volatile internal var sideloaded: List<LocalModelSpec>? = null
    val files: List<LocalModelSpec> get() = sideloaded ?: pinned
    val totalBytes: Long get() = files.sumOf { it.size }

    /** Size and SHA-256 of each file from `ppfn-manifest.json` in [folder] (written by formula_export/make_pack.py). */
    internal fun readManifest(folder: File): List<LocalModelSpec> {
        val entries = org.json.JSONArray(File(folder, "ppfn-manifest.json").readText(Charsets.UTF_8))
        val byName = (0 until entries.length()).map { entries.getJSONObject(it) }.associateBy { it.getString("name") }
        return pinned.map { spec ->
            val entry = requireNotNull(byName[spec.fileName]) { "The formula model manifest has no ${spec.fileName}." }
            spec.copy(size = entry.getLong("size"), sha256 = entry.getString("sha256").lowercase().also {
                require(it.matches(Regex("[0-9a-f]{64}"))) { "The formula model manifest has an invalid hash." }
            })
        }
    }
}

private const val ENCODER_SIZE = 0L
private const val ENCODER_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"
private const val STEP_SIZE = 0L
private const val STEP_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"
private const val TOKENS_SIZE = 0L
private const val TOKENS_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"

internal const val FORMULA_NET_SIZE = 384
private const val FORMULA_NET_MEAN = .7931f
private const val FORMULA_NET_STD = .1738f

/**
 * PaddleOCR's UniMERNetImgDecode + UniMERNetTestTransform + LatexImageFormat on packed ARGB pixels:
 * crop to the ink (pixels darker than 200 after stretching the crop's grey range to 0–255), scale to fit 384×384
 * keeping the aspect ratio, centre on black padding, greyscale (OpenCV weights), then (v / 255 − 0.7931) / 0.1738.
 * Upstream resizes twice with PIL (short side to 384, then thumbnail); one triangle-filter resize is used here.
 */
internal fun formulaNetPlanes(argb: IntArray, width: Int, height: Int): FloatArray {
    require(width > 0 && height > 0 && argb.size == width * height)
    // Transparent pixels count as white, like a PNG crop on paper.
    val pixels = IntArray(argb.size) { i ->
        val p = argb[i]; val a = p ushr 24 and 255
        if (a == 255) p else {
            fun c(shift: Int) = ((p ushr shift and 255) * a + 255 * (255 - a)) / 255
            PagePixels.rgb(c(16), c(8), c(0))
        }
    }
    val box = formulaNetInkBox(pixels, width, height)
    val (left, top, cropWidth, cropHeight) = box
    val scale = minOf(FORMULA_NET_SIZE.toFloat() / cropWidth, FORMULA_NET_SIZE.toFloat() / cropHeight)
    val newWidth = (cropWidth * scale).toInt().coerceIn(1, FORMULA_NET_SIZE)
    val newHeight = (cropHeight * scale).toInt().coerceIn(1, FORMULA_NET_SIZE)
    val scaled = mixedSmoothScale(cropWidth, cropHeight, newWidth, newHeight) { y, into ->
        System.arraycopy(pixels, (top + y) * width + left, into, 0, cropWidth)
    }
    val padLeft = (FORMULA_NET_SIZE - newWidth) / 2
    val padTop = (FORMULA_NET_SIZE - newHeight) / 2
    val black = (0f / 255f - FORMULA_NET_MEAN) / FORMULA_NET_STD
    val values = FloatArray(FORMULA_NET_SIZE * FORMULA_NET_SIZE) { black }
    for (y in 0 until newHeight) for (x in 0 until newWidth) {
        val p = scaled[y * newWidth + x]
        // cv2 RGB2GRAY fixed point: (R*4899 + G*9617 + B*1868 + 8192) >> 14.
        val grey = ((p ushr 16 and 255) * 4899 + (p ushr 8 and 255) * 9617 + (p and 255) * 1868 + 8192) shr 14
        values[(padTop + y) * FORMULA_NET_SIZE + padLeft + x] = (grey / 255f - FORMULA_NET_MEAN) / FORMULA_NET_STD
    }
    return values
}

internal fun formulaNetPlanes(bitmap: Bitmap): FloatArray {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return formulaNetPlanes(pixels, bitmap.width, bitmap.height)
}

/** [left, top, width, height] of the ink, or the whole crop when it is blank or the ink box is extremely thin. */
internal fun formulaNetInkBox(pixels: IntArray, width: Int, height: Int): IntArray {
    val whole = intArrayOf(0, 0, width, height)
    var lo = 255; var hi = 0
    val grey = IntArray(pixels.size) { i ->
        val p = pixels[i]
        // PIL "L": R*299/1000 + G*587/1000 + B*114/1000.
        ((p ushr 16 and 255) * 299 + (p ushr 8 and 255) * 587 + (p and 255) * 114) / 1000
    }
    for (g in grey) { if (g < lo) lo = g; if (g > hi) hi = g }
    if (lo == hi) return whole
    var x0 = width; var y0 = height; var x1 = -1; var y1 = -1
    val range = (hi - lo).toFloat()
    for (y in 0 until height) for (x in 0 until width) {
        if ((grey[y * width + x] - lo) / range * 255f < 200f) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
        }
    }
    if (x1 < 0) return whole
    val w = x1 - x0 + 1; val h = y1 - y0 + 1
    if (maxOf(w, h).toFloat() / minOf(w, h) > 200f) return whole
    return intArrayOf(x0, y0, w, h)
}

/** The model's 50,000-token byte-level BPE vocabulary, exported from its inference.yml as JSON. */
internal class FormulaNetTokens(json: String) {
    private val pieces: Array<String>
    private val special: BooleanArray
    private val byteForCharacter = IntArray(512) { -1 }

    init {
        val visibleBytes = ((33..126) + (161..172) + (174..255)).toSet()
        var extra = 0
        for (byte in 0..255) byteForCharacter[if (byte in visibleBytes) byte else 256 + extra++] = byte
        try {
            val root = JSONObject(json)
            val list = root.getJSONArray("tokens")
            pieces = Array(list.length()) { list.getString(it) }
            special = BooleanArray(pieces.size)
            val ids = root.getJSONArray("special")
            for (i in 0 until ids.length()) special[ids.getInt(i)] = true
            if (pieces.size != VOCABULARY_SIZE || pieces[EOS] != "</s>" || !special[EOS]) throw IOException("The formula vocabulary does not match this model.")
        } catch (failure: IOException) { throw failure }
        catch (failure: Exception) { throw IOException("The formula vocabulary could not be read. Install the formula model again.", failure) }
    }

    /** Decodes ids up to the first end token, skipping special tokens; malformed UTF-8 becomes U+FFFD like upstream. */
    fun decode(ids: List<Int>): String {
        val bytes = ByteArrayOutputStream()
        for (id in ids) {
            if (id == EOS) break
            if (id !in pieces.indices) throw IOException("The formula model returned an invalid token.")
            if (special[id]) continue
            for (character in pieces[id]) {
                val byte = byteForCharacter.getOrElse(character.code) { -1 }
                if (byte >= 0) bytes.write(byte) else bytes.write(character.toString().toByteArray(Charsets.UTF_8))
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    companion object {
        const val EOS = 2
        const val VOCABULARY_SIZE = 50_000
        /** Tokens per decoding step (the model's parallel_step) and steps the exported loop allows (1,024 tokens). */
        const val PER_STEP = 3
        const val MAX_STEPS = 342
    }
}

private val chineseText = Pattern.compile("\\\\text\\s*\\{\\s*([^}]*?[\\u4e00-\\u9fff]+[^}]*?)\\s*\\}")
private const val NOT_LETTER = "[\\W_^\\d]"
private const val LETTER = "[a-zA-Z]"
/**
 * Python's `\W`, `\d` and `\s` are Unicode-aware. Android's ICU regex already is, and rejects the
 * UNICODE_CHARACTER_CLASS flag that a desktop JVM (unit tests) needs for the same behaviour.
 */
private fun unicodePattern(regex: String): Pattern =
    try { Pattern.compile(regex, Pattern.UNICODE_CHARACTER_CLASS) } catch (_: RuntimeException) { Pattern.compile(regex) }
private val spaceBetweenSymbols = unicodePattern("(?!\\\\ )($NOT_LETTER)\\s+?($NOT_LETTER)")
private val spaceBeforeLetter = unicodePattern("(?!\\\\ )($NOT_LETTER)\\s+?($LETTER)")
private val spaceAfterLetter = unicodePattern("($LETTER)\\s+?($NOT_LETTER)")

/**
 * UniMERNetDecode.post_process (is_infer): unwrap `\text{…}` holding Chinese, drop `"`, then remove spaces that
 * LaTeX ignores (between two symbols, or a symbol and a letter) until nothing changes. The upstream step that
 * rewrites `\mathrm {…}` groups containing a command and a space is left out: it copies the whole formula into the
 * group (an upstream bug) and is rare.
 */
internal fun formulaNetLatex(decoded: String): String {
    var text = chineseText.matcher(decoded).replaceAll("$1").replace("\"", "")
    while (true) {
        var next = spaceBetweenSymbols.matcher(text).replaceAll("$1$2")
        next = spaceBeforeLetter.matcher(next).replaceAll("$1$2")
        next = spaceAfterLetter.matcher(next).replaceAll("$1$2")
        if (next == text) break
        text = next
    }
    return text.trim()
}

/** PP-FormulaNet_plus-S sessions for one batch of equations; see [FormulaNetArtifacts]. */
internal class FormulaNetModel(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val step: OrtSession,
    private val tokens: FormulaNetTokens,
) : FormulaModel {
    private val states = step.inputNames.count { it.startsWith("state_") }

    init {
        require(states > 0 && "hidden" in step.inputNames && "iter" in step.inputNames && "new_tokens" in step.outputNames && "token_probs" in step.outputNames) {
            "The formula decoder does not match this app."
        }
    }

    override fun partial(ids: List<Int>): String? = runCatching { formulaNetLatex(tokens.decode(ids)) }.getOrNull()

    override fun read(bitmap: Bitmap, pageCrop: Boolean, options: OrtSession.RunOptions, trace: OcrTrace?, onTokens: (List<Int>) -> Unit): FormulaReading {
        val pixels = trace.span("formula.prepare") { formulaNetPlanes(bitmap) }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), longArrayOf(1, 1, FORMULA_NET_SIZE.toLong(), FORMULA_NET_SIZE.toLong())).use { image ->
            trace.span("formula.encode", OcrTrace.Kind.RUN) { encoder.run(mapOf(encoder.inputNames.first() to image), options) }.use { encoded ->
                onTokens(emptyList())
                val hidden = encoded.get("hidden").get() as OnnxTensor
                var state: List<OnnxTensor> = List(states) { encoded.get("state_$it").get() as OnnxTensor }
                var previous: OrtSession.Result? = null
                val generated = ArrayList<Int>()
                var probabilitySum = 0.0
                try {
                    for (index in 0 until FormulaNetTokens.MAX_STEPS) {
                        val result = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(index.toLong())), longArrayOf(1)).use { iteration ->
                            val inputs = HashMap<String, OnnxTensor>(states + 2)
                            inputs["iter"] = iteration; inputs["hidden"] = hidden
                            state.forEachIndexed { i, tensor -> inputs["state_$i"] = tensor }
                            trace?.count("formula decoder steps")
                            trace.span("formula.decode", OcrTrace.Kind.RUN, detail = false) { step.run(inputs, options) }
                        }
                        // The previous step's outputs were this step's inputs; they can go now.
                        previous?.close()
                        previous = result
                        state = List(states) { result.get("next_$it").get() as OnnxTensor }
                        val newTokens = (result.get("new_tokens").get() as OnnxTensor).longBuffer
                        val probabilities = (result.get("token_probs").get() as OnnxTensor).floatBuffer
                        require(newTokens.remaining() == FormulaNetTokens.PER_STEP && probabilities.remaining() == FormulaNetTokens.PER_STEP) {
                            "The formula model returned an unexpected output shape."
                        }
                        var finished = false
                        for (k in 0 until FormulaNetTokens.PER_STEP) {
                            val id = newTokens.get(k).toInt()
                            val p = probabilities.get(k)
                            require(p.isFinite()) { "The formula model did not produce a readable equation." }
                            probabilitySum += p
                            if (id == FormulaNetTokens.EOS) { finished = true; break }
                            generated += id
                        }
                        onTokens(generated)
                        val going = ((result.get("next_0").get() as OnnxValue).value as? Boolean) ?: true
                        if (finished || !going) {
                            val latex = formulaNetLatex(tokens.decode(generated))
                            if (latex.isBlank()) throw IOException("No equation was recognised. Crop one clear formula and try again.")
                            val counted = generated.size + if (finished) 1 else 0
                            return FormulaReading(latex, generated.size, (probabilitySum / counted.coerceAtLeast(1)).toFloat())
                        }
                    }
                } finally { previous?.close() }
                throw IOException("The equation exceeded the 1,024-token limit. Adjust its crop and try again.")
            }
        }
    }
}
