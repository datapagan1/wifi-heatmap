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
        assertTrue(report, report.contains("3 tracked independently (1 below height), 2 subsumed"))
        assertTrue(report, report.endsWith("0:1/5.0→1/5.0 (0/1) 1:0/0→1/5.0 (2/2)"))
        assertTrue(report, "123" !in report && "456" !in report)
    }

    @Test
    fun includesInitialEmptyAndEmptyMergeAndBoundsLongWalks() {
        val stats = PlaneStats()
        stats.observe(0, 0, 0, 0, emptyList())
        stats.observe(600000, 1, 0, 0, emptyList())
        stats.observe(3600000, 1, 0, 0, preview)
        assertTrue(stats.report, stats.report.endsWith("0:0/0→0/0.0 (1/1) 20+:1/5.0→1/5.0 (1/2)"))
    }
}
