package dev.datapagan.heatmap.reconstruction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ConfidenceCheckTest {
    /** Depth only from column [from] on, confidence only from column [sure] on. */
    private fun frame(from: Int, sure: Int = from, width: Int = 8) =
        Triple(
            width,
            ShortArray(2 * width) { if (it % width >= from) -1 else 0 },
            ByteArray(2 * width) { if (it % width >= sure) -1 else 0 },
        )

    private fun check(vararg frames: Triple<Int, ShortArray, ByteArray>) =
        ConfidenceCheck()
            .apply { for ((width, depth, confidence) in frames) add(width, 2, depth, confidence) }
            .let { it.same to it.previous }

    @Test
    fun matchingImagesDifferFromTheControl() {
        // The holes move, so the confidence of the image before does not fit.
        assertEquals(
            ConfidenceCount(3, 24, 0) to ConfidenceCount(2, 20, 8),
            check(frame(2), frame(4), frame(6)),
        )
        // Confidence that lags one image behind is found.
        assertEquals(
            ConfidenceCount(2, 20, 8) to ConfidenceCount(1, 12, 8),
            check(frame(4, 2), frame(6, 4)),
        )
    }

    @Test
    fun scenesThatShowNothingHaveNoEmptyPixels() {
        assertEquals(
            ConfidenceCount(2, 0, 0) to ConfidenceCount(1, 0, 0),
            check(frame(0), frame(0)),
        )
        // Depth with the lowest confidence is allowed.
        assertEquals(ConfidenceCount(1, 0, 0), check(frame(0, 8)).first)
    }

    @Test
    fun onlyImagesOfOneSizeAreCompared() {
        assertEquals(ConfidenceCount(0, 0, 0), check(frame(2), frame(2, width = 4)).second)
        assertThrows(IllegalArgumentException::class.java) {
            check(Triple(1, ShortArray(2), ByteArray(0)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            check(Triple(1, ShortArray(1), ByteArray(1)))
        }
    }

    @Test
    fun comparedCountsCoverTheSamePixels() {
        val zero = ConfidenceCount(0, 0, 0)
        val check = ConfidenceCheck()
        // One image with many good holes, then one with a few that are all wrong.
        val edge = ByteArray(1000) { if (it >= 990) -1 else 0 }
        check.add(100, 10, ShortArray(1000) { if (it >= 990) 1 else 0 }, edge)
        assertEquals(zero, check.matched)
        check.add(100, 10, ShortArray(1000) { if (it >= 990) 0 else 1 }, edge.copyOf())
        assertEquals(ConfidenceCount(2, 1000, 10), check.same)
        assertEquals(ConfidenceCount(1, 10, 10), check.matched)
        assertEquals(check.matched, check.previous)
        // Another shape with as many pixels is not compared.
        check.add(10, 100, ShortArray(1000), ByteArray(1000))
        assertEquals(ConfidenceCount(3, 2000, 10), check.same)
        assertEquals(1, check.matched.pairs)
        assertEquals(1, check.previous.pairs)
    }
}
