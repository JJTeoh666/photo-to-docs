package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.ai.ModelCatalog
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*

class QwenSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private fun vm() = ViewModelProvider(compose.activity)[AppViewModel::class.java]
    private lateinit var original: String
    @Before fun open() {
        compose.waitUntil(15_000) { !vm().state.value.loading }
        original = vm().state.value.model.selectedModelId
        compose.runOnIdle { vm().closeDocument() }
        compose.onNodeWithTag("settings-shortcut").performClick()
    }
    @After fun restore() { compose.runOnIdle { vm().selectLocalModel(original) }; compose.waitUntil(15_000) { vm().state.value.model.selectedModelId == original } }
    @Test fun localModelSelectorPersistsAndShowsMatchingSizeWithoutChangingProvider() {
        val provider = vm().state.value.aiProvider
        for (model in listOf(ModelCatalog.qwen2b, ModelCatalog.qwenSmall, ModelCatalog.gemma)) {
            compose.onNodeWithTag("local-model-${model.id}").performScrollTo().performClick()
            compose.waitUntil(15_000) { vm().state.value.model.selectedModelId == model.id && !vm().state.value.model.loading }
            compose.onNodeWithTag("local-model-${model.id}").assertIsSelected()
            assertEquals(model.size, vm().state.value.model.totalBytes)
        }
        compose.onNodeWithTag("local-model-${ModelCatalog.qwen2b.id}").performScrollTo().performClick()
        compose.waitUntil(15_000) { vm().state.value.model.selectedModelId == ModelCatalog.qwen2b.id }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("local-model-${ModelCatalog.qwen2b.id}").performScrollTo().assertIsSelected()
        compose.onNodeWithText("3.15 GB download. ARM64 phone. 12 GB+ RAM recommended.").performScrollTo().assertIsDisplayed()
        assertEquals(provider, vm().state.value.aiProvider)
        SystemClock.sleep(350)
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()!!
        try {
            val folder = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            File(folder, "qwen-settings.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { screenshot.recycle() }
    }
    @Test fun invalidModelChoiceShowsActionableErrorAndPreservesSelection() {
        compose.onNodeWithTag("local-model-${original}").performScrollTo().assertIsSelected()
        compose.onNodeWithText("Import a .litertlm model file").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { vm().selectLocalModel("invalid-id") }
        compose.onNodeWithText("Unknown local model.").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        assertEquals(original, vm().state.value.model.selectedModelId)
    }
}
