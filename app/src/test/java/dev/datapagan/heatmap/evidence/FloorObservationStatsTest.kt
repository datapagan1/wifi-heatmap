package dev.datapagan.heatmap.evidence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorObservationStatsTest {
    @Test
    fun cachedObservationAndAgeAreNotIndependentFloorVotes() {
        val trace = FloorObservationStats()
        assertEquals("", trace.report)
        trace.admitted(0)
        trace.poll(100, 4f)
        trace.admitted(200)
        trace.admitted(500)
        trace.poll(700, null)
        trace.admitted(1100)
        trace.admitted(132_000)
        trace.poll(132_100, 3.8f)
        trace.admitted(132_200)
        trace.poll(132_300, 3.9f)
        val report = trace.report
        assertTrue(report.contains("Floor candidate polls: 3/4 plausible"))
        assertTrue(
            report.contains(
                "Accepted depth batches: 6 · no cached reference: 1 · reused same poll: 3"
            )
        )
        assertTrue(report.contains("latest poll had no plausible floor: 2"))
        assertTrue(
            report.contains("Cached candidate aged ≥1 s: 2 · oldest at admission: 131900 ms")
        )
        assertTrue(report.contains("largest poll rise/drop: 10/20 cm"))
        assertTrue(report.contains("0:1/2,1/4 120:2/2,1/2"))
    }

    @Test
    fun longWalkUsesExplicitOverflowBinWithoutDiscardingCounts() {
        val trace = FloorObservationStats()
        trace.poll(0, null)
        trace.poll(600_100, 2f)
        trace.admitted(600_200)
        trace.poll(3_600_000, Float.NaN)
        trace.admitted(3_600_100)
        assertTrue(trace.report.contains("600+:1/2,1/2"))
        assertTrue(trace.report.contains("Floor candidate polls: 1/3 plausible"))
        assertTrue(trace.report.contains("oldest at admission: 3000000 ms"))
    }
}
