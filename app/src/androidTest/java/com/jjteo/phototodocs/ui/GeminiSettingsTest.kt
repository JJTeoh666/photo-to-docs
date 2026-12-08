package com.jjteo.phototodocs.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.ai.AiProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class GeminiSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private fun vm() = ViewModelProvider(compose.activity)[AppViewModel::class.java]
    private lateinit var original: AiProvider
    private var ownNote: String? = null
    @Before fun setup() {
        compose.waitUntil(15_000) { !vm().state.value.loading }
        original = vm().state.value.aiProvider
    }
    @After fun restore() {
        compose.runOnIdle { vm().cancelGemini(); vm().setAiProvider(original); ownNote?.let(vm()::deleteDocument) }
    }

    @Test fun choosingGeminiShowsAMaskedKeyFieldInPlaceOfChatGptAndPersists() {
        assumeFalse("Do not change a key the user saved", vm().state.value.gemini.hasKey)
        compose.runOnIdle { vm().setAiProvider(AiProvider.LOCAL); vm().closeDocument() }
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithTag("provider-gemini").performScrollTo().performClick().assertIsSelected()
        assertEquals(AiProvider.GEMINI, vm().state.value.aiProvider)
        compose.onNodeWithTag("provider-privacy").performScrollTo().assertTextContains("document text to Google", substring = true)
        compose.onAllNodesWithTag("chatgpt-sign-in").assertCountEquals(0)
        compose.onNodeWithTag("gemini-save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("gemini-key").performScrollTo().performTextInput("short")
        compose.onNodeWithTag("gemini-key").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        // A malformed paste is refused on the phone: nothing is sent or saved.
        compose.onNodeWithTag("gemini-save").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { vm().state.value.gemini.status.startsWith("That does not look like a Gemini API key") }
        assertFalse(vm().state.value.gemini.hasKey)
        compose.onAllNodesWithTag("gemini-model").assertCountEquals(0)
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("provider-gemini").performScrollTo().assertIsSelected()
    }

    @Test fun withoutAKeyAiRequestsAskForSetupAndLeaveTheNoteUnchanged() {
        assumeFalse(vm().state.value.gemini.ready)
        val source = "Keep this note and ${'$'}x^2${'$'} unchanged."
        compose.runOnIdle {
            vm().setAiProvider(AiProvider.GEMINI); vm().createDocument()
            ownNote = vm().state.value.current!!.id
            vm().updateSource(source)
        }
        compose.onNodeWithTag("ai-edit").performClick()
        compose.onNodeWithText("Gemini · submitted photos and text are sent to Google").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { vm().requestEdit("Improve writing") }
        compose.onNodeWithText("Add a Gemini API key and choose a model in Settings first.").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        assertEquals(source, vm().state.value.current!!.source)
    }
}
