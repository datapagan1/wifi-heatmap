package dev.datapagan.heatmap

import dev.datapagan.heatmap.plan.PlanEditor
import dev.datapagan.heatmap.plan.Snap
import dev.datapagan.heatmap.plan.SnapTo
import dev.datapagan.heatmap.plan.erased
import dev.datapagan.heatmap.plan.isRectangle
import dev.datapagan.heatmap.plan.length
import dev.datapagan.heatmap.plan.moved
import dev.datapagan.heatmap.plan.roomAt
import dev.datapagan.heatmap.plan.snap
import dev.datapagan.heatmap.plan.withoutEstimates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallEditsTest {
    private val square = room(Pt(0f, 0f), Pt(4f, 4f))

    private fun List<Wall>.ends() = flatMap { listOf(it.a, it.b) }.toSet()

    private fun near(expected: Pt, actual: Pt) =
        assertEquals(0f, (expected - actual).length(), .02f)

    private var tool = "Select"

    private fun editor(walls: List<Wall>) =
        PlanEditor({ "%.2f m".format(it) }, { tool }).also { e ->
            e.walls = walls
            e.commit = { e.walls = it }
        }

    @Test
    fun joinedWallsFollowASharedCorner() {
        val moved = square.moved(mapOf(Pt(4f, 4f) to Pt(5f, 4.5f)))!!
        assertEquals(setOf(Pt(0f, 0f), Pt(0f, 4f), Pt(4f, 0f), Pt(5f, 4.5f)), moved.ends())
        assertNull(square.moved(mapOf(Pt(4f, 4f) to Pt(4f, 0f))))
    }

    @Test
    fun doorKeepsItsWidthAndPlaceOrRefuses() {
        val walls = listOf(Wall(Pt(0f, 0f), Pt(4f, 0f))).insertDoor(Pt(1f, 0f))
        val longer = walls.moved(mapOf(Pt(4f, 0f) to Pt(6f, 0f)))!!.single { it.door }
        near(Pt(.55f, 0f), longer.a)
        near(Pt(1.45f, 0f), longer.b)
        val other = walls.moved(mapOf(Pt(0f, 0f) to Pt(-1f, 0f)))!!.single { it.door }
        near(Pt(.55f, 0f), other.a)
        assertNull(walls.moved(mapOf(Pt(4f, 0f) to Pt(1f, 0f))))
        val turned = walls.moved(mapOf(Pt(4f, 0f) to Pt(0f, 4f)))!!.single { it.door }
        near(Pt(0f, .55f), turned.a)
        near(Pt(0f, 1.45f), turned.b)
    }

    @Test
    fun wallEndingAlongAMovedWallStaysOnIt() {
        val inner = Wall(Pt(0f, 2f), Pt(4f, 2f))
        val stub = Wall(Pt(1f, 2f), Pt(1f, 3f))
        val walls = square + inner + stub
        val right = mapOf(Pt(4f, 0f) to Pt(6f, 0f), Pt(4f, 4f) to Pt(6f, 4f))
        assertTrue(Wall(Pt(0f, 2f), Pt(6f, 2f)) in walls.moved(right)!!)
        val by = Pt(1f, 1f)
        val all = square.ends().associateWith { it + by }
        assertTrue(Wall(stub.a + by, stub.b) in walls.moved(all)!!)
    }

    @Test
    fun joinedWallsNeverCross() {
        assertNull(square.moved(mapOf(Pt(4f, 4f) to Pt(-2f, 1f))))
    }

    @Test
    fun roomIsTheSmallestClearLoop() {
        val rooms = square + room(Pt(4f, 0f), Pt(8f, 4f))
        val both = rooms.resolveOpenings()
        assertEquals(room(Pt(4f, 0f), Pt(8f, 4f)).ends(), both.roomAt(Pt(6f, 2f))!!.toSet())
        assertEquals(square.ends(), both.roomAt(Pt(2f, 2f))!!.toSet())
        assertNull(both.roomAt(Pt(9f, 2f)))
        assertNull(square.drop(1).roomAt(Pt(2f, 2f)))
        // Another wall inside makes it unclear which room is meant.
        assertNull((square + Wall(Pt(2f, 0f), Pt(2f, 3f))).roomAt(Pt(1f, 2f)))
        assertNull((square + Wall(Pt(1f, -1f), Pt(1f, 9f))).roomAt(Pt(3f, 2f)))
        // A wall from side to side makes two rooms.
        val halves = square + Wall(Pt(2f, 0f), Pt(2f, 4f))
        assertEquals(room(Pt(0f, 0f), Pt(2f, 4f)).ends(), halves.roomAt(Pt(1f, 2f))!!.toSet())
        // Doors belong to the wall.
        assertEquals(4, square.insertDoor(Pt(2f, 0f)).roomAt(Pt(2f, 2f))!!.size)
        // A smaller room against the same wall, from the same corner.
        val small = square + room(Pt(0f, 0f), Pt(2f, -2f))
        assertEquals(4, small.roomAt(Pt(1f, -1f))!!.size)
        assertEquals(square.ends(), small.roomAt(Pt(1f, 1f))!!.toSet())
    }

    @Test
    fun snapsToCornerThenWallThenStraightThenGrid() {
        val from = Pt(6f, 4.1f)
        assertEquals(Snap(Pt(4f, 4f), SnapTo.Corner), square.snap(Pt(4.2f, 4.1f), .4f, from, true))
        val side = square.snap(Pt(4.2f, 2.9f), .4f)
        assertEquals(SnapTo.Side, side.to)
        near(Pt(4f, 3f), side.p)
        assertEquals(
            Snap(Pt(6f, 7.1f), SnapTo.Straight),
            square.snap(Pt(6.1f, 7f), .4f, from, true),
        )
        assertEquals(Snap(Pt(9f, 9f), SnapTo.Grid), square.snap(Pt(9.1f, 8.9f), .4f))
        near(Pt(9.1f, 8.9f), square.snap(Pt(9.11f, 8.89f), .1f).p)
        val held = Snap(Pt(4f, 4f), SnapTo.Corner)
        assertEquals(held, square.snap(Pt(4.5f, 4f), .4f, held = held))
        assertEquals(SnapTo.Corner, square.snap(Pt(4.3f, 4f), .4f).to)
        assertTrue(square.snap(Pt(4.5f, 4f), .4f).to != SnapTo.Corner)
    }

    @Test
    fun straightLineMeetsAWallWhereItCrosses() {
        val snap = square.snap(Pt(4.1f, 2.6f), .4f, Pt(7f, 2.4f), true)
        assertEquals(SnapTo.Side, snap.to)
        near(Pt(4f, 2.4f), snap.p)
    }

    @Test
    fun editorDrawsMovesAndSizesInOneStepEach() {
        tool = "Wall"
        val e = editor(square)
        e.reach = .4f
        assertTrue(e.begin(Pt(4.1f, .1f)))
        e.dragTo(Pt(7.1f, .1f))
        assertEquals("3.00 m · 0° · Straight", e.draft!!.note)
        assertEquals(square, e.walls)
        e.end(true)
        assertEquals(Wall(Pt(4f, 0f), Pt(7f, 0f)), e.walls.last())
        assertTrue(e.resize(2f, 90f))
        near(Pt(4f, -2f), e.walls.last().b)

        tool = "Select"
        e.pick(Pt(2f, 2f))
        assertTrue(e.isRoom)
        assertTrue(e.resize(5f, 3f))
        assertEquals("5.00 m × 3.00 m", e.describe())
        assertFalse(e.begin(Pt(9f, 9f)))
        assertTrue(e.begin(Pt(2f, 1f)))
        e.dragTo(Pt(8f, 8f))
        e.end(false)
        assertNull(e.draft)
        assertEquals("5.00 m × 3.00 m", e.describe())
    }

    @Test
    fun joinedWallMovesSidewaysAndRoomCornerStaysSquare() {
        val e = editor(square)
        e.reach = .4f
        e.pick(Pt(4f, 2f))
        e.begin(Pt(4f, 2f))
        e.dragTo(Pt(5f, 3f))
        e.end(true)
        assertEquals(room(Pt(0f, 0f), Pt(5f, 4f)).ends(), e.walls.ends())
        e.pick(Pt(2f, 2f))
        e.begin(Pt(5f, 4f))
        e.dragTo(Pt(6f, 6f))
        e.end(true)
        assertEquals(room(Pt(0f, 0f), Pt(6f, 6f)).ends(), e.walls.ends())
        assertTrue(e.picked.isRectangle())
        e.pick(Pt(0f, 3f))
        assertFalse(e.nudge(Pt(0f, .05f)))
        assertTrue(e.nudge(Pt(.05f, 0f)))
        assertTrue(e.walls.roomAt(Pt(2f, 2f))!!.isRectangle())
    }

    @Test
    fun deletingARoomKeepsTheWallOfItsNeighbour() {
        val e = editor((square + room(Pt(4f, 0f), Pt(8f, 4f))).resolveOpenings())
        e.pick(Pt(2f, 2f))
        e.remove()
        assertEquals(4, e.walls.size)
        assertNotNull(e.walls.roomAt(Pt(6f, 2f)))
        e.pick(Pt(6f, 0f))
        e.remove()
        assertEquals(3, e.walls.size)
    }

    @Test
    fun erasedDoorClosesTheWall() {
        val wall = Wall(Pt(0f, 0f), Pt(4f, 0f))
        val erased = listOf(wall).insertDoor(Pt(2f, 0f)).erased(Pt(2f, .1f)).single()
        assertEquals(setOf(wall.a, wall.b), setOf(erased.a, erased.b))
        assertFalse(erased.door)
        assertEquals(3, square.erased(Pt(2f, 0f)).size)
        assertEquals(square, square.erased(Pt(2f, 2f)))
    }

    // One long wall, with a room against its middle.
    private val long = Wall(Pt(0f, 0f), Pt(4f, 0f))
    private val against =
        listOf(Pt(1f, 0f), Pt(1f, 2f), Pt(3f, 2f), Pt(3f, 0f)).zipWithNext { a, b -> Wall(a, b) }

    @Test
    fun roomAgainstALongerWallIsEditedWithoutLeavingIt() {
        val e = editor(against + long)
        e.pick(Pt(2f, 1f))
        assertEquals(4, e.picked.size)
        assertTrue(e.nudge(Pt(-.5f, 0f)))
        assertTrue(Wall(Pt(.5f, 0f), Pt(.5f, 2f)) in e.walls)
        assertFalse(e.nudge(Pt(0f, .5f)))
        assertTrue(e.resize(3f, 3f) && e.picked.isRectangle())
        assertEquals("3.00 m × 3.00 m", e.describe())
        assertTrue(long in e.walls && e.picked.count { it.y == 0f } == 2)
        e.pick(Pt(2f, 1f))
        e.remove()
        assertEquals(listOf(long), e.walls)
    }

    @Test
    fun deletingALargeRoomKeepsTheWallAPartOfWhichIsShared() {
        val large = room(Pt(0f, 0f), Pt(4f, -4f))
        val e =
            editor(large + room(Pt(0f, 0f), Pt(1f, 1f)).filterNot { it.a.y == 0f && it.b.y == 0f })
        assertEquals(4, e.walls.roomAt(Pt(2f, -2f))!!.size)
        e.pick(Pt(2f, -2f))
        e.remove()
        assertEquals(4, e.walls.size)
        assertNotNull(e.walls.roomAt(Pt(.5f, .5f)))
        assertNotNull((large + against).insertDoor(Pt(2f, 0f)).roomAt(Pt(2f, 1f)))
    }

    @Test
    fun looseWallNeverNewlyCrossesButMayTouch() {
        val post = Wall(Pt(1f, 1f), Pt(1f, 3f))
        val walls = listOf(Wall(Pt(0f, 0f), Pt(2f, 0f)), post)
        fun at(y: Float) = walls.moved(mapOf(Pt(0f, 0f) to Pt(0f, y), Pt(2f, 0f) to Pt(2f, y)))
        assertNull(at(2f))
        assertNull(walls.moved(mapOf(Pt(2f, 0f) to Pt(2f, 4f))))
        assertNotNull(at(1f))
        assertNotNull(at(4f))
    }

    @Test
    fun hugeSizesAreRefusedAndDoorsNeverStretch() {
        val big = Float.MAX_VALUE
        assertNull(listOf(long).moved(mapOf(long.a to Pt(big, big), long.b to Pt(-big, -big))))
        val e = editor(listOf(long))
        e.pick(Pt(2f, 0f))
        for (size in listOf(big, Float.POSITIVE_INFINITY, Float.NaN, 1e6f)) {
            assertFalse(e.resize(size, 0f))
        }
        assertEquals(listOf(long), e.walls)
        val walls = listOf(long).insertDoor(Pt(2f, 0f), 1f)
        val door = walls.moved(mapOf(long.b to Pt(4.005f, 0f)))!!.single { it.door }
        assertEquals(1f, door.length(), 1e-5f)
        val only = listOf(long.copy(door = true))
        assertNull(only.moved(mapOf(long.b to Pt(4.005f, 0f))))
        assertNotNull(only.moved(mapOf(long.a to Pt(0f, 1f), long.b to Pt(4f, 1f))))
        assertFalse(only.erased(Pt(2f, 0f)).single().door)
    }

    @Test
    fun releasingWhereItDoesNotFitChangesNothing() {
        val e = editor(square)
        e.reach = .1f
        e.pick(Pt(4f, 2f))
        e.begin(Pt(4f, 4f))
        e.dragTo(Pt(5f, 5f))
        assertTrue(e.draft!!.walls != square)
        e.dragTo(Pt(-2f, 1f))
        assertEquals("Does not fit here", e.draft!!.note)
        e.end(true)
        assertEquals(square, e.walls)
        assertNull(e.draft)
    }

    @Test
    fun aWallAcrossAMissingSideDoesNotCloseTheRoom() {
        val e = editor(against + long + Wall(Pt(4.75f, -1f), Pt(4.75f, 1f)))
        e.pick(Pt(2f, 1f))
        assertFalse(e.nudge(Pt(2.5f, 0f)))
        assertTrue(e.nudge(Pt(1f, 0f)))
    }

    @Test
    fun doorsStayWhileADrawnWallHoldsThem() {
        val guess = Wall(Pt(0f, 0f), Pt(2f, 0f), estimated = true)
        val drawn = Wall(Pt(0f, 0f), Pt(2f, 0f))
        val door = Wall(Pt(2f, 0f), Pt(3f, 0f), door = true)
        val beyond = Wall(Pt(3f, 0f), Pt(4f, 0f))
        // Overlapping walls in any order, then a drawn wall on the other side of the door.
        assertEquals(listOf(door, drawn), listOf(guess, door, drawn).withoutEstimates())
        assertEquals(listOf(drawn, door), listOf(drawn, door, guess).withoutEstimates())
        assertEquals(listOf(door, drawn), listOf(door, guess, drawn).withoutEstimates())
        assertEquals(listOf(door, beyond), listOf(guess, door, beyond).withoutEstimates())
        assertEquals(emptyList<Wall>(), listOf(guess, door).withoutEstimates())
        assertEquals(listOf(door), listOf(door).withoutEstimates())
        // Overlapping doors on one drawn wall, and a door behind a door.
        val wider = Wall(Pt(2f, 0f), Pt(3.2f, 0f), door = true)
        val next = Wall(Pt(3f, 0f), Pt(4f, 0f), door = true)
        for ((one, other) in listOf(door to wider, wider to door, door to next, next to door)) {
            val kept = listOf(drawn, one, other)
            assertEquals(kept, listOf(drawn, one, guess, other).withoutEstimates())
            assertEquals(emptyList<Wall>(), listOf(one, guess, other).withoutEstimates())
        }
        // A drawn wall around the corner does not hold the door.
        val corner = Wall(Pt(3f, 0f), Pt(3f, 2f))
        assertEquals(listOf(corner), listOf(guess, door, corner).withoutEstimates())
    }
}
