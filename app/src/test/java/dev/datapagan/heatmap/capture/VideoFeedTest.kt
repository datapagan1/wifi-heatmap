package dev.datapagan.heatmap.capture

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.walk.Registration
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val FRAME_NS = 33_000_000L

private fun nal(value: Int, size: Int = 4) =
    byteArrayOf(0, 0, 0, 1) + ByteArray(size) { value.toByte() }

private val CONFIG = nal(7) + nal(8)

private class FakeEncoder(val output: VideoOutput) : VideoEncoder {
    override val codec = CaptureVideoCodec.H264
    override val width = 1280
    override val height = 720
    val drawn = mutableListOf<Long>()
    var keyRequests = 0
    var closed = false
    var drawFails = false
    var onClose: () -> Unit = {}
    var onDraw: () -> Unit = {}

    override fun draw(timestampNs: Long, paint: () -> Unit) {
        check(!drawFails)
        paint()
        onDraw()
        drawn.add(timestampNs / 1_000)
    }

    override fun requestKeyFrame() {
        keyRequests++
    }

    override fun close() {
        onClose()
        closed = true
    }

    fun emit(index: Int, key: Boolean = false, size: Int = 4) =
        output.unit(nal(index + 1, size), drawn[index], key)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoFeedTest {
    @get:Rule val folder = TemporaryFolder()

    private var result: RecordingResult? = null
    private val ar = FakeAr()
    private lateinit var encoder: FakeEncoder
    private var made = 0
    private var painted = 0

    private fun recording(off: Set<String> = emptySet(), queued: Long = 8_000_000) =
        Recording(
            File(folder.root, "run"),
            CaptureInfo(
                "run",
                0,
                0,
                "test",
                "synthetic",
                "35",
                null,
                CaptureMode.STANDALONE,
                sourceStates(off + listOf("raw_depth", "smoothed_depth"), emptySet(), emptySet()),
            ),
            maxQueued = queued,
        ) {
            result = it
        }

    private fun feed(recording: Recording = recording()) =
        ArFeed(recording) { width, height, output ->
            assertEquals(1920 to 1080, width to height)
            made++
            FakeEncoder(output).also { encoder = it }
        }

    private fun ArFeed.next() {
        ar.timestamp += FRAME_NS
        frame(ar.session, ar.frame, -1f, Registration(Pt(0f, 0f), Pt(4f, 5f), 1f, 0f)) { painted++ }
    }

    private fun ArFeed.finish() {
        recording.stop()
        recording.await()
    }

    private fun ArFeed.records(name: String) =
        File(recording.directory, name)
            .readLines()
            .filter { it.isNotEmpty() }
            .drop(1)
            .map { it.split(",") }

    private fun missed() = result!!.drops[CaptureStream.VIDEO] ?: 0L

    @Test
    fun sizeAndOrientationKeepTheNativeImage() {
        // Corners bottom-left, bottom-right, top-left, top-right: the top is image row v = 0.
        assertEquals(listOf(1f, 1f, 0f, 0f), CODED_UV.filterIndexed { i, _ -> i % 2 == 1 })
        assertEquals(listOf(0f, 1f, 0f, 1f), CODED_UV.filterIndexed { i, _ -> i % 2 == 0 })
        assertEquals(0, presentationRotation(0f, -1f))
        assertEquals(90, presentationRotation(-1f, 0f))
        assertEquals(180, presentationRotation(0f, 1f))
        assertEquals(270, presentationRotation(1f, 0f))
        assertEquals(1920 to 1080, videoSize(1920, 1080) { _, _ -> true })
        assertEquals(1280 to 720, videoSize(1920, 1080) { w, _ -> w <= 1280 })
        assertNull(videoSize(1920, 1080) { _, _ -> false })
    }

    private fun short(vararg unit: Byte) = byteArrayOf(0, 0, 1, *unit)

    private fun long(vararg unit: Byte) = byteArrayOf(0) + short(*unit)

    @Test
    fun onlyAnnexBIsAcceptedAndNothingIsGuessed() {
        val units = nalUnits(long(7, 1) + short(8, 2) + long(5, 0, 3))!!.map { it.toList() }
        assertEquals(listOf<List<Byte>>(listOf(7, 1), listOf(8, 2), listOf(5, 0, 3)), units)
        // Length prefixes, no start code, an empty unit and a forbidden first bit.
        val lengths = byteArrayOf(0, 0, 0, 4, 7, 7, 7, 7, 0, 0, 0, 4, 8, 8, 8, 8)
        for (bad in
            listOf(lengths, byteArrayOf(5, 5, 5, 5, 5), long(7) + short(), long(-1, 1))) assertNull(
            nalUnits(bad)
        )
        // As lengths, this reads as one unit of 357 bytes. It is a three-byte start code.
        val tricky = short(0x65) + ByteArray(357) { 1 }
        assertEquals(1, nalUnits(tricky)!!.size)
        val feed = feed()
        feed.next()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.output.unit(tricky, encoder.drawn[0], true)
        encoder.output.unit(lengths, encoder.drawn[1], false)
        feed.finish()
        assertArrayEquals(tricky, File(feed.recording.directory, "video.bin").readBytes())
        assertEquals(1L, missed())
    }

    @Test
    fun parameterSetsArriveInPartsAndAreNeverLost() {
        val h264 = CaptureVideoCodec.H264
        val whole = short(0x67, 1) + long(0x68, 2) + long(0x68, 3)
        assertTrue(h264.complete(whole))
        assertSame(whole, h264.merge(null, whole))
        // A repeated part changes nothing, whatever its start code.
        assertSame(whole, h264.merge(whole, short(0x68, 3)))
        assertSame(whole, h264.merge(whole, long(0x67, 1)))
        val part = h264.merge(null, short(0x68, 2))!!
        assertTrue(!h264.complete(part))
        assertArrayEquals(long(0x67, 1) + long(0x68, 2), h264.merge(part, long(0x67, 1)))
        // A new sequence set replaces only its own kind.
        assertArrayEquals(
            long(0x67, 9) + long(0x68, 2) + long(0x68, 3),
            h264.merge(whole, long(0x67, 9)),
        )
        assertNull(h264.merge(whole, byteArrayOf(0, 0, 0, 2, 0x67, 1)))
        val h265 = CaptureVideoCodec.H265
        assertTrue(h265.complete(long(0x40, 1) + long(0x42, 1) + long(0x44, 1)))
        assertTrue(!h265.complete(long(0x42, 1) + long(0x44, 1)))
        // Without the picture set no clip starts.
        val feed = feed()
        feed.next()
        feed.next()
        encoder.output.config(h264, long(0x67, 1))
        encoder.emit(0, key = true)
        encoder.output.config(h264, long(0x68, 2))
        encoder.emit(1, key = true)
        feed.finish()
        assertEquals(listOf("1"), feed.records("video.csv").map { it[5] })
        assertEquals(1L, missed())
    }

    @Test
    fun anEncoderThatCannotOpenIsPassedOver() {
        val tried = mutableListOf<Int>()
        val open = { candidate: Int ->
            tried.add(candidate)
            check(candidate > 1)
            "encoder $candidate"
        }
        assertEquals("encoder 2", firstWorking(listOf(0, 1, 2, 3), open))
        assertEquals(listOf(0, 1, 2), tried)
        assertThrows(IllegalStateException::class.java) { firstWorking(listOf(0, 1), open) }
    }

    @Test
    fun noFrameIsAcceptedOnceTheRecordingStops() {
        val feed = feed()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.onClose = { encoder.emit(0, key = true) }
        // The next frame is past the first check when the recording stops.
        ar.onRotation = { feed.recording.stop() }
        feed.next()
        feed.recording.await()
        assertEquals(1, encoder.drawn.size)
        assertEquals(1, feed.records("video.csv").size)
        assertTrue(result!!.drops.toString(), result!!.drops.isEmpty())
    }

    @Test
    fun anEncoderThatOpensAfterTheStopIsClosedUnused() {
        val recording = recording()
        val feed =
            ArFeed(recording) { _, _, output ->
                recording.stop()
                FakeEncoder(output).also { encoder = it }
            }
        feed.next()
        recording.await()
        assertTrue(encoder.closed && encoder.drawn.isEmpty())
        assertTrue(result!!.drops.toString(), result!!.drops.isEmpty())
    }

    @Test
    fun framesAreCountedEvenIfTheEncoderCannotClose() {
        val feed = feed()
        repeat(3) { feed.next() }
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        encoder.onClose = { error("Vendor code failed") }
        feed.finish()
        assertEquals(RecordingOutcome.SAVED, result!!.outcome)
        assertEquals(mapOf(CaptureStream.VIDEO to 2L), result!!.drops)
        assertEquals(1, feed.records("video.csv").size)
        assertEquals(3, feed.records("poses.csv").size)
    }

    @Test
    fun anEncoderThatFailsJustBeforeAFrameIsNotDrawnTo() {
        val feed = feed()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        ar.onRotation = { encoder.output.failed() }
        feed.next()
        feed.finish()
        assertEquals(1, encoder.drawn.size)
        assertEquals(mapOf(CaptureStream.VIDEO to 1L), result!!.drops)
    }

    @Test
    fun stoppingDoesNotWaitForAStuckFrameOrTheEncoder() {
        val feed = feed()
        feed.next()
        val drawing = CountDownLatch(1)
        val free = CountDownLatch(1)
        val drain = CountDownLatch(1)
        encoder.onDraw = {
            drawing.countDown()
            free.await()
            error("The encoder is gone")
        }
        encoder.onClose = {
            free.countDown() // Closing it ends the swap.
            drain.await()
        }
        val gl = thread { feed.next() }
        drawing.await()
        feed.recording.stop() // Would hang here if it drained the encoder.
        assertNull(result)
        drain.countDown()
        feed.recording.await()
        gl.join(5_000)
        assertTrue(!gl.isAlive)
        assertEquals(RecordingOutcome.SAVED, result!!.outcome)
        assertEquals(mapOf(CaptureStream.VIDEO to 2L), result!!.drops)
    }

    @Test
    fun unitsLinkToTheirOwnPosesAndTheReaderAcceptsTheRun() {
        val feed = feed()
        repeat(4) { feed.next() }
        // The encoder is late: the first unit arrives after three more frames.
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        encoder.emit(1)
        encoder.emit(2)
        encoder.onClose = { encoder.emit(3) } // The rest comes out while it drains.
        feed.finish()
        assertTrue(encoder.closed)
        assertEquals(4, painted)
        assertEquals(result!!.drops.toString(), 0L, missed())
        val clip = feed.records("video_clips.csv").single()
        assertEquals(listOf("H264", "1280", "720", "90"), clip.subList(3, 7))
        val units = feed.records("video.csv")
        assertEquals(listOf("0", "1", "2", "3"), units.map { it[5] }) // pose_id
        assertEquals(encoder.drawn.map(Long::toString), units.map { it[6] })
        // Texture intrinsics at the coded size.
        assertEquals(1400f * 1280 / 1920, units[0][8].toFloat(), .001f)
        val reader =
            ProcessBuilder(
                    "python3",
                    "-m",
                    "tools.capture.reader",
                    feed.recording.directory.absolutePath,
                )
                .directory(File(".."))
                .redirectErrorStream(true)
                .start()
        val report = reader.inputStream.bufferedReader().readText()
        assertEquals(report, 0, reader.waitFor())
        assertTrue(report, "\"complete\": true" in report)
    }

    @Test
    fun afterALossNothingIsKeptUntilAKeyframe() {
        val feed = feed(recording(queued = 100_000))
        repeat(8) { feed.next() }
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        // Frame 1 never comes out: counted, and frame 2 cannot be decoded.
        encoder.emit(2)
        assertEquals(1, encoder.keyRequests)
        encoder.emit(3, key = true)
        encoder.emit(4, size = 200_000) // Does not fit the queue.
        assertEquals(2, encoder.keyRequests)
        encoder.emit(5)
        encoder.emit(6, key = true)
        encoder.emit(2) // Late, and already counted.
        encoder.output.unit(nal(1), 1L, false) // No frame of ours.
        feed.finish()
        assertEquals(
            listOf(0, 3, 6).map { encoder.drawn[it].toString() },
            feed.records("video.csv").map { it[6] },
        )
        assertEquals(1, feed.records("video_clips.csv").size)
        // Frames 1, 2, 4, 5 and frame 7, which was still in the encoder.
        assertEquals(5L, missed())
    }

    @Test
    fun aNewSegmentOrConfigurationStartsAClip() {
        val feed = feed()
        feed.next()
        ar.anchorState = com.google.ar.core.TrackingState.STOPPED
        feed.next()
        assertEquals(1, encoder.keyRequests)
        feed.next()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        encoder.emit(1) // Still needs the new segment's keyframe.
        encoder.emit(2, key = true)
        encoder.output.config(CaptureVideoCodec.H264, nal(7, 5) + nal(8))
        encoder.emit(3, key = true)
        feed.finish()
        assertEquals(
            listOf("0" to "0", "1" to "1", "2" to "1"),
            feed.records("video_clips.csv").map { it[0] to it[2] },
        )
        assertEquals(listOf("0", "1", "2"), feed.records("video.csv").map { it[1] })
        assertEquals(1L, missed())
    }

    @Test
    fun aPoseOutsideTheWritersWindowIsLeftOut() {
        val recording = recording()
        fun pose(frame: Long) =
            CapturePose(
                frame,
                frame,
                0,
                CaptureTracking.TRACKING,
                CaptureTransform(0f, 0f, 0f, 0f, 0f, 0f, 1f),
                null,
                null,
                null,
            )
        repeat(RECENT_POSE_LINKS + 1) { recording.pose(pose(it + 1L)) }
        val clip = CaptureVideo.Clip(1, 0, CaptureVideoCodec.H264, 2, 2, 0, nal(9))
        for ((frame, header) in listOf(1L to clip, 2L to null)) {
            recording.video(header, 8L, frame, 0) { id, pose ->
                CaptureVideo.AccessUnit(frame, 0, id, frame, pose, frame, true, null, nal(1))
            }
        }
        recording.stop()
        recording.await()
        val rows = File(recording.directory, "video.csv").readLines().drop(1)
        assertEquals(listOf("", "1"), rows.filter { it.isNotEmpty() }.map { it.split(",")[5] })
    }

    @Test
    fun nothingThatDependsOnARejectedUnitIsWritten() {
        val recording = recording()
        val clip = CaptureVideo.Clip(1, 0, CaptureVideoCodec.H264, 2, 2, 0, CONFIG)
        // The writer refuses a unit or a clip from before the last clip.
        fun unit(at: Long, key: Boolean = false, header: CaptureVideo.Clip? = null) =
            recording.video(header, 8, at, 0) { id, pose ->
                CaptureVideo.AccessUnit(at, 0, id, at, pose, at, key, null, nal(1))
            }
        unit(2, key = true, header = clip)
        unit(0)
        unit(3)
        unit(4, key = true)
        unit(5)
        val early = CaptureVideo.Clip(0, 0, CaptureVideoCodec.H264, 2, 2, 0, CONFIG)
        unit(6, key = true, header = early)
        unit(7)
        unit(
            8,
            key = true,
            header = CaptureVideo.Clip(8, 0, CaptureVideoCodec.H264, 2, 2, 0, CONFIG),
        )
        recording.stop()
        recording.await()
        val rows = File(recording.directory, "video.csv").readLines().filter { it.isNotEmpty() }
        assertEquals(listOf("2", "4", "5", "8"), rows.drop(1).map { it.split(",")[2] })
        assertEquals(4L, missed())
    }

    @Test
    fun theEncoderCanDeliverWhileAFrameIsBeingDrawn() {
        val feed = feed()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        // A swap that waits for the output thread must not hold what that thread needs.
        encoder.onDraw = {
            val output = thread { encoder.emit(0, key = true) }
            output.join(5_000)
            assertTrue("The output thread is blocked", !output.isAlive)
        }
        feed.next()
        encoder.onDraw = {}
        encoder.onClose = { encoder.emit(1) }
        feed.finish()
        assertEquals(2, feed.records("video.csv").size)
        assertTrue(result!!.drops.toString(), result!!.drops.isEmpty())
    }

    @Test
    fun switchedOffNothingIsCreated() {
        val feed = feed(recording(off = setOf("video")))
        feed.next()
        feed.finish()
        assertEquals(0, made)
        assertEquals(0, painted)
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun anEncoderThatFailsStopsOnlyTheVideo() {
        val feed = feed()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        encoder.drawFails = true
        repeat(4) { feed.next() }
        feed.finish()
        assertEquals(1, encoder.drawn.size)
        assertTrue(encoder.closed)
        assertEquals(RecordingOutcome.SAVED, result!!.outcome)
        // The frame it failed on and the three after it, each once.
        assertEquals(mapOf(CaptureStream.VIDEO to 4L), result!!.drops)
        assertEquals(1, feed.records("video.csv").size)
        assertEquals(5, feed.records("poses.csv").size)
    }

    @Test
    fun afterAnOutputFailureEveryLaterFrameIsCounted() {
        val feed = feed()
        feed.next()
        encoder.output.config(CaptureVideoCodec.H264, CONFIG)
        encoder.emit(0, key = true)
        encoder.output.failed()
        repeat(3) { feed.next() }
        feed.finish()
        assertEquals(mapOf(CaptureStream.VIDEO to 3L), result!!.drops)
    }

    @Test
    fun anEncoderThatCannotStartLosesEveryFrame() {
        var tries = 0
        val feed =
            ArFeed(recording()) { _, _, _ ->
                tries++
                error("No encoder")
            }
        repeat(3) { feed.next() }
        feed.finish()
        assertEquals(1, tries)
        assertEquals(mapOf(CaptureStream.VIDEO to 3L), result!!.drops)
    }
}
