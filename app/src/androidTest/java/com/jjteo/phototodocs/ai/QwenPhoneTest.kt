package com.jjteo.phototodocs.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in only: uses already installed model weights on a real ARM64 phone. */
class QwenPhoneTest {
    @Test fun installedModelsCompleteIndependentEditsAndReadAnImage() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realQwen") == "true")
        assumeTrue(Build.SUPPORTED_ABIS.contains("arm64-v8a"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ai = LocalAi(context)
        val original = ai.state.value.selectedModelId
        val image = File.createTempFile("qwen-phone-check-", ".png", context.cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 42f }
                drawText("LOCAL TEST 42", 45f, 65f, pen)
                pen.strokeWidth = 5f
                drawLine(80f, 400f, 430f, 400f, pen); drawLine(80f, 400f, 80f, 150f, pen)
                pen.color = Color.RED
                drawLine(80f, 390f, 400f, 180f, pen)
            }
            image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            for (model in listOf(ModelCatalog.qwen2b, ModelCatalog.qwenSmall)) {
                ai.selectModel(model.id)
                assertTrue("Install ${model.label} before running this opt-in check", ai.state.value.installed)
                val first = ai.revise("word", "Replace this with APPLE only.") { }
                val second = ai.revise("word", "Replace this with BANANA only.") { }
                assertTrue(first.uppercase().contains("APPLE"))
                assertTrue(second.uppercase().contains("BANANA")); assertFalse(second.uppercase().contains("APPLE"))
                assertFalse("Qwen engine must release after each request", ai.state.value.ready)
                val page = ai.transcribeWithDiagrams(image, image.path, "", false)
                assertTrue(page.source.contains("42"))
                assertTrue("Plot detection requires model review", page.diagrams.isNotEmpty())
                assertFalse(ai.state.value.ready)
            }
        } finally { image.delete(); ai.selectModel(original); ai.close() }
    }
}
