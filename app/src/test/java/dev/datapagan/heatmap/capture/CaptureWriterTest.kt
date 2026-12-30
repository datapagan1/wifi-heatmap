package dev.datapagan.heatmap.capture

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureWriterTest {
    @get:Rule val folder = TemporaryFolder()

    private val info =
        CaptureInfo(
            "fixture",
            100,
            1000,
            "test",
            "synthetic",
            "35",
            "1.58.0",
            CaptureMode.STANDALONE,
        )
    private val transform = CaptureTransform(1f, 2f, 3f, 0f, 0f, 0f, 1f)

    private fun directory() = File(folder.root, "run")

    private fun frame(pose: Long?, kind: CaptureDepthKind = CaptureDepthKind.RAW) =
        CaptureDepth(
            110,
            50,
            49,
            pose,
            kind,
            2,
            1,
            CaptureIntrinsics(2f, 2f, 1f, .5f),
            byteArrayOf(0xe8.toByte(), 3, 0, 0),
            if (kind == CaptureDepthKind.RAW) byteArrayOf(255.toByte(), 0) else null,
        )

    @Test
    fun recordsExactStreamsAndCompletion() {
        val dir = directory()
        CaptureWriter.create(dir, info).use { writer ->
            val pose =
                writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, transform, transform))
            assertEquals(0L, pose)
            writer.wifi(CaptureWifi(120, 1001, pose, CaptureNetwork.UNVERIFIED, -60, 5180))
            writer.depth(frame(pose))
            writer.depth(frame(pose, CaptureDepthKind.SMOOTHED))
            writer.pose(CapturePose(130, 51, 0, CaptureTracking.PAUSED, null, null))
            writer.wifi(CaptureWifi(140, 1002, network = CaptureNetwork.UNVERIFIED))
            writer.checkpoint()
            writer.finish(150, CaptureDrops(1, 0, 2))
        }
        val binary = File(dir, "depth.bin").readBytes()
        assertArrayEquals(
            byteArrayOf(0xe8.toByte(), 3, 0, 0, 255.toByte(), 0, 0xe8.toByte(), 3, 0, 0),
            binary,
        )
        val index = File(dir, "depth.csv").readLines()
        assertEquals("0,110,50,49,0,0,RAW,2,1,2.0,2.0,1.0,0.5,0,4,2", index[1])
        assertEquals("1,110,50,49,0,0,SMOOTHED,2,1,2.0,2.0,1.0,0.5,6,4,0", index[2])
        val wifi = File(dir, "wifi.csv").readLines()
        assertTrue(wifi[1].startsWith("0,120,1001,0,10,UNVERIFIED,-60,5180,"))
        assertTrue(wifi[2].startsWith("1,140,1002,,,UNVERIFIED,"))
        assertTrue(File(dir, "complete.json").readText().contains("\"depth_count\":2"))
        assertTrue(File(dir, "complete.json").readText().contains("\"dropped_depth\":2"))
        assertFalse(File(dir, "complete.tmp").exists())
    }

    @Test
    fun matchesSharedPythonFixtureByteForByte() {
        val dir = directory()
        CaptureWriter.create(dir, info).use { writer ->
            val pose =
                writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, transform, transform))
            writer.wifi(CaptureWifi(120, 1001, pose, CaptureNetwork.UNVERIFIED, -60, 5180))
            writer.depth(frame(pose))
            writer.pose(CapturePose(130, 51, 0, CaptureTracking.PAUSED, null, null))
            writer.auxiliary(
                CaptureMotion(CaptureStream.ACCELEROMETER, 140, 135, listOf(1f, 2f, 3f), 3)
            )
            writer.auxiliary(CaptureScan(140, 1, 120, "fixture, \"α\nβ\"", null, 5180, -63, null))
            val geometry = GeometryFrame(140, 50, 0, pose)
            writer.geometry(
                CaptureGeometry.Points(geometry, 49, floatArrayOf(1f, 2f, 3f, .5f), intArrayOf(7))
            )
            writer.geometry(
                CaptureGeometry.Plane(
                    geometry,
                    2,
                    CapturePlaneType.VERTICAL,
                    CaptureTracking.TRACKING,
                    null,
                    transform,
                    2f,
                    3f,
                    floatArrayOf(-1f, -1.5f, 1f, -1.5f, 1f, 1.5f),
                )
            )
            writeFixtureVideo(writer, pose)
            writer.finish(150, CaptureDrops(1, 0, 0))
        }
        val fixture =
            listOf(File("../tools/fixtures/capture-v1"), File("tools/fixtures/capture-v1"))
                .first(File::isDirectory)
        for (name in
            listOf(
                "manifest.json",
                "poses.csv",
                "wifi.csv",
                "depth.csv",
                "depth.bin",
                "complete.json",
            ) +
                AUXILIARY_STREAMS.map { it.wire + ".jsonl" } +
                GEOMETRY_STREAMS.flatMap { listOf(it.wire + ".csv", it.wire + ".bin") } +
                listOf("video_clips.csv", "video_config.bin", "video.csv", "video.bin")) {
            assertArrayEquals(name, File(fixture, name).readBytes(), File(dir, name).readBytes())
        }
    }

    @Test
    fun closeWithoutFinishIsIncomplete() {
        val dir = directory()
        CaptureWriter.create(dir, info).use { writer ->
            writer.pose(CapturePose(110, null, 0, CaptureTracking.PAUSED, null, null))
        }
        assertFalse(File(dir, "complete.json").exists())
        assertEquals(2, File(dir, "poses.csv").readLines().size)
        assertThrows(IllegalArgumentException::class.java) { CaptureWriter.create(dir, info) }
    }

    @Test
    fun storageReservePreventsPartialRecordAndAllowsFinish() {
        val dir = directory()
        var available = 1000000L
        CaptureWriter.create(dir, info, availableSpace = { available }).use { writer ->
            val id = writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, transform, null))
            val large =
                CaptureDepth(
                    110,
                    50,
                    50,
                    id,
                    CaptureDepthKind.SMOOTHED,
                    64,
                    64,
                    CaptureIntrinsics(1f, 1f, 0f, 0f),
                    ByteArray(8192),
                    null,
                )
            available = 1000
            assertThrows(CaptureStorageFullException::class.java) { writer.depth(large) }
            assertEquals(0L, File(dir, "depth.bin").length())
            assertEquals(1, File(dir, "depth.csv").readLines().size)
            writer.finish(120, CaptureDrops(0, 0, 1), CaptureEnd.STORAGE_FULL)
        }
        assertTrue(File(dir, "complete.json").readText().contains("STORAGE_FULL"))
    }

    @Test
    fun rejectsBadAssociationsWithoutDamagingRecording() {
        val dir = directory()
        CaptureWriter.create(dir, info).use { writer ->
            val old =
                writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, transform, null))
            val paused = writer.pose(CapturePose(115, 51, 0, CaptureTracking.PAUSED, null, null))
            val newer =
                writer.pose(CapturePose(120, 52, 0, CaptureTracking.TRACKING, transform, null))
            assertThrows(IllegalArgumentException::class.java) {
                writer.wifi(CaptureWifi(130, 1001, paused, CaptureNetwork.UNVERIFIED))
            }
            assertThrows(IllegalArgumentException::class.java) {
                writer.wifi(CaptureWifi(100, 1001, old, CaptureNetwork.UNVERIFIED))
            }
            assertThrows(IllegalArgumentException::class.java) { writer.depth(frame(newer)) }
            writer.wifi(CaptureWifi(130, 1001, old, CaptureNetwork.UNVERIFIED))
            writer.depth(frame(old))
            writer.finish(140, CaptureDrops(0, 0, 0))
        }
        assertTrue(File(dir, "wifi.csv").readLines()[1].startsWith("0,130,1001,0,20,"))
        assertEquals(2, File(dir, "depth.csv").readLines().size)
    }

    @Test
    fun expiredPoseCanOnlyBeRecordedAsUnassociatedWifi() {
        CaptureWriter.create(directory(), info).use { writer ->
            val old =
                writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, transform, null))
            repeat(RECENT_POSE_LINKS) {
                writer.pose(CapturePose(120L + it, null, 0, CaptureTracking.PAUSED, null, null))
            }
            assertThrows(IllegalArgumentException::class.java) {
                writer.wifi(CaptureWifi(10000, 1001, old, CaptureNetwork.UNVERIFIED))
            }
            writer.wifi(CaptureWifi(10000, 1001, network = CaptureNetwork.UNVERIFIED))
            writer.finish(10001, CaptureDrops(0, 0, 0))
        }
        assertTrue(File(directory(), "wifi.csv").readLines()[1].startsWith("0,10000,1001,,,"))
    }

    @Test
    fun recordsDepthWithoutPoseAndRejectsDisabledSources() {
        val states =
            CaptureStream.entries.associateWith {
                when (it) {
                    CaptureStream.POSES -> CaptureStreamState.DISABLED
                    CaptureStream.WIFI -> CaptureStreamState.PERMISSION_DENIED
                    CaptureStream.SMOOTHED_DEPTH -> CaptureStreamState.UNAVAILABLE
                    else -> CaptureStreamState.ENABLED
                }
            }
        CaptureWriter.create(directory(), info.copy(streams = states)).use { writer ->
            assertThrows(IllegalArgumentException::class.java) {
                writer.pose(CapturePose(110, 50, 0, CaptureTracking.TRACKING, transform, null))
            }
            assertThrows(IllegalArgumentException::class.java) {
                writer.wifi(CaptureWifi(120, 1001, network = CaptureNetwork.UNVERIFIED))
            }
            assertThrows(IllegalArgumentException::class.java) {
                writer.depth(frame(null, CaptureDepthKind.SMOOTHED))
            }
            writer.depth(frame(null))
            writer.finish(120, CaptureDrops(0, 0, 0))
        }
        assertTrue(File(directory(), "depth.csv").readLines()[1].startsWith("0,110,50,49,,0,RAW,"))
        assertTrue(File(directory(), "manifest.json").readText().contains("\"poses\":\"DISABLED\""))
    }

    @Test
    fun auxiliaryObservationsKeepNativeTimesAndEscapedText() {
        val states =
            CaptureStream.entries.associateWith {
                if (it == CaptureStream.GYROSCOPE) CaptureStreamState.DISABLED
                else CaptureStreamState.ENABLED
            }
        val text = "synthetic, \"line\nnext\" 日本語"
        CaptureWriter.create(directory(), info.copy(streams = states)).use { writer ->
            assertThrows(IllegalArgumentException::class.java) {
                writer.auxiliary(
                    CaptureMotion(CaptureStream.GYROSCOPE, 110, 108, listOf(1f, 2f, 3f), 3)
                )
            }
            assertEquals(
                0L,
                writer.auxiliary(
                    CaptureMotion(CaptureStream.ACCELEROMETER, 110, 105, listOf(1f, 2f, 3f), 3)
                ),
            )
            assertEquals(
                0L,
                writer.auxiliary(CaptureScan(120, 1, 100, text, null, 5180, -63, null)),
            )
            assertEquals(
                1L,
                writer.auxiliary(CaptureScan(130, 2, null, null, null, null, null, null)),
            )
            writer.auxiliary(
                CaptureConnectedIdentity(
                    130,
                    text,
                    null,
                    5180,
                    -60,
                    CaptureConnectionState.CONNECTED,
                )
            )
            writer.auxiliary(
                CaptureTrackingEvent(140, 50, 0, CaptureTracking.PAUSED, "INSUFFICIENT_LIGHT")
            )
            writer.auxiliary(CaptureLight(140, 50, 0, false, null, null))
            writer.auxiliary(
                CaptureCameraIntrinsics(140, 50, 0, 640, 480, CaptureIntrinsics(1f, 1f, 0f, 0f))
            )
            writer.finish(
                150,
                CaptureDrops(0, 0, 0, auxiliary = mapOf(CaptureStream.WIFI_SCAN to 2L)),
            )
        }
        val rows = File(directory(), "wifi_scan.jsonl").readLines()
        assertEquals(2, rows.size)
        val decoded = Json.parseToJsonElement(rows[0]).jsonObject
        assertEquals(text, decoded.getValue("ssid").jsonPrimitive.content)
        assertEquals("100", decoded.getValue("observed_us").jsonPrimitive.content)
        assertEquals(0L, File(directory(), "gyroscope.jsonl").length())
        assertScanCounts()
    }

    private fun assertScanCounts() {
        val marker =
            Json.parseToJsonElement(File(directory(), "complete.json").readText()).jsonObject
        assertEquals(
            "2",
            marker.getValue("aux_counts").jsonObject.getValue("wifi_scan").jsonPrimitive.content,
        )
        assertEquals(
            "2",
            marker.getValue("aux_drops").jsonObject.getValue("wifi_scan").jsonPrimitive.content,
        )
    }

    @Test
    fun auxiliaryUncalibratedAndHexScanMetadata() {
        CaptureWriter.create(directory(), info).use { writer ->
            writer.auxiliary(
                CaptureMotion(
                    CaptureStream.GYROSCOPE_UNCALIBRATED,
                    140,
                    130,
                    listOf(1f, 2f, 3f, .1f, .2f, .3f),
                    3,
                )
            )
            writer.auxiliary(
                CaptureScan(
                    140,
                    3,
                    125,
                    "ff00",
                    null,
                    5180,
                    -63,
                    null,
                    CaptureScanDetails(2, 5210, 0, 6),
                    CaptureSsidEncoding.HEX,
                )
            )
            writer.auxiliary(
                CaptureConnectedIdentity(
                    140,
                    null,
                    null,
                    null,
                    null,
                    CaptureConnectionState.DISCONNECTED,
                )
            )
            assertThrows(IllegalArgumentException::class.java) {
                CaptureScan(
                    140,
                    4,
                    125,
                    "not-hex",
                    null,
                    null,
                    null,
                    null,
                    ssidEncoding = CaptureSsidEncoding.HEX,
                )
            }
            writer.finish(150, CaptureDrops(0, 0, 0))
        }
        val scan =
            Json.parseToJsonElement(File(directory(), "wifi_scan.jsonl").readLines().single())
                .jsonObject
        assertEquals("HEX", scan.getValue("ssid_encoding").jsonPrimitive.content)
        assertEquals("5210", scan.getValue("center_freq0_mhz").jsonPrimitive.content)
        assertEquals("6", scan.getValue("wifi_standard").jsonPrimitive.content)
    }

    @Test
    fun rejectsInvalidInputAndFuturePose() {
        CaptureWriter.create(directory(), info).use { writer ->
            assertThrows(IllegalArgumentException::class.java) { writer.depth(frame(0)) }
            assertThrows(IllegalArgumentException::class.java) {
                writer.wifi(CaptureWifi(120, 1001, 0, CaptureNetwork.UNVERIFIED))
            }
            assertThrows(IllegalArgumentException::class.java) {
                CaptureDepth(
                    110,
                    50,
                    50,
                    0,
                    CaptureDepthKind.RAW,
                    2,
                    1,
                    CaptureIntrinsics(1f, 1f, 0f, 0f),
                    ByteArray(2),
                    null,
                )
            }
        }
    }
}

private fun writeFixtureVideo(writer: CaptureWriter, pose: Long) {
    val clip =
        writer.video(
            CaptureVideo.Clip(
                135,
                0,
                CaptureVideoCodec.H264,
                640,
                480,
                90,
                byteArrayOf(0, 0, 0, 1, 103),
            )
        )
    writer.video(
        CaptureVideo.AccessUnit(
            140,
            0,
            clip,
            50,
            pose,
            45,
            true,
            CaptureIntrinsics(2f, 2f, 1f, .5f),
            byteArrayOf(0, 0, 1, 101),
        )
    )
}
