package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.csv
import dev.datapagan.heatmap.walkDraft
import java.io.StringWriter
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SurveyNetworkTest {
    private val home = "\"Home, \\ Wi-Fi\""
    private val reading =
        Sample(Pt(1f, 2f), rssi = -60, frequency = 5180, bssid = "01:23:45:67:89:ab")

    @Test
    fun bindsOneNameAndAllowsSameNameAcrossAccessPointsAndBands() {
        val first = Survey().bindSsid(home).copy(samples = listOf(reading))
        val next = reading.copy(frequency = 2412, bssid = "01:23:45:67:89:cd")
        val continued = first.bindSsid(home).copy(samples = first.samples + next)
        assertEquals(home, continued.ssid)
        assertEquals(first.id, continued.id)
        assertEquals(listOf(reading, next), continued.samples)
        assertFalse(continued.networkNotVerified)
        assertThrows(IllegalStateException::class.java) {
            continued.bindSsid("\"Guest\"")
        }
        assertThrows(IllegalStateException::class.java) {
            continued.bindSsid(home.lowercase())
        }
    }

    @Test
    fun unavailableNamesAreAcceptedButNeverVerifyTheSurvey() {
        val bound = Survey().bindSsid(home)
        for (missing in listOf(null, "", "\"\"", "<unknown ssid>")) {
            val unknown = Survey().bindSsid(missing).copy(samples = listOf(reading))
            assertNull(unknown.ssid)
            assertTrue(unknown.networkNotVerified)
            assertEquals("Wi-Fi · network not verified", unknown.networkLabel())
            val mixed = bound.bindSsid(missing).copy(samples = listOf(reading))
            assertEquals(home, mixed.ssid)
            assertTrue(mixed.networkNotVerified)
            assertTrue(mixed.networkLabel().contains("network not verified"))
            assertTrue(mixed.bindSsid(home).networkNotVerified)
            assertThrows(IllegalStateException::class.java) { mixed.bindSsid("\"Guest\"") }
        }
        assertEquals("\"<unknown ssid>\"", knownSsid("\"<unknown ssid>\""))
        assertEquals("abcd", knownSsid("abcd"))
    }

    @Test
    fun legacyAndInitiallyHiddenReadingsRemainUnverifiedAfterANameIsSeen() {
        val old =
            Json.decodeFromString<Survey>("""{"samples":[{"p":{"x":1.0,"y":2.0},"rssi":-60}]}""")
        val initiallyHidden = Survey().bindSsid(null).copy(samples = listOf(reading))
        for (survey in listOf(old, initiallyHidden)) {
            assertNull(survey.ssid)
            assertEquals(1, survey.samples.size)
            assertTrue(survey.networkNotVerified)
            val named = survey.bindSsid(home)
            assertEquals(home, named.ssid)
            assertEquals(survey.samples, named.samples)
            assertTrue(named.networkNotVerified)
            assertThrows(IllegalStateException::class.java) { named.bindSsid("\"Guest\"") }
        }
        assertEquals(home, Survey().bindSsid(home).ssid)
        assertFalse(Survey().networkNotVerified)
    }

    @Test
    fun bindingAndUncertaintySurvivePersistenceButNameIsNotExported() {
        val survey = Survey().bindSsid(home).bindSsid(null).copy(samples = listOf(reading))
        val restored = Json.decodeFromString<Survey>(Json.encodeToString(survey))
        assertEquals(survey, restored)
        assertTrue(restored.networkNotVerified)
        assertThrows(IllegalStateException::class.java) { restored.bindSsid("\"Other\"") }
        for (ids in listOf(false, true)) {
            val out = StringWriter()
            csv(restored, ids, out)
            assertFalse(out.toString().contains("Home"))
            if (!ids) assertFalse(out.toString().contains(reading.bssid!!))
        }
    }

    @Test
    fun checkpointAndRecoveredWalkKeepNameAndUncertainty() {
        val survey = Survey().bindSsid(null).bindSsid(home).copy(samples = listOf(reading))
        val floor =
            Floor("House", "Ground", walkDraft = walkDraft(survey, emptyList(), emptyList(), true))
        val restored = Json.decodeFromString<Floor>(Json.encodeToString(floor))
        val recovered = restored.walkDraft!!.recover(restored).surveys.single()
        assertEquals(survey, recovered)
        assertTrue(recovered.networkNotVerified)
        assertEquals(home, recovered.ssid)
        assertThrows(IllegalStateException::class.java) { recovered.bindSsid("\"Other\"") }
    }
}
