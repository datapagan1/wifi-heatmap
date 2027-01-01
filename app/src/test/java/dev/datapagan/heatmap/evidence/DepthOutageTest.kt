package dev.datapagan.heatmap.evidence

import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthOutageTest {
    private val outage = DepthOutage()
    private val raw = DepthSource("Raw")
    private val smooth = DepthSource("Smoothed")

    private fun miss(now: Long) {
        for (source in listOf(raw, smooth)) source.acquire<Unit> {
            throw NotYetAvailableException()
        }
        outage.observe(now, raw.result, smooth.result)
    }

    @Test
    fun sustainedPairedRefusalAfterResumeEndsAtFirstAdmission() {
        outage.observe(0, DepthResult.ADMITTED, DepthResult.ADMITTED)
        outage.gap(DepthBreak.RESUME)
        outage.gap(DepthBreak.TRACKING)
        for (now in 10000L..141600L step 40L) miss(now)
        outage.cloud(141600, DepthResult.UNAVAILABLE)
        outage.cloud(141601, DepthResult.ADMITTED)
        val report = outage.report
        assertTrue(
            report,
            report.contains("131600 ms after RESUME, TRACKING · ongoing · both unavailable 3291"),
        )
        assertTrue(report, report.endsWith("Cloud on same callbacks: UNAVAILABLE 1"))
        smooth.used(10, 11, 141640)
        outage.observe(141640, raw.result, smooth.result)
        miss(141680)
        assertTrue(
            outage.report,
            outage.report.contains("recovered in 131640 ms (UNAVAILABLE/ADMITTED)"),
        )
    }

    @Test
    fun oldConfidenceAndResourceFailuresDoNotCountAsPairedRefusals() {
        raw.used(10, 10, 0)
        smooth.used(10, 10, 0)
        outage.observe(0, raw.result, smooth.result)
        raw.acquire { raw.fresh(9) }
        smooth.acquire { smooth.fresh(10) }
        outage.observe(400, raw.result, smooth.result)
        raw.acquire<Unit> {
            assertTrue(raw.fresh(11))
            raw.missingConfidence()
            throw NotYetAvailableException()
        }
        smooth.acquire<Unit> { throw ResourceExhaustedException() }
        outage.observe(440, raw.result, smooth.result)
        outage.observe(480, DepthResult.BUSY, DepthResult.BUSY)
        raw.declined()
        smooth.declined()
        outage.observe(520, raw.result, smooth.result)
        assertTrue(raw.fresh(11))
        val report = outage.report
        assertTrue(report, report.contains("both unavailable 0"))
        assertTrue(report, report.contains("Raw: CONFIDENCE 1, STALE 1, DECLINED 1, BUSY 1"))
        assertTrue(report, report.contains("Smoothed: STALE 1, EXHAUSTED 1, DECLINED 1, BUSY 1"))
    }

    @Test
    fun silenceAndCollectionBreaksCannotExtendTheLongestMiss() {
        miss(0)
        miss(400)
        outage.gap(DepthBreak.COLLECTION)
        val interrupted = outage.report
        miss(1000)
        miss(9000)
        assertEquals(interrupted, outage.report)
        miss(9500)
        assertTrue(
            outage.report,
            outage.report.contains("500 ms after SILENCE · ongoing · both unavailable 2"),
        )
    }
}
