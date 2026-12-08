package com.jjteo.phototodocs.ai

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QwenStorageTest {
    private class Storage(base: Context) : ContextWrapper(base) {
        val token = "qwen-test-${UUID.randomUUID()}"
        val root = File(base.cacheDir, token).apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = super.getSharedPreferences("$token-$name", mode)
        fun clean() { root.deleteRecursively(); super.deleteSharedPreferences("$token-local_models") }
    }
    @Test fun legacyPartialSelectionAndIndependentFilesSurviveSwitchingAndReopening() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val folder = File(context.filesDir, "models").apply { mkdirs() }
        val gemma = File(folder, "${ModelCatalog.gemma.fileName}.part").apply { writeText("legacy download") }
        val ai = LocalAi(context)
        try {
            assertEquals(ModelCatalog.gemma.id, ai.state.value.selectedModelId)
            assertFalse(ai.supportsDiagramDetection)
            ai.selectModel(ModelCatalog.qwen2b.id)
            assertTrue(ai.supportsDiagramDetection)
            val large = File(folder, "${ModelCatalog.qwen2b.fileName}.part").apply { writeText("Qwen download") }
            ai.selectModel(ModelCatalog.qwenSmall.id)
            val small = File(folder, ModelCatalog.qwenSmall.fileName).apply { writeText("small fixture") }
            val imported = File(context.cacheDir, "wrong-model.litertlm").apply { writeText("wrong model") }
            val failure = runCatching { ai.importModel(Uri.fromFile(imported)) }.exceptionOrNull()
            // A small AVD can reject the import for storage before reading its bytes.
            // Both failure paths must preserve every existing model and partial download.
            assertTrue("Expected safe import rejection; actual=$failure; status=${ai.state.value.message}",
                failure is IOException || (failure is IllegalStateException && failure.message.orEmpty().startsWith("Not enough storage.")))
            assertEquals("small fixture", small.readText())
            assertEquals("legacy download", gemma.readText())
            assertEquals("Qwen download", large.readText())
            ai.deleteModel()
            assertFalse(small.exists()); assertTrue(gemma.isFile); assertTrue(large.isFile)
            assertEquals(ModelCatalog.qwenSmall.size, ai.state.value.totalBytes)
            val reopened = LocalAi(context)
            try { assertEquals(ModelCatalog.qwenSmall.id, reopened.state.value.selectedModelId) } finally { reopened.close() }
        } finally { ai.close(); context.clean() }
    }
    @Test fun freshInstallRecommendsTwoBAndRejectsUnknownModelWithoutChangingSelection() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val ai = LocalAi(context)
        try {
            assertEquals(ModelCatalog.qwen2b.id, ai.state.value.selectedModelId)
            assertFalse(ai.state.value.installed)
            assertTrue(runCatching { ai.selectModel("unknown") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(ModelCatalog.qwen2b.id, ai.state.value.selectedModelId)
        } finally { ai.close(); context.clean() }
    }
    @Test fun photoIsSquarePaddedMappedAndRemovedWithoutChangingOriginal() {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val source = File(context.cacheDir, "page.png")
        val bitmap = Bitmap.createBitmap(1000, 500, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        val bytes = source.readBytes()
        try {
            val photo = QwenPhoto.prepare(context, source)
            val path = photo.file
            photo.use {
                val prepared = BitmapFactory.decodeFile(path.path)
                assertEquals(512, prepared.width); assertEquals(512, prepared.height)
                assertTrue(Color.green(prepared.getPixel(256, 1)) > 240)
                assertTrue(Color.red(prepared.getPixel(256, 256)) > 240)
                assertTrue(Color.green(prepared.getPixel(256, 256)) < 10)
                prepared.recycle()
                assertEquals(128f, photo.geometry.top, .01f)
            }
            assertFalse(path.exists()); assertArrayEquals(bytes, source.readBytes())
        } finally { context.clean() }
    }
}
