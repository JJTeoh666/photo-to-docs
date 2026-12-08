package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.MainActivity
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Real taps and native typing in a note much taller than the keyboard viewport. */
class EditorPositionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private var createdId: String? = null
    private fun vm() = ViewModelProvider(compose.activity)[AppViewModel::class.java]
    private val editor get() = compose.onNodeWithTag("document-source")
    private val source = (1..120).joinToString("\n") { "Line %03d: edit here.".format(it) }

    private fun openLongNote() {
        compose.waitUntil(15_000) { !vm().state.value.loading }
        compose.runOnIdle {
            vm().createDocument()
            createdId = vm().state.value.current!!.id
            vm().updateSource(source)
        }
        editor.assertTextEquals(source)
    }

    @After fun removeOwnNote() {
        compose.runOnIdle { createdId?.let(vm()::deleteDocument) }
    }

    private fun tapUpperPassage() {
        val density = compose.activity.resources.displayMetrics.density
        // Separate synthetic MotionEvent times as well as wall time: otherwise two intended
        // single taps can be interpreted as a double-tap selecting/replacing a word.
        editor.performTouchInput { advanceEventTime(600); click(Offset(65 * density, 65 * density)) }
        compose.waitUntil(10_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        compose.waitForIdle()
        SystemClock.sleep(400)
    }

    private fun selection() = editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

    @Test fun keyboardOpeningKeepsTappedPassageVisible() {
        openLongNote()
        tapUpperPassage()
        val first = selection().start
        assertTrue("Initial tap should select an early line: $first", first < 300)
        saveScreenshot("long-note-keyboard.png")
        tapUpperPassage()
        val second = selection().start
        assertTrue("The viewport jumped away from the tapped passage: $first -> $second", second < 300)
        val before = vm().state.value.current!!.source
        InstrumentationRegistry.getInstrumentation().sendStringSync("INSERT")
        try {
            compose.waitUntil(10_000) {
                vm().state.value.current?.source == before.replaceRange(second, second, "INSERT")
            }
        } catch (failure: Throwable) {
            println("Native insertion expected at $second; selection now ${selection()}; expected prefix ${before.replaceRange(second, second, "INSERT").take(180)}; actual prefix ${vm().state.value.current?.source?.take(180)}")
            saveScreenshot("long-note-input-failure.png")
            throw failure
        }
        saveScreenshot("long-note-typing.png")
        tapUpperPassage()
        assertTrue("Typing should not jump to the last lines", selection().start < 300)
    }

    @Test fun scrollingBackFromTheEndLetsMeTapAnEarlierPassage() {
        openLongNote()
        editor.performTextInputSelection(androidx.compose.ui.text.TextRange(source.length))
        tapUpperPassage()
        // Scroll back through a long note while its keyboard remains open.
        repeat(5) { editor.performTouchInput { swipeDown(durationMillis = 500) } }
        compose.waitForIdle()
        // Reopening the keyboard after scrolling is different from scrolling with it open.
        compose.runOnIdle {
            (compose.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
        }
        compose.waitUntil(10_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) != true
        }
        tapUpperPassage()
        val position = selection().start
        assertTrue("Swiping should expose an earlier passage: $position", position < source.length - 500)
        saveScreenshot("long-note-middle.png")
        val before = vm().state.value.current!!.source
        InstrumentationRegistry.getInstrumentation().sendStringSync("MIDDLE")
        compose.waitUntil(10_000) {
            vm().state.value.current?.source == before.replaceRange(position, position, "MIDDLE")
        }
        tapUpperPassage()
        assertTrue("Typing must keep this passage nearby", kotlin.math.abs(selection().start - position) < 300)
    }

    @Test fun previewRoundTripPreservesTheScrolledPassageAndAiSelection() {
        openLongNote()
        editor.performTextInputSelection(androidx.compose.ui.text.TextRange(source.length))
        tapUpperPassage()
        repeat(4) { editor.performTouchInput { swipeDown(durationMillis = 500) } }
        tapUpperPassage()
        val position = selection().start
        compose.onNodeWithText("Preview").performClick()
        compose.onNodeWithText("Edit").performClick()
        tapUpperPassage()
        assertTrue("Preview should not reset the editor viewport: $position -> ${selection().start}",
            kotlin.math.abs(selection().start - position) < 50)

        editor.performTextInputSelection(androidx.compose.ui.text.TextRange(position, position + 20))
        compose.onNodeWithTag("ai-edit").performClick()
        compose.onNodeWithText("Revise the selected text.").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue("AI dialog must keep the selection", selection().length == 20)
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        SystemClock.sleep(350)
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            val folder = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            File(folder, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }
}
