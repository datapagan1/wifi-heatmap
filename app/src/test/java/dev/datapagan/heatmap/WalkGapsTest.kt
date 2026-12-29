package dev.datapagan.heatmap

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
}
