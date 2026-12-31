package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.Point3
import dev.datapagan.heatmap.Pt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurveyDepthBudgetTest {
    @Test
    fun fullPointCloudReportsOnlyActualOmittedVoxels() {
        val cloud = Voxels(limit = 1)
        val point = Point3(Pt(0f, 0f), 1f)
        cloud.add(point)
        cloud.add(point)
        assertFalse(cloud.saturated)
        cloud.add(Point3(Pt(1f, 0f), 1f))
        assertTrue(cloud.saturated)
        assertEquals(listOf(point), cloud.project(Registration.identity, 0f))
    }
}
