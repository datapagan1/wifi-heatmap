package dev.datapagan.heatmap.capture

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureGeometryTest {
    @get:Rule val folder = TemporaryFolder()

    private val info =
        CaptureInfo("geometry", 100, 1000, "test", "synthetic", "35", null, CaptureMode.STANDALONE)
    private val frame = GeometryFrame(110, 50, 0, null)

    private fun directory() = File(folder.root, "run")

    @Test
    fun largeFrameIsWrittenInFullAndUnlinked() {
        val dir = directory()
        val count = 10_000
        CaptureWriter.create(dir, info).use { writer ->
            assertEquals(
                0L,
                writer.geometry(
                    CaptureGeometry.Points(
                        frame,
                        48,
                        FloatArray(count * 4) { 0.5f },
                        IntArray(count) { it },
                    )
                ),
            )
            assertEquals(
                1L,
                writer.geometry(CaptureGeometry.Points(frame, 49, floatArrayOf(), intArrayOf())),
            )
            writer.geometry(
                CaptureGeometry.Plane(
                    frame,
                    2,
                    CapturePlaneType.VERTICAL,
                    CaptureTracking.STOPPED,
                    3,
                    null,
                    null,
                    null,
                    floatArrayOf(),
                )
            )
            writer.finish(120, CaptureDrops(0, 0, 0, geometry = mapOf(CaptureStream.PLANES to 1L)))
        }
        val payload = File(dir, "feature_points.bin").readBytes()
        assertEquals(count * 20, payload.size)
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(count - 1, buffer.getInt(payload.size - 4))
        assertEquals("1,110,50,0,,49,0,200000", File(dir, "feature_points.csv").readLines().last())
        assertTrue(
            File(dir, "complete.json")
                .readText()
                .contains("\"geometry_drops\":{\"feature_points\":0,\"planes\":1}")
        )
    }

    @Test
    fun storageAndWrongPoseDoNotWritePartialGeometry() {
        var available = 1000000L
        val dir = directory()
        val transform = CaptureTransform(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        CaptureWriter.create(dir, info, availableSpace = { available }).use { writer ->
            val pose =
                writer.pose(CapturePose(110, 51, 0, CaptureTracking.TRACKING, transform, null))
            assertThrows(IllegalArgumentException::class.java) {
                writer.geometry(
                    CaptureGeometry.Points(
                        frame.copy(poseId = pose),
                        49,
                        floatArrayOf(),
                        intArrayOf(),
                    )
                )
            }
            available = 1000
            assertThrows(CaptureStorageFullException::class.java) {
                writer.geometry(
                    CaptureGeometry.Points(frame, 49, floatArrayOf(0f, 0f, 0f, 1f), intArrayOf(1))
                )
            }
            assertEquals(0L, File(dir, "feature_points.bin").length())
            assertEquals(1, File(dir, "feature_points.csv").readLines().size)
            writer.finish(120, CaptureDrops(0, 0, 0), CaptureEnd.STORAGE_FULL)
        }
    }

    @Test
    fun invalidGeometryIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            CaptureGeometry.Points(frame, 49, floatArrayOf(0f, 0f, 0f, 2f), intArrayOf(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CaptureGeometry.Plane(
                frame,
                1,
                CapturePlaneType.VERTICAL,
                CaptureTracking.TRACKING,
                1,
                null,
                null,
                null,
                floatArrayOf(),
            )
        }
    }
}
