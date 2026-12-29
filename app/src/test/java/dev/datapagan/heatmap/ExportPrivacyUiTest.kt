package dev.datapagan.heatmap

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val BSSID = "aa:bb:cc:dd:ee:ff"
private const val TARGET = "private.example"
private const val SSID = "Private network"
private const val REDACTED = "CSV files omit access point IDs and test destinations."
private const val WARNING = "CSV files will include access point IDs and test destinations."

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExportPrivacyUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun await(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openDetails(): Maps {
        await("New survey")
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val survey =
            Survey(
                ssid = SSID,
                samples = listOf(Sample(Pt(1f, 2f), rssi = -65, bssid = BSSID, target = TARGET)),
            )
        val floor = Floor("Export fixture", "Ground", surveys = listOf(survey))
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Details").performClick()
        return vm
    }

    private class Sink : ByteArrayOutputStream() {
        val closed = CountDownLatch(1)

        override fun close() {
            closed.countDown()
        }
    }

    private fun deliver(label: String, uri: Uri, result: Int, expectedName: String): Sink {
        val sink = Sink()
        shadowOf(ui.activity.contentResolver).registerOutputStream(uri, sink)
        ui.onNodeWithText(label).performScrollTo().performClick()
        ui.runOnIdle {
            val activity = shadowOf(ui.activity)
            val request = activity.nextStartedActivityForResult.intent
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.action)
            assertEquals(expectedName, request.getStringExtra(Intent.EXTRA_TITLE))
            activity.receiveResult(request, result, Intent().setData(uri))
        }
        return sink
    }

    @Test
    fun csvDisclosesIdentifiersBeforeExportAndOmitsThemByDefault() {
        val vm = openDetails()
        assertFalse(vm.prefs.value.identifiers)
        ui.onNodeWithText(WARNING, substring = true).assertDoesNotExist()
        ui.onNodeWithText(REDACTED, substring = true).performScrollTo().assertIsDisplayed()

        val redacted =
            deliver(
                "CSV",
                Uri.parse("content://test/redacted"),
                Activity.RESULT_OK,
                "survey-CSV.csv",
            )
        assertTrue(redacted.closed.await(10, TimeUnit.SECONDS))
        await("CSV export saved.")
        val plain = redacted.toString(Charsets.UTF_8.name())
        assertFalse("bssid" in plain)
        assertFalse("target" in plain)
        assertFalse(BSSID in plain)
        assertFalse(TARGET in plain)
        assertFalse(SSID in plain)
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("CSV export saved.").fetchSemanticsNodes().isEmpty()
        }

        ui.runOnIdle { vm.settings(vm.prefs.value.copy(identifiers = true)) }
        ui.waitUntil(5000) { vm.prefs.value.identifiers }
        ui.onNodeWithText(WARNING, substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(REDACTED, substring = true).assertDoesNotExist()
        val identified =
            deliver(
                "CSV",
                Uri.parse("content://test/identified"),
                Activity.RESULT_OK,
                "survey-CSV.csv",
            )
        assertTrue(identified.closed.await(10, TimeUnit.SECONDS))
        await("CSV export saved.")
        val included = identified.toString(Charsets.UTF_8.name())
        assertTrue(",bssid,target," in included)
        assertTrue(BSSID in included)
        assertTrue(TARGET in included)
        assertFalse(SSID in included)
    }

    @Test
    fun cancelledDocumentPickerDoesNotExportOrReportSuccess() {
        openDetails()
        // Even a result intent containing a URI must be ignored when the picker was cancelled.
        val cancelled =
            deliver(
                "CSV",
                Uri.parse("content://test/cancelled"),
                Activity.RESULT_CANCELED,
                "survey-CSV.csv",
            )
        ui.waitForIdle()
        ui.onNodeWithText("CSV export saved.").assertDoesNotExist()
        ui.onNodeWithText("Could not save the CSV export.", substring = true).assertDoesNotExist()

        // Drive a subsequent successful export through the same picker. It must not reuse
        // the cancelled request's format or write to the cancelled document.
        val next =
            deliver(
                "Wi-Fi PLY",
                Uri.parse("content://test/next"),
                Activity.RESULT_OK,
                "survey-Wi-Fi.ply",
            )
        assertTrue(next.closed.await(10, TimeUnit.SECONDS))
        await("Wi-Fi PLY export saved.")
        assertTrue(next.toString(Charsets.UTF_8.name()).startsWith("ply\n"))
        assertEquals(0, cancelled.size())
        assertEquals(1L, cancelled.closed.count)
    }
}
