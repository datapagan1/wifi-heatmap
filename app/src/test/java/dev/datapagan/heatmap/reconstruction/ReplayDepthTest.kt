package dev.datapagan.heatmap.reconstruction

import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ReplayDepthTest {
    private val lens = floatArrayOf(2f, 2f, 1f, 0f)
    private val pose = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f, 0f, -1f, 0f)

    @Test
    fun exactRawAndSmoothPayloadsAreReplayedIndependently() {
        val file = Files.createTempFile("replay", ".bin").toFile()
        try {
            file.writeBytes(byteArrayOf(99, 0, 0, -1, -1, 0, 127, 2, 1, 3, 2))
            val raw = ReplayDepth(2, 1, true, 1, 4, 2, lens)
            val smooth = ReplayDepth(2, 1, false, 7, 4, 0, lens)
            val first = raw.read(file, pose, 10)
            assertArrayEquals(shortArrayOf(0, -1), first.millimetres)
            assertArrayEquals(byteArrayOf(0, 127), first.confidence)
            assertArrayEquals(shortArrayOf(258, 515), smooth.read(file, pose, 8).millimetres)
            assertNull(smooth.read(file, pose, 8).confidence)
            first.millimetres[0] = 100
            assertArrayEquals(shortArrayOf(0, -1), raw.read(file, pose, 10).millimetres)
            assertEquals(7, raw.end)
            assertEquals(11, smooth.end)
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsMalformedByteCountsBoundsAndMemoryBeforeAllocating() {
        assertThrows(IllegalArgumentException::class.java) {
            ReplayDepth(2, 1, true, 0, 4, 0, lens)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplayDepth(2, 1, false, 0, 4, 2, lens)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplayDepth(Int.MAX_VALUE, 2, false, 0, 4, 0, lens)
        }
        assertThrows(ArithmeticException::class.java) {
            ReplayDepth(2, 1, false, Long.MAX_VALUE, 4, 0, lens).end
        }
        val file = Files.createTempFile("short-replay", ".bin").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3))
            val frame = ReplayDepth(2, 1, false, 0, 4, 0, lens)
            assertThrows(IllegalArgumentException::class.java) { frame.read(file, pose, 8) }
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertThrows(IllegalArgumentException::class.java) { frame.read(file, pose, 7) }
        } finally {
            file.delete()
        }
    }
}
