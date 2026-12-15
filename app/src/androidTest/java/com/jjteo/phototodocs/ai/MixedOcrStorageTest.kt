package com.jjteo.phototodocs.ai

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MixedOcrStorageTest {
    private class Storage(base: Context) : ContextWrapper(base) {
        val root = File(base.cacheDir, "mixed-storage-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        fun clean() {
            check(root.parentFile?.canonicalFile == baseContext.cacheDir.canonicalFile && root.name.startsWith("mixed-storage-"))
            root.deleteRecursively()
        }
    }

    private val bytes = "verified OCR fixture".toByteArray()
    private fun spec(id: String) = LocalModelSpec(id, "Fixture $id", "inference.onnx", "a".repeat(40),
        bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }, "PaddlePaddle/test")

    private fun manifest(vararg ids: String) = OfflineOcrManifest(1, "offline-ocr",
        listOf(OcrPackDefinition("core", "Offline OCR", false, ids.map { OcrPackFile(spec(it), "Apache-2.0") })), emptyList(), emptyList())

    @Test fun duplicateRemoteFileNamesRemainIndependentAndMigrationPreservesOtherContent() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            val files = OfflineOcrFiles(context, manifest("text-det", "text-rec"))
            assertFalse(files.pack("core").usable)
            val detector = files.file("text-det")
            val recognizer = files.file("text-rec")
            assertNotEquals(detector.canonicalPath, recognizer.canonicalPath)
            listOf(detector, recognizer).forEach { it.parentFile!!.mkdirs(); it.writeBytes(bytes) }
            val note = File(context.filesDir, "documents/note.json").apply { parentFile!!.mkdirs(); writeText("existing note") }
            assertTrue(files.pack("core").installed)
            files.verify(listOf("text-det", "text-rec"))
            OfflineOcrMigration.run(OfflineOcrManifest.bundled, context.filesDir)
            assertEquals("existing note", note.readText())
            assertArrayEquals(bytes, detector.readBytes())
        } finally { context.clean() }
    }

    @Test fun matchingLengthCannotBypassHashVerificationAndMissingFilesFailWithoutNetwork() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            val files = OfflineOcrFiles(context, manifest("recognizer"))
            assertTrue(runCatching { files.verify(listOf("recognizer")) }.exceptionOrNull() is IOException)
            val target = files.file("recognizer")
            target.parentFile!!.mkdirs(); target.writeBytes(ByteArray(bytes.size))
            val failure = runCatching { files.verify(listOf("recognizer")) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure!!.message.orEmpty().contains("integrity"))
            assertArrayEquals(ByteArray(bytes.size), target.readBytes())
            assertTrue(runCatching { files.file("../outside") }.exceptionOrNull() is IllegalArgumentException)
        } finally { context.clean() }
    }

    @Test fun verificationCancellationLeavesModelFiles() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            val files = OfflineOcrFiles(context, manifest("recognizer"))
            val target = files.file("recognizer")
            target.parentFile!!.mkdirs(); target.writeBytes(bytes)
            val failure = runCatching { files.verify(listOf("recognizer")) { throw CancellationException("test cancellation") } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertArrayEquals(bytes, target.readBytes())
        } finally { context.clean() }
    }
}
