package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ModelViewerUiDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test(timeout = 90_000)
    fun readOnlyViewerOpensOrbitsAndClosesWithoutCameraPermission() {
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val floor = fixture()
        ui.waitUntil(15000) { vm.floors.value != null }
        val prefs = Prefs()
        ui.runOnIdle {
            vm.settings(prefs)
            vm.save(floor)
        }
        ui.waitUntil(15000) {
            vm.prefs.value == prefs &&
                vm.writes.value.isEmpty() &&
                vm.floors.value!!.any { it.id == floor.id }
        }
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Details").performClick()
        ui.onNodeWithText("View 3D model").performScrollTo().performClick()
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("Confirmed walls:", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Openings: 1", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Raise").performScrollTo().performClick()
        ui.onNodeWithText("Openings: 1", substring = true).assertExists()
        ui.onNodeWithText("Assumed height: 2.75", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Rotate right").performScrollTo().performClick()
        ui.onNodeWithText("Zoom in").performScrollTo().performClick()
        ui.onNodeWithText("Fit model").performScrollTo().performClick()
        ui.onNodeWithText("3D rendering unavailable on this device.").assertDoesNotExist()
        ui.onNodeWithText("Close 3D model").performClick()
        ui.onNodeWithText("View 3D model").performScrollTo().assertIsDisplayed()
        assertEquals(floor, vm.floors.value!!.single { it.id == floor.id })
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            ui.activity.checkSelfPermission(Manifest.permission.CAMERA),
        )
    }

    private fun fixture(): Floor {
        val walls =
            (room(Pt(0f, 0f), Pt(4f, 4f)) + room(Pt(4f, 0f), Pt(8f, 4f))).insertDoor(Pt(4f, 2f))
        return Floor(
            "3D fixture",
            "Model ${UUID.randomUUID().toString().take(8)}",
            width = 8f,
            height = 4f,
            walls = walls,
            surveys = listOf(Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))),
        )
    }
}
