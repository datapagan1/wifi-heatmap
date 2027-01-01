package dev.datapagan.heatmap.reconstruction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ConfidenceCheckTest {
    /** Depth only from column [from] on, confidence only from column [sure] on. */
    private fun frame(from: Int, sure: Int = from, width: Int = 8) =
        DepthFrame(
            width,
            2,
            ShortArray(2 * width) { if (it % width >= from) -1 else 0 },
            ByteArray(2 * width) { if (it % width >= sure) -1 else 0 },
            FloatArray(4),
            FloatArray(12),
        )

    private fun check(vararg frames: DepthFrame) =
        ConfidenceCheck().apply { frames.forEach(::add) }.let { it.same to it.previous }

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
        val smoothed = DepthFrame(1, 1, ShortArray(1), null, FloatArray(4), FloatArray(12))
        assertThrows(IllegalArgumentException::class.java) { check(smoothed) }
    }
}
