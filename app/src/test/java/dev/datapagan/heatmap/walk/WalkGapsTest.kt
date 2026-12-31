package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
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

    private fun straight(walls: List<Wall>) = wallGaps(walls).mapNotNull { it.singleOrNull() }

    private fun corners(walls: List<Wall>) = wallGaps(walls).filter { it.size == 2 }

    private fun ends(walls: List<Wall>) = straight(walls).map { setOf(it.a, it.b) }

    // Every offer closes, whichever way the person answers.
    private fun assertCloses(walls: List<Wall>) {
        for (gap in straight(walls)) for (door in listOf(false, true)) {
            val after = walls + gap.copy(door = door)
            assertEquals(false, setOf(gap.a, gap.b) in ends(after))
            assertEquals(false, gap.a in candidateWallEnds(after))
            assertEquals(false, gap.b in candidateWallEnds(after))
        }
    }

    @Test
    fun doorwayInAStraightWallIsOneGap() {
        assertEquals(listOf(setOf(left, right)), ends(doorway))
        assertEquals(true, straight(doorway).single().estimated)
        assertCloses(doorway)
    }

    @Test
    fun endFacingAWallReachesIt() {
        // Also onto a slightly slanted wall.
        for (far in listOf(2f, 2.1f)) {
            val walls = scanned(Wall(Pt(2f, -2f), Pt(far, 2f)), Wall(a, Pt(1f, 0f)))
            val gap = wallGaps(walls).single().single()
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
    fun closedRoomsAndHandDrawnWallsAreNotQueried() {
        assertEquals(emptyList<List<Wall>>(), wallGaps(scanned(*room.toTypedArray())))
        assertEquals(emptyList<List<Wall>>(), wallGaps(doorway.map { it.copy(estimated = false) }))
    }

    @Test
    fun wideGapsAreNotOffered() {
        val walls = scanned(Wall(a, Pt(1f, 0f)), Wall(Pt(5.1f, 0f), Pt(6f, 0f)))
        assertEquals(emptyList<List<Wall>>(), wallGaps(walls))
    }

    @Test
    fun gapsDoNotPassThroughOrRunAlongWalls() {
        val across = Wall(Pt(2f, -1f), Pt(2f, 1f), estimated = true)
        for (door in listOf(false, true)) {
            val gaps = straight(doorway.take(2) + across.copy(door = door))
            assertEquals(false, setOf(left, right) in gaps.map { setOf(it.a, it.b) })
            assertEquals(true, gaps.all { it.a.x == 2f || it.b.x == 2f })
        }
        // A wall 12 cm beside the line, alongside the end and beyond.
        val beside = scanned(Wall(a, left), Wall(Pt(1f, .12f), Pt(3f, .12f)))
        assertEquals(false, straight(beside).any { it.a == left })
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
                straight(walls),
            )
        }
    }

    // An L-shaped room with the corner at b missing.
    private val cut = Pt(3f, 0f)
    private val rise = Pt(4f, 1f)
    private val cornerless = scanned(Wall(a, cut), Wall(rise, c), Wall(c, d), Wall(d, a))

    @Test
    fun missingCornerIsOfferedAsTwoWalls() {
        for (angle in listOf(0f, .3f, 1.2f, 2.5f)) {
            val turn = Registration(a, a, cos(angle), sin(angle))
            val walls = cornerless.map { it.copy(a = turn.map(it.a), b = turn.map(it.b)) }
            val legs = wallGaps(walls).single()
            assertEquals(listOf(turn.map(cut), turn.map(rise)), legs.map { it.a })
            assertEquals(legs[0].b, legs[1].b)
            assertEquals(0f, (legs[0].b - turn.map(b)).length(), 1e-4f)
            assertEquals(true, legs.all { it.estimated && !it.door })
            assertEquals(emptyList<Pt>(), candidateWallEnds(walls + legs))
        }
    }

    @Test
    fun unlikelyCornersAreNotOffered() {
        // The lines meet behind one end.
        assertEquals(
            emptyList<List<Wall>>(),
            corners(scanned(Wall(a, Pt(5f, 0f)), Wall(rise, c))),
        )
        // Nearly parallel, though both lines do meet ahead, at (3, 0).
        val slant = scanned(Wall(Pt(-1f, 0f), a), Wall(Pt(6.96f, .6f), Pt(5.97f, .45f)))
        assertEquals(emptyList<List<Wall>>(), wallGaps(slant))
        // One leg would be 4.5 m.
        val far = scanned(Wall(Pt(-1f, 0f), a), Wall(Pt(4.5f, 2f), Pt(4.5f, 1f)))
        assertEquals(emptyList<List<Wall>>(), corners(far))
        for (door in listOf(false, true)) {
            val across = Wall(Pt(3.5f, -1f), Pt(3.5f, .5f), door)
            assertEquals(emptyList<List<Wall>>(), corners(cornerless + across))
        }
    }

    // Both ends open towards (0, 0) from one side only.
    @Test
    fun endsFacingAwayAreNotJoined() {
        val walls = scanned(Wall(Pt(2f, 0f), Pt(1f, 0f)), Wall(Pt(0f, 2f), Pt(0f, 1f)))
        // Their other ends face away: the lines only meet behind them.
        assertEquals(
            listOf(listOf(Pt(1f, 0f), Pt(0f, 1f))),
            corners(walls).map { l -> l.map { it.a } },
        )
    }

    @Test
    fun aDoorwayLyingInALegStopsTheCorner() {
        for ((from, to) in listOf(3.05f to 3.35f, 3.3f to 3.7f, 3.6f to 3.9f, 3.55f to 3.8f)) {
            val door = Wall(Pt(from, 0f), Pt(to, 0f), door = true)
            assertEquals(emptyList<List<Wall>>(), corners(cornerless + door))
        }
    }

    @Test
    fun aNearerWallEndStopsTheCorner() {
        for (door in listOf(false, true)) for (y in listOf(-1f, 1f)) {
            // Its end only touches the leg from (3, 0), which a straight gap already joins.
            val junction = Wall(Pt(3.5f, 0f), Pt(3.5f, y), door)
            assertEquals(true, setOf(cut, junction.a) in ends(cornerless + junction))
            assertEquals(emptyList<List<Wall>>(), corners(cornerless + junction))
        }
        // A wall end past the corner does not.
        val beyond = Wall(Pt(4.5f, 0f), Pt(5f, 0f))
        assertEquals(1, corners(cornerless + beyond).size)
    }

    @Test
    fun cornersThatAStraightGapCoversAreNotOffered() {
        // A 5 cm leg would be no wall: the other end reaches this one instead.
        val short = scanned(Wall(a, Pt(3.95f, 0f)), Wall(rise, c))
        assertEquals(listOf(listOf(Wall(rise, Pt(3.95f, 0f), estimated = true))), wallGaps(short))
        // Nor when the straight gap joins the same two ends, past where the lines meet.
        val bend = scanned(Wall(Pt(-1f, 0f), a), Wall(Pt(1.6f, .28f), Pt(1f, .14f)))
        assertEquals(listOf(Pt(1f, .14f)), straight(bend).map { it.b })
        assertEquals(emptyList<List<Wall>>(), corners(bend))
        // Nor when a wall end just beside that other line takes its straight gap elsewhere.
        val stub = Wall(Pt(4.1f, .5f), Pt(5f, .5f))
        assertEquals(emptyList<List<Wall>>(), corners(listOf(short[0], short[1], stub)))
        // Both ends already reach a wall that runs through the corner.
        val through = cornerless + Wall(Pt(3.5f, -.5f), Pt(4.5f, .5f))
        assertEquals(false, straight(through).isEmpty())
        assertEquals(emptyList<List<Wall>>(), corners(through))
    }

    @Test
    fun anEndWithTwoCornersIsAskedTheShortestFirst() {
        val walls = scanned(Wall(a, cut), Wall(Pt(5f, 3f), Pt(5f, 1f)), Wall(Pt(4f, 3f), rise))
        assertEquals(listOf(b, Pt(5f, 0f)), corners(walls).map { it[0].b })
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
