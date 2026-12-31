package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import java.util.Random
import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CornerTest {
    private val houses = listOf(0f, 17f, 45f, 70f, 88f)

    private fun wall(x: Float, y: Float, u: Float, v: Float) =
        Wall(Pt(x, y), Pt(u, v), estimated = true)

    // Turns the house, then puts each end up to 5 cm along and 2.5 cm across the wall off.
    private fun scan(plan: List<Wall>, degrees: Float): List<Wall> {
        val random = Random(degrees.toLong())
        val angle = degrees * PI.toFloat() / 180
        val turn = Registration(Pt(0f, 0f), Pt(0f, 0f), cos(angle), sin(angle))
        return plan.map {
            val a = turn.map(it.a)
            val b = turn.map(it.b)
            val u = (b - a) * (1f / (b - a).length())
            fun noisy(p: Pt) =
                p +
                    u * (random.nextFloat() * .1f - .05f) +
                    Pt(-u.y, u.x) * (random.nextFloat() * .05f - .025f)
            it.copy(a = noisy(a), b = noisy(b))
        }
    }

    private fun corners(walls: List<Wall>) =
        walls.flatMap { listOf(it.a, it.b) }.groupingBy { it }.eachCount().filterValues { it > 1 }

    private fun angle(w: Wall) = atan2(w.b.y - w.a.y, w.b.x - w.a.x)

    private fun assertSquare(walls: List<Wall>) {
        for (w in walls) {
            val off = (angle(w) - angle(walls[0])).IEEErem(PI.toFloat() / 2)
            assertEquals(0f, off, 1e-3f)
        }
    }

    @Test
    fun adjoiningRoomsShareCorners() {
        val plan =
            listOf(
                wall(0f, 0f, 8f, 0f),
                wall(8f, 0f, 8f, 3f),
                wall(8f, 3f, 0f, 3f),
                wall(0f, 3f, 0f, 0f),
                wall(4f, 0f, 4f, 3f),
            )
        for (degrees in houses) {
            val walls = tidyWalls(scan(plan, degrees))
            assertEquals(5, walls.size)
            assertEquals(4, corners(walls).size)
            // The dividing wall ends exactly on the two long walls, which stay whole.
            assertEquals(0f, walls[0].distance(walls[4].a), 1e-5f)
            assertEquals(0f, walls[2].distance(walls[4].b), 1e-5f)
            assertSquare(walls)
        }
    }

    @Test
    fun lShapedRoomAndMissingWall() {
        val plan =
            listOf(
                wall(0f, 0f, 5f, 0f),
                wall(5f, 0f, 5f, 2f),
                wall(5f, 2f, 2f, 2f),
                wall(2f, 2f, 2f, 4f),
                wall(2f, 4f, 0f, 4f),
                wall(0f, 4f, 0f, 0f),
            )
        for (degrees in houses) {
            val walls = tidyWalls(scan(plan, degrees))
            assertEquals(6, walls.size)
            assertEquals(6, corners(walls).size)
            assertSquare(walls)
            val open = tidyWalls(scan(plan.drop(1), degrees))
            assertEquals(5, open.size)
            assertEquals(4, corners(open).size)
        }
    }

    @Test
    fun doorwaysStayOpen() {
        // A 90 cm door in the middle of the bottom wall and one 45 cm from the top right corner.
        // The 80 cm gap on the left starts right at a corner.
        val plan =
            listOf(
                wall(0f, 0f, 2f, 0f),
                wall(2.9f, 0f, 5f, 0f),
                wall(5f, 0f, 5f, 3f),
                wall(5f, 3f, 4.55f, 3f),
                wall(3.65f, 3f, 0f, 3f),
                wall(0f, 3f, 0f, .8f),
            )
        for (degrees in houses) {
            val walls = tidyWalls(scan(plan, degrees))
            assertEquals(.9f, (walls[1].a - walls[0].b).length(), .11f)
            assertEquals(.9f, (walls[4].a - walls[3].b).length(), .11f)
            assertEquals(.8f, walls[0].distance(walls[5].b), .08f)
            assertEquals(3, corners(walls).size)
        }
    }

    @Test
    fun openingBesideAWallIsNotNarrowed() {
        // A wall runs 20 cm inside the doorway: the jamb must not stretch to it.
        val walls = listOf(wall(0f, 0f, 2f, 0f), wall(2.9f, 0f, 5f, 0f), wall(2.2f, -2f, 2.2f, 2f))
        assertEquals(walls, tidyWalls(walls))
    }

    @Test
    fun angledWallsStayAngled() {
        for (degrees in listOf(20f, 45f)) {
            val angle = degrees * PI.toFloat() / 180
            val end = Pt(4f + 2 * cos(angle), .03f + 2 * sin(angle))
            val walls =
                tidyWalls(
                    listOf(
                        wall(0f, 0f, 3.95f, 0f),
                        wall(4f, .03f, end.x, end.y),
                        wall(0f, .05f, 0f, 3f),
                    )
                )
            assertEquals(angle, angle(walls[1]), 1e-3f)
            assertEquals(2, corners(walls).size)
        }
    }

    @Test
    fun emptyAndSingleWall() {
        assertEquals(emptyList<Wall>(), tidyWalls(emptyList()))
        val single = tidyWalls(listOf(wall(1f, 2f, 3f, 2.5f))).single()
        assertTrue((single.a - Pt(1f, 2f)).length() < 1e-4f)
        assertTrue((single.b - Pt(3f, 2.5f)).length() < 1e-4f)
        assertTrue(single.estimated)
    }
}
