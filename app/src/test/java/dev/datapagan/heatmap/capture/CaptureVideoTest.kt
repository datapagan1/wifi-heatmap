package dev.datapagan.heatmap.capture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureVideoTest {
    @get:Rule val folder = TemporaryFolder()
    private val info =
        CaptureInfo("video", 100, 1000, "test", "synthetic", "35", null, CaptureMode.STANDALONE)
    private val config = byteArrayOf(0, 0, 0, 1, 103)
    private val unit = byteArrayOf(0, 0, 1, 101)

    private fun clip(elapsed: Long, segment: Int = 0) =
        CaptureVideo.Clip(elapsed, segment, CaptureVideoCodec.H264, 640, 480, 0, config)

    private fun frame(id: Long, elapsed: Long, pts: Long, key: Boolean, segment: Int = 0) =
        CaptureVideo.AccessUnit(elapsed, segment, id, elapsed, null, pts, key, null, unit)

    @Test
    fun recordsIndependentClockAndClipRestart() {
        val dir = File(folder.root, "recording")
        CaptureWriter.create(dir, info).use { writer ->
            val clip = writer.video(clip(110))
            assertThrows(IllegalArgumentException::class.java) {
                writer.video(frame(clip, 120, 42, false))
            }
            writer.video(frame(clip, 120, 42, true))
            writer.video(frame(clip, 125, 40, false)) // Decode order need not match PTS order.
            val next = writer.video(clip(130, 1))
            assertThrows(IllegalArgumentException::class.java) {
                writer.video(frame(clip, 135, 50, true))
            }
            writer.video(frame(next, 135, 51, true, 1))
            writer.finish(140, CaptureDrops(0, 0, 0, video = 2))
        }
        assertEquals(2L * config.size, File(dir, "video_config.bin").length())
        assertEquals(3L * unit.size, File(dir, "video.bin").length())
        assertTrue(File(dir, "complete.json").readText().contains("\"video_count\":3"))
        assertTrue(File(dir, "complete.json").readText().contains("\"dropped_video\":2"))
    }

    @Test
    fun reserveProtectsVideoIndexAndPayload() {
        val dir = File(folder.root, "recording")
        var available = 1000000L
        CaptureWriter.create(dir, info, availableSpace = { available }).use { writer ->
            val id = writer.video(clip(110))
            available = 1000
            assertThrows(CaptureStorageFullException::class.java) {
                writer.video(frame(id, 120, 42, true))
            }
            assertEquals(0L, File(dir, "video.bin").length())
            assertEquals(1, File(dir, "video.csv").readLines().size)
            writer.finish(120, CaptureDrops(0, 0, 0, video = 1), CaptureEnd.STORAGE_FULL)
        }
    }

    @Test
    fun disabledSourceAndMismatchedPoseAreRejected() {
        val states =
            CaptureStream.entries.associateWith {
                if (it == CaptureStream.VIDEO) CaptureStreamState.DISABLED
                else CaptureStreamState.ENABLED
            }
        CaptureWriter.create(File(folder.root, "disabled"), info.copy(streams = states)).use {
            writer ->
            assertThrows(IllegalArgumentException::class.java) { writer.video(clip(110)) }
        }
        CaptureWriter.create(File(folder.root, "mismatch"), info).use { writer ->
            val t = CaptureTransform(0f, 0f, 0f, 0f, 0f, 0f, 1f)
            val pose = writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, t, null))
            val clip = writer.video(clip(110))
            assertThrows(IllegalArgumentException::class.java) {
                writer.video(CaptureVideo.AccessUnit(120, 0, clip, 51, pose, 42, true, null, unit))
            }
            writer.video(CaptureVideo.AccessUnit(120, 0, clip, 50, pose, 42, true, null, unit))
            writer.finish(130, CaptureDrops(0, 0, 0))
        }
    }

    @Test
    fun unframedPayloadIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            CaptureVideo.Clip(110, 0, CaptureVideoCodec.H265, 640, 480, 0, byteArrayOf(1, 2))
        }
    }
}
