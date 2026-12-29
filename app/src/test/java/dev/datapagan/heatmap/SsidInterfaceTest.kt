package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowWifiInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SsidInterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Suppress("DEPRECATION")
    @Test
    fun manualMeasurementWithoutLocationPermissionShowsUnverifiedNetwork() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val floor = Floor("Home", "Network test floor")
        ui.runOnIdle {
            shadowOf(app)
                .denyPermissions(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val netInfo =
                ShadowNetworkInfo.newInstance(
                    NetworkInfo.DetailedState.CONNECTED,
                    ConnectivityManager.TYPE_WIFI,
                    0,
                    true,
                    NetworkInfo.State.CONNECTED,
                )
            val shadowCm = shadowOf(cm)
            shadowCm.setActiveNetworkInfo(netInfo)
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            val network = requireNotNull(cm.activeNetwork)
            shadowCm.setNetworkCapabilities(network, caps)
            // No default gateway: the default optional ping returns without network traffic.
            shadowCm.setLinkProperties(network, LinkProperties())
            val wifi = app.getSystemService(WifiManager::class.java)
            val info = ShadowWifiInfo.newInstance()
            shadowOf(info).setRssi(-60)
            shadowOf(info).setFrequency(5180)
            shadowOf(wifi).setConnectionInfo(info)
            assertNull(knownSsid(info.ssid))
            val fixture = Diagnostics(app).read(Pt(0f, 0f))
            assertEquals(-60, fixture.sample.rssi)
            assertNull(fixture.ssid)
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
}
