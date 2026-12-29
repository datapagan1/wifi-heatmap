package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SurveySnackbarTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Suppress("DEPRECATION")
    private fun measureDuringFeedback() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle {
            shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
            installUnidentifiedTestWifi(app)
        }
        disableTestArCoreService(ui.activity.application)
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Walk & Scan").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.onNodeWithText("Continue to camera").performClick()
        ui.runOnIdle {
            val request = requireNotNull(shadowOf(ui.activity).lastRequestedPermission)
            assertTrue(request.requestedPermissions.contains(Manifest.permission.CAMERA))
            ui.activity.onRequestPermissionsResult(
                request.requestCode,
                request.requestedPermissions,
                IntArray(request.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
            )
        }
        val feedback = "Camera access is needed for AR. Tap the map to survey manually."
        ui.waitUntil(5000) { ui.onAllNodesWithText(feedback).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        val measure = ui.onNodeWithText("Measure").performScrollTo()
        measure.assertIsDisplayed()
        // The snackbar must still be visible when the actual touch is delivered.
        ui.onNodeWithText(feedback).assertIsDisplayed()
        measure.performTouchInput { click(center) }
        ui.waitUntil(5000) {
            vm.writes.value.isEmpty() &&
                vm.floors.value?.singleOrNull()?.surveys?.single()?.samples?.size == 1
        }
        assertEquals(-60, vm.floors.value!!.single().surveys.single().samples.single().rssi)
        assertStablePlanAfterFeedback()
    }

    private fun assertStablePlanAfterFeedback() {
        // The usual ping-unavailable message can appear after every manual measurement.
        val feedback = "Signal saved. Ping unavailable. Check router and local access."
        ui.waitUntil(5000) { ui.onAllNodesWithText(feedback).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(feedback).assertIsDisplayed()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        val before = canvas.fetchSemanticsNode().boundsInRoot
        ui.mainClock.advanceTimeBy(15000)
        ui.waitForIdle()
        ui.onNodeWithText(feedback).assertDoesNotExist()
        assertEquals(before, canvas.fetchSemanticsNode().boundsInRoot)
    }

    @Test fun cameraDenialFeedbackDoesNotBlockMeasure() = measureDuringFeedback()

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    fun cameraDenialFeedbackDoesNotBlockMeasureOnSmallScreen() = measureDuringFeedback()
}
