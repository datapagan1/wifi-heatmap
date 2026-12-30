package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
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
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import dev.datapagan.heatmap.network.Diagnostics
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ManualSurveyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun shown(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(text).assertIsDisplayed()
    }

    private fun openManualAfterDeniedCamera() {
        val app = ui.activity.application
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
        shown("Camera access is needed for AR. Tap the map to survey manually.")
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.CAMERA),
        )
    }

    @Test
    fun cameraPrivacyNoticeCanBeDeclinedBeforePermissionRequest() {
        shown("New survey")
        val app = ui.activity.application
        disableTestArCoreService(app)
        ui.runOnIdle { shadowOf(app).denyPermissions(Manifest.permission.CAMERA) }
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Walk & Scan").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        shown("Camera mapping privacy")
        for (link in
            listOf("Google Play Services for AR", "Google Privacy Policy", "ARCore terms")) {
            ui.onNodeWithText(link).performScrollTo().assertIsDisplayed()
        }
        ui.runOnIdle { assertNull(shadowOf(ui.activity).lastRequestedPermission) }
        ui.onNodeWithText("Use manual").performClick()
        shown("Survey")
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.CAMERA),
        )
        ui.runOnIdle { assertNull(shadowOf(ui.activity).lastRequestedPermission) }
    }

    private fun assertDurable(measured: Floor) {
        val app = ui.activity.application
        // A fresh Maps instance loads from Room, not the retained or optimistic UI snapshot.
        val reopened = Maps(app)
        ui.waitUntil(5000) { reopened.floors.value != null }
        assertEquals(measured, reopened.floors.value!!.single())
        val db = Room.databaseBuilder(app, MapsDb::class.java, "homes.db").build()
        try {
            val saved = runBlocking {
                decodeFloor(db.plans().all().filter { it.floorId == measured.id })
            }
            assertEquals(measured, saved)
        } finally {
            db.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun assertDisconnectedMeasurement() {
        val app = ui.activity.application
        ui.runOnIdle {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            shadowOf(cm).setActiveNetworkInfo(null)
            assertNull(cm.activeNetwork)
            val failure = runCatching { Diagnostics(app).read(Pt(0f, 0f)) }.exceptionOrNull()
            assertEquals("Connect to Wi-Fi before measuring.", failure?.message)
        }
        ui.onNodeWithText("Measure").performScrollTo().performClick()
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("Connect to Wi-Fi before measuring.")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Connect to Wi-Fi before measuring.")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Suppress("DEPRECATION")
    @Test
    fun cameraDenialThenWifiRetryProducesDurableManualSignalSurvey() {
        shown("New survey")
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle {
            shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
            val cm = app.getSystemService(ConnectivityManager::class.java)
            shadowOf(cm).setActiveNetworkInfo(null)
        }
        openManualAfterDeniedCamera()
        // The camera-denied snackbar overlaps the controls; wait for its dismissal.
        ui.mainClock.advanceTimeBy(15000)
        ui.waitForIdle()
        ui.onNodeWithText("Edit").performClick()
        ui.onNodeWithText("Room").assertIsSelected()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        canvas.performTouchInput { click(center * .5f) }
        canvas.performTouchInput { click(center * 1.5f) }
        ui.waitUntil(5000) { vm.floors.value?.singleOrNull()?.walls?.size == 4 }
        val floor = requireNotNull(vm.floors.value?.singleOrNull())
        ui.onNodeWithText("Survey").performClick()
        canvas.performTouchInput { click(center) }
        assertDisconnectedMeasurement()
        assertTrue(vm.floors.value!!.single().surveys.single().samples.isEmpty())
        assertEquals(floor.walls, vm.floors.value!!.single().walls)

        ui.runOnIdle { installUnidentifiedTestWifi(app) }
        // A failed measurement must leave the point selected, so the user can retry it.
        ui.onNodeWithText("Measure").performScrollTo().performClick()
        ui.waitUntil(5000) {
            vm.writes.value.isEmpty() &&
                vm.floors.value?.singleOrNull()?.surveys?.single()?.samples?.size == 1
        }
        val measured = vm.floors.value!!.single()
        assertEquals(floor.id, measured.id)
        assertEquals(floor.walls, measured.walls)
        assertEquals(-60, measured.surveys.single().samples.single().rssi)
        assertTrue(measured.surveys.single().networkNotVerified)

        assertDurable(measured)
        // A bad reading can be removed straight after it is taken.
        ui.onNodeWithText("Remove reading").performScrollTo().assertIsDisplayed()

        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Layers").performClick()
        ui.onNodeWithText("Signal").assertIsSelected()
        ui.onNodeWithContentDescription("Floor plan, 1 readings.", substring = true)
            .assertIsDisplayed()
        ui.onNodeWithText("-90 dBm").assertIsDisplayed()
        ui.onNodeWithText("Details").performClick()
        ui.onNodeWithText("Signal · -60.0 dBm average").performScrollTo().assertIsDisplayed()
    }
}
