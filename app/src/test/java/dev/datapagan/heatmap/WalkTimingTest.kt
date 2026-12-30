package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.TIMING_COLLECTING
import dev.datapagan.heatmap.tracking.TIMING_DEPTH
import dev.datapagan.heatmap.tracking.TIMING_DOTS
import dev.datapagan.heatmap.tracking.TIMING_FIELD
import dev.datapagan.heatmap.tracking.TIMING_RECORDING
import dev.datapagan.heatmap.tracking.WalkTiming
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkTimingTest {
    @Test
    fun separatesUpdateAndAppTimeAndCountsOnlyNewFrameIntervals() {
        val timing = WalkTiming()
        val ms = 1_000_000L
        timing.record(60 * ms, 40 * ms, 20 * ms, 1, 100 * ms, TIMING_DEPTH, false)
        timing.record(20 * ms, 10 * ms, 10 * ms, 1, 130 * ms, TIMING_DOTS, false)
        timing.record(80 * ms, 10 * ms, 70 * ms, 2, 170 * ms, TIMING_RECORDING, false)
        timing.record(10 * ms, 10 * ms, 0, 0, 180 * ms, TIMING_FIELD, false)
        timing.record(15 * ms, -1, -1, -1, -1, TIMING_COLLECTING, true)
        timing.resume()
        timing.record(10 * ms, 5 * ms, 5 * ms, 1, 10_000 * ms, TIMING_DEPTH, false)
        val report = timing.summary()
        assertTrue(
            report,
            report.contains("GL callbacks: 6 · camera frames: 3 new, 1 repeated/older"),
        )
        assertTrue(report, report.contains("Zero timestamp: 1 · callback errors: 1"))
        assertTrue(
            report,
            report.contains("Session.update: 5 samples · mean 15.0 ms · max 40.0 ms · >50 ms: 0"),
        )
        assertTrue(
            report,
            report.contains("App after update: 5 samples · mean 21.0 ms · max 70.0 ms · >50 ms: 1"),
        )
        assertTrue(
            report,
            report.contains(
                "New camera frame interval: 1 samples · mean 70.0 ms · max 70.0 ms · >50 ms: 1"
            ),
        )
        assertTrue(report, report.contains("Configured depth: 2/6"))
        assertTrue(report, report.contains("Recording: 1/6 · Survey collecting: 1/6"))
    }

    @Test
    fun emptyMeasurementsAreUnavailableNotZeroLatency() {
        val report = WalkTiming().summary()
        assertTrue(report, report.contains("Session.update: unavailable"))
        assertTrue(report, report.contains("New camera frame interval: unavailable"))
    }
}
