package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.Layer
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

class RssiTrackerTest {
    private val reading = Sample(Pt(0f, 0f), rssi = -60, frequency = 5180, bssid = "ap")

    @Test
    fun unchangedReadingsAreFlaggedAfterFiveSeconds() {
        val tracker = RssiTracker()
        repeat(6) { i ->
            val duration = tracker.observe(1L, reading.copy(p = Pt(i.toFloat(), 0f)), i * 1_000L)
            assertEquals(i * 1_000L, duration)
            assertEquals(i == 5, reading.copy(rssiUnchangedMs = duration).rssiPossiblyStale)
        }
        assertEquals(0L, tracker.observe(1L, reading.copy(rssi = -61), 6_000L))
    }

    @Test
    fun changesAndPollingGapsResetTheRun() {
        val tracker = RssiTracker()
        assertEquals(0L, tracker.observe(1L, reading, 0L))
        assertEquals(1_000L, tracker.observe(1L, reading, 1_000L))
        val roamed = reading.copy(bssid = "other")
        val changedChannel = roamed.copy(frequency = 2412)
        assertEquals(0L, tracker.observe(1L, roamed, 2_000L))
        assertEquals(0L, tracker.observe(1L, changedChannel, 3_000L))
        assertEquals(0L, tracker.observe(2L, changedChannel, 4_000L))
        assertEquals(0L, tracker.observe(2L, changedChannel, 6_000L))
    }

    @Test
    fun flagsSurvivePersistenceAndCsvWithoutRemovingSignal() {
        val flagged = reading.copy(rssiUnchangedMs = 5_000L)
        val restored = Json.decodeFromString<Sample>(Json.encodeToString(flagged))
        assertTrue(restored.rssiPossiblyStale)
        assertEquals(-60f, Layer.Signal.read(restored)!!)
        val old = Json.decodeFromString<Sample>("""{"p":{"x":0.0,"y":0.0},"rssi":-60}""")
        assertNull(old.rssiUnchangedMs)
        assertFalse(old.rssiPossiblyStale)
        val output = StringWriter()
        csv(Survey(samples = listOf(flagged, old)), false, output)
        val rows = output.toString().lines()
        val duration = rows[0].split(',').indexOf("rssi_unchanged_ms")
        assertEquals("5000", rows[1].split(',')[duration])
        assertEquals("", rows[2].split(',')[duration])
        assertFalse(rows[1].contains("ap"))
    }
}
