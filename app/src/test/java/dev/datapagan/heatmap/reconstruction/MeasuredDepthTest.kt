package dev.datapagan.heatmap.reconstruction

import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

private val AHEAD = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1.2f, 0f, 0f, -1f, 0f)

/** What is checked before native code sees anything. The result itself needs a device. */
class MeasuredDepthTest {
    private fun frame(
        pose: FloatArray = AHEAD,
        width: Int = 2,
        confidence: ByteArray? = null,
        lens: FloatArray = floatArrayOf(1f, 1f, 0f, 0f),
    ) = DepthFrame(width, 2, ShortArray(4), confidence, lens, pose)

    private fun input(
        vararg frames: DepthFrame,
        floorY: Float = 0f,
        route: FloatArray = floatArrayOf(0f, 0f, 0f),
    ) = EngineInput({ frames.asSequence() }, floorY, route)

    @Test
    fun theBoxSurroundsEveryCameraAndTheFloor() {
        val moved = AHEAD.copyOf().also { it[3] = -2f } // the camera stands at x = 2
        val steps = mutableListOf<Int>()
        val (bounds, count) =
            depthBounds(
                // The first number only counts stretches, so it may be large.
                input(frame(), frame(moved), floorY = -1f, route = floatArrayOf(5000f, 0f, 0f)),
                steps::add,
            )
        assertArrayEquals(floatArrayOf(-8f, -1.1f, -8f, 10f, 1.4f, 8f), bounds, 1e-3f)
        assertEquals(2, count)
        assertEquals(listOf(1, 2), steps)
    }

    @Test
    fun refusesWhatItCannotUse() {
        val mirrored = AHEAD.copyOf().also { it[0] = -1f }
        val stretched = AHEAD.copyOf().also { it[0] = 1.01f }
        for (bad in
            listOf(
                input(),
                input(frame(), floorY = Float.NaN),
                input(frame(), floorY = 1e9f),
                input(frame(), route = floatArrayOf(0f, 1f)),
                input(frame(), route = floatArrayOf(0f, 1e9f, 0f)),
                input(frame(), route = floatArrayOf(Float.NaN, 0f, 0f)),
                input(frame(), route = floatArrayOf(0f, 1f, Float.NaN)),
                input(frame(width = 3)),
                input(frame(confidence = ByteArray(3))),
                input(frame(lens = floatArrayOf(0f, 1f, 0f, 0f))),
                input(frame(pose = mirrored)),
                input(frame(pose = stretched)),
                input(frame(pose = AHEAD.copyOf(11))),
                input(frame(pose = AHEAD.copyOf().also { it[3] = 1.2e8f })),
            )) assertThrows(IllegalArgumentException::class.java) { measuredDepth(bad) {} }
    }

    @Test
    fun theCallerCanCancelFromTheFirstReading() {
        assertThrows(CancellationException::class.java) {
            measuredDepth(input(frame(), frame())) { throw CancellationException() }
        }
    }
}
