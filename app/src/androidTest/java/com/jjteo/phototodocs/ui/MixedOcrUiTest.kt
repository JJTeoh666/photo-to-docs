package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.jjteo.phototodocs.ai.FormulaRegion
import com.jjteo.phototodocs.ai.MixedOcrDraft
import com.jjteo.phototodocs.ai.OcrPackStatus
import com.jjteo.phototodocs.ai.OfflineOcrStatus
import com.jjteo.phototodocs.ai.MixedTextLine
import com.jjteo.phototodocs.ai.OcrRect
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MixedOcrUiTest {
    @get:Rule val compose = createComposeRule()
    private val ownedFiles = mutableListOf<File>()
    private val fixture by lazy {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "mixed-ocr-ui-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(700, 1000, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 30f }
            canvas.drawText("Lecture notes", 70f, 100f, paint)
            paint.textSize = 24f
            canvas.drawText("Given", 70f, 335f, paint)
            canvas.drawText("x = 2", 190f, 335f, paint)
            canvas.drawText("find speed.", 440f, 335f, paint)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
        ownedFiles += file
        file.absolutePath
    }
    @After fun cleanup() { ownedFiles.forEach { it.delete() } }

    private fun draft(latex: String? = null) = MixedOcrDraft("page", fixture, 700, 1000,
        formulas = listOf(FormulaRegion("equation", OcrRect(.25f, .3f, .6f, .36f),
            inline = true, latex = latex, error = if (latex == null) "Check this equation." else null)),
        textLines = listOf(MixedTextLine(bounds = OcrRect(.1f, .05f, .9f, .1f), text = "Lecture notes"),
            MixedTextLine(bounds = OcrRect(.1f, .3f, .23f, .36f), text = "Given"),
            MixedTextLine(bounds = OcrRect(.62f, .3f, .95f, .36f), text = "find speed.")))

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrument = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrument.uiAutomation.takeScreenshot() ?: return
        try {
            val folder = File(instrument.targetContext.getExternalFilesDir(null), "verification").apply { mkdirs() }
            File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }

    @Test fun lightReviewRequiresResolvedEquationsAndSupportsImageFallback() {
        var current by mutableStateOf(draft())
        var text by mutableStateOf(current.markdown())
        var accepts = 0
        compose.setContent {
            PhotoToDocsTheme(darkTheme = false) {
                MixedOcrReview(current, text, false, false,
                    onFormulaChange = { formula ->
                        current = current.copy(formulas = listOf(formula))
                        text = current.markdown()
                    }, onAddFormula = {}, onRemoveFormula = {}, onRetry = {}, onTextChange = { text = it },
                    onAccept = { accepts++ }, onReject = {}, onCancel = {})
            }
        }
        compose.onNodeWithText("Review transcription").assertIsDisplayed()
        screenshot("mixed-review-light.png")
        compose.onNodeWithTag("mixed-accept").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-latex").performScrollTo().performTextReplacement("x=2")
        compose.onNodeWithTag("mixed-accept").assertIsEnabled()
        compose.onNodeWithTag("mixed-keep-image").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("mixed-latex").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-inline").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-accept").performClick()
        compose.runOnIdle { assertEquals(1, accepts) }
    }

    @Test fun darkReviewProtectsManualTranscriptionBeforeRemovingRegion() {
        val current = draft("x=2")
        var removals = 0
        compose.setContent {
            PhotoToDocsTheme(darkTheme = true) {
                MixedOcrReview(current, "My edited transcription", false, false,
                    onFormulaChange = {}, onAddFormula = {}, onRemoveFormula = { removals++ }, onRetry = {},
                    onTextChange = {}, onAccept = {}, onReject = {}, onCancel = {})
            }
        }
        compose.onNodeWithText("Review transcription").assertIsDisplayed()
        screenshot("mixed-review-dark.png")
        compose.onNodeWithTag("mixed-remove-formula").performScrollTo().performClick()
        compose.onNodeWithText("Replace your transcription edits?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, removals) }
        compose.onNodeWithText("Keep edits").performClick()
        compose.onNodeWithTag("mixed-remove-formula").performScrollTo().performClick()
        compose.onNodeWithTag("mixed-confirm-rebuild").performClick()
        compose.runOnIdle { assertEquals(1, removals) }
    }

    @Test fun busyReviewAllowsCancelAndBlocksAcceptanceOrChanges() {
        val current = draft("x=2")
        var cancellations = 0
        compose.setContent {
            PhotoToDocsTheme(darkTheme = true) {
                MixedOcrReview(current, current.markdown(), true, true,
                    onFormulaChange = {}, onAddFormula = {}, onRemoveFormula = {}, onRetry = {},
                    onTextChange = {}, onAccept = {}, onReject = {}, onCancel = { cancellations++ })
            }
        }
        compose.onNodeWithTag("mixed-accept").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-reject").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-transcription").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-retry").assertIsNotEnabled()
        compose.onNodeWithTag("mixed-ocr-cancel").performClick()
        compose.runOnIdle { assertEquals(1, cancellations) }
    }

    @Test fun tidyUsesTheLocalModelOnlyWhenReadyAndCanBeUndone() {
        val current = draft("x=2")
        var ready by mutableStateOf(false)
        var text by mutableStateOf(current.markdown())
        var before by mutableStateOf<String?>(null)
        var notice by mutableStateOf<String?>(null)
        var tidies = 0
        compose.setContent {
            PhotoToDocsTheme(darkTheme = false) {
                MixedOcrReview(current, text, false, false,
                    onFormulaChange = {}, onAddFormula = {}, onRemoveFormula = {}, onRetry = {},
                    onTextChange = { text = it }, onAccept = {}, onReject = {}, onCancel = {},
                    tidyReady = ready, canUndoTidy = before != null, notice = notice,
                    onTidy = { tidies++; before = text; text = "# Lecture notes\n\nGiven \\(x=2\\) find speed."
                        notice = "Tidied 1 part. Equations and diagram references are unchanged; check the wording." },
                    onUndoTidy = { text = before!!; before = null; notice = null })
            }
        }
        compose.onNodeWithTag("mixed-tidy").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("To tidy this text with AI on this phone", substring = true).assertExists()
        compose.runOnIdle { ready = true }
        compose.onNodeWithTag("mixed-tidy").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, tidies) }
        compose.onNodeWithTag("mixed-tidy-notice").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("mixed-undo-tidy").performScrollTo()
        screenshot("mixed-review-tidy.png")
        compose.onNodeWithTag("mixed-undo-tidy").performClick()
        compose.runOnIdle { assertEquals(current.markdown(), text) }
        compose.onNodeWithTag("mixed-undo-tidy").assertDoesNotExist()
    }

    @Test fun uncertainLinesAreListedAndFiguresHaveNoLatexControls() {
        val base = draft("x=2")
        val current = base.copy(
            formulas = base.formulas + FormulaRegion("figure", OcrRect(.1f, .45f, .9f, .8f), keepAsImage = true, kind = "Figure"),
            textLines = base.textLines.mapIndexed { index, line -> if (index == 2) line.copy(text = "find spead.", confidence = .52f) else line })
        compose.setContent {
            PhotoToDocsTheme(darkTheme = false) {
                MixedOcrReview(current, current.markdown(), false, false,
                    onFormulaChange = {}, onAddFormula = {}, onRemoveFormula = {}, onRetry = {},
                    onTextChange = {}, onAccept = {}, onReject = {}, onCancel = {})
            }
        }
        compose.onNodeWithText("Uncertain text (1)").performScrollTo().assertIsDisplayed()
        val line = current.textLines[2]
        compose.onNodeWithTag("mixed-uncertain-${line.id}").performScrollTo().performClick()
        compose.onNodeWithTag("mixed-uncertain-selected").assertTextContains("find spead.", substring = true)
        compose.onNodeWithText("Figure 1").performScrollTo().performClick()
        compose.onNodeWithTag("mixed-latex").assertDoesNotExist()
        compose.onNodeWithTag("mixed-keep-image").assertDoesNotExist()
        compose.onNodeWithText("Remove figure box").assertExists()
        compose.onNodeWithTag("mixed-ocr-review").performTouchInput { swipeDown() }
        compose.onNodeWithText("Check the equation boxes first", substring = true).performScrollTo()
        screenshot("mixed-review-figure-uncertain.png")
        compose.runOnIdle { assertEquals(true, current.markdown().contains("![Figure](attachment:figure)")) }
    }

    @Test fun offlineOcrPackDownloadHasExplicitActionAndBusyGuard() {
        var busy by mutableStateOf(true)
        val downloads = mutableListOf<String>()
        val status = OfflineOcrStatus(core = OcrPackStatus("core", "Offline OCR", 199_962_689L),
            layout = OcrPackStatus("layout", "Page layout", 130_502_049L), ready = true)
        compose.setContent {
            PhotoToDocsTheme(darkTheme = false) {
                OfflineOcrCard(status, busy, { downloads += it }, {}, {}, {}, {})
            }
        }
        compose.onNodeWithTag("offline-ocr-download").assertIsNotEnabled()
        compose.onNodeWithTag("layout-enabled").assertIsNotEnabled()
        compose.runOnIdle { busy = false }
        compose.onNodeWithTag("offline-ocr-download").assertTextContains("200 MB", substring = true).performClick()
        compose.runOnIdle { assertEquals(listOf("core"), downloads) }
    }

    @Test fun setupQuestionShowsSizeAndWifiAndContinuesOnOk() {
        var confirmed = 0
        compose.setContent { PhotoToDocsTheme(darkTheme = false) { OcrSetupDialog(199_962_689L, 1, false, { confirmed++ }, {}) } }
        compose.onNodeWithText("200 MB", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("ocr-setup-wifi").assertIsDisplayed()
        compose.onNodeWithTag("ocr-setup-ok").performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }
}
