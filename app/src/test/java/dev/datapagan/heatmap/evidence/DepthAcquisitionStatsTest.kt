package dev.datapagan.heatmap.evidence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        val report = stats.report() + stats.binsReport()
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
        val report = stats.report() + stats.binsReport()
        assertTrue(report, report.contains("0/0/0/0/0 · longest 0 ms (travel n/a)"))
        assertTrue(report, report.contains("0s:2/2/0/0/0 600+s:0/1/0/0/0"))
    }

    @Test
    fun jitterDoesNotAccumulateAsTravel() {
        val stats = DepthAcquisitionStats()
        for (now in 0L..60_000L step 30) {
            val x = if (now % 60 == 0L) .002f else -.002f
            stats.observe(now, x, 0f, 0f)
        }
        assertTrue(
            stats.report(),
            stats.report().contains("60000 ms (0 cm estimated horizontal travel)"),
        )
        assertEquals(60_000L, stats.ageMs())
        stats.gap()
        assertNull(stats.ageMs())
        assertTrue(stats.report(), stats.report().contains("59000 ms"))
    }

    @Test
    fun timePartitionsAtAdmissionsAndInterruptions() {
        val stats = DepthAcquisitionStats()
        for (now in 0L..4000L step 250) {
            val x = if (now <= 2000L) 0f else (now - 2000) / 1000f
            val yaw = if (now <= 1000L) 179f else if (now <= 2000L) -150f else -150f
            stats.observe(now, x, 0f, yaw)
            if (now == 250L || now == 2750L) stats.accepted(now)
        }
        val report = stats.report()
        assertTrue(report, report.contains("Observed time beyond 1 s without admission: 1750 ms"))
        assertTrue(report, report.contains("within 1 s 1000/250/1000/0; beyond 1 s 0/750/1000/0"))
        assertEquals(1250L, stats.ageMs())
        stats.gap()
        assertEquals(
            report.substringAfter("Observed time"),
            stats.report().substringAfter("Observed time"),
        )
        stats.observe(10_000L, 0f, 0f, Float.NaN)
        stats.observe(10_250L, 0f, 0f, Float.NaN)
        assertTrue(stats.report(), stats.report().contains("within 1 s 1000/250/1000/250"))
    }

    @Test
    fun lateWorkerResultsStayInTheirOriginalBinsAndPausesDoNotAddDistance() {
        val stats = DepthAcquisitionStats()
        stats.observe(0, 0f, 0f)
        stats.attempt()
        val bins = stats.bins
        stats.accepted(0)
        for (i in 1..60) stats.observe(i * 500L, i / 10f, 0f)
        stats.attempt()
        stats.integrated(bins, 13, true)
        stats.gap()
        stats.observe(90_000, 742.125f, -123.125f)
        stats.attempt()
        stats.accepted(90_000)
        val report = stats.report() + stats.binsReport()
        assertTrue(
            report,
            report.contains("Elapsed (30 s): 0s:1/60/1/1/13 30s:0/1/1/0/0 90s:1/1/1/0/0"),
        )
        assertTrue(report, report.contains("Estimated path (5 m): 0m:1/50/1/1/13 5m:1/12/2/0/0"))
        assertTrue(report, "742" !in report && "123" !in report)
    }

    @Test
    fun invalidIntermediatePoseMakesMotionUnknownAndBreaksDistance() {
        val stats = DepthAcquisitionStats()
        stats.observe(0, 0f, 0f, 0f)
        stats.observe(500, Float.NaN, 0f, 0f)
        stats.observe(1000, 10f, 0f, 0f)
        val report = stats.report() + stats.binsReport()
        assertTrue(report, report.contains("within 1 s 0/0/0/1000"))
        assertTrue(report, report.contains("Estimated path (5 m): 0m:0/2/0/0/0 unknown:0/1/0/0/0"))
    }

    @Test
    fun missingHeadingCannotEstablishStillnessOrTurning() {
        val stats = DepthAcquisitionStats()
        stats.observe(0, 0f, 0f, 0f)
        stats.observe(500, 0f, 0f, Float.NaN)
        stats.observe(1000, 0f, 0f, 90f)
        stats.observe(1500, .5f, 0f, Float.NaN)
        stats.observe(2000, 1f, 0f, 90f)
        val report = stats.report()
        assertTrue(report, report.contains("within 1 s 0/0/0/1000; beyond 1 s 0/0/1000/0"))
        assertTrue(report, "Estimated path" !in report)
    }

    @Test
    fun longWalkUsesFixedOverflowBins() {
        val stats = DepthAcquisitionStats()
        for (i in 0..2000) stats.observe(i * 500L, i / 2f, 0f)
        val report = stats.report() + stats.binsReport()
        assertTrue(report, report.contains("100+m:0/1801/0/0/0"))
        assertTrue(report, report.contains("600+s:0/801/0/0/0"))
    }
}
