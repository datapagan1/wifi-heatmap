package dev.datapagan.heatmap

import org.junit.Assert.*
import org.junit.Test

class DepthTest {
    @Test
    fun jniProjectsVerticalPlane() {
        val scan =
            (0..50).flatMap { x ->
                (1..10).map { h -> Point3(Pt(x * .1f + .02f, .05f), h * .2f) }
            }
        val wall = DepthWalls.extract(scan).single()
        assertTrue(wall.estimated)
        assertEquals(5f, (wall.a - wall.b).length(), .1f)
    }
}
