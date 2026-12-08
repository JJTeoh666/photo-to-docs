package com.jjteo.phototodocs.ai

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MixedOcrDeviceTest {
    private class Storage(base: Context) : ContextWrapper(base) {
        val root = File(base.filesDir, "mixed-device-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        fun clean() {
            check(root.name.startsWith("mixed-device-") && root.parentFile?.canonicalFile == baseContext.filesDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun missingPageModelsFailBeforeReadingThePhotoWithoutChangingIt() = runBlocking {
        val context = Storage(InstrumentationRegistry.getInstrumentation().targetContext)
        val formula = FormulaOcr(context); val models = MixedOcrModels(context); val ocr = MixedOcr(context, formula, models)
        try {
            val source = File(context.filesDir, "source.png").apply { writeText("keep source") }
            val before = source.readBytes()
            val failure = runCatching { ocr.transcribe("page", source) }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure !is OutOfMemoryError)
            assertArrayEquals(before, source.readBytes())
        } finally { ocr.close(); models.close(); formula.close(); context.clean() }
    }

    @Test fun normalisingAndCroppingKeepsSourceBitmapOwnedByCaller() {
        for (transparent in listOf(false, true)) {
            val source = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
            Canvas(source).apply {
                drawColor(if (transparent) Color.TRANSPARENT else Color.BLACK)
                drawRect(30f, 25f, 70f, 55f, Paint().apply { color = if (transparent) Color.BLACK else Color.WHITE })
            }
            val original = source.getPixel(40, 40)
            val page = mixedPageBitmap(source)
            assertEquals(Color.WHITE, page.getPixel(0, 0))
            assertEquals(Color.BLACK, page.getPixel(40, 40))
            assertEquals(original, source.getPixel(40, 40))
            val crop = mixedCrop(page, OcrRect(0f, 0f, 1f, 1f))
            crop.recycle()
            assertFalse(page.isRecycled)
            assertFalse(source.isRecycled)
            page.recycle(); source.recycle()
        }
    }

    /** Opt in only after staging official artifacts directly in target files/formula-ocr and mixed-page-ocr. */
    @Test fun installedModelsReadMixedProseInlineAndDisplayMathOnAndroid() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nativeMixed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val formula = FormulaOcr(context); val models = MixedOcrModels(context); val ocr = MixedOcr(context, formula, models)
        val source = File(context.filesDir, "mixed-fixture-${UUID.randomUUID()}.png")
        try {
            assertTrue("Stage official Formula OCR files after APK install", formula.state.value.installed)
            assertTrue("Stage official Page OCR files after APK install", models.state.value.installed)
            instrumentation.context.assets.open("mixed/mixed-fixture.png").use { input -> source.outputStream().use { input.copyTo(it) } }
            val before = source.readBytes()
            val stages = mutableListOf<String>(); val partial = mutableListOf<MixedOcrDraft>()
            val draft = ocr.transcribe("fixture-page", source, stages::add, partial::add)
            assertEquals(2, draft.formulas.size)
            assertEquals(1, draft.formulas.count { it.inline })
            assertEquals("All detected equations should be resolved: ${draft.formulas}", 0, draft.unresolved)
            assertTrue(draft.warnings.toString(), draft.warnings.isEmpty())
            val text = draft.textLines.joinToString(" ") { it.text }.lowercase()
            assertTrue("Expected surrounding English prose: $text", text.contains("motion and energy") && text.contains("the speed is") && text.contains("for constant motion"))
            assertTrue("Expected later lines: $text", text.contains("check the units") && text.contains("an explanation"))
            assertTrue(draft.formulas.any { it.inline && it.latex.orEmpty().contains("\\frac") })
            assertTrue(draft.formulas.any { !it.inline && it.latex.orEmpty().contains("E") })
            val markdown = draft.markdown()
            assertTrue(markdown, markdown.contains("\\(") && markdown.contains("${'$'}${'$'}"))
            assertFalse(markdown.contains("needs review"))
            assertTrue("Draft callbacks must preserve recognised prose before math finishes", partial.any { it.textLines.isNotEmpty() && it.unresolved > 0 })
            assertArrayEquals(before, source.readBytes())

            // Changing placement alone reuses completed equation strings and rereads affected prose.
            stages.clear()
            val revised = ocr.revise(draft, draft.formulas.map { it.copy(inline = false) }, stages::add)
            assertEquals(draft.formulas.map { it.latex }, revised.formulas.map { it.latex })
            assertFalse("Unchanged crops should reuse equation recognition", stages.any { it.startsWith("Reading equation ") })
            assertArrayEquals(before, source.readBytes())

            // Cancellation at a stage boundary does not enter native decoding or modify the photo.
            val cancelled = runCatching { ocr.transcribe("cancel-page", source, { stage -> if (stage == "Finding equations…") ocr.cancel() }) }.exceptionOrNull()
            assertTrue("Cancel should stop this request: $cancelled", cancelled is CancellationException)
            assertArrayEquals(before, source.readBytes())
        } finally { ocr.close(); models.close(); formula.close(); source.delete() }
    }

    /** Opt in after staging the official layout files too (files/mixed-page-ocr/layout-detector, page-orientation). */
    @Test fun denseEquationPageHasNoOverlappingEquationsOnAndroid(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nativeMixed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val formula = FormulaOcr(context); val models = MixedOcrModels(context); val ocr = MixedOcr(context, formula, models)
        val source = File(context.filesDir, "dense-equations-${UUID.randomUUID()}.png")
        try {
            assertTrue("Stage official Page OCR files after APK install", models.state.value.installed && formula.state.value.installed)
            // Stacked display equations and lines with several inline equations: before the overlap fix the
            // real detector left 9 overlapping pairs on this page, so symbols were read twice.
            instrumentation.context.assets.open("mixed/dense-equations.png").use { input -> source.outputStream().use { input.copyTo(it) } }
            val stamps = mutableMapOf<String, Long>()
            val draft = ocr.transcribe("dense-page", source, { stage -> stamps.putIfAbsent(stage, android.os.SystemClock.elapsedRealtime()) })
            val detection = (stamps["Finding text lines…"] ?: 0L) - (stamps["Finding equations…"] ?: 0L)
            // Smooth shrinking lets the detector find the E=mc² row that was read as prose before.
            assertTrue("Equations read as prose: ${draft.textLines.map { it.text }}", draft.textLines.none { "mc²" in it.text || "=mc" in it.text })
            val equations = draft.formulas
            assertTrue("Expected the page's equations: ${equations.size}", equations.size >= 15)
            for (i in equations.indices) for (j in i + 1 until equations.size) {
                assertFalse("${equations[i].bounds} overlaps ${equations[j].bounds}", equations[i].bounds.intersects(equations[j].bounds))
            }
            assertEquals("Unresolved: ${equations.filter { !it.resolved }}", 0, draft.unresolved)
            // No prose line may sit on top of an equation either: the text reader skips masked equations.
            val shared = draft.textLines.filter { line -> equations.any { it.bounds.overlapOfSmaller(line.bounds) > .5f } }
            assertTrue("Prose read from inside equations: ${shared.map { it.text }}", shared.isEmpty())
            android.util.Log.i("MixedOcrDeviceTest", "dense page: ${equations.size} equations, ${draft.textLines.size} lines, equation stage $detection ms\n${draft.markdown()}")
        } finally { ocr.close(); models.close(); formula.close(); source.delete() }
    }

    @Test fun installedLayoutModelsTurnSidewaysPagesAndAddHeadingsOnAndroid() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nativeLayout") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val formula = FormulaOcr(context); val models = MixedOcrModels(context)
        val layout = MixedOcrModels(context, LayoutArtifacts.files, name = "Page layout")
        val ocr = MixedOcr(context, formula, models, layout)
        val source = File(context.filesDir, "layout-fixture-${UUID.randomUUID()}.png")
        val sideways = File(context.filesDir, "layout-sideways-${UUID.randomUUID()}.png")
        try {
            assertTrue("Stage official layout files after APK install", layout.state.value.installed)
            instrumentation.context.assets.open("mixed/mixed-fixture.png").use { input -> source.outputStream().use { input.copyTo(it) } }
            val page = android.graphics.BitmapFactory.decodeFile(source.path)
            val turned = Bitmap.createBitmap(page, 0, 0, page.width, page.height, android.graphics.Matrix().apply { postRotate(-90f) }, true)
            sideways.outputStream().use { turned.compress(Bitmap.CompressFormat.PNG, 100, it) }
            page.recycle(); turned.recycle()
            assertEquals("A page turned 90° anticlockwise needs a 90° clockwise turn", 90, ocr.uprightTurn(sideways))
            assertEquals(0, ocr.uprightTurn(source))
            val before = source.readBytes()
            val started = android.os.SystemClock.elapsedRealtime()
            val draft = ocr.transcribe("layout-page", source)
            android.util.Log.i("PhotoToDocsBench", "layout transcribe ms=${android.os.SystemClock.elapsedRealtime() - started}")
            assertTrue(draft.layout.toString(), draft.layout.any { it.label == "paragraph_title" } && draft.layout.any { it.label == "text" })
            assertEquals(2, draft.formulas.count { it.kind == FormulaRegion.EQUATION })
            assertEquals(0, draft.unresolved)
            val markdown = draft.markdown()
            assertTrue(markdown, markdown.startsWith("## "))
            assertTrue(markdown, markdown.contains("\\(") && markdown.contains("${'$'}${'$'}"))
            assertArrayEquals(before, source.readBytes())
        } finally { ocr.close(); layout.close(); models.close(); formula.close(); source.delete(); sideways.delete() }
    }

    /** Opt-in timing of one page with 2 and 4 ONNX Runtime threads; results go to logcat. */
    @Test fun benchmarkOcrRuntimeOptions() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("benchmarkOrt") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val formula = FormulaOcr(context); val models = MixedOcrModels(context); val ocr = MixedOcr(context, formula, models)
        val source = File(context.filesDir, "bench-${UUID.randomUUID()}.png")
        val original = OrtTuning.maxThreads
        try {
            instrumentation.context.assets.open("mixed/mixed-fixture.png").use { input -> source.outputStream().use { input.copyTo(it) } }
            ocr.transcribe("warm", source)
            for (threads in listOf(2, 4, 2, 4)) {
                OrtTuning.maxThreads = threads
                val started = android.os.SystemClock.elapsedRealtime()
                val draft = ocr.transcribe("bench", source)
                android.util.Log.i("PhotoToDocsBench", "threads=${OrtTuning.threads} ms=${android.os.SystemClock.elapsedRealtime() - started} unresolved=${draft.unresolved}")
            }
        } finally { OrtTuning.maxThreads = original; ocr.close(); models.close(); formula.close(); source.delete() }
    }
}
