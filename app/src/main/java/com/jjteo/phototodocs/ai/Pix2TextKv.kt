package com.jjteo.phototodocs.ai

import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * pix2text-mfr (MIT) with a KV-cache decoder (plan.md Phase 2 follow-up). The published decoder re-reads the whole
 * sequence for every new token; tools/ocr_bench/formula_export/p2t_kv.py rebuilds the same decoder from its ONNX
 * weights as two graphs:
 *  - `p2t-cross.onnx`: the encoder output to each layer's cross-attention keys and values, once per equation;
 *  - `p2t-step.onnx`: one token in, with the self-attention cache, giving the next token, its probability and the
 *    grown cache.
 * Greedy decoding gives the same tokens as the published decoder (69 of 69 benchmark crops). The encoder and the
 * vocabulary are the downloaded pix2text-mfr files, unless a sideloaded test pack brings its own `p2t-encoder.onnx`.
 *
 * The two files (float32, MIT like the upstream model) are hosted at Hugging Face `jjteoh01/pix2text-mfr-kv` and
 * downloaded pinned to one commit, size and SHA-256, together with the upstream encoder and vocabulary
 * ([FormulaArtifacts.downloads]); never from this app's GitHub releases.
 */
object Pix2TextKvArtifacts {
    const val folder = "formula-kv"
    const val repository = "jjteoh01/pix2text-mfr-kv"
    const val revision = KV_REVISION
    private val cross = LocalModelSpec("formula-kv-cross", "Formula OCR decoder setup", "p2t-cross.onnx", revision,
        4_735_962L, "60cdc8da9a1e2bbff080d66508e6eb42f41aca892c7f9afe12d57beab9b7c972", repository)
    private val step = LocalModelSpec("formula-kv-step", "Formula OCR decoder", "p2t-step.onnx", revision,
        25_138_814L, "d54c560a4bf26e79fab5b9ff2a094f01b8567ddb2089c053a080b4b9b171f1ed", repository)
    private val encoder = LocalModelSpec("formula-kv-encoder", "Formula OCR encoder", "p2t-encoder.onnx", revision, 0L,
        "0000000000000000000000000000000000000000000000000000000000000000", repository)
    /** The published cross and step models. */
    internal val pinned: List<LocalModelSpec> = listOf(cross, step)

    /** Benchmarks only: specs read from a sideloaded `p2t-manifest.json` ([readManifest]) instead of the pinned ones. */
    @Volatile internal var sideloaded: List<LocalModelSpec>? = null
    /** Cross and step models, then (sideloaded experiments only) the pack's own encoder if it has one. */
    val files: List<LocalModelSpec> get() = sideloaded ?: pinned

    /** Size and SHA-256 of each file from `p2t-manifest.json` in [folder] (written by formula_export/p2t_pack.py). */
    internal fun readManifest(folder: File): List<LocalModelSpec> {
        val entries = org.json.JSONArray(File(folder, "p2t-manifest.json").readText(Charsets.UTF_8))
        val byName = (0 until entries.length()).map { entries.getJSONObject(it) }.associateBy { it.getString("name") }
        require(cross.fileName in byName && step.fileName in byName) { "The formula model manifest is incomplete." }
        return listOf(cross, step, encoder).filter { it.fileName in byName }.map { spec ->
            val entry = byName.getValue(spec.fileName)
            spec.copy(size = entry.getLong("size"), sha256 = entry.getString("sha256").lowercase().also {
                require(it.matches(Regex("[0-9a-f]{64}"))) { "The formula model manifest has an invalid hash." }
            })
        }
    }
}

/** Commit of `jjteoh01/pix2text-mfr-kv` holding the pinned files. */
private const val KV_REVISION = "f6614b5735d55977cfe2388a2380193cf8565ff1"

/** pix2text-mfr's sessions for one batch of equations, decoded with the KV cache; see [Pix2TextKvArtifacts]. */
internal class Pix2TextKvModel(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val cross: OrtSession,
    private val step: OrtSession,
    private val tokens: FormulaTokens,
) : FormulaModel {
    private val layers = step.inputNames.count { it.startsWith("past_k_") }
    private val wanted = buildSet { add("token"); add("prob"); repeat(layers) { add("present_k_$it"); add("present_v_$it") } }

    init {
        require(layers > 0 && "input_id" in step.inputNames && (0 until layers).all { "cross_k_$it" in cross.outputNames }) {
            "The formula decoder does not match this app."
        }
    }

    override fun partial(ids: List<Int>): String? = runCatching { tokens.decode(ids) }.getOrNull()

    override fun read(bitmap: Bitmap, pageCrop: Boolean, options: OrtSession.RunOptions, trace: OcrTrace?, onTokens: (List<Int>) -> Unit): FormulaReading {
        val pixels = trace.span("formula.prepare") { formulaPixels(bitmap, invertDark = !pageCrop) }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), longArrayOf(1, 3, 384, 384)).use { image ->
            trace.span("formula.encode", OcrTrace.Kind.RUN) { encoder.run(mapOf("pixel_values" to image), options) }.use { encoded ->
                val hidden = encoded[0] as OnnxTensor
                trace.span("formula.cross", OcrTrace.Kind.RUN) { cross.run(mapOf("encoder_hidden_states" to hidden), options) }.use { crossed ->
                    onTokens(emptyList())
                    val crossInputs = HashMap<String, OnnxTensor>(2 * layers)
                    repeat(layers) { i ->
                        crossInputs["cross_k_$i"] = crossed.get("cross_k_$i").get() as OnnxTensor
                        crossInputs["cross_v_$i"] = crossed.get("cross_v_$i").get() as OnnxTensor
                    }
                    // The cache starts as one dummy slot of zeros that the step model masks out (no empty tensors).
                    val start = List(2 * layers) { OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(CACHE_SLOT)), longArrayOf(1, HEADS, 1, HEAD_SIZE)) }
                    var past: List<OnnxTensor> = start
                    var previous: OrtSession.Result? = null
                    val generated = ArrayList<Int>()
                    var probabilitySum = 0.0
                    var token = FormulaTokens.START.toLong()
                    try {
                        repeat(FormulaTokens.MAX_NEW_TOKENS) {
                            val result = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(token)), longArrayOf(1, 1)).use { input ->
                                val inputs = HashMap<String, OnnxTensor>(crossInputs)
                                inputs["input_id"] = input
                                repeat(layers) { i -> inputs["past_k_$i"] = past[2 * i]; inputs["past_v_$i"] = past[2 * i + 1] }
                                trace?.count("formula decoder steps")
                                trace.span("formula.decode", OcrTrace.Kind.RUN, detail = false) { step.run(inputs, wanted, options) }
                            }
                            // The previous step's cache was this step's input; it can go now.
                            previous?.close()
                            previous = result
                            past = List(2 * layers) { result.get(if (it % 2 == 0) "present_k_${it / 2}" else "present_v_${it / 2}").get() as OnnxTensor }
                            token = (result.get("token").get() as OnnxTensor).longBuffer.get(0)
                            val probability = (result.get("prob").get() as OnnxTensor).floatBuffer.get(0)
                            require(probability.isFinite() && token in 0 until FormulaTokens.VOCABULARY_SIZE) {
                                "The formula model did not produce a readable equation."
                            }
                            probabilitySum += probability
                            generated.add(token.toInt())
                            if (token.toInt() == FormulaTokens.EOS) {
                                return FormulaReading(tokens.completedLatex(generated), generated.size - 1, (probabilitySum / generated.size).toFloat())
                            }
                            onTokens(generated)
                        }
                    } finally {
                        previous?.close()
                        start.forEach { it.close() }
                    }
                    throw IOException("The equation exceeded the 512-token limit. Adjust its crop and try again.")
                }
            }
        }
    }

    private companion object {
        const val HEADS = 8L
        const val HEAD_SIZE = 32L
        const val CACHE_SLOT = (HEADS * HEAD_SIZE).toInt()
    }
}
