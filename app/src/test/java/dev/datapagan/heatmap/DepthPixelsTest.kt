package dev.datapagan.heatmap

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPixelsTest {
    @Test
    fun paddedStridesAndBufferOffsetAreRespected() {
        val depth = ByteBuffer.allocate(20)
        depth.order(ByteOrder.LITTLE_ENDIAN)
        depth.putShort(1, 1500)
        depth.putShort(5, 3400)
        depth.putShort(11, 0)
        depth.putShort(15, 65000.toShort())
        depth.position(1)
        depth.order(ByteOrder.BIG_ENDIAN)
        val pixels = DepthPixels(depth, 2, 2, 10, 4, 2)
        assertEquals(1500, pixels.sample(0, 0))
        assertEquals(3400, pixels.sample(0, 1))
        assertEquals(0, pixels.sample(1, 0))
        assertEquals(65000, pixels.sample(1, 1))
        assertEquals(1, depth.position())
        assertEquals(ByteOrder.BIG_ENDIAN, depth.order())
        val confidence = ByteBuffer.wrap(byteArrayOf(0, 0, -1, 0, 0, -128, 0, 1))
        assertEquals(128, DepthPixels(confidence, 2, 2, 5, 2, 1).sample(1, 0))
    }

    @Test
    fun onlyFreshMatchingTimestampsAreAccepted() {
        assertTrue(freshRawDepth(100L, 100L, 50L))
        assertFalse(freshRawDepth(100L, 100L, 100L))
        assertFalse(freshRawDepth(110L, 100L, 50L))
        assertFalse(freshRawDepth(0L, 0L, -1L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidStrideCannotReadOutsidePlane() {
        DepthPixels(ByteBuffer.allocate(8), 3, 3, 4, 2, 2)
    }
}
