package dev.datapagan.heatmap.capture

import android.Manifest
import android.app.Application
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Looper
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.recordingMessage
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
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
        val denied = sourceStates(app, emptySet(), depth = false)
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
        val all = sourceStates(app, emptySet(), depth = true)
        assertEquals(CaptureStreamState.UNAVAILABLE, all[CaptureStream.VIDEO])
        assertTrue(all.minus(CaptureStream.VIDEO).values.all { it == CaptureStreamState.ENABLED })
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
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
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
        val states = sourceStates(app, emptySet(), depth = false)
        val recording = startRecording(app, states, CaptureMode.STANDALONE) { result = it }
        shadowOf(Looper.getMainLooper()).idle()
        app.sendBroadcast(Intent(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        repeat(50) {
            shadowOf(Looper.getMainLooper()).idle()
            if (recording.file("wifi_scan.jsonl").isEmpty()) Thread.sleep(100)
        }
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
