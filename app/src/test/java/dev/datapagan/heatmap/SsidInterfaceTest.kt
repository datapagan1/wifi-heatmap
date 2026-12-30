package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SsidInterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun manualMeasurementWithoutLocationPermissionShowsUnverifiedNetwork() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val floor = Floor("Home", "Network test floor")
        ui.runOnIdle {
            installUnidentifiedTestWifi(app)
            vm.save(floor)
        }
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION),
        )
        ui.onNodeWithText("Network test floor").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        ui.onNodeWithText("Measure").performScrollTo().performClick()
        ui.waitUntil(5000) {
            vm.floors.value?.firstOrNull { it.id == floor.id }?.surveys?.single()?.samples?.size ==
                1
        }
        val survey = vm.floors.value!!.first { it.id == floor.id }.surveys.single()
        assertEquals(-60, survey.samples.single().rssi)
        assertNull(survey.ssid)
        assertTrue(survey.networkNotVerified)
        ui.onNodeWithText("Wi-Fi · network not verified").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun manualMeasurementRefusesAnotherNetworkAndResumesOnTheSurveysOwn() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val survey = Survey(ssid = "\"Home\"", samples = listOf(Sample(Pt(1f, 1f), rssi = -50)))
        val floor = Floor("Home", "Bound floor", surveys = listOf(survey))
        fun saved() = vm.floors.value!!.first { it.id == floor.id }.surveys.single()
        fun connect(name: String) {
            @Suppress("DEPRECATION")
            shadowOf(app.getSystemService(WifiManager::class.java).connectionInfo).setSSID(name)
        }
        ui.runOnIdle {
            installUnidentifiedTestWifi(app)
            connect("Guest")
            vm.save(floor)
        }
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Bound floor").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Bound floor").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        ui.onNodeWithText("Measure").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("Different Wi-Fi network.", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(survey, saved())

        ui.runOnIdle { connect("Home") }
        ui.onNodeWithText("Measure").performScrollTo().performClick()
        ui.waitUntil(5000) { saved().samples.size == 2 }
        assertEquals(survey.ssid, saved().ssid)
        assertFalse(saved().networkNotVerified)
    }
}
