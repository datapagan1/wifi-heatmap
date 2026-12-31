package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.PingOutcome
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.csv
import java.io.StringWriter
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UncertaintyTest {
    @Test
    fun flagsDoNotPersistIdentifiersOrRemoveMeasuredRssi() {
        val secret = "aa:bb:cc:dd:ee:ff"
        val reading =
            Sample(
                Pt(1f, 2f),
                rssi = -65,
                bssid = secret,
                target = "private.example",
                apIdentityAvailable = true,
                pingOutcome = PingOutcome.ConnectionChanged,
                rssiUnchangedMs = 5_000L,
            )
        val stored = reading.withIdentifiers(false)
        val restored = Json.decodeFromString<Sample>(Json.encodeToString(stored))
        assertEquals(stored, restored)
        assertNull(restored.bssid)
        assertNull(restored.target)
        assertEquals(true, restored.apIdentityAvailable)
        assertEquals(PingOutcome.ConnectionChanged, restored.pingOutcome)
        assertTrue(restored.rssiPossiblyStale)
        assertEquals(-65f, Layer.Signal.read(restored)!!)
        assertNull(Layer.Ping.read(restored))

        val older = Json.decodeFromString<Sample>("""{"p":{"x":1.0,"y":2.0},"rssi":-70}""")
        assertNull(older.apIdentityAvailable)
        assertNull(older.pingOutcome)
        val redacted =
            stored.copy(apIdentityAvailable = false, pingOutcome = PingOutcome.Unavailable)
        val csv = StringWriter()
        csv(Survey(samples = listOf(restored, redacted, older)), false, csv)
        val rows = csv.toString().trimEnd().lines().map { it.split(',') }
        val ap = rows.first().indexOf("ap_identity_available")
        val ping = rows.first().indexOf("ping_outcome")
        assertEquals(listOf("true", "false", ""), rows.drop(1).map { it[ap] })
        assertEquals(listOf("ConnectionChanged", "Unavailable", ""), rows.drop(1).map { it[ping] })
        assertFalse(csv.toString().contains(secret))
        assertFalse(csv.toString().contains("private.example"))
    }
}
