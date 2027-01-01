package dev.datapagan.heatmap.reconstruction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasuredMemoryTest {
    private val input =
        MeasuredMemoryInput(
            floatArrayOf(-9f, -.1f, -8f, 9f, 2.4f, 8f),
            .05f,
            48_000_000,
            2_000_000,
            10_000,
            1_000_000,
        )

    @Test
    fun exactNativeGridAndConservativeEvidenceReserve() {
        val estimate = estimateMeasuredMemory(input)
        assertEquals(5_760_000L, estimate.gridCells)
        assertEquals(46_080_000L, estimate.gridBytes)
        assertTrue(estimate.paddedHorizontalCells > 360L * 320)
        assertTrue(estimate.javaBytes > 24_000_000)
        assertTrue(estimate.systemBytes > estimate.gridBytes + estimate.javaBytes)
        val larger =
            estimateMeasuredMemory(
                input.copy(bounds = floatArrayOf(-12f, -.1f, -10f, 12f, 2.4f, 10f))
            )
        assertTrue(larger.systemBytes > estimate.systemBytes)
        assertTrue(larger.javaBytes > estimate.javaBytes)
    }

    @Test
    fun refusesGridAboveNativeBudgetAndMalformedDimensions() {
        assertThrows(IllegalArgumentException::class.java) {
            estimateMeasuredMemory(input.copy(maxGridCells = 100_000))
        }
        assertThrows(IllegalArgumentException::class.java) {
            estimateMeasuredMemory(input.copy(voxel = Float.MIN_VALUE))
        }
        assertThrows(IllegalArgumentException::class.java) {
            estimateMeasuredMemory(input.copy(bounds = floatArrayOf(0f, 0f, 0f, 0f, 1f, 1f)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            estimateMeasuredMemory(input.copy(bounds = floatArrayOf(0f, 0f, 0f, Float.NaN, 1f, 1f)))
        }
    }

    @Test
    fun bothJavaAndSystemHeadroomAreRequired() {
        val estimate = estimateMeasuredMemory(input)
        requireMeasuredMemory(
            estimate,
            MeasuredMemoryAvailable(estimate.systemBytes, estimate.javaBytes, false),
        )
        for (v in
            listOf(
                MeasuredMemoryAvailable(estimate.systemBytes - 1, estimate.javaBytes, false),
                MeasuredMemoryAvailable(estimate.systemBytes, estimate.javaBytes - 1, false),
                MeasuredMemoryAvailable(estimate.systemBytes, estimate.javaBytes, true),
            )) assertThrows(IllegalStateException::class.java) {
            requireMeasuredMemory(estimate, v)
        }
    }
}
