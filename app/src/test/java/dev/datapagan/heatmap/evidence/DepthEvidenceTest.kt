package dev.datapagan.heatmap.evidence

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthEvidenceTest {
    private fun rows(grid: DepthEvidence) =
        grid.snapshot().toList().chunked(11).associateBy { it[0].toInt() to it[1].toInt() }

    @Test
    fun signedCoordinatesAndPerFrameMaxima() {
        val grid = DepthEvidence()
        repeat(3) { grid.updateFloor(0f) }
        val origin = EvidencePoint(-1.025f, 1.1f, 0.025f)
        val hit = EvidencePoint(-.025f, 1.1f, .025f)
        repeat(5) { grid.add(origin, hit, 255) }
        grid.finishFrame()
        val first = rows(grid)
        assertEquals(.8f, first.getValue(-1 to 0)[6], .0001f)
        assertEquals(0f, first.getValue(-1 to 0)[10], .0001f)
        assertTrue(first.getValue(-12 to 0)[10] > 0)
        assertFalse(first.containsKey(0 to 0))
        grid.add(origin, hit, 255)
        grid.finishFrame()
        assertEquals(1.6f, rows(grid).getValue(-1 to 0)[6], .0001f)
    }

    @Test
    fun freeRayClipsHeightAndStopsBeforeSurface() {
        val grid = DepthEvidence()
        repeat(3) { grid.updateFloor(0f) }
        grid.add(EvidencePoint(.025f, 2.6f, .025f), EvidencePoint(2.025f, .1f, .025f), 255)
        grid.finishFrame()
        // The range is >3m, so neither the hit nor free observations are accepted.
        assertTrue(rows(grid).isEmpty())
        grid.add(EvidencePoint(.025f, 2.6f, .025f), EvidencePoint(1.025f, .6f, .025f), 255)
        grid.finishFrame()
        val cells = rows(grid)
        assertFalse(cells.containsKey(0 to 0))
        assertTrue(cells.getValue(10 to 0)[10] > 0f)
        assertFalse(cells.containsKey(19 to 0))
        assertTrue(cells.getValue(20 to 0)[4] > 0f)
        assertEquals(0f, cells.getValue(20 to 0)[10], .001f)
    }

    @Test
    fun lowConfidenceAndMissingFloorDoNotBecomeEvidence() {
        val grid = DepthEvidence()
        val o = EvidencePoint(0f, 1f, 0f)
        val h = EvidencePoint(1f, 1f, 0f)
        grid.add(o, h, 255)
        grid.finishFrame()
        assertTrue(rows(grid).isEmpty())
        repeat(3) { grid.updateFloor(0f) }
        grid.add(o, h, 127)
        grid.reject()
        grid.finishFrame()
        assertTrue(rows(grid).isEmpty())
        grid.add(o, h, 128)
        grid.finishFrame()
        assertTrue(grid.usable)
        assertTrue(grid.report.contains("0 floor changes"))
    }

    @Test
    fun diagnosticsSeparatePixelAndHeightRejectionFromHits() {
        val grid = DepthEvidence()
        repeat(3) { grid.updateFloor(0f) }
        val origin = EvidencePoint(0f, 1f, 0f)
        grid.reject(2, 3)
        grid.add(origin, EvidencePoint(4f, 1f, 0f), 255)
        grid.add(origin, EvidencePoint(1f, 2.2f, 0f), 255)
        grid.add(origin, EvidencePoint(1f, 1f, 0f), 255)
        grid.finishFrame()
        assertTrue(
            grid.report,
            grid.report.contains(
                "2 no depth · 3 low confidence · 1 invalid/range · 1 outside hit height (of these 1 free-only rays)"
            ),
        )
        assertTrue(grid.report, grid.report.contains("Evidence-cell area:"))
        repeat(3) { grid.updateFloor(.2f) }
        assertTrue(grid.report, grid.report.contains("Largest floor rise/drop: 20/0 cm"))
    }

    @Test
    fun finalFloorMismatchIsReportedWithoutLosingEvidence() {
        val grid = DepthEvidence()
        repeat(3) { grid.updateFloor(0f) }
        grid.add(EvidencePoint(0f, 1f, 0f), EvidencePoint(1f, 1f, 0f), 255)
        grid.finishFrame()
        assertTrue(grid.usable)
        val before = grid.snapshot()
        assertArrayEquals(before, grid.snapshot(-.2f), 0f)
        assertTrue(grid.usable)
        assertTrue(grid.report.contains("final floor reference differs"))
    }

    @Test
    fun tableReferenceIsRejectedOrRecoverableWhenTrueFloorAppears() {
        assertFalse(plausibleEvidenceFloor(0f, -.7f))
        assertTrue(plausibleEvidenceFloor(0f, -1.4f))
        assertFalse(plausibleEvidenceFloor(0f, -2.2f))
        val grid = DepthEvidence()
        // Even a mistaken accepted floor cannot permanently prevent the whole walk.
        repeat(3) { grid.updateFloor(-.7f) }
        grid.add(EvidencePoint(0f, 0f, 0f), EvidencePoint(1f, 0f, 0f), 255)
        grid.finishFrame()
        assertTrue(grid.usable)
        repeat(500) {
            grid.updateFloor(-1.4f)
            grid.add(EvidencePoint(3f, 0f, 0f), EvidencePoint(4f, 0f, 0f), 255)
            grid.finishFrame()
        }
        assertTrue(grid.usable)
        assertTrue(grid.report.contains("1 floor changes · 1 floor restarts"))
        assertTrue(grid.report.contains("earlier evidence discarded"))
        assertTrue(rows(grid).keys.all { it.first >= 59 })
        assertTrue(rows(grid).getValue(80 to 0)[7] > 300f)
    }

    @Test
    fun smallSustainedChangesKeepOldCellsAndIsolatedOutliersDoNotRebase() {
        val grid = DepthEvidence()
        repeat(3) { grid.updateFloor(0f) }
        grid.add(EvidencePoint(0f, 1f, 0f), EvidencePoint(1f, 1f, 0f), 255)
        grid.finishFrame()
        val before = rows(grid)
        grid.updateFloor(-.7f)
        grid.updateFloor(-.2f)
        grid.updateFloor(0f)
        assertEquals(before, rows(grid))
        assertTrue(grid.report.contains("0 floor changes"))
        repeat(3) { grid.updateFloor(-.2f) }
        grid.add(EvidencePoint(3f, 1f, 0f), EvidencePoint(4f, 1f, 0f), 255)
        grid.finishFrame()
        assertTrue(grid.usable)
        assertTrue(rows(grid).keys.containsAll(before.keys))
        assertTrue(grid.report.contains("1 floor changes · 0 floor restarts"))
    }

    @Test
    fun floorMustStabilizeAndAbortedImagesDoNotVote() {
        val grid = DepthEvidence()
        val o = EvidencePoint(0f, 1f, 0f)
        val h = EvidencePoint(1f, 1f, 0f)
        grid.updateFloor(.3f)
        grid.updateFloor(0f)
        grid.add(o, h, 255)
        grid.finishFrame()
        assertTrue(rows(grid).isEmpty())
        repeat(2) { grid.updateFloor(0f) }
        grid.add(o, h, 255)
        grid.discardFrame()
        assertTrue(rows(grid).isEmpty())
        grid.finishFrame()
        assertTrue(rows(grid).isEmpty())
        assertTrue(grid.report.contains("1 invalid images"))
    }

    @Test
    fun delayedPoseStartsNewPathSegment() {
        val path = EvidencePath()
        path.add(0f, 0f, 100)
        path.add(.2f, 0f, 250)
        path.add(1f, 0f, 1100)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 0f, .2f, 0f, 1f, 1f, 0f), path.snapshot(), 0f)
    }

    @Test
    fun budgetIsExplicitAndTrackingGapsAreSeparateSegments() {
        val grid = DepthEvidence(limit = 2)
        repeat(3) { grid.updateFloor(0f) }
        grid.add(EvidencePoint(0f, 1f, 0f), EvidencePoint(1f, 1f, 0f), 255)
        grid.finishFrame()
        assertEquals(2, rows(grid).size)
        assertTrue(grid.report.contains("budget reached"))
        val path = EvidencePath(limit = 2)
        path.add(-1f, 0f, 0)
        path.gap()
        path.gap()
        path.add(1f, 0f, 150)
        path.add(2f, 0f, 300)
        assertArrayEquals(floatArrayOf(0f, -1f, 0f, 1f, 1f, 0f), path.snapshot(), 0f)
        assertTrue(path.saturated)
    }

    @Test
    fun seenSquaresFollowHitsAndFreeSpaceUntilARestart() {
        val grid = DepthEvidence()
        val origin = EvidencePoint(-.01f, 1f, -.01f)
        grid.add(origin, EvidencePoint(-2.01f, 1f, -.01f), 255)
        grid.finishFrame()
        assertTrue("no floor yet", grid.seen.isEmpty())
        repeat(3) { grid.updateFloor(0f) }
        grid.add(origin, EvidencePoint(-2.01f, 1f, -.01f), 255)
        assertTrue("only finished images", grid.seen.isEmpty())
        grid.finishFrame()
        val seen = grid.seen
        // One ray marks every square from the phone to the surface at -2.01 m, which is square -9.
        assertEquals((-9..-1).map { square(it, -1) }.toSet(), seen)
        grid.add(origin, EvidencePoint(4f, 1f, 0f), 255)
        grid.finishFrame()
        assertSame("nothing new, nothing copied", seen, grid.seen)
        repeat(3) { grid.updateFloor(-.5f) }
        assertTrue("a floor restart discards the evidence", grid.seen.isEmpty())
    }

    @Test
    fun cellsOverTheLimitAreNotShown() {
        val grid = DepthEvidence(limit = 1)
        repeat(3) { grid.updateFloor(0f) }
        val origin = EvidencePoint(0f, 1f, 0f)
        grid.add(origin, EvidencePoint(.26f, 1f, 0f), 255)
        grid.finishFrame()
        val seen = grid.seen
        assertEquals(1, seen.size)
        grid.add(origin, EvidencePoint(-2f, 1f, 0f), 255)
        grid.finishFrame()
        assertTrue(grid.report, grid.report.contains("memory budget reached"))
        assertEquals(seen, grid.seen)
    }
}
