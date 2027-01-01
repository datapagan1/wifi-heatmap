package dev.datapagan.heatmap.reconstruction

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The expected numbers come from the Python tool, see `tools/reconstruction`. */
class LearnedSizeTest {
    private fun points(vararg values: Double) = values.toList().chunked(3) { it.toDoubleArray() }

    private val walked =
        points(
            0.0,
            1.5,
            0.0,
            .3,
            1.5,
            .1,
            .6,
            1.45,
            .1,
            .9,
            1.5,
            -.2,
            1.0,
            1.6,
            -.6,
            1.0,
            1.5,
            -1.0,
        )

    @Test
    fun everyPictureIsInAGroup() {
        for (count in 1..60) {
            val groups = depthGroups(count, 16, 4)
            assertEquals((0 until count).toSet(), groups.flatten().toSet())
            assertTrue(groups.all { it.count() == minOf(count, 16) })
            assertTrue(groups.zipWithNext().all { (a, b) -> a.last - b.first + 1 >= 4 })
        }
        assertEquals(listOf(5..20, 9..24), depthGroups(20, 16, 4, 5))
        assertThrows(IllegalArgumentException::class.java) { depthGroups(20, 16, 16) }
    }

    @Test
    fun pathGivesTheSizeThatPythonFinds() {
        val found =
            points(
                1.01,
                4.75,
                1.0,
                1.7347,
                4.77,
                .708,
                2.3083,
                4.625,
                .2149,
                2.3788,
                4.75,
                -.8319,
            ) + points(1.9458, 4.99, -1.7478, 1.3116, 4.75, -2.5226)
        val fit = requireNotNull(pathFit(found, walked))
        assertEquals(2.489753828923369, fit.ratio, 1e-9)
        assertEquals(.005117079793190932, fit.leftOverM, 1e-9)
        // A mirrored path is not turned back into a good one.
        val mirrored = found.map { doubleArrayOf(it[0], it[1], -it[2]) }
        val bad = requireNotNull(pathFit(mirrored, walked))
        assertEquals(2.4651022223287384, bad.ratio, 1e-9)
        assertEquals(.07908015979035556, bad.leftOverM, 1e-9)
        val line = List(4) { doubleArrayOf(it * .2, 0.0, 0.0) }
        val straight = requireNotNull(pathFit(line.map { p -> DoubleArray(3) { p[it] * 3 } }, line))
        assertEquals(3.0, straight.ratio, 1e-6)
        assertNull(pathFit(line.map { DoubleArray(3) }, line))
    }

    /** A wall 2 m away, seen by groups that each have their own size. */
    private fun groups(vararg sizes: Double, still: Set<Int> = emptySet()): SizedDepth {
        val cameras = List(14) { doubleArrayOf(it * .3, 0.0, 0.0) }
        val ranges = listOf(0..5, 4..9, 8..13)
        return sizedDepth(
            ranges.mapIndexed { i, range ->
                DepthGroup(
                    range,
                    range.map { floatArrayOf((2 * sizes[i]).toFloat(), 0f) },
                    range.map { p ->
                        DoubleArray(3) { if (i in still) 0.0 else cameras[p][it] * sizes[i] }
                    },
                )
            },
            cameras,
        )
    }

    private fun near(mm: ShortArray?) = mm != null && abs(mm[0] - 2000) <= 1 && mm[1] == 0.toShort()

    @Test
    fun neighboursGiveAGroupItsSize() {
        val found = groups(1.0, 2.0, .5, still = setOf(1))
        assertNull(found.fits[1])
        assertEquals(2.0, exp(requireNotNull(found.logSizes[1])), 1e-6)
        assertTrue(found.depths.all(::near))
    }

    @Test
    fun aBrokenGroupGetsNoDepthAndSpoilsNoOther() {
        val found = groups(1.0, 1.0, 1e9)
        assertEquals(listOf(false, false, true), found.logSizes.map { it == null })
        assertEquals(List(14) { it > 9 }, found.depths.map { it == null })
        assertTrue(found.depths.take(10).all(::near))
    }

    @Test
    fun withoutMovementThereIsNoSize() {
        val cameras = List(4) { doubleArrayOf(it * .01, 0.0, 0.0) }
        val group = DepthGroup(0..3, List(4) { floatArrayOf(2f) }, cameras)
        assertTrue(sizedDepth(listOf(group), cameras).depths.all { it == null })
    }

    @Test
    fun aPictureCountsOnceWhateverItsPixels() {
        val cameras = List(5) { doubleArrayOf(it.toDouble(), 0.0, 0.0) }
        val one = List(4) { FloatArray(9) { 1f } }
        // Shared pictures 1 to 3: one size in two of them, another in the third's nine pixels.
        val odd = FloatArray(9) { 4f }
        val few = FloatArray(9) { if (it == 0) 2f else 0f }
        val still = List(4) { DoubleArray(3) }
        val found =
            sizedDepth(
                listOf(
                    DepthGroup(0..3, one, cameras.take(4)),
                    DepthGroup(1..4, listOf(few, few, odd, odd), still),
                ),
                cameras,
            )
        assertEquals(ln(2.0), requireNotNull(found.logSizes[1]), 1e-6)
    }

    @Test
    fun infiniteDepthIsLeftOut() {
        val cameras = List(3) { doubleArrayOf(it.toDouble(), 0.0, 0.0) }
        fun group(pictures: IntRange, vararg shared: Float) =
            DepthGroup(pictures, pictures.map { shared }, cameras.slice(pictures))
        for (bad in listOf(Float.POSITIVE_INFINITY, Float.NaN, -1f)) {
            val found = sizedDepth(listOf(group(0..1, 2f, 2f), group(1..2, bad, 2f)), cameras)
            assertTrue(found.logSizes.all { abs(requireNotNull(it)) < 1e-6 })
            assertEquals(listOf(2000, 2000, 0), found.depths.map { requireNotNull(it)[0].toInt() })
            assertTrue(found.depths.all { abs(requireNotNull(it)[1] - 2000) <= 1 })
        }
    }

    @Test
    fun groupsThatDoNotFitAreRefused() {
        val cameras = List(4) { doubleArrayOf(it.toDouble(), 0.0, 0.0) }
        fun group(pictures: IntRange, pixels: Int = 1) =
            DepthGroup(
                pictures,
                pictures.map { FloatArray(pixels) { 2f } },
                cameras.slice(pictures),
            )
        assertThrows(IllegalArgumentException::class.java) {
            DepthGroup(0..2, List(2) { FloatArray(1) }, cameras.take(3))
        }
        for (wrong in
            listOf(
                listOf(),
                listOf(group(1..3), group(0..2)),
                listOf(group(0..2), group(1..3, 2)),
            )) {
            assertThrows(IllegalArgumentException::class.java) { sizedDepth(wrong, cameras) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            sizedDepth(listOf(group(0..3)), cameras.take(3))
        }
    }
}
