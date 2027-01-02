package dev.datapagan.heatmap.reconstruction

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ReplayRouteMemoryTest {
    private val anchor = ReplayPose(doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0))

    @Test
    fun primitiveRoutePreservesGapsDuplicatesAndMakesDefensiveCopy() {
        val route = ReplayRoute()
        fun add(x: Double, time: Long, elapsed: Long = time) =
            route.add(doubleArrayOf(x, 0.0, 1.0), time, elapsed)
        assertEquals(0, add(0.0, 1L))
        assertEquals(0, add(.2, 2L))
        assertNull(add(.2, 2L))
        assertEquals(1, add(.3, 3L))
        route.gap()
        assertEquals(2, add(.4, 4L))
        assertEquals(3, add(1.0, 5L))
        val expected = floatArrayOf(0f, 0f, 1f, 0f, .2f, 1f, 1f, .3f, 1f, 2f, .4f, 1f, 3f, 1f, 1f)
        val copy = route.toFloatArray()
        assertArrayEquals(expected, copy, 0f)
        copy[0] = 100f
        assertArrayEquals(expected, route.toFloatArray(), 0f)
        repeat(1000) { i -> add(1.0 + i / 1000.0, 6L + i) }
        assertEquals(3015, route.toFloatArray().size)
        assertArrayEquals(expected, route.toFloatArray().copyOf(15), 0f)
    }

    @Test
    fun floorUsesLastEligibleGroundAndInclusiveThirtySecondWindow() {
        fun pose(t: Long, y: Double?, tracked: Boolean = true) =
            LinkedPose(
                t,
                t,
                tracked,
                if (tracked) anchor else null,
                if (tracked) anchor else null,
                y,
            )
        val poses =
            linkedMapOf(
                0L to pose(9_999_999_999L, -5.0),
                1L to pose(10_000_000_000L, -2.0),
                2L to pose(20_000_000_000L, 99.0, tracked = false),
                3L to pose(40_000_000_000L, -1.0),
                4L to pose(100_000_000_000L, null),
            )
        assertEquals(
            FloorObservations(-1.0, -5.0, -1.0, 40_000_000_000L, -2.0, -1.0),
            replayFloorObservations(poses),
        )
        assertNull(replayFloorObservations(mapOf(0L to pose(1L, null))))
        var visits = 0
        assertThrows(InterruptedException::class.java) {
            replayFloorObservations(poses) {
                if (++visits > poses.size) throw InterruptedException()
            }
        }
    }
}
