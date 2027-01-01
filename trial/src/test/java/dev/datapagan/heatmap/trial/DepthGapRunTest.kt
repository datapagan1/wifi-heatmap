package dev.datapagan.heatmap.trial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthGapRunTest {
    private fun pose(x: Double) = GapPose(x, 0.0, 0.0, listOf(0.0, 0.0, 0.0, 1.0))

    private fun DepthGapRun.missing(time: Long, x: Double) =
        observe(time, pose(x), GapDepth.UNAVAILABLE, GapDepth.UNAVAILABLE)

    @Test
    fun onlyOneRestartInContinuousMovingJointOutage() {
        val run = DepthGapRun(true)
        for (t in 0L until 5_000L step 100) assertFalse(run.missing(t, t / 4_000.0))
        assertTrue(run.missing(5_000, 1.25))
        run.restartResult("Restored mode")
        for (t in 5_100L..9_000L step 100) assertFalse(run.missing(t, t / 4_000.0))
        assertFalse(run.observe(9_100, pose(2.5), GapDepth.FRESH, GapDepth.FRESH))
        assertTrue(run.report("test").contains("Both sources fresh after restart: 4.100 s"))
    }

    @Test
    fun stationaryControlAndInterruptedSpansNeverTrigger() {
        val control = DepthGapRun(false)
        val stationary = DepthGapRun(true)
        val interrupted = DepthGapRun(true)
        for (t in 0L..10_000L step 100) {
            assertFalse(control.missing(t, t / 1_000.0))
            assertFalse(stationary.missing(t, 0.0))
            if (t % 4_000 == 0L) interrupted.interruption()
            assertFalse(interrupted.missing(t, t / 1_000.0))
        }
    }

    @Test
    fun staleImagesAndConfidenceFailuresDoNotTrigger() {
        val run = DepthGapRun(true)
        for (t in 0L..7_000L step 100) assertFalse(
            run.observe(t, pose(t / 1000.0), GapDepth.OLD, GapDepth.CONFIDENCE_MISSING)
        )
        assertTrue(
            run.report("test")
                .contains("Longest joint no-fresh span: 7.000 s; joint unavailable: 0.000 s")
        )
    }

    @Test
    fun unsampledGapDoesNotTriggerAndRotationIsNotTranslation() {
        val run = DepthGapRun(true)
        assertFalse(run.missing(0, 0.0))
        assertFalse(run.missing(132_000, 20.0))
        val before = pose(0.0)
        val rotated = before.copy(q = listOf(0.0, 1.0, 0.0, 0.0))
        assertTrue(before.distance(rotated) == 0.0)
        assertTrue(before.rotation(rotated) == 180.0)
    }

    @Test
    fun restoreAlwaysAttemptedEvenWhenDisableFails() {
        var restores = 0
        assertEquals(DepthToggle.DISABLE_FAILED, toggleDepth({ error("disable") }, { restores++ }))
        assertEquals(1, restores)
        assertEquals(DepthToggle.RESTORED, toggleDepth({}, { restores++ }))
        assertEquals(2, restores)
        assertEquals(DepthToggle.RESTORE_FAILED, toggleDepth({}, { error("restore") }))
        assertEquals(
            DepthToggle.BOTH_FAILED,
            toggleDepth({ error("disable") }, { error("restore") }),
        )
    }

    @Test
    fun stampsAndThrottleStaySeparatePerSource() {
        val stamps = GapTimestamps()
        assertTrue(stamps.due(0))
        assertFalse(stamps.fresh(true, 0))
        stamps.admit(true, 10)
        assertFalse(stamps.fresh(true, 10))
        assertTrue(stamps.fresh(false, 10))
        stamps.admittedAt = 100
        assertFalse(stamps.due(449))
        assertTrue(stamps.due(450))
    }
}
