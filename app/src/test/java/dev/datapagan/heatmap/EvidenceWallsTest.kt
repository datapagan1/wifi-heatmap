package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceWallsTest {
    @Test
    fun crossingEndsAndCollinearPathAreRejectedButGapsAreUnknown() {
        val wall = Wall(Pt(0f, 0f), Pt(0f, 4f), estimated = true)
        val walls = listOf(wall)
        assertTrue(walls.clearOfPath(floatArrayOf(0f, .2f, .4f, 0f, -2f, 3.5f)).isEmpty())
        assertTrue(walls.clearOfPath(floatArrayOf(0f, 0f, 2f)).isEmpty())
        assertTrue(walls.clearOfPath(floatArrayOf(0f, 0f, 1f, 0f, 0f, 3f)).isEmpty())
        assertTrue(walls.clearOfPath(floatArrayOf(0f, -1f, 0f, 0f, 1f, 0f)).isEmpty())
        assertEquals(walls, walls.clearOfPath(floatArrayOf(0f, -1f, 2f, 1f, 1f, 2f)))
        assertEquals(walls, walls.clearOfPath(floatArrayOf(0f, 1f, 0f, 0f, 1f, 4f)))
    }

    @Test
    fun surfacesMayNotCrossSpaceThatDepthSawThrough() {
        // Cells along x = 0 for z from 0 to 4 m, with hits in the bands above the lowest.
        fun cells(length: Int, hit: Float, pass: Float) =
            (0 until length)
                .flatMap { listOf(0f, it.toFloat(), 9f) + List(7) { hit } + pass }
                .toFloatArray()
        val walls = listOf(Wall(Pt(.02f, 0f), Pt(.02f, 4f), estimated = true))
        assertTrue(walls.clearOfSpace(cells(80, 0f, 1f)).isEmpty())
        assertTrue(walls.clearOfSpace(cells(80, .1f, 1f)).isEmpty())
        assertTrue(walls.clearOfSpace(cells(45, 0f, 1f)).isEmpty())
        // Seen as solid, open for less than half its length, or not seen at all.
        assertEquals(walls, walls.clearOfSpace(cells(80, .5f, 1f)))
        assertEquals(walls, walls.clearOfSpace(cells(30, 0f, 1f)))
        assertEquals(walls, walls.clearOfSpace(FloatArray(0)))
    }
}
