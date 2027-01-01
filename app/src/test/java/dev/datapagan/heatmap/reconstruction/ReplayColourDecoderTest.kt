package dev.datapagan.heatmap.reconstruction

import android.media.MediaFormat
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReplayColourDecoderTest {
    private fun rgb(converter: ReplayRgbConverter, y: Int, u: Int, v: Int) =
        ByteArray(3)
            .also { converter.write(y, u, v, it, 0) }
            .map { it.toInt() and 255 }
            .toIntArray()

    @Test
    fun honoursReportedMatrixAndRangeAndMarksAbsentMetadata() {
        val limited =
            ReplayRgbConverter(
                replayColourEncoding(
                    MediaFormat.COLOR_STANDARD_BT601_NTSC,
                    MediaFormat.COLOR_RANGE_LIMITED,
                )
            )
        assertArrayEquals(intArrayOf(0, 0, 0), rgb(limited, 16, 128, 128))
        assertArrayEquals(intArrayOf(255, 255, 255), rgb(limited, 235, 128, 128))
        assertArrayEquals(intArrayOf(254, 0, 0), rgb(limited, 81, 90, 240))
        val full =
            ReplayRgbConverter(
                replayColourEncoding(MediaFormat.COLOR_STANDARD_BT709, MediaFormat.COLOR_RANGE_FULL)
            )
        assertArrayEquals(intArrayOf(16, 16, 16), rgb(full, 16, 128, 128))
        assertArrayEquals(intArrayOf(235, 235, 235), rgb(full, 235, 128, 128))
        assertEquals(
            ReplayColourEncoding(ReplayColourMatrix.BT601, false, assumedMatrix = true),
            replayColourEncoding(0, MediaFormat.COLOR_RANGE_FULL),
        )
        assertEquals(
            ReplayColourEncoding(ReplayColourMatrix.BT709, true, assumedRange = true),
            replayColourEncoding(MediaFormat.COLOR_STANDARD_BT709, 0),
        )
        assertEquals(
            ReplayColourEncoding(ReplayColourMatrix.BT601, true, true, true),
            replayColourEncoding(0, 0),
        )
        assertThrows(IllegalStateException::class.java) { replayColourEncoding(99, 0) }
        assertThrows(IllegalStateException::class.java) { replayColourEncoding(0, 99) }
    }

    @Test
    fun planeRespectsBufferPositionStrideAndLimit() {
        val bytes = ByteBuffer.wrap(byteArrayOf(99, 10, 99, 20, 99, 99, 30, 99, 40))
        bytes.position(1)
        val plane = ReplayPlane(bytes, 5, 2)
        assertEquals(10, plane.get(0, 0))
        assertEquals(20, plane.get(1, 0))
        assertEquals(30, plane.get(0, 1))
        assertEquals(40, plane.get(1, 1))
        assertThrows(IllegalArgumentException::class.java) { plane.get(2, 1) }
        assertEquals(1, bytes.position())
    }
}
