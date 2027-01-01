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
        assertTrue(run.report("test").contains("Both sources fresh after mark: 4.100 s"))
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
    fun identicalSequencesMarkAndMeasureBothArmsWithoutFalseStartupLoss() {
        for (experimental in listOf(false, true)) {
            val run = DepthGapRun(experimental)
            repeat(3) { run.interruption() }
            for (t in 0L until 5_000L step 100) assertFalse(run.missing(t, t / 4_000.0))
            assertEquals(experimental, run.missing(5_000, 1.25))
            if (experimental) run.restartResult("Restored mode")
            repeat(5) { run.interruption() }
            for (t in 6_000L..9_000L step 100) assertFalse(run.missing(t, t / 4_000.0))
            assertFalse(run.observe(9_100, pose(2.5), GapDepth.FRESH, GapDepth.FRESH))
            val report = run.report("test")
            assertTrue(report.contains("Initial untracked callbacks: Observed"))
            assertTrue(report.contains("tracking interruptions: 1;"))
            assertTrue(report.contains("Tracking interruptions after mark: 1"))
            assertTrue(report.contains("Both sources fresh after mark: 4.100 s"))
            assertTrue(report.contains("First subsequent tracked pose: 1.000 s"))
            if (!experimental) assertTrue(report.contains("Not restarted (control)"))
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
    fun rawPairMismatchesAndFailuresAreReportedSeparatelyWithoutRestart() {
        val run = DepthGapRun(true)
        val depth = GapImageStamp(100_000_000L, 160, 120)
        val same = depth.copy()
        val timestamp = same.copy(timestamp = 90_000_000L)
        val shape = same.copy(width = 80)
        val both = shape.copy(timestamp = 120_000_000L)
        assertEquals(GapDepth.FRESH, run.probes.pair(depth, same, depth.timestamp))
        assertEquals(
            GapDepth.CONFIDENCE_TIMESTAMP_MISMATCH,
            run.probes.pair(depth, timestamp, timestamp.timestamp),
        )
        assertEquals(
            GapDepth.CONFIDENCE_DIMENSIONS_MISMATCH,
            run.probes.pair(depth, shape, depth.timestamp),
        )
        assertEquals(
            GapDepth.CONFIDENCE_BOTH_MISMATCH,
            run.probes.pair(depth, both, depth.timestamp),
        )
        for (t in listOf(100L, 100L, 99L, 101L, 0L)) {
            run.probes.rawAcquired()
            run.probes.rawStamp(t)
        }
        run.probes.failure(GapProbeStage.RAW_ACQUIRE, IllegalStateException("private message"))
        run.probes.failure(GapProbeStage.CONFIDENCE_ACQUIRE, IllegalArgumentException("secret"))
        for (t in 0L..10_000L step 100) assertFalse(
            run.observe(
                t,
                pose(t / 1000.0),
                GapDepth.CONFIDENCE_TIMESTAMP_MISMATCH,
                GapDepth.FRESH,
            )
        )
        val report = run.report("test")
        assertTrue(
            report.contains(
                "Raw image acquisitions: 5 · metadata read: 5 · new positive stamp: 2 · " +
                    "repeated/older: 2 · nonpositive: 1"
            )
        )
        assertTrue(report.contains("Raw confidence metadata pairs checked: 4"))
        assertTrue(report.contains("Confidence minus raw timestamp mismatch: -10.000 to 20.000 ms"))
        assertTrue(report.contains("First raw vs confidence size mismatch: 160x120 vs 80x120"))
        assertTrue(
            report.contains(
                "On timestamp mismatch: confidence equals camera frame 1 · raw equals camera frame 1"
            )
        )
        assertTrue(report.contains("Probe RAW_ACQUIRE: IllegalStateException: 1"))
        assertTrue(report.contains("Probe CONFIDENCE_ACQUIRE: IllegalArgumentException: 1"))
        assertTrue(report.contains("Qualifying gap not observed"))
        assertFalse(report.contains("private message"))
        assertFalse(report.contains("secret"))
    }

    @Test
    fun mismatchAttributionUsesBoundedPriorRawAndSameCallbackSmoothOnly() {
        val probes = GapProbeDiagnostics()
        for (i in 1L..8L) probes.rawStamp(i)
        probes.beginSample()
        probes.rawStamp(9L)
        val raw = GapImageStamp(9, 160, 120)
        assertEquals(
            GapDepth.CONFIDENCE_TIMESTAMP_MISMATCH,
            probes.pair(raw, raw.copy(timestamp = 8), 10),
        )
        probes.smoothedStamp(8)
        probes.beginSample()
        assertEquals(
            GapDepth.CONFIDENCE_TIMESTAMP_MISMATCH,
            probes.pair(raw, raw.copy(timestamp = 1), 10),
        )
        // No smoothed acquisition in this callback. The next one must not match it.
        probes.beginSample()
        probes.smoothedStamp(1)
        probes.beginSample()
        assertEquals(
            GapDepth.CONFIDENCE_TIMESTAMP_MISMATCH,
            probes.pair(raw, raw.copy(timestamp = 10), 10),
        )
        probes.smoothedStamp(11)
        val text = buildString { probes.report(this) }
        assertTrue(
            text.contains(
                "Confidence earlier: 2 · later: 1 · " +
                    "matches earlier observed raw stamp (last 8 distinct): 1"
            )
        )
        assertTrue(
            text.contains(
                "Confidence stamp matches same-callback smoothed: 1 of 2 " +
                    "mismatches with smoothed metadata"
            )
        )
    }

    @Test
    fun recoveryOfBothImageClocksCanPrecedeStrictAdmission() {
        val run = DepthGapRun(false)
        for (t in 0L..5_000L step 100) assertFalse(run.missing(t, t / 4_000.0))
        run.probes.beginSample()
        run.probes.rawStamp(100)
        val raw = run.probes.pair(GapImageStamp(100, 160, 120), GapImageStamp(110, 160, 120), 120)
        run.probes.smoothedStamp(110)
        assertFalse(run.observe(5_100, pose(1.275), raw, GapDepth.FRESH))
        val report = run.report("test")
        assertTrue(report, report.contains("Both image stamps advanced after mark: 0.100 s"))
        assertTrue(report, report.contains("Both sources fresh after mark: Not observed"))
        assertTrue(
            report,
            report.contains("Longest span with neither timestamp advancing: 5.000 s"),
        )
        run.probes.beginSample()
        run.probes.rawStamp(130)
        run.probes.smoothedStamp(130)
        run.observe(5_500, pose(1.3), GapDepth.FRESH, GapDepth.FRESH)
        assertTrue(run.report("test").contains("Both sources fresh after mark: 0.500 s"))
    }

    @Test
    fun staleMissingAndInterruptedSamplesCannotBorrowEarlierAdvances() {
        val run = DepthGapRun(false)
        run.probes.beginSample()
        run.probes.rawStamp(100)
        run.observe(0, pose(0.0), GapDepth.CONFIDENCE_MISSING, GapDepth.UNAVAILABLE)
        run.probes.beginSample()
        run.probes.smoothedStamp(110)
        run.observe(100, pose(0.1), GapDepth.RESOURCE_EXHAUSTED, GapDepth.FRESH)
        run.probes.beginSample()
        run.probes.rawStamp(90)
        run.probes.smoothedStamp(110)
        run.observe(500, pose(0.2), GapDepth.CONFIDENCE_MISSING, GapDepth.OLD)
        run.missing(600, 0.3)
        run.interruption()
        run.missing(900, 0.4)
        run.missing(1_600, 0.5)
        val report = run.report("test")
        assertTrue(report, report.contains("NEITHER: 4 · RAW_ONLY: 1 · SMOOTHED_ONLY: 1 · BOTH: 0"))
        assertTrue(
            report,
            report.contains("Longest span with neither timestamp advancing: 0.100 s"),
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
