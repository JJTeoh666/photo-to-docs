package com.jjteo.phototodocs.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NavigationDockTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lightGradientLeavesSideGapsVisibleAndTouchable() {
        var underneath = 0
        var searches = 0
        compose.setContent {
            PhotoToDocsTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize().background(Color.Magenta).clickable { underneath++ }.testTag("behind-dock")) {
                    NavigationDock(false, false, {}, {}, { searches++ }, {}, {}, modifier = Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        val root = compose.onNodeWithTag("behind-dock")
        val rootBounds = root.fetchSemanticsNode().boundsInRoot
        val dock = compose.onNodeWithTag("navigation-dock", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val clearPoint = Offset(2f, dock.center.y - rootBounds.top)
        val pixels = root.captureToImage().toPixelMap()
        assertEquals(Color.Magenta, pixels[clearPoint.x.toInt(), clearPoint.y.toInt()])
        root.performTouchInput { click(clearPoint) }
        compose.runOnIdle { assertEquals(1, underneath) }
        compose.onNodeWithTag("search-shortcut", useUnmergedTree = true).performClick()
        compose.runOnIdle { assertEquals(1, searches); assertEquals(1, underneath) }

        val bar = compose.onNodeWithTag("navigation-dock", useUnmergedTree = true).captureToImage().toPixelMap()
        val left = bar[(bar.width * .25f).toInt(), (bar.height * .08f).toInt()]
        val right = bar[(bar.width * .75f).toInt(), (bar.height * .08f).toInt()]
        assertTrue("Light dock should shift from blue toward teal", left.blue > right.blue && left.green < right.green)
    }

    @Test fun darkDockKeepsSlateAndSelectedTabSemantics() {
        compose.setContent {
            PhotoToDocsTheme(darkTheme = true) {
                NavigationDock(true, true, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithTag("notes-tab").assertIsSelected()
        compose.onNodeWithTag("home-tab").assertIsNotSelected()
        val pixels = compose.onNodeWithTag("navigation-dock", useUnmergedTree = true).captureToImage().toPixelMap()
        assertEquals(Color(0xFF141C27), pixels[(pixels.width * .25f).toInt(), (pixels.height * .08f).toInt()])
    }
}
