package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun manualSurveyWorksWithoutCameraPermission() {
        ui.waitUntil(30000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            ui.activity.checkSelfPermission(Manifest.permission.CAMERA),
        )
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Draw").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.waitUntil(30000) {
            ui.onAllNodesWithText("Room").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Room").assertIsSelected()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        canvas.performTouchInput { click(center * .5f) }
        ui.onNodeWithText("First point set.", substring = true).assertExists()
        canvas.performTouchInput { click(center * 1.5f) }
        ui.onNodeWithText("Undo").performScrollTo().assertIsEnabled()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Floor 1").performScrollTo().performClick()
        ui.onNodeWithText("Survey").assertIsSelected()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        ui.onNodeWithText("Measure").performScrollTo().assertIsDisplayed()
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            ui.activity.checkSelfPermission(Manifest.permission.CAMERA),
        )
    }
}
