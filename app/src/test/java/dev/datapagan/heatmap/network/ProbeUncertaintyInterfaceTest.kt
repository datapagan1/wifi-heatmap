package dev.datapagan.heatmap.network

import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.PingOutcome
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.installUnidentifiedTestWifi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
class ProbeUncertaintyInterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Suppress("DEPRECATION")
    @Test
    fun redactionRoamingAndDisconnectHaveDistinctOutcomesWithoutSavingIds() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { installUnidentifiedTestWifi(app) }
        val diag = Diagnostics(app)
        val prefs = Prefs(identifiers = false)
        val hidden = diag.read(Pt(1f, 1f))
        assertEquals(false, hidden.sample.apIdentityAvailable)
        val unavailable = runBlocking {
            diag.ping(hidden, prefs)
        }
            .withIdentifiers(false)
            .copy(rssiUnchangedMs = 5_000L)
        assertEquals(PingOutcome.Unavailable, unavailable.pingOutcome)
        assertNull(unavailable.loss)
        assertNull(runBlocking { diag.ping(hidden, prefs.copy(probe = false)) }.pingOutcome)

        val wifi = app.getSystemService(WifiManager::class.java)
        ui.runOnIdle { shadowOf(wifi.connectionInfo).setBSSID("01:23:45:67:89:ab") }
        val beforeRoam = diag.read(Pt(2f, 2f))
        assertEquals(true, beforeRoam.sample.apIdentityAvailable)
        ui.runOnIdle { shadowOf(wifi.connectionInfo).setBSSID("01:23:45:67:89:cd") }
        val roamed = runBlocking { diag.ping(beforeRoam, prefs) }.withIdentifiers(false)
        assertEquals(PingOutcome.ConnectionChanged, roamed.pingOutcome)
        assertNull(roamed.bssid)
        assertNull(roamed.ping)
        assertNull(roamed.loss)

        val beforeDisconnect = diag.read(Pt(3f, 3f))
        ui.runOnIdle {
            shadowOf(app.getSystemService(ConnectivityManager::class.java))
                .setActiveNetworkInfo(null)
        }
        val disconnected = runBlocking { diag.ping(beforeDisconnect, prefs) }.withIdentifiers(false)
        assertEquals(PingOutcome.ConnectionChanged, disconnected.pingOutcome)
        assertNull(disconnected.bssid)
        val floor =
            Floor(
                "Home",
                "Uncertainty floor",
                surveys = listOf(Survey(samples = listOf(unavailable, roamed))),
            )
        ui.runOnIdle { vm.save(floor) }
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Details").performClick()
        assertUncertaintyDetails()
    }

    private fun assertUncertaintyDetails() {
        ui.onNodeWithText("Access point ID unavailable: 1. AP continuity is unverified.")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("AP continuity unverified", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("RSSI possibly stale", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Ping unavailable", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Ping discarded: Wi-Fi connection changed", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }
}
