package com.jjteo.phototodocs.ai

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * One model file of an offline OCR pack (plan.md Phase 3, item 1).
 * - [legacy]: where earlier app versions stored the same file (relative to the app's files folder); an exact-size copy
 *   there is moved into the pack instead of being downloaded again.
 * - [neededToRun]: false for a file that improves results but is not needed to read a page (page orientation).
 * - [replaces]: for a fallback file, the pack files it stands in for (the original no-cache formula decoder stands in
 *   for the KV-cache decoder on phones that installed it before).
 * - [upstreamOnly]: always fetched from its original repository and never mirrored (pix2text-mfd: AGPL-3.0 metadata).
 */
data class OcrPackFile(
    val spec: LocalModelSpec,
    val licence: String,
    val legacy: List<String> = emptyList(),
    val neededToRun: Boolean = true,
    val replaces: List<String> = emptyList(),
    val upstreamOnly: Boolean = false,
) {
    val id: String get() = spec.id
}

data class OcrPackDefinition(val id: String, val label: String, val optional: Boolean, val files: List<OcrPackFile>) {
    val totalBytes: Long get() = files.sumOf { it.spec.size }
}

/**
 * The offline OCR download packs, read from the JSON manifest bundled with the app (`resources/ocr/
 * offline-ocr-manifest.json`). Every file is pinned to a commit, a size and a SHA-256, so the manifest never changes
 * without an app update. Files live in `<filesDir>/<folder>/<file id>/<file name>`.
 */
data class OfflineOcrManifest(
    val version: Int,
    val folder: String,
    val packs: List<OcrPackDefinition>,
    val fallbacks: List<OcrPackFile>,
    val legacyFolders: List<String>,
) {
    val core: OcrPackDefinition get() = pack(CORE)
    val layout: OcrPackDefinition get() = pack(LAYOUT)
    val allFiles: List<OcrPackFile> get() = packs.flatMap { it.files } + fallbacks

    fun pack(id: String): OcrPackDefinition = packs.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Unknown OCR pack $id.")
    fun entry(id: String): OcrPackFile = allFiles.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Unknown OCR model $id.")
    fun spec(id: String): LocalModelSpec = entry(id).spec
    /** Folder of [id], relative to the app's files folder. */
    fun folderOf(id: String): String = "$folder/$id"
    fun file(filesDirectory: File, id: String): File = File(File(filesDirectory, folderOf(id)), spec(id).fileName)

    companion object {
        const val CORE = "core"
        const val LAYOUT = "layout"
        const val RESOURCE = "/ocr/offline-ocr-manifest.json"

        /** The manifest shipped with this app version. */
        val bundled: OfflineOcrManifest by lazy {
            val stream = OfflineOcrManifest::class.java.getResourceAsStream(RESOURCE)
                ?: throw IllegalStateException("The offline OCR manifest is missing from the app.")
            parse(stream.use { it.readBytes().toString(Charsets.UTF_8) })
        }

        private val safeId = Regex("[a-z0-9-]+")
        private val safeName = Regex("[a-zA-Z0-9_.-]+")
        private val commit = Regex("[0-9a-f]{40}")
        private val hash = Regex("[0-9a-f]{64}")
        private val repository = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")

        /** Parses and checks a manifest; anything unpinned, unsafe or duplicated is rejected. */
        fun parse(json: String): OfflineOcrManifest {
            val root = JSONObject(json)
            require(root.getInt("schema") == 1) { "Unsupported offline OCR manifest schema." }
            val folder = root.getString("folder")
            require(folder.matches(safeId)) { "Unsafe offline OCR folder name." }
            val packs = root.getJSONArray("packs").objects().map { pack ->
                OcrPackDefinition(pack.getString("id").also { require(it.matches(safeId)) { "Unsafe pack id." } },
                    pack.getString("label"), pack.optBoolean("optional", false),
                    pack.getJSONArray("files").objects().map(::file))
            }
            val fallbacks = root.optJSONArray("fallbacks")?.objects()?.map(::file).orEmpty()
            val legacyFolders = root.optJSONArray("legacyFolders")?.strings().orEmpty()
            legacyFolders.forEach { require(it.matches(safeId) && it != folder) { "Unsafe legacy folder $it." } }
            val manifest = OfflineOcrManifest(root.getInt("version"), folder, packs, fallbacks, legacyFolders)
            val ids = manifest.allFiles.map { it.id }
            require(ids.size == ids.toSet().size) { "Duplicate model id in the offline OCR manifest." }
            require(packs.map { it.id }.toSet().size == packs.size && packs.any { it.id == CORE }) { "The offline OCR manifest needs one core pack." }
            require(packs.none { it.files.isEmpty() }) { "An offline OCR pack has no files." }
            val coreIds = manifest.core.files.map { it.id }.toSet()
            fallbacks.forEach { fallback -> require(fallback.replaces.isNotEmpty() && coreIds.containsAll(fallback.replaces)) { "A fallback must replace core files." } }
            return manifest
        }

        private fun file(item: JSONObject): OcrPackFile {
            val id = item.getString("id")
            val name = item.getString("file")
            val revision = item.getString("revision")
            val sha256 = item.getString("sha256")
            val repo = item.getString("repository")
            val size = item.getLong("size")
            require(id.matches(safeId)) { "Unsafe model id $id." }
            require(name.matches(safeName) && name != "." && name != "..") { "Unsafe model file name $name." }
            require(revision.matches(commit)) { "$id must be pinned to a commit, not a branch." }
            require(sha256.matches(hash)) { "$id needs a SHA-256." }
            require(repo.matches(repository)) { "$id has an invalid repository." }
            require(size > 0) { "$id needs its size." }
            val legacy = item.optJSONArray("legacy")?.strings().orEmpty()
            legacy.forEach { path -> require(safeRelativePath(path)) { "Unsafe legacy path $path." } }
            return OcrPackFile(
                LocalModelSpec(id, item.getString("label"), name, revision, size, sha256, repo),
                licence = item.optString("licence", ""), legacy = legacy,
                neededToRun = item.optBoolean("neededToRun", true),
                replaces = item.optJSONArray("replaces")?.strings().orEmpty(),
                upstreamOnly = item.optBoolean("upstreamOnly", false),
            )
        }

        internal fun safeRelativePath(path: String): Boolean {
            val parts = path.split('/')
            return parts.size >= 2 && parts.all { it.matches(safeName) && it != "." && it != ".." }
        }

        private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
        private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
    }
}

/** What is on disk for one pack. [usable]: a page can be read now (perhaps with an older or reduced file set). */
data class OcrPackDisk(
    val totalBytes: Long,
    /** Bytes of complete files plus resumable `.part` files. */
    val presentBytes: Long,
    /** Bytes a download of the whole pack would still fetch. */
    val missingBytes: Long,
    val installed: Boolean,
    val usable: Boolean,
    /** Ids of the pack files not complete yet. */
    val missing: Set<String> = emptySet(),
)

/** Pure file checks for the offline OCR packs. Sizes only: hashes are checked by [VerifiedModelFiles] before use. */
internal object OfflineOcrDisk {
    fun complete(manifest: OfflineOcrManifest, filesDirectory: File, id: String): Boolean =
        manifest.file(filesDirectory, id).let { it.isFile && it.length() == manifest.spec(id).size }

    fun partial(manifest: OfflineOcrManifest, filesDirectory: File, id: String): File =
        manifest.file(filesDirectory, id).let { File(it.parentFile, "${it.name}.part") }

    fun state(manifest: OfflineOcrManifest, filesDirectory: File, packId: String): OcrPackDisk {
        val pack = manifest.pack(packId)
        fun has(id: String) = complete(manifest, filesDirectory, id)
        val present = pack.files.sumOf { entry ->
            if (has(entry.id)) entry.spec.size
            else partial(manifest, filesDirectory, entry.id).length().coerceIn(0, entry.spec.size)
        }
        val missing = pack.files.filterNot { has(it.id) }
        val covered = manifest.fallbacks.filter { has(it.id) }.flatMap { it.replaces }.toSet()
        val usable = pack.files.all { !it.neededToRun || has(it.id) || it.id in covered }
        return OcrPackDisk(pack.totalBytes, present, missing.sumOf { it.spec.size }, missing.isEmpty(), usable, missing.map { it.id }.toSet())
    }
}

/**
 * Moves model files that earlier app versions stored in `formula-ocr/`, `formula-kv/` and `mixed-page-ocr/` into the
 * pack folder, so an upgrade never downloads them again (plan.md Phase 3, item 1). Idempotent and cheap: a move is a
 * rename on the same storage. Afterwards it removes what is left over:
 *  - legacy copies that duplicate a complete pack file, and `.part` files of the old downloaders;
 *  - the original formula decoder once the KV-cache decoder is complete (it is only a fallback);
 *  - empty legacy folders.
 * A legacy folder holding a benchmark pack (a `*-manifest.json` file, see tools/ocr_bench) is left untouched.
 */
internal object OfflineOcrMigration {
    data class Result(val moved: List<String>, val removed: List<String>)

    fun run(
        manifest: OfflineOcrManifest, filesDirectory: File,
        onMoved: (from: File, to: File) -> Unit = { _, _ -> }, onRemoved: (File) -> Unit = {},
    ): Result {
        val moved = mutableListOf<String>()
        val removed = mutableListOf<String>()
        fun sideloaded(file: File) = file.parentFile?.listFiles()?.any { it.isFile && it.name.endsWith("-manifest.json") } == true
        fun delete(file: File) {
            if (file.exists()) {
                onRemoved(file)
                if (file.delete()) removed += file.relativeTo(filesDirectory).invariantSeparatorsPath
                else throw IOException("Could not remove the old OCR file ${file.name}.")
            }
        }
        for (entry in manifest.allFiles) {
            val target = manifest.file(filesDirectory, entry.id)
            for (path in entry.legacy) {
                val source = File(filesDirectory, path)
                if (sideloaded(source)) continue
                if (!OfflineOcrDisk.complete(manifest, filesDirectory, entry.id) && source.isFile && source.length() == entry.spec.size) {
                    val folder = target.parentFile!!
                    if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not open the offline OCR folder.")
                    if (target.exists() && !target.delete()) throw IOException("Could not replace ${target.name}.")
                    if (!source.renameTo(target)) throw IOException("Could not move ${entry.spec.label} into the offline OCR pack.")
                    onMoved(source, target)
                    moved += entry.id
                } else delete(source)
                delete(File(source.parentFile, "${source.name}.part"))
            }
        }
        // The original decoder is only needed until the KV-cache decoder it stands in for is complete.
        for (fallback in manifest.fallbacks) {
            if (fallback.replaces.all { OfflineOcrDisk.complete(manifest, filesDirectory, it) }) {
                val file = manifest.file(filesDirectory, fallback.id)
                delete(file)
                delete(File(file.parentFile, "${file.name}.part"))
                file.parentFile?.takeIf { it.isDirectory && it.list().isNullOrEmpty() }?.delete()
            }
        }
        for (name in manifest.legacyFolders) removeEmptyFolders(File(filesDirectory, name))
        return Result(moved, removed)
    }

    /** Deletes [folder] and its subfolders when they hold no files. */
    internal fun removeEmptyFolders(folder: File): Boolean {
        if (!folder.isDirectory) return !folder.exists()
        val children = folder.listFiles().orEmpty()
        var empty = true
        for (child in children) if (!(child.isDirectory && removeEmptyFolders(child))) empty = false
        return empty && folder.delete()
    }
}
