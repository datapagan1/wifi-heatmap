package dev.datapagan.heatmap

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.datapagan.heatmap.capture.CandidatePlanRead
import dev.datapagan.heatmap.capture.CaptureDepth
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.CaptureDrops
import dev.datapagan.heatmap.capture.CaptureInfo
import dev.datapagan.heatmap.capture.CaptureIntrinsics
import dev.datapagan.heatmap.capture.CaptureMode
import dev.datapagan.heatmap.capture.CapturePose
import dev.datapagan.heatmap.capture.CaptureTracking
import dev.datapagan.heatmap.capture.CaptureTransform
import dev.datapagan.heatmap.capture.CaptureVideo
import dev.datapagan.heatmap.capture.CaptureVideoCodec
import dev.datapagan.heatmap.capture.CaptureWriter
import dev.datapagan.heatmap.capture.comparisonDirectory
import dev.datapagan.heatmap.capture.fileDigest
import dev.datapagan.heatmap.capture.inUse
import dev.datapagan.heatmap.capture.readCandidatePlan
import dev.datapagan.heatmap.capture.recordingsDirectory
import dev.datapagan.heatmap.reconstruction.MeasuredMemoryAvailable
import dev.datapagan.heatmap.reconstruction.MeasuredWeightRule
import dev.datapagan.heatmap.reconstruction.ReplayBudget
import dev.datapagan.heatmap.reconstruction.learnedDepthSupported
import dev.datapagan.heatmap.reconstruction.prepareMeasuredComparison
import dev.datapagan.heatmap.reconstruction.runMeasuredComparison
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MeasuredComparisonDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test(timeout = 90_000)
    fun recordingEntryReservesSourceThroughFloorConfirmationAndBackCancels() {
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val capture =
            File(recordingsDirectory(vm.app).apply { mkdirs() }, "comparison-${UUID.randomUUID()}")
        makeCapture(capture, withVideo = true)
        val original = capture.listFiles()!!.associate { it.name to fileDigest(it) {} }
        try {
            ui.waitUntil(15000) { vm.floors.value != null }
            ui.onNodeWithContentDescription("Settings").performClick()
            ui.onNodeWithText("Recordings").performScrollTo().performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithTag("recording-compare-${capture.name}")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.onNodeWithTag("recording-compare-${capture.name}").performScrollTo().performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("Segment 0").fetchSemanticsNodes().isNotEmpty()
            }
            ui.runOnIdle { assertTrue(vm.inUse(capture)) }
            ui.onNodeWithText("Segment 0").performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("New measured depth comparison")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.onNodeWithText("New learned depth comparison").performScrollTo().assertExists()
            if (!learnedDepthSupported()) {
                ui.onNodeWithText("New learned depth comparison").assertIsNotEnabled()
                ui.onNodeWithText("Learned depth requires a 64-bit ARM phone.")
                    .performScrollTo()
                    .assertExists()
            }
            ui.runOnIdle { assertTrue(vm.inUse(capture)) }
            ui.onNodeWithText("New measured depth comparison").performScrollTo().performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("Confirm floor · more walls (fixed 0.7)")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.runOnIdle { assertTrue(vm.inUse(capture)) }
            ui.onNodeWithContentDescription("Back").performClick()
            ui.waitUntil(15000) { vm.comparisonRun.value == null }
            assertNull(vm.comparisonRun.value)
            assertEquals(original, capture.listFiles()!!.associate { it.name to fileDigest(it) {} })
        } finally {
            comparisonDirectory(vm.app.noBackupFilesDir, capture).deleteRecursively()
            capture.deleteRecursively()
        }
    }

    @Test(timeout = 90_000)
    fun modelManagerDoesNotLoadRuntimeOnUnsupportedDevice() {
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.waitUntil(15000) { vm.floors.value != null }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Recordings").performScrollTo().performClick()
        ui.onNodeWithText("Learned depth models").performScrollTo().performClick()
        ui.onNodeWithText("Landscape · first part:", substring = true).assertExists()
        ui.onNodeWithText("Portrait · second part:", substring = true)
            .performScrollTo()
            .assertExists()
        if (!learnedDepthSupported()) {
            ui.onNodeWithText("Learned depth requires a 64-bit ARM phone.", substring = true)
                .performScrollTo()
                .assertExists()
            ui.onNodeWithText("Import model files").performScrollTo().assertIsNotEnabled()
        }
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Recordings").assertExists()
    }

    @Test(timeout = 90_000)
    fun rawOnlyRecordingProducesCopyableNumericReportWithoutCandidate() {
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val capture =
            File(
                recordingsDirectory(vm.app).apply { mkdirs() },
                "raw-comparison-${UUID.randomUUID()}",
            )
        makeCapture(capture, CaptureDepthKind.RAW)
        val original = capture.listFiles()!!.associate { it.name to fileDigest(it) {} }
        try {
            ui.waitUntil(15000) { vm.floors.value != null }
            ui.onNodeWithContentDescription("Settings").performClick()
            ui.onNodeWithText("Recordings").performScrollTo().performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithTag("recording-compare-${capture.name}")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.onNodeWithTag("recording-compare-${capture.name}").performScrollTo().performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("Segment 0").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("Segment 0").performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("Raw depth confidence report")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertTrue(
                ui.onAllNodesWithText("New measured depth comparison")
                    .fetchSemanticsNodes()
                    .isEmpty()
            )
            ui.onNodeWithText("Raw depth confidence report").performClick()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("Distinct raw images: 9", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.waitUntil(15000) { vm.comparisonRun.value == null }
            assertEquals(original, capture.listFiles()!!.associate { it.name to fileDigest(it) {} })
            assertTrue(!comparisonDirectory(vm.app.noBackupFilesDir, capture).exists())
        } finally {
            comparisonDirectory(vm.app.noBackupFilesDir, capture).deleteRecursively()
            capture.deleteRecursively()
        }
    }

    @Test
    fun stoppedSmoothedRecordingToReadOnlyCandidateThroughActualEngine() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val parent =
            Files.createTempDirectory(context.cacheDir.toPath(), "measured-comparison-").toFile()
        try {
            val capture = File(parent, "capture")
            val output = File(parent, "candidates").apply { check(mkdir()) }
            makeCapture(capture)
            val index =
                prepareMeasuredComparison(
                    capture,
                    0,
                    CaptureDepthKind.SMOOTHED,
                    ReplayBudget(100, 1_000_000),
                ) {}
            assertEquals(9, index.frameCount)
            assertEquals(0.0, checkNotNull(index.metadata.floorObservations).lastY, 1e-6)
            val result =
                runMeasuredComparison(
                    index,
                    0f,
                    MeasuredWeightRule.FIXED,
                    output,
                    "device-test",
                    { MeasuredMemoryAvailable(2_000_000_000, 1_000_000_000, false) },
                    {},
                    {},
                )
            val checked =
                readCandidatePlan(capture, result, 0) as CandidatePlanRead.FingerprintChecked
            assertEquals("partial", checked.manifest.result.status)
            assertTrue(checked.manifest.result.comparisonOnly)
            assertTrue(checked.plan.walls.isNotEmpty())
            assertTrue(
                checked.plan.walls.all { wall ->
                    kotlin.math.abs(wall.from.z + 2.0) < .15 &&
                        kotlin.math.abs(wall.to.z + 2.0) < .15
                }
            )
            assertEquals(listOf(result), output.listFiles()!!.toList())
            index.verify {}
        } finally {
            parent.deleteRecursively()
        }
    }

    private fun makeCapture(
        root: File,
        kind: CaptureDepthKind = CaptureDepthKind.SMOOTHED,
        withVideo: Boolean = false,
    ) {
        val width = 40
        val height = 30
        val depth =
            ByteBuffer.allocate(width * height * 2)
                .order(ByteOrder.LITTLE_ENDIAN)
                .apply { repeat(width * height) { putShort(2000) } }
                .array()
        val anchor = CaptureTransform(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        CaptureWriter.create(
                root,
                CaptureInfo(
                    "synthetic",
                    1,
                    1,
                    "test",
                    "synthetic",
                    "35",
                    null,
                    CaptureMode.STANDALONE,
                ),
            )
            .use { writer ->
                val clip = if (withVideo) writer.video(discoveryClip(width, height)) else null
                repeat(9) { i ->
                    val time = 100_000_000L * (i + 1)
                    val camera = anchor.copy(x = -1.4f + .35f * i, y = 1.2f)
                    val pose =
                        writer.pose(
                            CapturePose(
                                time,
                                time,
                                0,
                                CaptureTracking.TRACKING,
                                camera,
                                anchor,
                                groundY = 0f,
                            )
                        )
                    clip?.let { writer.video(discoveryFrame(time, it, pose, i == 0)) }
                    writer.depth(
                        CaptureDepth(
                            time,
                            time,
                            time,
                            pose,
                            kind,
                            width,
                            height,
                            CaptureIntrinsics(30f, 30f, 19.5f, 14.5f),
                            depth,
                            if (kind == CaptureDepthKind.RAW) ByteArray(width * height) { -1 }
                            else null,
                        )
                    )
                }
                writer.finish(1_000_000_000, CaptureDrops(0, 0, 0))
            }
    }

    // Discovery validates the writer index, not the decoder. No actual video is decoded.
    private fun discoveryClip(width: Int, height: Int) =
        CaptureVideo.Clip(
            100_000_000L,
            0,
            CaptureVideoCodec.H264,
            width,
            height,
            0,
            byteArrayOf(0, 0, 0, 1, 103),
        )

    private fun discoveryFrame(time: Long, clip: Long, pose: Long, key: Boolean) =
        CaptureVideo.AccessUnit(
            time,
            0,
            clip,
            time,
            pose,
            time / 1000,
            key,
            CaptureIntrinsics(30f, 30f, 19.5f, 14.5f),
            byteArrayOf(0, 0, 1, 101),
        )
}
