package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaneStatsTest {
    private val preview = listOf(Wall(Pt(123f, 456f), Pt(126f, 460f)))

    @Test
    fun emptyAndHeightFilteredSnapshotsDoNotInheritCurrentWalls() {
        val stats = PlaneStats()
        assertEquals("", stats.report)
        stats.observe(1000, 2, 0, 0, preview)
        stats.observe(31000, 0, 2, 0, preview)
        stats.observe(31500, 1, 0, 1, preview)
        val report = stats.report
        assertTrue(
            report,
            report.contains(
                "1.0 tracked independently (0.3 below height), 0.7 subsumed observations"
            ),
        )
        assertTrue(
            report,
            report.contains("30 s: current low 0.0 m, peak 0.0 m, no current walls 2 of 2"),
        )
        assertTrue(report, report.endsWith("Last wall count 0 (0.0 m), preview 1 (5.0 m)"))
        assertTrue(report, "123" !in report && "456" !in report)
    }

    @Test
    fun includesInitialEmptyAndEmptyMergeAndBoundsLongWalks() {
        val stats = PlaneStats()
        stats.observe(0, 0, 0, 0, emptyList())
        stats.observe(600000, 1, 0, 0, emptyList())
        stats.observe(3600000, 1, 0, 0, preview)
        val report = stats.report
        assertTrue(
            report,
            report.contains("0 s: current low 0.0 m, peak 0.0 m, no current walls 1 of 1"),
        )
        assertTrue(
            report,
            report.contains("600+ s: current low 0.0 m, peak 5.0 m, no current walls 1 of 2"),
        )
    }

    @Test
    fun remembersDropEvenAfterRecoveryWithinOneWindow() {
        val stats = PlaneStats()
        for ((index, count) in listOf(8, 3, 8).withIndex()) {
            stats.observe(1000L * index, count, 0, 0, List(count) { preview.single() })
        }
        val report = stats.report
        assertTrue(
            report,
            report.contains("current low 15.0 m, peak 40.0 m, no current walls 0 of 3"),
        )
        assertTrue(report, report.endsWith("Last wall count 8 (40.0 m), preview 8 (40.0 m)"))
    }

    @Test
    fun interruptionAndMissingMetadataDoNotEraseThePreview() {
        val stats = PlaneStats()
        stats.observe(1000, 1, 0, 0, preview)
        stats.gap()
        stats.gap() // Multiple paused callbacks are one interruption.
        stats.observe(61_000, 1, null, 0, preview)
        stats.observe(62_000, 0, 0, 0, preview)

        val report = stats.report
        assertTrue(report, report.contains("Observation interruptions: 1 · unobserved windows: 1"))
        assertTrue(report, report.contains("no current walls 1 of 2"))
        assertTrue(report, report.contains("1 unavailable metadata samples"))
        assertTrue(report, report.endsWith("Last wall count 0 (0.0 m), preview 1 (5.0 m)"))
    }
}
