package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.TranscribeMode
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** plan.md Phase 3a: the offline OCR manifest, the v1.7.0 migration and resumable downloads. */
class OfflineOcrPackTest {
    @get:Rule val temp = TemporaryFolder()
    private val manifest = OfflineOcrManifest.bundled

    @After fun reset() { VerifiedModelFiles.forgetAll() }

    // ---- Manifest ----

    @Test fun bundledManifestDefinesOneCorePackAndAnOptionalLayoutPack() {
        assertEquals(listOf("core", "layout"), manifest.packs.map { it.id })
        assertEquals(listOf(
            "mixed-text-detector", "mixed-text-recognizer", "mixed-text-config", "mixed-formula-detector", "page-orientation",
            "formula-encoder", "formula-tokens", "formula-kv-cross", "formula-kv-step",
        ), manifest.core.files.map { it.id })
        assertFalse(manifest.core.optional)
        assertTrue(manifest.layout.optional)
        assertEquals(listOf("layout-detector"), manifest.layout.files.map { it.id })
        // The real sizes: about 200 MB, not the ≈ 143 MB planned with a 60 MB formula model.
        assertEquals(199_962_689L, manifest.core.totalBytes)
        assertEquals(130_502_049L, manifest.layout.totalBytes)
        assertEquals("offline-ocr", manifest.folder)
    }

    @Test fun everyFileIsPinnedToACommitSizeAndHashOnHuggingFaceNeverGitHub() {
        for (entry in manifest.allFiles) {
            val spec = entry.spec
            assertTrue(spec.id, spec.revision.matches(Regex("[0-9a-f]{40}")))
            assertTrue(spec.id, spec.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(spec.id, spec.size > 0)
            assertTrue(spec.url, spec.url.startsWith("https://huggingface.co/${spec.repository}/resolve/${spec.revision}/"))
            assertFalse(spec.url, spec.url.contains("/resolve/main/") || spec.url.contains("github.com"))
        }
        val detector = manifest.entry("mixed-formula-detector")
        assertTrue("pix2text-mfd is fetched from upstream only", detector.upstreamOnly)
        assertEquals("breezedeus/pix2text-mfd", detector.spec.repository)
        for (id in listOf("formula-kv-cross", "formula-kv-step")) {
            assertEquals("jjteoh01/pix2text-mfr-kv", manifest.spec(id).repository)
            assertEquals("f6614b5735d55977cfe2388a2380193cf8565ff1", manifest.spec(id).revision)
        }
        assertFalse("orientation helps but is not needed to read a page", manifest.entry("page-orientation").neededToRun)
    }

    @Test fun legacyPathsMatchWhereVersion170StoredEachFile() {
        assertEquals(listOf("mixed-page-ocr/mixed-text-detector/inference.onnx"), manifest.entry("mixed-text-detector").legacy)
        assertEquals(listOf("mixed-page-ocr/page-orientation/inference.onnx"), manifest.entry("page-orientation").legacy)
        assertEquals(listOf("mixed-page-ocr/layout-detector/inference.onnx"), manifest.entry("layout-detector").legacy)
        assertEquals(listOf("formula-ocr/encoder_model.onnx"), manifest.entry("formula-encoder").legacy)
        assertEquals(listOf("formula-ocr/decoder_model.onnx"), manifest.entry("formula-decoder").legacy)
        assertEquals(listOf("formula-kv/p2t-step.onnx"), manifest.entry("formula-kv-step").legacy)
        assertEquals(listOf("formula-kv-cross", "formula-kv-step"), manifest.entry("formula-decoder").replaces)
        assertEquals(File(temp.root, "offline-ocr/formula-kv-step/p2t-step.onnx"), manifest.file(temp.root, "formula-kv-step"))
    }

    private fun bundledJson(): JSONObject = JSONObject(javaClass.getResourceAsStream(OfflineOcrManifest.RESOURCE)!!.use { it.readBytes().toString(Charsets.UTF_8) })
    private fun firstFile(json: JSONObject): JSONObject = json.getJSONArray("packs").getJSONObject(0).getJSONArray("files").getJSONObject(0)

    @Test fun parserRejectsBranchesUnsafePathsAndDuplicates() {
        assertEquals(manifest, OfflineOcrManifest.parse(bundledJson().toString()))
        val branch = bundledJson().also { firstFile(it).put("revision", "main") }
        assertThrows(IllegalArgumentException::class.java) { OfflineOcrManifest.parse(branch.toString()) }
        val escape = bundledJson().also { firstFile(it).put("legacy", org.json.JSONArray().put("../outside/file.onnx")) }
        assertThrows(IllegalArgumentException::class.java) { OfflineOcrManifest.parse(escape.toString()) }
        val name = bundledJson().also { firstFile(it).put("file", "../inference.onnx") }
        assertThrows(IllegalArgumentException::class.java) { OfflineOcrManifest.parse(name.toString()) }
        val duplicate = bundledJson().also { firstFile(it).put("id", "mixed-text-recognizer") }
        assertThrows(IllegalArgumentException::class.java) { OfflineOcrManifest.parse(duplicate.toString()) }
        val hashless = bundledJson().also { firstFile(it).put("sha256", "abc") }
        assertThrows(IllegalArgumentException::class.java) { OfflineOcrManifest.parse(hashless.toString()) }
    }

    // ---- Disk state and v1.7.0 migration ----

    private fun put(path: String, size: Long): File = File(temp.root, path).apply {
        parentFile!!.mkdirs()
        RandomAccessFile(this, "rw").use { it.setLength(size) }
    }
    private fun legacy(id: String, size: Long = manifest.spec(id).size) = put(manifest.entry(id).legacy.first(), size)
    private fun installed(id: String) = OfflineOcrDisk.complete(manifest, temp.root, id)

    @Test fun anEmptyPhoneNeedsTheWholePack() {
        val core = OfflineOcrDisk.state(manifest, temp.root, "core")
        assertFalse(core.usable); assertFalse(core.installed)
        assertEquals(199_962_689L, core.missingBytes)
        assertEquals(0L, core.presentBytes)
    }

    @Test fun version170WithMixedPageAndFormulaOcrMovesEverythingAndKeepsTheOldDecoderAsFallback() {
        for (id in OfflineOcrFiles.PAGE_MODELS + listOf("formula-encoder", "formula-decoder", "formula-tokens")) legacy(id)
        File(temp.root, "documents/note.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val result = OfflineOcrMigration.run(manifest, temp.root)
        assertEquals(7, result.moved.size)
        assertFalse(File(temp.root, "mixed-page-ocr").exists())
        assertFalse(File(temp.root, "formula-ocr").exists())
        assertTrue("notes are never touched", File(temp.root, "documents/note.json").isFile)
        assertTrue(installed("formula-decoder"))
        val core = OfflineOcrDisk.state(manifest, temp.root, "core")
        assertTrue("the original decoder still reads equations", core.usable)
        assertFalse(core.installed)
        // Only orientation (6.8 MB) and the KV-cache decoder (29.9 MB) are left to download, not 194 MB.
        assertEquals(36_662_845L, core.missingBytes)
        assertEquals(setOf("page-orientation", "formula-kv-cross", "formula-kv-step"), core.missing)
        assertTrue(FormulaBackend.PIX2TEXT.installedIn(temp.root))
        assertFalse(FormulaBackend.PIX2TEXT_KV.installedIn(temp.root))
    }

    @Test fun phase2UpdateAndLayoutAreReusedAndTheObsoleteDecoderIsRemoved() {
        for (id in OfflineOcrFiles.PAGE_MODELS + listOf("formula-encoder", "formula-decoder", "formula-tokens",
            "formula-kv-cross", "formula-kv-step", "page-orientation", "layout-detector")) legacy(id)
        OfflineOcrMigration.run(manifest, temp.root)
        val core = OfflineOcrDisk.state(manifest, temp.root, "core")
        assertTrue(core.installed); assertEquals(0L, core.missingBytes)
        assertTrue(OfflineOcrDisk.state(manifest, temp.root, "layout").installed)
        assertFalse("the no-cache decoder is obsolete once the KV-cache decoder is in place", installed("formula-decoder"))
        assertFalse(File(temp.root, "offline-ocr/formula-decoder").exists())
        for (folder in listOf("mixed-page-ocr", "formula-ocr", "formula-kv")) assertFalse(folder, File(temp.root, folder).exists())
        assertTrue(FormulaBackend.PIX2TEXT_KV.installedIn(temp.root))
    }

    @Test fun migrationIsIdempotentAndDropsDamagedOrDuplicateLegacyFiles() {
        legacy("formula-encoder", size = 1234)                                  // damaged: wrong size
        File(temp.root, "formula-ocr/tokenizer.json.part").writeText("partial")  // an old partial download
        legacy("mixed-text-detector")
        put(manifest.folderOf("mixed-text-recognizer") + "/inference.onnx", manifest.spec("mixed-text-recognizer").size)
        legacy("mixed-text-recognizer")                                         // duplicate of an installed file
        val first = OfflineOcrMigration.run(manifest, temp.root)
        assertEquals(listOf("mixed-text-detector"), first.moved)
        assertFalse(installed("formula-encoder"))
        assertFalse(File(temp.root, "formula-ocr").exists())
        assertFalse(File(temp.root, "mixed-page-ocr").exists())
        assertTrue(installed("mixed-text-recognizer"))
        val second = OfflineOcrMigration.run(manifest, temp.root)
        assertTrue(second.moved.isEmpty() && second.removed.isEmpty())
    }

    @Test fun aSideloadedBenchmarkPackAndUnknownFilesAreLeftAlone() {
        legacy("formula-kv-cross"); legacy("formula-kv-step")
        File(temp.root, "formula-kv/p2t-manifest.json").writeText("[]")
        legacy("mixed-text-detector")
        File(temp.root, "mixed-page-ocr/notes.txt").writeText("not ours")
        OfflineOcrMigration.run(manifest, temp.root)
        assertTrue(File(temp.root, "formula-kv/p2t-step.onnx").isFile)
        assertFalse(installed("formula-kv-step"))
        assertTrue(installed("mixed-text-detector"))
        assertTrue(File(temp.root, "mixed-page-ocr/notes.txt").isFile)
        assertFalse("the emptied model folder is gone", File(temp.root, "mixed-page-ocr/mixed-text-detector").exists())
    }

    @Test fun aMovedFileKeepsItsHashCheck() {
        val bytes = "model".toByteArray()
        val spec = LocalModelSpec("small", "Small", "small.onnx", "a".repeat(40), bytes.size.toLong(), sha256(bytes), "a/b")
        val from = File(temp.root, "old/small.onnx").apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        VerifiedModelFiles.verify(spec, from)
        val to = File(temp.root, "new/small.onnx").apply { parentFile!!.mkdirs() }
        assertTrue(from.renameTo(to))
        VerifiedModelFiles.moved(from, to)
        assertTrue(VerifiedModelFiles.isRemembered(spec, to))
        assertFalse(VerifiedModelFiles.isRemembered(spec, from))
    }

    // ---- Resumable downloads ----

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val first = ByteArray(300_000) { (it * 7 % 251).toByte() }
    private val second = ByteArray(120_000) { (it * 13 % 241).toByte() }

    private fun smallManifest(): OfflineOcrManifest {
        fun entry(id: String, data: ByteArray) = OcrPackFile(LocalModelSpec(id, id, "$id.onnx", "b".repeat(40), data.size.toLong(), sha256(data), "test/$id"), "MIT")
        return OfflineOcrManifest(1, "offline-ocr", listOf(OcrPackDefinition("core", "Offline OCR", false,
            listOf(entry("first", first), entry("second", second)))), emptyList(), emptyList())
    }

    /** Serves the files like Hugging Face: 206 with Content-Range for a Range request, unless told otherwise. */
    private class FakeServer(val files: Map<String, ByteArray>) : RangeHttp {
        val requests = mutableListOf<Pair<String, Long>>()
        var ignoreRange = false
        var secure = true
        var dropAfter: Long? = null
        var wrongStart = false
        var status416 = false
        var corrupt = false
        override fun open(url: String, offset: Long): RangeResponse {
            requests += url.substringAfterLast('/') to offset
            val data = files.getValue(url.substringAfterLast('/')).let { if (corrupt) it.copyOf().also { c -> c[c.size - 1] = (c.last() + 1).toByte() } else it }
            val ranged = offset > 0 && !ignoreRange
            val start = if (ranged) offset else 0
            val rest = data.copyOfRange(start.toInt(), data.size)
            val limit = dropAfter
            val stream: InputStream = if (limit == null) ByteArrayInputStream(rest) else object : InputStream() {
                var sent = 0L
                val inner = ByteArrayInputStream(rest)
                override fun read(): Int = if (sent >= limit) throw IOException("connection reset") else inner.read().also { if (it >= 0) sent++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (sent >= limit) throw IOException("connection reset")
                    val n = inner.read(b, off, minOf(len.toLong(), limit - sent).toInt())
                    if (n > 0) sent += n
                    return n
                }
            }
            val outer = this
            return object : RangeResponse {
                override val code = if (status416) 416 else if (ranged) 206 else 200
                override val contentRange = if (ranged) "bytes ${if (outer.wrongStart) start + 1 else start}-${data.size - 1}/${data.size}" else null
                override val contentLength = rest.size.toLong()
                override val secure = outer.secure
                override val body = stream
                override fun close() {}
            }
        }
    }

    private fun downloader(server: FakeServer, small: OfflineOcrManifest, free: Long = Long.MAX_VALUE) =
        OfflineOcrDownloader(small, temp.root, server, { free }, verify = { spec, file, check -> spec.verifyFile(file, check) }, forget = {}, moved = { _, _ -> })

    private fun part(small: OfflineOcrManifest, id: String) = OfflineOcrDisk.partial(small, temp.root, id)

    @Test fun aFreshDownloadInstallsVerifiedFilesWithoutRanges() = runBlocking {
        val small = smallManifest()
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second))
        val seen = mutableListOf<Long>()
        downloader(server, small).download("core") { done, _, _ -> seen += done }
        assertEquals(listOf("first.onnx" to 0L, "second.onnx" to 0L), server.requests)
        assertArrayEquals(first, small.file(temp.root, "first").readBytes())
        assertArrayEquals(second, small.file(temp.root, "second").readBytes())
        assertFalse(part(small, "first").exists())
        assertTrue(OfflineOcrDisk.state(small, temp.root, "core").installed)
        assertEquals(420_000L, seen.last())
    }

    @Test fun anInterruptedDownloadKeepsItsPartAndResumesWithARange() = runBlocking {
        val small = smallManifest()
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second)).apply { dropAfter = 100_000 }
        val failure = assertThrows(OcrDownloadException::class.java) { runBlocking { downloader(server, small).download("core") } }
        assertTrue("a dropped connection is retried", failure.retry)
        assertEquals(100_000L, part(small, "first").length())
        assertEquals(100_000L, OfflineOcrDisk.state(small, temp.root, "core").presentBytes)
        server.dropAfter = null
        downloader(server, small).download("core")
        assertEquals("the second attempt asks only for the rest", "first.onnx" to 100_000L, server.requests[1])
        assertArrayEquals(first, small.file(temp.root, "first").readBytes())
        assertArrayEquals(second, small.file(temp.root, "second").readBytes())
    }

    @Test fun aServerThatIgnoresRangeRestartsTheFileInsteadOfAppending() = runBlocking {
        val small = smallManifest()
        part(small, "first").apply { parentFile!!.mkdirs(); writeBytes(first.copyOf(50_000)) }
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second)).apply { ignoreRange = true }
        downloader(server, small).download("core")
        assertEquals("first.onnx" to 50_000L, server.requests.first())
        assertArrayEquals(first, small.file(temp.root, "first").readBytes())
    }

    @Test fun aMismatchedContentRangeIsRefusedBeforeAnythingIsAppended() {
        val small = smallManifest()
        val partial = part(small, "first").apply { parentFile!!.mkdirs(); writeBytes(first.copyOf(50_000)) }
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second)).apply { wrongStart = true }
        val failure = assertThrows(OcrDownloadException::class.java) { runBlocking { downloader(server, small).download("core") } }
        assertTrue(failure.retry)
        assertArrayEquals(first.copyOf(50_000), partial.readBytes())
        assertFalse(small.file(temp.root, "first").exists())
    }

    @Test fun aRangeTheServerCannotServeStartsTheFileAgain() {
        val small = smallManifest()
        val partial = part(small, "first").apply { parentFile!!.mkdirs(); writeBytes(first.copyOf(50_000)) }
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second)).apply { status416 = true }
        assertThrows(OcrDownloadException::class.java) { runBlocking { downloader(server, small).download("core") } }
        assertFalse(partial.exists())
    }

    @Test fun aCorruptDownloadIsDiscardedNeverInstalled() {
        val small = smallManifest()
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second)).apply { corrupt = true }
        val failure = assertThrows(OcrDownloadException::class.java) { runBlocking { downloader(server, small).download("core") } }
        assertTrue(failure.message!!.contains("checksum"))
        assertFalse(part(small, "first").exists())
        assertFalse(small.file(temp.root, "first").exists())
    }

    @Test fun aCompletePartIsVerifiedAndInstalledWithoutARequest() = runBlocking {
        val small = smallManifest()
        part(small, "first").apply { parentFile!!.mkdirs(); writeBytes(first) }
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second))
        downloader(server, small).download("core")
        assertEquals(listOf("second.onnx" to 0L), server.requests)
        assertTrue(OfflineOcrDisk.state(small, temp.root, "core").installed)
    }

    @Test fun storageAndInsecureRedirectsAreNotRetried() {
        val small = smallManifest()
        val server = FakeServer(mapOf("first.onnx" to first, "second.onnx" to second))
        val full = assertThrows(OcrDownloadException::class.java) { runBlocking { downloader(server, small, free = 1_000).download("core") } }
        assertFalse(full.retry)
        assertTrue(full.message!!.startsWith("Not enough storage"))
        assertTrue(server.requests.isEmpty())
        server.secure = false
        val insecure = assertThrows(OcrDownloadException::class.java) { runBlocking { downloader(server, small).download("core") } }
        assertFalse(insecure.retry)
    }

    // ---- Device floor and remembered mode ----

    @Test fun deviceFloorIsFourGigabytes() {
        assertFalse("a 4 GB phone reports about 3.7 GB", ocrBelowRamFloor(3_700_000_000L, false))
        assertTrue(ocrBelowRamFloor(2_900_000_000L, false))
        assertTrue(ocrBelowRamFloor(12_000_000_000L, true))
        assertEquals(0L, ocrSessionBudget(3_000_000_000L))
    }

    @Test fun transcribeModeDefaultsToOfflineAndRemembersTheLastChoice() {
        assertEquals(TranscribeMode.OFFLINE, TranscribeMode.parse(null))
        assertEquals(TranscribeMode.OFFLINE, TranscribeMode.parse("unknown"))
        assertEquals(TranscribeMode.FORMULA, TranscribeMode.parse(TranscribeMode.FORMULA.name))
        assertNull(OfflineOcrManifest.bundled.packs.firstOrNull { it.id == "formula" })
    }

    @Test fun backgroundLaunchHintTargetsHonorAndHuaweiDevicesOnly() {
        assertTrue(needsBackgroundLaunchHint("HONOR", "HONOR"))
        assertTrue(needsBackgroundLaunchHint("honor", "other"))
        assertTrue(needsBackgroundLaunchHint("HUAWEI", "HUAWEI"))
        assertTrue(needsBackgroundLaunchHint("other", "Huawei"))
        assertTrue(needsBackgroundLaunchHint(" Honor ", ""))
        assertFalse(needsBackgroundLaunchHint("Google", "google"))
        assertFalse(needsBackgroundLaunchHint("samsung", "samsung"))
        assertFalse(needsBackgroundLaunchHint(null, null))
        assertFalse(needsBackgroundLaunchHint("", ""))
    }
}
