package dev.datapagan.heatmap

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val UNSIGNED_BYTE = 0xff
private const val UNSIGNED_SHORT = 0xffff

/** A validated strided image plane; never changes the producer's buffer position or byte order. */
internal class DepthPixels(
    source: ByteBuffer,
    private val width: Int,
    private val height: Int,
    private val rowStride: Int,
    private val pixelStride: Int,
    private val bytes: Int,
) {
    private val buffer = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    private val start = source.position()

    init {
        require(width > 0 && height > 0 && bytes in 1..2 && pixelStride >= bytes)
        val row = (width - 1L) * pixelStride + bytes
        require(rowStride >= row && (height - 1L) * rowStride + row <= source.remaining())
    }

    fun sample(row: Int, column: Int): Int {
        require(row in 0 until height && column in 0 until width)
        val at = start + row * rowStride + column * pixelStride
        return if (bytes == 1) buffer.get(at).toInt() and UNSIGNED_BYTE
        else buffer.getShort(at).toInt() and UNSIGNED_SHORT
    }
}

/**
 * Between new depth images, ARCore returns the last one again, reprojected and with its old
 * timestamp. A new one may be older than the camera frame, as depth takes time to compute.
 */
internal fun freshRawDepth(rawTimestamp: Long, previous: Long) = rawTimestamp > previous
