package dev.datapagan.heatmap.tracking

import dev.datapagan.heatmap.Point3
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopCheckTest {
    private fun tracking(
        x: Float,
        z: Float,
        y: Float,
        time: Long,
        lossesMs: List<Long> = emptyList(),
    ) =
        Tracking(
            "Tracking",
            Point3(Pt(x, z), y),
            observedAtMs = time,
            health = TrackingEvidence(lossesMs.size, lossesMs = lossesMs),
        )

    @Test
    fun sameSessionReturnReportsOnlyDistances() {
        val start = LoopCheck().start(tracking(10f, 20f, 1f, 1000), 7, 1001)
        val result = start.returned(tracking(10.3f, 20.4f, 1.12f, 11000), 7, 11001)
        assertNull(result.mark)
        assertTrue(result.report!!.contains("horizontal 0.50 m"))
        assertTrue(result.report!!.contains("vertical 0.12 m"))
        assertTrue(result.report!!.contains("3D 0.51 m"))
        assertTrue(result.report!!.contains("10.0 s"))
        assertFalse(result.report!!.contains("20.40"))
    }

    @Test
    fun lossesSinceTheStartAreReportedWithTheDistance() {
        val start = LoopCheck().start(tracking(0f, 0f, 1f, 1000, listOf(9000)), 7, 1000)
        val lost = Tracking("Lost", health = TrackingEvidence(2, lossesMs = listOf(9000)))
        assertEquals(start, start.observe(7))
        assertTrue(start.returned(lost, 7, 2000).report!!.contains("unavailable"))
        val back = tracking(1f, 0f, 1f, 3000, listOf(9000, 60, 1500))
        val report = start.returned(back, 7, 3000).report!!
        assertTrue(report, report.contains("horizontal 1.00 m"))
        assertTrue(
            report,
            report.endsWith(
                "Interrupted and not verified: 2 tracking losses, 1.56 s in total, longest 1.50 s."
            ),
        )
    }

    @Test
    fun lossLastsUntilTrackingReturnsWhateverItsReasons() {
        val health = TrackingHealth()
        health.observe("PAUSED", "NONE", 0) // not yet tracked
        health.observe("TRACKING", "NONE", 100)
        health.observe("PAUSED", "EXCESSIVE_MOTION", 200)
        health.observe("PAUSED", "INSUFFICIENT_FEATURES", 250)
        assertEquals(emptyList<Long>(), health.evidence.lossesMs)
        health.observe("TRACKING", "NONE", 300)
        assertEquals(listOf(100L), health.evidence.lossesMs)
        health.observe("PAUSED", "NONE", 400)
        health.resume(5000) // a deliberate pause
        health.observe("TRACKING", "NONE", 9000)
        assertEquals(listOf(100L), health.evidence.lossesMs)
    }

    @Test
    fun restartedTrialDoesNotReportDisplacement() {
        val start = LoopCheck().start(tracking(0f, 0f, 1f, 1000), 7, 1000)
        val restarted = tracking(1f, 0f, 1f, 2000)
        assertTrue(start.returned(restarted, 8, 2000).report!!.contains("canceled"))
    }

    @Test
    fun staleMissingOrRepeatedPoseRefused() {
        val pose = tracking(0f, 0f, 1f, 1000)
        assertNull(LoopCheck().start(pose, 7, 2000).mark)
        val start = LoopCheck().start(pose, 7, 1001)
        assertTrue(start.returned(pose, 7, 1002).report!!.contains("not newer"))
        assertTrue(start.returned(Tracking("Lost"), 7, 2000).report!!.contains("unavailable"))
        assertTrue(
            start.returned(tracking(1f, 0f, 1f, 2000), 7, 3000).report!!.contains("unavailable")
        )
    }

    @Test
    fun pauseCancelsUnfinishedButRetainsCompletedResult() {
        val start = LoopCheck().start(tracking(0f, 0f, 1f, 1000), 7, 1001)
        assertTrue(start.cancel("paused").report!!.contains("paused"))
        val result = start.returned(tracking(0f, 0f, 1f, 2000), 7, 2001)
        assertEquals(result, result.cancel("paused"))
    }
}
