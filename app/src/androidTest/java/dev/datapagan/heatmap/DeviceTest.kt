package dev.datapagan.heatmap

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test

class DeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun manualSurveyWorksWithoutCameraPermission() {
        ui.waitUntil(30000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Draw").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.waitUntil(30000) {
            ui.onAllNodesWithText("Room").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Room").assertIsSelected()
        ui.onNodeWithText("Survey").performClick()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        ui.onNodeWithText("Measure").performScrollTo().assertIsDisplayed()
    }
}
