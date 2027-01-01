package dev.datapagan.heatmap.walk

import org.junit.Assert.assertTrue
import org.junit.Test

class WalkSurveyStatsTest {
    @Test
    fun separatesCallbackConditionsAndDepthConsumption() {
        val stats = WalkSurveyStats()
        stats.callback(CameraCallbackKind.ZERO)
        stats.callback(CameraCallbackKind.PAUSED)
        stats.callback(CameraCallbackKind.NONTRACKING)
        stats.callback(CameraCallbackKind.FROZEN)
        stats.callback(CameraCallbackKind.REPEATED)

        stats.observe(1000, 0f, 0f)
        stats.attempt(evidenceAttempted = true)
        stats.consumed(timestamp = 10, now = 1000)
        stats.observe(1400, .1f, 0f)
        stats.attempt(evidenceAttempted = false)
        stats.consumed(timestamp = 10, now = 1400)
        stats.observe(1800, .2f, 0f)
        stats.attempt(evidenceAttempted = true)
        stats.unavailable(evidenceAttempted = true)
        stats.observe(2200, .3f, 0f)
        stats.attempt(evidenceAttempted = false)
        stats.error()
        stats.observe(2600, .4f, 0f)
        stats.attempt(evidenceAttempted = false)
        stats.consumed(timestamp = 20, now = 2600)

        assertTrue("Estimated path" !in stats.report)
        val report = stats.report + stats.details
        assertTrue(report, report.contains("5 attempts"))
        assertTrue(report, report.contains("2 fresh / 1 stale consumed"))
        assertTrue(
            report,
            report.contains("1 unavailable · 1 errors · 2 coincident (1 unavailable)"),
        )
        assertTrue(
            report,
            report.contains(
                "Camera callbacks: zero 1 · paused 1 · nontracking 1 · frozen 1 · repeated 1"
            ),
        )
        assertTrue(report, report.contains("Eligible callbacks: 5 · admitted: 2"))
        assertTrue(report, report.contains("Elapsed (30 s): 0s:2/5/5"))
        assertTrue(report, report.contains("Estimated path (5 m): 0m:2/5/5"))
        assertTrue(report, !report.contains("new cells"))
    }
}
