package dev.datapagan.heatmap.capture

import android.Manifest
import android.app.Application
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Looper
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.captureWifi
import dev.datapagan.heatmap.network.WifiReading
import dev.datapagan.heatmap.recordingMessage
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingTest {
    @get:Rule val folder = TemporaryFolder()

    private var result: RecordingResult? = null
    private val app: Application
        get() = RuntimeEnvironment.getApplication()

    private fun info(off: Set<String> = emptySet()) =
        CaptureInfo(
            "run",
            0,
            0,
            "test",
            "synthetic",
            "35",
            null,
            CaptureMode.STANDALONE,
            sourceStates(off, emptySet(), emptySet()),
        )

    private fun recording(
        space: () -> Long = { Long.MAX_VALUE },
        queued: Long = 1_000_000,
    ) = Recording(File(folder.root, "run"), info(), space, queued) { result = it }

    private fun Recording.finish() {
        stop()
        await()
    }

    private fun Recording.file(name: String) = File(directory, name).readText()

    private fun light(elapsed: Long) = CaptureLight(elapsed, 1, 0, false, null, null)

    private fun depth(pixels: Int) =
        CaptureDepth(
            10,
            5,
            5,
            null,
            CaptureDepthKind.RAW,
            pixels,
            1,
            CaptureIntrinsics(1f, 1f, 0f, 0f),
            ByteArray(pixels * 2),
            ByteArray(pixels),
        )

    private fun avcEncoder(): MediaCodecInfo {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val capabilities =
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createVideoFormat(mime, 1280, 720))
                .setIsEncoder(true)
                .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface))
                .build()
        return MediaCodecInfoBuilder.newBuilder()
            .setName("test.avc")
            .setIsEncoder(true)
            .setCapabilities(capabilities)
            .build()
    }

    @Test
    fun everySourceIsOnByDefaultAndEachStateIsResolved() {
        assertTrue(Prefs().recordingOff.isEmpty())
        val states =
            sourceStates(
                setOf("light"),
                setOf(CaptureStream.BAROMETER, CaptureStream.LIGHT),
                setOf(CaptureStream.WIFI_SCAN, CaptureStream.BAROMETER),
            )
        assertEquals(CaptureStreamState.DISABLED, states[CaptureStream.LIGHT])
        assertEquals(CaptureStreamState.UNAVAILABLE, states[CaptureStream.BAROMETER])
        assertEquals(CaptureStreamState.PERMISSION_DENIED, states[CaptureStream.WIFI_SCAN])
        assertEquals(CaptureStreamState.ENABLED, states[CaptureStream.POSES])

        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val denied = sourceStates(app, emptySet(), camera = true, depth = false)
        assertEquals(CaptureStreamState.PERMISSION_DENIED, denied[CaptureStream.CONNECTED_IDENTITY])
        assertEquals(CaptureStreamState.UNAVAILABLE, denied[CaptureStream.RAW_DEPTH])
        assertEquals(CaptureStreamState.UNAVAILABLE, denied[CaptureStream.GYROSCOPE])

        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val sensors = shadowOf(app.getSystemService(SensorManager::class.java))
        for (type in
            listOf(
                Sensor.TYPE_ACCELEROMETER,
                Sensor.TYPE_GYROSCOPE,
                Sensor.TYPE_MAGNETIC_FIELD,
                Sensor.TYPE_PRESSURE,
                Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
                Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
                Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
            )) sensors.addSensor(ShadowSensor.newInstance(type))
        val all = sourceStates(app, emptySet(), camera = true, depth = true)
        // No video encoder until one is registered.
        assertEquals(CaptureStreamState.UNAVAILABLE, all[CaptureStream.VIDEO])
        assertTrue(all.minus(CaptureStream.VIDEO).values.all { it == CaptureStreamState.ENABLED })
    }

    // Apart from the above: Android reads the codec list once.
    @Test
    fun aSurfaceEncoderMakesVideoAvailable() {
        ShadowMediaCodecList.addCodec(avcEncoder())
        val states = sourceStates(app, emptySet(), camera = true, depth = false)
        assertEquals(CaptureStreamState.ENABLED, states[CaptureStream.VIDEO])
    }

    @Test
    fun whatDoesNotFitTheQueueIsCountedAsDropped() {
        val recording = recording(queued = 1_000)
        recording.depth(depth(1_000))
        recording.aux(light(10))
        recording.finish()
        assertEquals(RecordingOutcome.SAVED, result!!.outcome)
        assertEquals(mapOf(CaptureStream.RAW_DEPTH to 1L), result!!.drops)
        assertTrue("\"dropped_raw_depth\":1" in recording.file("complete.json"))
        assertEquals(1, recording.file("light.jsonl").lines().count { it.isNotEmpty() })
        assertTrue("Raw depth and confidence: 1" in recordingMessage(result!!))
    }

    @Test
    fun runningOutOfStorageKeepsWhatWasWrittenAndSaysWhy() {
        val writes = AtomicInteger()
        // Three records fit; after that only the completion marker does.
        val recording = recording({ if (writes.incrementAndGet() <= 3) Long.MAX_VALUE else 65_536 })
        repeat(6) { recording.aux(light(10L + it)) }
        recording.await()
        assertTrue(recording.stopped)
        assertEquals(RecordingOutcome.STORAGE_FULL, result!!.outcome)
        assertEquals(mapOf(CaptureStream.LIGHT to 3L), result!!.drops)
        assertEquals(3, recording.file("light.jsonl").lines().count { it.isNotEmpty() })
        assertTrue("\"reason\":\"STORAGE_FULL\"" in recording.file("complete.json"))
        assertTrue("ran out of storage" in recordingMessage(result!!))
    }

    @Test
    fun observationsWaitingForTheirPingAreBoundedToo() {
        val recording = recording(queued = 3 * 512)
        val rows =
            List(10) {
                recording.wifi(CaptureWifi(5L + it, 1, network = CaptureNetwork.UNVERIFIED))
            }
        // Slowly, so that the writer makes room again. That must not bring back a refused row.
        rows.forEach {
            recording.complete(it)
            Thread.sleep(50)
        }
        recording.finish()
        assertEquals(mapOf(CaptureStream.WIFI to 7L), result!!.drops)
        val written = recording.file("wifi.csv").lines().drop(1).filter { it.isNotEmpty() }
        assertEquals(3, written.size)
    }

    @Test
    fun aFailedWriteCountsEverythingThatWasNotWritten() {
        val filled = CountDownLatch(1)
        val writes = AtomicInteger()
        val recording =
            recording({
                filled.await()
                if (writes.incrementAndGet() <= 2) Long.MAX_VALUE else throw IOException("gone")
            })
        repeat(5) { recording.aux(light(10L + it)) }
        repeat(4) { recording.wifi(CaptureWifi(20L + it, 1, network = CaptureNetwork.UNVERIFIED)) }
        filled.countDown()
        recording.await()
        assertTrue(recording.stopped)
        assertEquals(RecordingOutcome.INCOMPLETE, result!!.outcome)
        assertEquals(
            mapOf(CaptureStream.LIGHT to 3L, CaptureStream.WIFI to 4L),
            result!!.drops,
        )
        assertEquals(2, recording.file("light.jsonl").lines().count { it.isNotEmpty() })
        assertFalse(File(recording.directory, "complete.json").exists())
    }

    @Test
    fun aRecordingThatCannotStartStopsItsSources() {
        File(folder.root, "run").mkdirs() // The writer never reuses a directory.
        val recording = recording()
        recording.await()
        var cleaned = false
        recording.onStop { cleaned = true }
        assertTrue(recording.stopped && cleaned)
        assertEquals(RecordingOutcome.NOT_STARTED, result!!.outcome)
    }

    @Test
    fun onlyTheSurveysOwnNetworkIsVerified() {
        fun network(seen: String?, survey: String?): CaptureNetwork {
            val sample = Sample(Pt(0f, 0f), rssi = -50, frequency = 5180)
            val reading = WifiReading(sample, ShadowNetwork.newInstance(1), seen)
            return captureWifi(reading, survey, null, null).network
        }
        assertEquals(CaptureNetwork.VERIFIED, network("\"a\"", "\"a\""))
        assertEquals(CaptureNetwork.CHANGED, network("\"b\"", "\"a\""))
        assertEquals(CaptureNetwork.UNVERIFIED, network("\"a\"", null))
        assertEquals(CaptureNetwork.UNVERIFIED, network(null, "\"a\""))
        assertEquals(CaptureNetwork.UNAVAILABLE, captureWifi(null, "\"a\"", null, null).network)
    }

    private fun started(): Recording {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val states = sourceStates(app, emptySet(), camera = false, depth = false)
        return startRecording(app, states, CaptureMode.STANDALONE) { result = it }
    }

    @Test
    fun eachWifiNetworkReportsItselfUntilTheLastIsLost() {
        val recording = started()
        val connections = app.getSystemService(ConnectivityManager::class.java)
        val callback = shadowOf(connections).networkCallbacks.single()
        fun connected(id: Int, name: String) {
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps)
                .setTransportInfo(
                    WifiInfo.Builder().setSsid(name.encodeToByteArray()).setRssi(-50).build()
                )
            callback.onCapabilitiesChanged(ShadowNetwork.newInstance(id), caps)
        }
        connected(1, "first")
        connected(2, "second")
        callback.onLost(ShadowNetwork.newInstance(1))
        connected(2, "roamed")
        callback.onLost(ShadowNetwork.newInstance(2))
        recording.finish()
        val seen =
            recording
                .file("connected_identity.jsonl")
                .lines()
                .filter { it.isNotEmpty() }
                .map {
                    val row = Json.parseToJsonElement(it).jsonObject
                    row["state"]!!.jsonPrimitive.content to
                        row["ssid"]!!.jsonPrimitive.contentOrNull
                }
        assertEquals(
            listOf(
                "UNKNOWN" to null,
                "CONNECTED" to "first",
                "CONNECTED" to "second",
                "CONNECTED" to "roamed",
                "DISCONNECTED" to null,
            ),
            seen,
        )
    }

    /** The looper of the newest recording's sources. */
    private fun sources() =
        ShadowLooper.getAllLoopers().last {
            it.thread.name == "capture-sources" && it.thread.isAlive
        }

    private fun scanDrops(accepted: Boolean): Long? {
        val wifi = shadowOf(app.getSystemService(WifiManager::class.java))
        wifi.setStartScanSucceeds(accepted)
        wifi.setScanResults(emptyList())
        val recording = started()
        shadowOf(sources()).idle()
        app.sendBroadcast(
            Intent(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
                .putExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
        )
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(sources()).idle()
        recording.finish()
        assertEquals("", recording.file("wifi_scan.jsonl"))
        return result!!.drops[CaptureStream.WIFI_SCAN]
    }

    @Test
    fun aRefusedOrFailedScanIsCountedOnceWithoutItsOldResults() {
        assertEquals(1L, scanDrops(accepted = false))
        assertEquals(1L, scanDrops(accepted = true))
    }

    @Test
    fun linksDepthAndWifiToRecordedPoses() {
        val recording = recording()
        val camera = CaptureTransform(1f, 1f, 1f, 0f, 0f, 0f, 1f)
        recording.pose(CapturePose(4, 5, 0, CaptureTracking.TRACKING, camera, null))
        val early = recording.wifi(CaptureWifi(6, 1, network = CaptureNetwork.UNVERIFIED))
        recording.depth(depth(2))
        recording.pose(CapturePose(20, 6, 0, CaptureTracking.PAUSED, null, null))
        recording.wifi(CaptureWifi(21, 1, network = CaptureNetwork.UNAVAILABLE))
        recording.complete(early)
        // The second observation is still waiting for its ping when the recording stops.
        recording.finish()
        val wifi = recording.file("wifi.csv").lines()
        assertTrue(wifi[1], wifi[1].startsWith("0,6,1,0,2,UNVERIFIED"))
        assertTrue(wifi[2], wifi[2].startsWith("1,21,1,,,UNAVAILABLE"))
        assertTrue(recording.file("depth.csv").lines()[1].startsWith("0,10,5,5,0,0,RAW"))
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun nothingNewIsAcceptedWhileTheSourcesStop() {
        val recording = recording()
        recording.aux(light(10))
        val early = recording.wifi(CaptureWifi(20, 1, network = CaptureNetwork.UNVERIFIED))
        recording.onStop {
            // A callback on another thread that got past its own check just before the stop.
            thread {
                recording.aux(light(30))
                recording.pose(CapturePose(30, 6, 0, CaptureTracking.PAUSED, null, null))
                recording.wifi(CaptureWifi(30, 1, network = CaptureNetwork.UNVERIFIED))
                recording.fail(CaptureStream.LIGHT)
                recording.complete(early)
            }
                .join()
        }
        recording.finish()
        fun rows(name: String) = recording.file(name).lines().count { it.isNotEmpty() }
        assertEquals(1, rows("light.jsonl"))
        assertEquals(2, rows("wifi.csv")) // With the header; the early one was still completed.
        assertEquals(1, rows("poses.csv"))
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun aReadingThatOutlivesItsPoseIsKeptWithoutIt() {
        val recording = recording(queued = 10_000_000)
        val camera = CaptureTransform(1f, 1f, 1f, 0f, 0f, 0f, 1f)
        fun pose(at: Long) =
            recording.pose(CapturePose(at, at, 0, CaptureTracking.TRACKING, camera, null))
        pose(1)
        val late = recording.wifi(CaptureWifi(2, 1, network = CaptureNetwork.UNVERIFIED))
        repeat(RECENT_POSE_LINKS) { pose(3L + it) }
        recording.complete(late, late.event.copy(pingStartNs = 3, pingEndNs = 9_000))
        recording.finish()
        val row = recording.file("wifi.csv").lines()[1]
        assertTrue(row, row.startsWith("0,2,1,,,UNVERIFIED") && "3,9000" in row)
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun convertsSsids() {
        assertEquals("Home \"2\"" to CaptureSsidEncoding.TEXT, captureSsid("\"Home \"2\"\""))
        assertEquals("" to CaptureSsidEncoding.TEXT, captureSsid("\"\""))
        assertEquals("ff00ab" to CaptureSsidEncoding.HEX, captureSsid("ff00ab"))
        for (unknown in listOf(null, "<unknown ssid>", "0x", "", "\"a\uFFFD\"")) assertEquals(
            null to null,
            captureSsid(unknown),
        )
        assertEquals("cafe" to CaptureSsidEncoding.TEXT, textSsid("cafe"))
        assertEquals(null to null, textSsid("<unknown ssid>"))
    }

    @Test
    fun packsRowsWithoutPadding() {
        val padded = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 9, 9, 5, 6, 7, 8))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), pack(padded, 2, 2, 6, 2, 2))
        val spread = ByteBuffer.wrap(byteArrayOf(1, 9, 2, 9, 3, 9, 4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), pack(spread, 2, 2, 4, 2, 1))
        assertEquals(0, padded.position())
    }

    @Test
    @Suppress("DEPRECATION")
    fun recordsTheNetworkOnlyInTheRecording() {
        val wifi = app.getSystemService(WifiManager::class.java)
        val network =
            ScanResult().apply {
                SSID = "SecretNet"
                BSSID = "aa:bb:cc:dd:ee:ff"
                capabilities = "[ESS]"
                frequency = 5180
                level = -50
                timestamp = 123
            }
        ScanResult::class
            .java
            .getDeclaredField("wifiSsid")
            .apply { isAccessible = true }
            .set(network, wifiSsid("SecretNet"))
        shadowOf(wifi).setScanResults(listOf(network))
        val recording = started()
        app.sendBroadcast(Intent(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(sources()).idle()
        recording.finish()
        assertEquals(RecordingOutcome.SAVED, result!!.outcome)
        val scan = recording.file("wifi_scan.jsonl")
        assertTrue(scan, "SecretNet" in scan && "aa:bb:cc:dd:ee:ff" in scan)
        assertTrue(recording.directory.path.startsWith(app.noBackupFilesDir.path))
        val outside =
            app.dataDir.walk().filter {
                it.isFile && !it.path.startsWith(app.noBackupFilesDir.path)
            }
        assertTrue(outside.none { "SecretNet" in it.readText() })
    }

    private fun wifiSsid(name: String): Any =
        Class.forName("android.net.wifi.WifiSsid")
            .getMethod("fromUtf8Text", CharSequence::class.java)
            .invoke(null, name)!!
}
