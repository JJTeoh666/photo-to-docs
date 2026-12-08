package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.MainActivity
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LastPageNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private var noteId: String? = null
    private var fixture: File? = null
    private fun vm() = ViewModelProvider(compose.activity)[AppViewModel::class.java]

    private fun createNote() {
        compose.waitUntil(15_000) { !vm().state.value.loading }
        compose.runOnIdle {
            vm().createDocument()
            noteId = vm().state.value.current!!.id
            vm().renameDocument("Last page navigation fixture")
        }
    }

    @After fun cleanup() {
        noteId?.let { id ->
            compose.runOnIdle { vm().cancelTask(); vm().rejectProposal(); vm().dismissError(); vm().deleteDocument(id) }
            compose.waitUntil(15_000) { vm().state.value.documents.none { it.id == id } }
        }
        fixture?.delete()
    }

    @Test fun emptyTabsHaveNoLastPageButton() {
        createNote()
        compose.onNodeWithText("Photos").performClick()
        compose.onNodeWithText("Add your first photo").assertIsDisplayed()
        compose.onNodeWithTag("photos-last-page").assertDoesNotExist()
        compose.onNodeWithText("Diagrams").performClick()
        compose.onNodeWithText("No diagrams yet. Open Photos to add one.").assertIsDisplayed()
        compose.onNodeWithTag("diagrams-last-page").assertDoesNotExist()
    }

    @Test fun jumpsToLastPhotoAndDiagramAndKeepsBothTabPositions() {
        createNote()
        val file = File(compose.activity.cacheDir, "last-page-${UUID.randomUUID()}.png").also { fixture = it }
        val image = Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.LTGRAY)
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        repeat(5) { number ->
            compose.runOnIdle { vm().importPhoto(Uri.fromFile(file)) }
            compose.waitUntil(15_000) { !vm().state.value.busy && vm().state.value.current!!.pages.size == number + 1 }
            assertNull(vm().state.value.error)
        }
        val page = vm().state.value.current!!.pages.first()
        repeat(3) { number ->
            compose.runOnIdle {
                vm().selectDiagram(page.id)
                val candidate = vm().state.value.proposal!!.diagrams.single()
                vm().updateCandidate(candidate.copy(caption = "Navigation diagram ${number + 1}"))
                vm().acceptProposal()
            }
            compose.waitUntil(15_000) { !vm().state.value.busy && vm().state.value.current!!.diagrams.size == number + 1 }
            assertNull(vm().state.value.error)
        }
        compose.onNodeWithText("Photos").performClick()
        compose.onNodeWithTag("photos-last-page").assertContentDescriptionEquals("Go to last page").assertIsDisplayed()
        screenshot("photos-last-page-button.png")
        compose.onNodeWithTag("photos-last-page").performClick()
        compose.onNodeWithText("Page 5").assertIsDisplayed()
        compose.onNodeWithTag("photos-last-page").assertDoesNotExist()

        compose.onNodeWithText("Diagrams").performClick()
        compose.onNodeWithTag("diagrams-last-page").assertContentDescriptionEquals("Go to last diagram").assertIsDisplayed()
        screenshot("diagrams-last-page-button.png")
        compose.onNodeWithTag("diagrams-last-page").performClick()
        compose.onNodeWithText("Navigation diagram 3").assertIsDisplayed()
        compose.onNodeWithTag("diagrams-last-page").assertDoesNotExist()

        compose.onNodeWithText("Photos").performClick()
        compose.onNodeWithText("Page 5").assertIsDisplayed()
        compose.onNodeWithTag("photos-last-page").assertDoesNotExist()
        compose.onNodeWithText("Diagrams").performClick()
        compose.onNodeWithText("Navigation diagram 3").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.waitUntil(15_000) { !vm().state.value.loading && vm().state.value.current?.id == noteId }
        compose.onNodeWithText("Navigation diagram 3").assertIsDisplayed()
        compose.onNodeWithText("Photos").performClick()
        compose.onNodeWithText("Page 5").assertIsDisplayed()
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val image = requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val directory = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            File(directory, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { image.recycle() }
    }
}
