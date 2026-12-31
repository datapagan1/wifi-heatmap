package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.LoopCheck
import dev.datapagan.heatmap.tracking.Tracking
import dev.datapagan.heatmap.tracking.TrackingEvidence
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
        losses: Int = 0,
    ) =
        Tracking(
            "Tracking",
            Point3(Pt(x, z), y),
            observedAtMs = time,
            health = TrackingEvidence(losses),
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
    fun interruptedOrRestartedTrialDoesNotReportDisplacement() {
        val start = LoopCheck().start(tracking(0f, 0f, 1f, 1000), 7, 1000)
        val moved = tracking(1f, 0f, 1f, 2000, losses = 1)
        assertNull(start.observe(moved, 7).mark)
        assertTrue(start.returned(moved, 7, 2000).report!!.contains("canceled"))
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
