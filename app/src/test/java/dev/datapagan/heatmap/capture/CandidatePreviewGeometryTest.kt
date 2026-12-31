package dev.datapagan.heatmap.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidatePreviewGeometryTest {
    @Test
    fun metricAxesStayOrthogonalAtEqualScaleWithOffsets() {
        val a = CandidateXZ(31.0, -40.0)
        val b = CandidateXZ(35.0, -38.0)
        val door = CandidateSpan(CandidateXZ(32.0, -40.0), CandidateXZ(33.0, -40.0))
        val bounds =
            CandidatePlan(listOf(CandidateSpan(a, b)), listOf(door), null).previewBounds()!!
        assertEquals(4.0, bounds.width, 0.0)
        assertEquals(2.0, bounds.depth, 0.0)
        val projection = bounds.projection(200.0, 200.0)!!
        assertEquals(CandidateXZ(0.0, 50.0), projection.point(a))
        assertEquals(CandidateXZ(200.0, 150.0), projection.point(b))
        assertEquals(CandidateXZ(50.0, 50.0), projection.point(door.from))
        assertEquals(CandidateXZ(100.0, 50.0), projection.point(door.to))
    }

    @Test
    fun singleAxisDoorOnlyAndLargeCoordinatesStayFinite() {
        val large = Float.MAX_VALUE.toDouble()
        val a = CandidateXZ(-large, 2.0)
        val b = CandidateXZ(large, 2.0)
        val bounds = CandidatePlan(emptyList(), listOf(CandidateSpan(a, b)), null).previewBounds()!!
        val projection = bounds.projection(320.0, 160.0)!!
        assertEquals(0.0, bounds.depth, 0.0)
        assertTrue(projection.point(a).x.isFinite())
        assertEquals(0.0, projection.point(a).x, .00001)
        assertEquals(320.0, projection.point(b).x, .00001)
        assertEquals(80.0, projection.point(b).z, .00001)
        assertNull(bounds.projection(0.0, 100.0))
        assertNull(CandidatePlan(emptyList(), emptyList(), null).previewBounds())
    }
}
