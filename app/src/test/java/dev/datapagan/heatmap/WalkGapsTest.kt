package dev.datapagan.heatmap

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Test

class WalkGapsTest {
    private val a = Pt(0f, 0f)
    private val b = Pt(4f, 0f)
    private val c = Pt(4f, 3f)
    private val d = Pt(0f, 3f)
    private val room = listOf(Wall(a, b), Wall(b, c), Wall(c, d), Wall(d, a))

    @Test
    fun closedRoomHasNoUnmatchedEndsButPartialRoomDoes() {
        assertEquals(emptyList<Pt>(), candidateWallEnds(room))
        assertEquals(setOf(a, d), candidateWallEnds(room.dropLast(1)).toSet())
        assertEquals(emptyList<Pt>(), candidateWallEnds(emptyList()))
    }

    @Test
    fun doorSegmentCountsAsConnectionButUnknownOpeningIsOnlyAFeedbackCandidate() {
        val left = Pt(1.5f, 0f)
        val right = Pt(2.4f, 0f)
        val walls = room.drop(1) + listOf(Wall(a, left), Wall(right, b))
        assertEquals(setOf(left, right), candidateWallEnds(walls).toSet())
        val explicitDoor = Wall(left, right, door = true)
        assertEquals(emptyList<Pt>(), candidateWallEnds(walls + explicitDoor))
        assertEquals(explicitDoor, (walls + explicitDoor).last())
    }

    @Test
    fun tJunctionAndNearbyCornerCountAsConnected() {
        val middle = Pt(2f, .04f)
        val free = Pt(2f, 1f)
        val nearlyB = Pt(4f, .06f)
        val walls = listOf(Wall(a, b), Wall(middle, free), Wall(nearlyB, c))
        assertEquals(setOf(a, c, free), candidateWallEnds(walls).toSet())
    }

    @Test
    fun duplicateAndReversedSegmentsDoNotHideUnmatchedEnds() {
        assertEquals(setOf(a, b), candidateWallEnds(listOf(Wall(a, b), Wall(b, a))).toSet())
    }

    @Test
    fun angledWallsAndInvalidSegmentsDoNotCreateArtificialClosure() {
        val angled = Pt(3f, 1f)
        val invalid = Wall(Pt(Float.NaN, 0f), d)
        val walls = listOf(Wall(a, b), Wall(b, angled), invalid, Wall(a, a))
        assertEquals(setOf(a, angled), candidateWallEnds(walls).toSet())
    }

    // Saving leaves all of these ends open, although others are within its 25 cm join distance.
    @Test
    fun nearbyEndsThatSavingLeavesOpenAreFlagged() {
        val parallel = listOf(Wall(a, b), Wall(Pt(0f, .2f), Pt(4f, .2f)))
        val jamb = Pt(2f, 0f)
        val beside = listOf(Wall(a, jamb), Wall(Pt(2.9f, 0f), b), Wall(Pt(2.2f, -2f), Pt(2.2f, 2f)))
        for (walls in listOf(parallel, beside)) assertEquals(walls, tidyWalls(walls))
        assertEquals(4, candidateWallEnds(parallel).size)
        assertEquals(true, jamb in candidateWallEnds(beside))
    }

    private val left = Pt(1.5f, 0f)
    private val right = Pt(2.4f, 0f)
    private val doorway = scanned(Wall(a, left), Wall(right, b), Wall(b, c), Wall(c, d), Wall(d, a))

    private fun scanned(vararg walls: Wall) = walls.map { it.copy(estimated = true) }

    private fun ends(walls: List<Wall>) = wallGaps(walls).map { setOf(it.a, it.b) }

    // Every offer closes, whichever way the person answers.
    private fun assertCloses(walls: List<Wall>) {
        for (gap in wallGaps(walls)) for (door in listOf(false, true)) {
            val after = walls + gap.copy(door = door)
            assertEquals(false, setOf(gap.a, gap.b) in ends(after))
            assertEquals(false, gap.a in candidateWallEnds(after))
            assertEquals(false, gap.b in candidateWallEnds(after))
        }
    }

    @Test
    fun doorwayInAStraightWallIsOneGap() {
        assertEquals(listOf(setOf(left, right)), ends(doorway))
        assertEquals(true, wallGaps(doorway).single().estimated)
        assertCloses(doorway)
    }

    @Test
    fun endFacingAWallReachesIt() {
        // Also onto a slightly slanted wall.
        for (far in listOf(2f, 2.1f)) {
            val walls = scanned(Wall(Pt(2f, -2f), Pt(far, 2f)), Wall(a, Pt(1f, 0f)))
            val gap = wallGaps(walls).single()
            assertEquals(Pt(1f, 0f), gap.a)
            assertEquals(0f, walls[0].distance(gap.b), 1e-4f)
            assertCloses(walls)
        }
    }

    @Test
    fun anOpenEndBeatsAHitJustShortOfIt() {
        val jamb = Pt(2.02f, -.13f)
        val walls = scanned(Wall(a, Pt(1f, 0f)), Wall(jamb, Pt(1.9f, 2f)))
        assertEquals(true, setOf(Pt(1f, 0f), jamb) in ends(walls))
    }

    @Test
    fun closedRoomsMissingCornersAndHandDrawnWallsAreNotQueried() {
        assertEquals(emptyList<Wall>(), wallGaps(scanned(*room.toTypedArray())))
        assertEquals(emptyList<Wall>(), wallGaps(scanned(Wall(a, Pt(3f, 0f)), Wall(Pt(4f, 1f), c))))
        assertEquals(emptyList<Wall>(), wallGaps(doorway.map { it.copy(estimated = false) }))
    }

    @Test
    fun wideGapsAreNotOffered() {
        val walls = scanned(Wall(a, Pt(1f, 0f)), Wall(Pt(5.1f, 0f), Pt(6f, 0f)))
        assertEquals(emptyList<Wall>(), wallGaps(walls))
    }

    @Test
    fun gapsDoNotPassThroughOrRunAlongWalls() {
        val across = Wall(Pt(2f, -1f), Pt(2f, 1f), estimated = true)
        for (door in listOf(false, true)) {
            val gaps = wallGaps(doorway.take(2) + across.copy(door = door))
            assertEquals(false, setOf(left, right) in gaps.map { setOf(it.a, it.b) })
            assertEquals(true, gaps.all { it.a.x == 2f || it.b.x == 2f })
        }
        // A wall 12 cm beside the line, alongside the end and beyond.
        val beside = scanned(Wall(a, left), Wall(Pt(1f, .12f), Pt(3f, .12f)))
        assertEquals(false, wallGaps(beside).any { it.a == left })
    }

    @Test
    fun rotatedPlansWork() {
        for (angle in listOf(.3f, .8f, 1.2f, 2.5f)) {
            val turn = Registration(a, a, cos(angle), sin(angle))
            val walls = doorway.map { it.copy(a = turn.map(it.a), b = turn.map(it.b)) }
            assertEquals(listOf(setOf(turn.map(left), turn.map(right))), ends(walls))
            assertCloses(walls)
        }
    }

    @Test
    fun wallsCrossingNearEitherEndStopTheGap() {
        val sides = scanned(Wall(Pt(-1f, 0f), Pt(0f, 0f)), Wall(Pt(.9f, 0f), Pt(2f, 0f)))
        for (x in listOf(.83f, .12f, .895f, .5f)) {
            val across = Wall(Pt(x, -1f), Pt(x, 1f))
            val plans = listOf(sides + across, sides + across.copy(door = true))
            for (walls in plans + plans.map { it.reversed() }) assertStopsAt(
                across,
                wallGaps(walls),
            )
        }
    }

    // Every gap ends on the crossing wall, not beyond it.
    private fun assertStopsAt(across: Wall, gaps: List<Wall>) {
        assertEquals(false, gaps.isEmpty())
        for (gap in gaps) {
            assertEquals(0f, across.distance(gap.b), 1e-4f)
            assertEquals(false, across.blocks(gap.a, gap.a + (gap.b - gap.a) * .99f))
        }
    }
}
