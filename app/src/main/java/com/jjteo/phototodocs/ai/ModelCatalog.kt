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
 * Remembers successful SHA-256 checks. A file is hashed again after any change to its path, size or modification
 * time (a new download, import or replacement), so a scan or retry no longer re-reads about 194 MB of OCR weights.
 *
 * With [persistIn], checks also survive an app restart (plan.md 1.3): each verified file is written as
 * `path, size, modified time, sha256` to a file in app-private storage. [forget] drops a file, for example after
 * ONNX Runtime fails to load it, so the next use hashes it again.
 */
internal object VerifiedModelFiles {
    internal data class Key(val path: String, val length: Long, val modified: Long, val sha256: String) {
        fun line() = "$path\t$length\t$modified\t$sha256"
        companion object {
            fun parse(line: String): Key? {
                val parts = line.split('\t')
                if (parts.size != 4) return null
                val length = parts[1].toLongOrNull() ?: return null
                val modified = parts[2].toLongOrNull() ?: return null
                if (parts[0].isEmpty() || !parts[3].matches(Regex("[0-9a-f]{64}"))) return null
                return Key(parts[0], length, modified, parts[3])
            }
        }
    }
    private val verified = java.util.Collections.synchronizedSet(mutableSetOf<Key>())
    @Volatile private var store: File? = null
    private fun key(spec: LocalModelSpec, file: File) = Key(file.canonicalPath, file.length(), file.lastModified(), spec.sha256)

    /** Loads earlier checks from [file] and keeps it up to date. Unreadable lines are ignored. */
    fun persistIn(file: File) = synchronized(this) {
        if (store?.path == file.path) return@synchronized
        store = file
        runCatching { if (file.isFile) file.readLines(Charsets.UTF_8).mapNotNullTo(verified) { Key.parse(it) } }
    }

    fun verify(spec: LocalModelSpec, file: File, checkCancelled: () -> Unit = {}) {
        val key = key(spec, file)
        if (key in verified) return
        spec.verifyFile(file, checkCancelled)
        synchronized(this) {
            verified.removeAll { it.path == key.path }
            verified += key
            save()
        }
    }

    fun forget(file: File) = synchronized(this) {
        val path = runCatching { file.canonicalPath }.getOrDefault(file.path)
        if (verified.removeAll { it.path == path }) save()
    }

    /**
     * Keeps the check of [from] for [to] after a rename (same size and modification time), so a file moved into the
     * offline OCR pack or renamed from `.part` is not hashed again.
     */
    fun moved(from: File, to: File) = synchronized(this) {
        val old = runCatching { from.canonicalPath }.getOrDefault(from.path)
        val new = runCatching { to.canonicalPath }.getOrDefault(to.path)
        val previous = verified.firstOrNull { it.path == old } ?: return@synchronized
        verified.removeAll { it.path == old || it.path == new }
        if (previous.length == to.length() && previous.modified == to.lastModified()) verified += previous.copy(path = new)
        save()
    }

    private fun save() {
        val target = store ?: return
        runCatching {
            val lines = synchronized(verified) { verified.map { it.line() } }
            val partial = File(target.parentFile, "${target.name}.part")
            partial.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            if (!partial.renameTo(target)) { target.delete(); partial.renameTo(target) }
        }
    }

    internal fun isRemembered(spec: LocalModelSpec, file: File) = key(spec, file) in verified
    /** Forgets the in-memory checks only, like an app restart; the store file is kept. */
    internal fun forgetAll() = synchronized(this) { verified.clear(); store = null }
}

/**
 * Shared ONNX Runtime settings for the OCR models: up to four CPU threads, one inter-op thread, full graph
 * optimisation. Memory-pattern planning stays off because text-line widths change on every run.
 * The switches below are for on-device benchmarks (plan.md 1.5); the defaults are what the app uses.
 */
internal object OrtTuning {
    @Volatile var maxThreads: Int = 4
    /**
     * XNNPACK execution provider with its own thread pool (ONNX Runtime threads drop to one). Off: it crashed
     * ONNX Runtime 1.23.2 on the emulator and 1.32.0 on the Honor X9d (SIGSEGV in libonnxruntime, 14 Dec 2026).
     */
    @Volatile var xnnpack: Boolean = false
    /**
     * ONNX Runtime's CPU memory arena. Sessions that ask for it (the equation decoder, thousands of small runs)
     * keep it unless this is false; detectors never use it, because a warm session's arena would keep its largest
     * activations (about 450 MB for text detection) between pages.
     */
    @Volatile var arena: Boolean = true
    /** Save each optimised graph once and load that copy afterwards (offline optimisation). */
    @Volatile var optimizedCache: Boolean = false
    /**
     * Whether ONNX Runtime's intra-op threads busy-wait between runs (`session.intra_op.allow_spinning`). Spinning
     * keeps cores hot between the many small decoder runs; null keeps ONNX Runtime's default (on).
     */
    @Volatile var spinning: Boolean? = null
    val threads: Int get() = Runtime.getRuntime().availableProcessors().coerceIn(1, maxThreads)
    /** Part of the warm-session and optimised-model keys: a session built with other settings is not reused. */
    fun signature(memoryArena: Boolean = false): String =
        "t$threads${if (xnnpack) "-xnn" else ""}${if (memoryArena && arena) "-arena" else ""}${when (spinning) { true -> "-spin"; false -> "-nospin"; null -> "" }}"
    val signature: String get() = signature()
    fun options(optimise: Boolean = true, memoryArena: Boolean = false): ai.onnxruntime.OrtSession.SessionOptions = ai.onnxruntime.OrtSession.SessionOptions().apply {
        if (xnnpack) {
            // XNNPACK's guidance: its own pool does the work, ORT's intra-op pool stays at one thread without spinning.
            setIntraOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
        } else {
            setIntraOpNumThreads(threads)
            spinning?.let { addConfigEntry("session.intra_op.allow_spinning", if (it) "1" else "0") }
        }
        setInterOpNumThreads(1)
        setMemoryPatternOptimization(false)
        setCPUArenaAllocator(memoryArena && arena)
        setOptimizationLevel(if (optimise) ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT
            else ai.onnxruntime.OrtSession.SessionOptions.OptLevel.NO_OPT)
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

/** App-private (not backed up) record of model files whose SHA-256 was already checked; see [VerifiedModelFiles]. */
internal const val VERIFIED_MODELS_FILE = "verified-models.tsv"
