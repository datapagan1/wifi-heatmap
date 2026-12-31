package dev.datapagan.heatmap

import dev.datapagan.heatmap.evidence.clearOfPath
import dev.datapagan.heatmap.evidence.clearOfSpace
import dev.datapagan.heatmap.evidence.depthWalls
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

    private val none = FloatArray(0)

    private fun wall(x: Float, from: Float, to: Float) =
        Wall(Pt(x, from), Pt(x, to), estimated = true)

    // Raw depth saw through the cells at x for these z cells, and hit nothing there.
    private fun seenThrough(x: Int, z: IntRange) =
        z.flatMap { listOf(x.toFloat(), it.toFloat()) + List(8) { 0f } + 5f }.toFloatArray()

    private fun List<Wall>.spans() = map { minOf(it.a.y, it.b.y) to maxOf(it.a.y, it.b.y) }

    @Test
    fun smoothedDepthCanNeitherRemoveNorMoveARawWall() {
        for (raw in listOf(wall(.025f, 0f, 4f), wall(.025f, 4f, 0f))) {
            for (cells in listOf(none, seenThrough(2, 0..80))) {
                val mixed =
                    listOf(
                        emptyList(), // smoothed depth saw through the wall
                        listOf(wall(.125f, 0f, 4f)), // seen a little beside it
                        listOf(wall(.125f, 4f, 0f)),
                        listOf(wall(.125f, 1f, 2f)),
                        listOf(wall(.1f, 0f, 1.5f), wall(.1f, 2.5f, 4f)),
                    )
                for (both in mixed) {
                    val (sure, unsure) = depthWalls(listOf(raw), both, cells, none)
                    assertEquals(listOf(raw), sure)
                    assertTrue(unsure.isEmpty())
                }
            }
        }
    }

    @Test
    fun rawWallsAreExactlyWhatRawDepthGivesAlone() {
        val raw = listOf(Wall(Pt(0f, 0f), Pt(4f, 0f), estimated = true))
        // Corners that would shorten, extend or turn the raw wall.
        for (corner in
            listOf(
                Wall(Pt(3.8f, .05f), Pt(3.8f, 2f), estimated = true),
                Wall(Pt(4.2f, .05f), Pt(4.2f, 2f), estimated = true),
                Wall(Pt(4f, 0f), Pt(4.1f, 3f), estimated = true),
            )) {
            val (sure, unsure) = depthWalls(raw, listOf(corner), none, none)
            assertEquals(depthWalls(raw, emptyList(), none, none).first, sure)
            assertEquals(raw, sure)
            assertEquals(1, unsure.size)
        }
    }

    @Test
    fun smoothedDepthExtendsRawWallsButNotThroughOpenSpaceOrThePath() {
        val raw = listOf(wall(.025f, 0f, 1f))
        fun added(raw: List<Wall>, both: Wall, cells: FloatArray, route: FloatArray = none) =
            depthWalls(raw, listOf(both), cells, route).second.spans()
        val long = wall(.025f, 0f, 4f)
        val rest = added(raw, long, none).single()
        assertEquals(1f, rest.first, .06f)
        assertEquals(4f, rest.second, .001f)
        assertEquals(listOf(0f to 4f), added(emptyList(), long, none)) // no raw depth at all
        // An opening that raw depth saw between two raw walls stays open.
        val sides = listOf(wall(.025f, 0f, 1.5f), wall(.025f, 2.5f, 4f))
        assertTrue(added(sides, long, seenThrough(0, 30..49)).isEmpty())
        assertTrue(added(raw, long, none, floatArrayOf(0f, -1f, 2f, 0f, 1f, 2f)).isEmpty())
        // The path and raw free space count against raw walls too.
        val across = floatArrayOf(0f, -1f, .5f, 0f, 1f, .5f)
        assertTrue(depthWalls(raw, emptyList(), none, across).first.isEmpty())
        assertTrue(depthWalls(raw, emptyList(), seenThrough(0, 0..20), none).first.isEmpty())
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
