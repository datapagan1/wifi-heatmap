package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.candidateFixture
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
