package dev.datapagan.heatmap

import java.io.StringWriter
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
        assertThrows(IllegalStateException::class.java) {
            continued.bindSsid("\"Guest\"")
        }
        assertThrows(IllegalStateException::class.java) {
            continued.bindSsid(home.lowercase())
        }
    }

    @Test
    fun unavailableNamesNeverBindOrMatch() {
        val bound = Survey().bindSsid(home)
        for (missing in listOf(null, "", "\"\"", "<unknown ssid>")) {
            assertThrows(IllegalStateException::class.java) { Survey().bindSsid(missing) }
            assertThrows(IllegalStateException::class.java) { bound.bindSsid(missing) }
        }
        assertEquals("\"<unknown ssid>\"", knownSsid("\"<unknown ssid>\""))
        assertEquals("abcd", knownSsid("abcd"))
    }

    @Test
    fun legacySurveyRemainsUnboundAndCannotBeRelabelled() {
        val old =
            Json.decodeFromString<Survey>("""{"samples":[{"p":{"x":1.0,"y":2.0},"rssi":-60}]}""")
        assertNull(old.ssid)
        assertEquals(1, old.samples.size)
        assertThrows(IllegalStateException::class.java) { old.bindSsid(home) }
        assertEquals(home, Survey().bindSsid(home).ssid)
    }

    @Test
    fun bindingSurvivesPersistenceButIsNotExported() {
        val survey = Survey().bindSsid(home).copy(samples = listOf(reading))
        val restored = Json.decodeFromString<Survey>(Json.encodeToString(survey))
        assertEquals(survey, restored)
        assertThrows(IllegalStateException::class.java) { restored.bindSsid("\"Other\"") }
        val csv = StringWriter()
        csv(restored, false, csv)
        assertFalse(csv.toString().contains(home))
        assertFalse(csv.toString().contains(reading.bssid!!))
    }
}
