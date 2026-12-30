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
    fun rawWallsStayAndRawFreeSpaceAndThePathCountAgainstAllWalls() {
        fun wall(x: Float, from: Float, to: Float) = Wall(Pt(x, from), Pt(x, to), estimated = true)
        fun result(raw: List<Wall>, both: List<Wall>, cells: FloatArray, route: FloatArray) =
            depthWalls(raw, both, cells, route).map {
                minOf(it.a.y, it.b.y) to maxOf(it.a.y, it.b.y)
            }
        val none = FloatArray(0)
        val raw = listOf(wall(0f, 0f, 3f))
        assertEquals(listOf(0f to 3f), result(raw, emptyList(), none, none)) // smoothed saw through
        assertEquals(listOf(0f to 3f), result(emptyList(), raw, none, none)) // no raw depth at all
        assertEquals(listOf(0f to 4f), result(raw, listOf(wall(.05f, 1f, 4f)), none, none))
        // Raw depth saw through the last two metres, whichever source the wall came from.
        val open =
            (40..80).flatMap { listOf(0f, it.toFloat()) + List(8) { 0f } + 5f }.toFloatArray()
        for (walls in
            listOf(
                raw to emptyList(),
                emptyList<Wall>() to listOf(wall(.02f, 0f, 4f)),
            )) assertEquals(
            1.95f,
            result(walls.first, walls.second, open, none).single().second,
            .06f,
        )
        val across = floatArrayOf(0f, -1f, 1f, 0f, 1f, 1f)
        assertTrue(result(raw, raw, none, across).isEmpty())
    }

    @Test
    fun surfacesMayNotCrossSpaceThatDepthSawThrough() {
        // Cells along x = 0 for z from 0 to 4 m: open ones, else solid above the lowest band.
        fun cells(solid: Float = 1f, open: (Int) -> Boolean) =
            (0..80)
                .flatMap {
                    val hit = if (open(it)) .1f else solid
                    listOf(0f, it.toFloat(), 9f) + List(7) { hit } + 1f
                }
                .toFloatArray()
        val walls = listOf(Wall(Pt(.02f, 0f), Pt(.02f, 4f), estimated = true))
        fun parts(cells: FloatArray) =
            walls.clearOfSpace(cells).map {
                assertTrue(it.estimated)
                it.a.y to it.b.y
            }
        val whole = listOf(0f to 4f)
        assertEquals(whole, parts(FloatArray(0)))
        assertEquals(whole, parts(cells { false }))
        assertEquals(whole, parts(cells { it % 10 < 3 })) // noise
        assertTrue(parts(cells { true }).isEmpty())
        assertTrue(parts(cells { it % 10 < 6 }).isEmpty()) // short, but most of it

        // A doorway of 1 m, and an opening of 1.5 m at one end.
        val door = parts(cells { it in 30 until 50 })
        assertEquals(2, door.size)
        assertEquals(1.45f, door[0].second, .06f)
        assertEquals(2.5f, door[1].first, .06f)
        val end = parts(cells { it < 30 }).single()
        assertEquals(1.5f, end.first, .06f)
        assertEquals(4f, end.second, .001f)
        // The rest beside an opening is too short for a wall.
        assertTrue(parts(cells { it in 5 until 75 }).isEmpty())
    }
}
