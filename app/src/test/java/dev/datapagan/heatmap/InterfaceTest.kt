package dev.datapagan.heatmap

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
class InterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun oledBackgroundIsBlack() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("OLED Black").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodes(hasText("OLED Black") and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Back").performClick()
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        org.junit.Assert.assertEquals(
            android.graphics.Color.BLACK,
            image.getPixel(image.width / 2, image.height - 4),
        )
    }

    @Test
    fun drawAndReopen() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Draw").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.onNodeWithText("Room").assertIsSelected()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        canvas.performTouchInput { click(percentOffset(.25f, .35f)) }
        canvas.performTouchInput { click(percentOffset(.75f, .65f)) }
        ui.onNodeWithText("Undo").assertIsEnabled().performClick()
        ui.onNodeWithText("Redo").assertIsEnabled().performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Floor 1").performScrollTo().performClick()
        ui.onNodeWithText("Survey").assertIsSelected()
    }
}
