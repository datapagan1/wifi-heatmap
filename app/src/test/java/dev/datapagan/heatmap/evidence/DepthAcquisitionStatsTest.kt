package dev.datapagan.heatmap.evidence

import org.junit.Assert.assertTrue
import org.junit.Test

class DepthAcquisitionStatsTest {
    @Test
    fun retryBurstsAndBoundariesStaySeparate() {
        val stats = DepthAcquisitionStats()
        for (now in 0L..3000L step 250) {
            stats.observe(now, now / 1000f, 0f)
            if (now == 500L || now == 2500L) stats.accepted(now)
        }
        stats.gap()
        // A pause is not a depth outage. A complete segment with no depth is explicit.
        for (now in 9000L..10_000L step 250) stats.observe(now, 0f, 0f)
        stats.gap()
        stats.observe(20_000, 0f, 0f)
        stats.accepted(20_000)
        stats.accepted(20_000) // Duplicate notification is not a second image.
        val report = stats.report()
        assertTrue(report, report.contains("Eligible callbacks: 19 · admitted: 3"))
        assertTrue(
            report,
            report.contains("0/0/1/0/0 · longest 2000 ms (200 cm estimated horizontal travel)"),
        )
        assertTrue(
            report,
            report.contains("Initial/no-image max 1000 ms · tail max 500 ms · no-image segments 1"),
        )
        assertTrue(
            report,
            report.contains(
                "Longest interval incl initial/tail 2000 ms (200 cm estimated horizontal travel)"
            ),
        )
        assertTrue(report, report.contains("0s:3/19"))
    }

    @Test
    fun noCrossingAcrossFrozenCameraAndBoundedTimeBins() {
        val stats = DepthAcquisitionStats()
        stats.observe(1000, 0f, 0f)
        stats.accepted(1000)
        // No fresh tracked camera callbacks for >750ms; automatically separate.
        stats.observe(3000, 10f, 0f)
        stats.accepted(3000)
        stats.observe(601_100, Float.NaN, 0f)
        val report = stats.report()
        assertTrue(report, report.contains("0/0/0/0/0 · longest 0 ms (travel n/a)"))
        assertTrue(report, report.contains("0s:2/2 600+s:0/1"))
    }
}
