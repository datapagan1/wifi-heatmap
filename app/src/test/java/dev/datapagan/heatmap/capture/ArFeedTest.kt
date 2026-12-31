package dev.datapagan.heatmap.capture

import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Plane
import com.google.ar.core.PointCloud
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.Trackable
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.walk.Registration
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val POSE = Pose(floatArrayOf(1f, 2f, 3f), floatArrayOf(0f, 0f, 0f, 1f))

private fun intrinsics(width: Int, height: Int, focal: Float) =
    object : CameraIntrinsics() {
        override fun getImageDimensions() = intArrayOf(width, height)

        override fun getFocalLength() = floatArrayOf(focal, focal)

        override fun getPrincipalPoint() = floatArrayOf(width / 2f, height / 2f)
    }

// A 4:3 CPU image and a 16:9 texture, as on many phones.
private class FakeCamera : Camera() {
    override fun getPose() = POSE

    override fun getTrackingState() = TrackingState.TRACKING

    override fun getTrackingFailureReason() = TrackingFailureReason.NONE

    override fun getImageIntrinsics() = intrinsics(640, 480, 500f)

    override fun getTextureIntrinsics() = intrinsics(1920, 1080, 1400f)
}

private class FakePlane(
    var state: TrackingState = TrackingState.TRACKING,
    var parent: FakePlane? = null,
) : Plane() {
    override fun getType() = Plane.Type.VERTICAL

    override fun getTrackingState() = state

    override fun getSubsumedBy() = parent

    override fun getCenterPose() = if (state == TrackingState.STOPPED) error("No shape") else POSE

    override fun getExtentX() = 2f

    override fun getExtentZ() = 1f

    override fun getPolygon() = FloatBuffer.wrap(floatArrayOf(-1f, 0f, 1f, 0f, 0f, 1f))

    // Plane compares native handles, which fakes do not have.
    override fun equals(other: Any?) = this === other

    override fun hashCode() = System.identityHashCode(this)
}

/** One ARCore session whose next frame the test sets up. */
internal class FakeAr {
    var timestamp = 1L
    var onRotation: () -> Unit = {} // Runs just before the video accepts the frame.
    var upU = -.5f // The texture direction at the top of the screen.
    var pointNs = 10L
    var released = 0
    var detached = 0
    var acquired = 0
    var anchorState = TrackingState.TRACKING
    var all = emptyList<Plane>()
    var updated = emptyList<Plane>()

    private val camera = FakeCamera()

    private val cloud =
        object : PointCloud() {
            override fun getTimestamp() = pointNs

            override fun getPoints() = FloatBuffer.wrap(floatArrayOf(1f, 2f, 3f, .5f))

            override fun getIds() = IntBuffer.wrap(intArrayOf(7))

            override fun release() {
                released++
            }

            override fun close() = release()
        }

    private val estimate =
        object : LightEstimate() {
            override fun getState() = LightEstimate.State.NOT_VALID
        }

    val frame =
        object : Frame() {
            override fun getTimestamp() = this@FakeAr.timestamp

            override fun transformCoordinates2d(
                inputCoordinates: Coordinates2d,
                inputVertices2d: FloatBuffer,
                outputCoordinates: Coordinates2d,
                outputVertices2d: FloatBuffer,
            ) {
                onRotation()
                outputVertices2d.put(floatArrayOf(.5f, .5f, .5f + upU, .5f)).rewind()
            }

            override fun getCamera() = this@FakeAr.camera

            override fun getLightEstimate() = estimate

            override fun acquirePointCloud() = cloud.also { acquired++ }

            override fun <T : Trackable> getUpdatedTrackables(type: Class<T>) =
                updated.map { type.cast(it)!! }.toMutableList()

            override fun acquireRawDepthImage16Bits() = throw NotYetAvailableException()

            override fun acquireDepthImage16Bits() = error("Depth failed")
        }

    val session =
        object : Session() {
            override fun createAnchor(pose: Pose): Anchor {
                anchorState = TrackingState.TRACKING
                return object : Anchor() {
                    override fun getPose() = POSE

                    override fun getTrackingState() = anchorState

                    override fun detach() {
                        detached++
                    }
                }
            }

            override fun <T : Trackable> getAllTrackables(type: Class<T>) =
                all.map { type.cast(it)!! }.toMutableList()
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArFeedTest {
    @get:Rule val folder = TemporaryFolder()

    private var result: RecordingResult? = null
    private val ar = FakeAr()

    private fun recording(off: Set<String> = emptySet()) =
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
                // VideoFeedTest covers video; there is no encoder here.
                sourceStates(off + "video", emptySet(), emptySet()),
            ),
        ) {
            result = it
        }

    private fun ArFeed.next() {
        frame(ar.session, ar.frame, -1f, Registration(Pt(0f, 0f), Pt(4f, 5f), 1f, 0f))
        ar.timestamp++
    }

    private fun ArFeed.finish() {
        recording.stop()
        recording.await()
    }

    private fun ArFeed.rows(name: String) =
        File(recording.directory, name).readLines().filter { it.isNotEmpty() }

    private fun ArFeed.records(name: String) = rows(name).drop(1).map { it.split(",") }

    @Test
    fun recordsEveryNewArFrame() {
        val feed = ArFeed(recording())
        feed.next()
        ar.timestamp--
        feed.next() // The same camera frame again.
        feed.next()
        feed.finish()
        val poses = feed.rows("poses.csv")
        assertEquals(3, poses.size)
        assertTrue(poses[1], poses[1].endsWith("-1.0,4.0,5.0,1.0,0.0"))
        for (name in listOf("tracking", "light", "camera_intrinsics")) assertEquals(
            2,
            feed.rows("$name.jsonl").size,
        )
        // Depth that is not ready is not a loss; a failure is.
        assertEquals(mapOf(CaptureStream.SMOOTHED_DEPTH to 2L), result!!.drops)
        assertEquals(0, ar.detached) // Left to the GL thread.
        repeat(2) { feed.release() }
        assertEquals(1, ar.detached)
    }

    @Test
    fun recordsAPointCloudOncePerTimestampAndReleasesIt() {
        val feed = ArFeed(recording(setOf("smoothed_depth")))
        feed.next()
        feed.next()
        ar.pointNs = 20
        feed.next()
        feed.finish()
        val rows = feed.records("feature_points.csv")
        assertEquals(listOf("10", "20"), rows.map { it[5] })
        // Each is linked to the pose of its own frame: id, pose, count.
        assertEquals(listOf("0", "2"), rows.map { it[4] })
        assertEquals(listOf("1", "1"), rows.map { it[6] })
        assertEquals(40L, File(feed.recording.directory, "feature_points.bin").length())
        assertEquals(3, ar.released)
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun keepsPlaneIdsWithinASegment() {
        val first = FakePlane()
        val second = FakePlane()
        val unseen = FakePlane()
        ar.all = listOf(first, second)
        val feed = ArFeed(recording(setOf("smoothed_depth")))
        feed.next()
        second.parent = unseen
        second.state = TrackingState.STOPPED
        ar.updated = listOf(second)
        feed.next()
        ar.updated = listOf(unseen, first)
        feed.next()
        // A lost anchor starts a new segment: every current plane again, numbered afresh.
        ar.anchorState = TrackingState.STOPPED
        ar.all = listOf(unseen)
        feed.next()
        feed.finish()
        val rows = feed.records("planes.csv")
        // segment, plane ID, tracking, parent
        assertEquals(
            listOf(
                listOf("0", "0", "TRACKING", ""),
                listOf("0", "1", "TRACKING", ""),
                listOf("0", "1", "STOPPED", "2"),
                listOf("0", "2", "TRACKING", ""),
                listOf("0", "0", "TRACKING", ""),
                listOf("1", "0", "TRACKING", ""),
            ),
            rows.map { listOf(it[3], it[5], it[7], it[8]) },
        )
        val stopped = rows[2]
        assertTrue(stopped.subList(9, 18).all { it.isEmpty() })
        assertEquals("0", stopped[18])
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun switchedOffGeometryIsNotEvenRead() {
        ar.all = listOf(FakePlane())
        val feed = ArFeed(recording(setOf("smoothed_depth", "feature_points", "planes")))
        feed.next()
        feed.finish()
        assertTrue(feed.records("planes.csv").isEmpty())
        assertTrue(feed.records("feature_points.csv").isEmpty())
        assertEquals(0, ar.acquired)
        assertTrue(result!!.drops.isEmpty())
    }

    @Test
    fun theHostReaderAcceptsARunWithGeometry() {
        ar.all = listOf(FakePlane())
        val feed = ArFeed(recording(setOf("smoothed_depth")))
        feed.next()
        feed.finish()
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
        assertNull(result!!.drops[CaptureStream.PLANES])
    }

    @Test
    fun depthUsesTheTextureShapeNotTheCpuImage() {
        val intrinsics = FakeCamera().depthIntrinsics(160, 90)
        // 1400 at 1920 wide is 116.67 at 160; the CPU image would give 125 and 93.75.
        assertEquals(1400f / 12, intrinsics.fx, .001f)
        assertEquals(1400f / 12, intrinsics.fy, .001f)
        assertEquals(80f, intrinsics.cx, .001f)
        assertEquals(45f, intrinsics.cy, .001f)
    }
}
