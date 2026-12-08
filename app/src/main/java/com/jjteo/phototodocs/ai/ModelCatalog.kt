package com.jjteo.phototodocs.ai

import java.io.IOException
import java.io.File
import java.security.MessageDigest

data class LocalModelSpec(
    val id: String, val label: String, val fileName: String, val revision: String,
    val size: Long, val sha256: String, val repository: String,
    val qwen: Boolean = false, val minFreeMemory: Long = 1_500_000_000L,
) {
    val url: String get() = "https://huggingface.co/$repository/resolve/$revision/$fileName"
    val contextTokens: Int get() = if (qwen) 4096 else 8192
    val recommendedRam: String get() = if (id == "qwen-2b-vl") "12 GB+ RAM recommended" else "8 GB+ RAM recommended"
    internal fun verifyFile(file: File, checkCancelled: () -> Unit = {}) {
        if (file.length() != size) throw IOException("The $label file is incomplete or belongs to another model. Choose $fileName.")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (actual != sha256) throw IOException("Model integrity check failed. Download or import the pinned $label file again.")
    }

    /** Refuse mismatched resume responses before a single byte is appended. */
    fun checkResponse(code: Int, offset: Long, contentRange: String?, contentLength: Long): Boolean {
        if (code == 200) {
            if (contentLength >= 0 && contentLength != size) {
                throw IOException("The server returned an unexpected model size.")
            }
            return false // The server ignored Range: safely restart, never append.
        }
        if (code != 206) throw IOException("Model download failed (HTTP $code). Try again to resume.")
        val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(contentRange.orEmpty())
            ?: throw IOException("The server did not provide a valid model download range.")
        val start = match.groupValues[1].toLongOrNull()
        val end = match.groupValues[2].toLongOrNull()
        val total = match.groupValues[3].toLongOrNull()
        if (start != offset || end != size - 1 || total != size ||
            (contentLength >= 0 && contentLength != size - offset)) {
            throw IOException("The server returned a different model download range. Please retry.")
        }
        return offset > 0
    }
}

/**
 * Remembers successful SHA-256 checks for the lifetime of this process. A file is hashed again after any change
 * to its path, size or modification time (a new download, import or replacement), so a scan or retry no longer
 * re-reads about 194 MB of OCR weights every time.
 */
internal object VerifiedModelFiles {
    private data class Key(val path: String, val length: Long, val modified: Long, val sha256: String)
    private val verified = java.util.Collections.synchronizedSet(mutableSetOf<Key>())
    private fun key(spec: LocalModelSpec, file: File) = Key(file.canonicalPath, file.length(), file.lastModified(), spec.sha256)
    fun verify(spec: LocalModelSpec, file: File, checkCancelled: () -> Unit = {}) {
        val key = key(spec, file)
        if (key in verified) return
        spec.verifyFile(file, checkCancelled)
        verified += key
    }
    internal fun isRemembered(spec: LocalModelSpec, file: File) = key(spec, file) in verified
    internal fun forgetAll() = verified.clear()
}

/**
 * Shared ONNX Runtime settings for the OCR models: up to four CPU threads, one inter-op thread, full graph
 * optimisation. Memory-pattern planning stays off because text-line widths change on every run.
 */
internal object OrtTuning {
    /** Overridable for on-device benchmarks. The XNNPACK provider is not used: it crashed ONNX Runtime 1.23.2. */
    @Volatile var maxThreads: Int = 4
    val threads: Int get() = Runtime.getRuntime().availableProcessors().coerceIn(1, maxThreads)
    fun options(): ai.onnxruntime.OrtSession.SessionOptions = ai.onnxruntime.OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setInterOpNumThreads(1)
        setMemoryPatternOptimization(false)
        setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
}

object ModelCatalog {
    val gemma = LocalModelSpec("gemma-e2b", "Gemma 4 E2B", ModelArtifact.FILE_NAME, ModelArtifact.REVISION,
        ModelArtifact.SIZE, ModelArtifact.SHA256, "litert-community/gemma-4-E2B-it-litert-lm")
    val qwen2b = LocalModelSpec("qwen-2b-vl", "Qwen3.5 2B Vision", "Qwen3.5-2B-VL_int8.litertlm",
        "7537f3109665ab021e1c16e7ded2b3fda01de267", 3_152_378_448L,
        "33d9d9014eb36f6349e41efd272596756380ff4d0bce2290d0b77fb39c487120",
        "litert-community/Qwen3.5-2B", true, 4_000_000_000L)
    val qwenSmall = LocalModelSpec("qwen-08b-vl", "Qwen3.5 0.8B Vision", "Qwen3.5-0.8B-VL_int8.litertlm",
        "3a3e4aaf1a84a118cef285cba556140e842ef91f", 1_303_671_472L,
        "1ab56460263fe94fde5fec160363d3aacbae9c5ee3638121c11feb51e483e29d",
        "litert-community/Qwen3.5-0.8B", true, 2_500_000_000L)
    val models = listOf(qwen2b, qwenSmall, gemma)
    fun find(id: String?): LocalModelSpec? = models.find { it.id == id }
}

internal const val LOCAL_SYSTEM_PROMPT = "You transcribe and edit academic documents accurately. Follow the user's output format. Never invent unreadable source content."

/** Conservative byte-level upper bound; never trim a user's source to fit. */
internal object QwenBudget {
    fun outputTokens(prompt: String, image: Boolean): Int {
        val inputBound = prompt.toByteArray(Charsets.UTF_8).size + LOCAL_SYSTEM_PROMPT.toByteArray(Charsets.UTF_8).size + 256 + if (image) 256 else 0
        val remaining = 4096 - inputBound
        require(remaining >= 1024) { "Qwen has a shorter 4,096-token context. Select a smaller text section or crop the photo more tightly and retry. Your note is unchanged." }
        return minOf(2048, remaining)
    }
}
