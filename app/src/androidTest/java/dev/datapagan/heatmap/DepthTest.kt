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

    @Test
    fun evidenceKeepsNativeCoordinates() {
        // A wall 3 m long at x = -1 m, that somebody walked beside.
        val cells =
            (0 until 60).flatMap { z ->
                listOf(-20f, z.toFloat()) + List(8) { 1f } + 0f
            }
        val path = floatArrayOf(0f, 1f, 0f, 0f, 1f, 3f)
        val wall = DepthWalls.extract(cells.toFloatArray(), path).single()
        assertTrue(wall.estimated)
        assertEquals(-.975f, wall.a.x, .1f)
        assertEquals(-.975f, wall.b.x, .1f)
        assertEquals(3f, (wall.a - wall.b).length(), .15f)
    }
}
