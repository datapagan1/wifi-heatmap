package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.DEPTH_HEADER
import dev.datapagan.heatmap.capture.candidateFixture
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeasuredComparisonTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun replayBudgetUsesCurrentLowerHeadroomAndRefusesLowMemory() {
        val available = MeasuredMemoryAvailable(512L * 1024 * 1024, 256L * 1024 * 1024, false)
        assertEquals(ReplayBudget(32768, 64L * 1024 * 1024), comparisonReplayBudget(available))
        assertThrows(IllegalStateException::class.java) {
            comparisonReplayBudget(available.copy(systemLowMemory = true))
        }
        assertThrows(IllegalStateException::class.java) {
            comparisonReplayBudget(available.copy(javaHeadroomBytes = 0))
        }
    }

    @Test
    fun segmentDiscoveryListsOnlyLinkedSmoothedRowsAndIsCancellable() {
        val root = folder.newFolder()
        File(root, "depth.csv")
            .writeText(
                DEPTH_HEADER +
                    "0,110,50,49,0,2,RAW,2,2,1,1,1,1,0,8,4\n" +
                    "1,120,51,50,,3,SMOOTHED,2,2,1,1,1,1,12,8,0\n" +
                    "2,130,52,51,2,4,SMOOTHED,2,2,1,1,1,1,20,8,0\n" +
                    "3,140,53,52,3,7,SMOOTHED,2,2,1,1,1,1,28,8,0\n"
            )
        assertEquals(listOf(4L, 7L), measuredSegments(root, 2) {})
        assertThrows(IllegalArgumentException::class.java) { measuredSegments(root, 1) {} }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            measuredSegments(root, 2) { throw kotlinx.coroutines.CancellationException() }
        }
    }

    @Test
    fun cachedFloorMustBeFiniteAndStable() {
        val observed = FloorObservations(0.0, -0.5, 0.1, 0L, -0.04, 0.04)
        assertEquals(0f, confirmedFloor(observed))
        assertNull(confirmedFloor(observed.copy(lateMaxY = .07)))
        assertNull(confirmedFloor(observed.copy(lateMinY = Double.NaN)))
        assertNull(confirmedFloor(null))
    }

    @Test
    fun explicitSelectedSourceAndMemoryRefusalBeforeNativeAllocationLeaveNoCandidate() {
        val (root, _) = candidateFixture(folder)
        val index =
            prepareMeasuredComparison(root, 0, CaptureDepthKind.RAW, ReplayBudget(20, 1_000_000)) {}
        assertEquals(ReplaySampling(.30, 20.0), index.metadata.sampling)
        assertEquals(listOf("poses", "raw_depth"), index.source.inputs)
        assertEquals(5120L, index.frameWorkingBytes)
        val out = folder.newFolder()
        assertThrows(IllegalStateException::class.java) {
            runMeasuredComparison(
                index,
                -2f,
                MeasuredWeightRule.FIXED,
                out,
                "test",
                { MeasuredMemoryAvailable(0, 0, true) },
                {},
                {},
            )
        }
        assertTrue(out.listFiles()!!.isEmpty())
        index.verify {}
    }
}
