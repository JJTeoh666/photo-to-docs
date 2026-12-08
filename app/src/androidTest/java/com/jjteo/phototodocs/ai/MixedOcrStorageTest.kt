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

    @Test fun duplicateRemoteFileNamesRemainIndependentAndRemovalPreservesOtherContent() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val specs = listOf(spec("text-det"), spec("text-rec"))
        val first = MixedOcrModels(context, specs)
        try {
            assertFalse(first.state.value.installed)
            val detector = first.file("text-det")
            val recognizer = first.file("text-rec")
            assertNotEquals(detector.canonicalPath, recognizer.canonicalPath)
            listOf(detector, recognizer).forEach { it.parentFile!!.mkdirs(); it.writeBytes(bytes) }
            val formula = File(context.filesDir, "formula-ocr/encoder_model.onnx").apply { parentFile!!.mkdirs(); writeText("existing formula") }
            val note = File(context.filesDir, "documents/note.json").apply { parentFile!!.mkdirs(); writeText("existing note") }
            val reopened = MixedOcrModels(context, specs)
            try {
                assertTrue(reopened.state.value.installed)
                reopened.verify()
                reopened.remove()
                assertFalse(reopened.state.value.installed)
                assertFalse(detector.exists()); assertFalse(recognizer.exists())
                assertEquals("existing formula", formula.readText())
                assertEquals("existing note", note.readText())
            } finally { reopened.close() }
        } finally { first.close(); context.clean() }
    }

    @Test fun matchingLengthCannotBypassHashVerificationAndMissingFilesFailWithoutNetwork() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val models = MixedOcrModels(context, listOf(spec("recognizer")))
        try {
            assertTrue(runCatching { models.verify() }.exceptionOrNull() is IOException)
            val target = models.file("recognizer")
            target.parentFile!!.mkdirs(); target.writeBytes(ByteArray(bytes.size))
            val failure = runCatching { models.verify() }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure!!.message.orEmpty().contains("integrity"))
            assertArrayEquals(ByteArray(bytes.size), target.readBytes())
            assertTrue(runCatching { models.file("../outside") }.exceptionOrNull() is IllegalArgumentException)
        } finally { models.close(); context.clean() }
    }

    @Test fun verificationCancellationLeavesModelFilesAndPartialCleanupIsScoped() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val models = MixedOcrModels(context, listOf(spec("recognizer")))
        try {
            val target = models.file("recognizer")
            target.parentFile!!.mkdirs(); target.writeBytes(bytes)
            val failure = runCatching { models.verify { throw CancellationException("test cancellation") } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertArrayEquals(bytes, target.readBytes())
            val partial = File(target.parentFile, "${target.name}.part").apply { writeText("unfinished") }
            val unrelated = File(target.parentFile, "leave-this.txt").apply { writeText("keep") }
            models.remove()
            assertFalse(target.exists()); assertFalse(partial.exists())
            assertEquals("keep", unrelated.readText())
        } finally { models.close(); context.clean() }
    }
}
