package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.ExportFormat
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.data.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramWorkflowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private var noteId: String? = null
    private var fixture: File? = null
    private fun vm() = ViewModelProvider(compose.activity)[AppViewModel::class.java]
    private fun prepare() {
        compose.waitUntil(15_000) { !vm().state.value.loading }
        val file = File(compose.activity.cacheDir, "diagram-test-${UUID.randomUUID()}.png").also { fixture = it }
        val bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(300f, 225f, 900f, 675f, Paint().apply { color = Color.RED })
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        compose.runOnIdle {
            vm().createDocument(); noteId = vm().state.value.current!!.id
            vm().renameDocument("Diagram workflow fixture")
            vm().updateSource("Before\n\nAfter")
            vm().importPhoto(Uri.fromFile(file))
        }
        compose.waitUntil(15_000) { !vm().state.value.busy }
        assertNull(vm().state.value.error)
    }

    @After fun cleanup() {
        noteId?.let { id ->
            compose.runOnIdle { vm().cancelTask(); vm().dismissError(); vm().rejectProposal(); vm().deleteDocument(id) }
            compose.waitUntil(15_000) { vm().state.value.documents.none { it.id == id } }
        }
        fixture?.delete()
    }

    @Test fun cropReviewAcceptPreviewExportUndoAndPhotoRemoval() {
        prepare()
        val page = vm().state.value.current!!.pages.single()
        compose.runOnIdle { vm().setInsertionPoint(6); vm().selectDiagram(page.id) }
        val candidate = vm().state.value.proposal!!.diagrams.single()
        saveScreenshot("diagram-review.png")
        compose.onNodeWithTag("adjust-${candidate.id}").performScrollTo().performClick()
        compose.onNodeWithTag("diagram-caption").performTextReplacement("Voltage curve")
        compose.onNodeWithTag("diagram-caption").assertTextContains("Voltage curve")
        try {
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("save-diagram-crop") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        } catch (failure: Exception) {
            saveScreenshot("diagram-load-failure.png")
            val file = File(candidate.sourcePath)
            throw AssertionError("Crop photo exists=${file.isFile}, bytes=${file.length()}, decodedWidth=${BitmapFactory.decodeFile(file.path)?.width}; " +
                compose.onNodeWithTag("save-diagram-crop").printToString(), failure)
        }
        saveScreenshot("diagram-crop.png")
        compose.onNodeWithTag("save-diagram-crop").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("Crop dialog must send its edited caption", "Voltage curve", vm().state.value.proposal!!.diagrams.single().caption) }
        compose.runOnIdle { vm().updateCandidate(vm().state.value.proposal!!.diagrams.single().copy(bounds = CropBounds(.25f, .25f, .75f, .75f))) }
        compose.onNodeWithTag("accept-proposal").performClick()
        compose.waitUntil(15_000) { !vm().state.value.busy }
        assertNull(vm().state.value.error)
        val note = vm().state.value.current!!
        val diagram = note.diagrams.single()
        val files = DiagramFiles(compose.activity)
        assertEquals(600, diagram.width); assertEquals(450, diagram.height)
        assertEquals("Voltage curve", diagram.caption)
        val crop = BitmapFactory.decodeFile(files.file(note.id, diagram.imageName).path)
        assertTrue(Color.red(crop.getPixel(300, 225)) > 220)
        assertTrue(Color.blue(crop.getPixel(300, 225)) < 30)
        crop.recycle()
        assertTrue(note.source.indexOf("attachment:") in 7 until note.source.indexOf("After"))
        assertEquals(note, DocumentStore(File(compose.activity.filesDir, "documents")).load().first { it.id == note.id })

        compose.onNodeWithText("Diagrams").performClick()
        compose.onNodeWithTag("diagram-width-${diagram.id}").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(50f) }
        compose.waitUntil(10_000) { vm().state.value.current!!.diagrams.single().widthPercent == 50 }
        saveScreenshot("diagram-size-control.png")
        compose.onNodeWithText("Preview").performClick()
        val imageReady = AtomicReference(false)
        compose.waitUntil(15_000) {
            compose.activity.runOnUiThread {
                fun find(view: View): WebView? = when (view) {
                    is WebView -> view
                    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
                    else -> null
                }
                find(compose.activity.window.decorView)?.evaluateJavascript("Array.from(document.images).some(i => i.complete && i.style.width === '50%' && Math.abs(i.getBoundingClientRect().width / i.parentElement.clientWidth - .5) < .02 && i.naturalWidth === 600 && i.getBoundingClientRect().height > 50 && i.getBoundingClientRect().width > 50 && Math.abs(i.getBoundingClientRect().width / i.getBoundingClientRect().height - i.naturalWidth / i.naturalHeight) < 0.02)") { imageReady.set(it == "true") }
            }
            imageReady.get()
        }
        saveScreenshot("diagram-preview.png")
        compose.runOnIdle { vm().removePhoto(page.id) }
        compose.waitUntil(10_000) { vm().state.value.current!!.pages.isEmpty() }
        assertTrue(files.file(note.id, diagram.imageName).isFile)
        assertTrue(files.file(note.id, diagram.sourceName).isFile)
        compose.runOnIdle { vm().removeDiagram(diagram.id); vm().undo() }
        assertTrue(vm().state.value.current!!.source.contains("attachment:${diagram.id}"))
        compose.runOnIdle { vm().reviseDiagram(diagram.id, "Recropped curve", CropBounds(.3f, .3f, .7f, .7f)) }
        compose.waitUntil(10_000) { !vm().state.value.busy }
        assertNull(vm().state.value.error)
        assertEquals(480, vm().state.value.current!!.diagrams.single().width)

        for (format in listOf(ExportFormat.WORD, ExportFormat.LATEX_BUNDLE)) {
            val output = File(compose.activity.cacheDir, "diagram-test.${format.extension}")
            try {
                compose.runOnIdle { vm().export(format, Uri.fromFile(output)) }
                compose.waitUntil(15_000) { !vm().state.value.busy }
                assertNull(vm().state.value.error)
                assertTrue(output.length() > 500)
            } finally { output.delete() }
        }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(15_000) { !vm().state.value.loading && vm().state.value.current?.id == noteId }
        assertEquals("Recropped curve", vm().state.value.current!!.diagrams.single().caption)
        assertEquals(50, vm().state.value.current!!.diagrams.single().widthPercent)
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        android.os.SystemClock.sleep(350)
        val bitmap = requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val folder = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }

    @Test fun staleOrRejectedProposalCreatesNoAssets() {
        prepare()
        val page = vm().state.value.current!!.pages.single()
        compose.runOnIdle {
            vm().selectDiagram(page.id)
            vm().updateSource("Changed while reviewing")
            vm().acceptProposal()
        }
        assertTrue(vm().state.value.error.orEmpty().contains("note changed"))
        assertTrue(vm().state.value.current!!.diagrams.isEmpty())
        assertTrue(DiagramFiles(compose.activity).directory(noteId!!).listFiles().isNullOrEmpty())
        compose.runOnIdle { vm().dismissError(); vm().rejectProposal() }
        assertNull(vm().state.value.proposal)
        assertEquals("Changed while reviewing", vm().state.value.current!!.source)
    }
}
