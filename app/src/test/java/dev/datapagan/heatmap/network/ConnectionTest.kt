package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTest {
    private val sample =
        Sample(Pt(1f, 2f), rssi = -65, frequency = 5180, bssid = "01:23:45:67:89:ab")

    @Test
    fun rejectsNetworkChangeOrDisconnect() {
        assertTrue(sample.matchesConnection(1, 1, sample.bssid, 5180))
        assertFalse(sample.matchesConnection(1, 2, sample.bssid, 5180))
        assertFalse(sample.matchesConnection(1, null, sample.bssid, 5180))
    }

    @Test
    fun rejectsRoamingOrChannelChangeEvenOnSameNetwork() {
        assertFalse(sample.matchesConnection(1, 1, "01:23:45:67:89:cd", 5180))
        assertFalse(sample.matchesConnection(1, 1, sample.bssid, 2412))
    }

    @Test
    fun handlesRedactedAccessPointWithoutRecordingPlaceholder() {
        val redacted = sample.copy(bssid = null)
        assertTrue(redacted.matchesConnection(1, 1, "02:00:00:00:00:00", 5180))
        assertTrue(redacted.matchesConnection(1, 1, null, 5180))
        assertFalse(redacted.matchesConnection(1, 1, sample.bssid, 5180))
    }
}
