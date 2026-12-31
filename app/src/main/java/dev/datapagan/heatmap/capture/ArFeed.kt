package dev.datapagan.heatmap.capture

import android.media.Image
import android.os.SystemClock
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import dev.datapagan.heatmap.walk.Registration
import java.nio.ByteBuffer

/** Copies an image plane into tightly packed rows. */
@Suppress("LongParameterList") // The layout of an Image plane.
internal fun pack(
    source: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    bytesPerPixel: Int,
): ByteArray {
    val row = width * bytesPerPixel
    val out = ByteArray(row * height)
    val data = source.duplicate()
    for (y in 0 until height) {
        if (pixelStride == bytesPerPixel) {
            data.position(y * rowStride)
            data.get(out, y * row, row)
        } else
            for (i in 0 until row) {
                val x = i / bytesPerPixel
                out[y * row + i] = data.get(y * rowStride + x * pixelStride + i % bytesPerPixel)
            }
    }
    return out
}

private const val DEPTH_BYTES = 2
private const val COLOR_CHANNELS = 4

private fun Image.packed(bytesPerPixel: Int) =
    planes[0].let { pack(it.buffer, width, height, it.rowStride, it.pixelStride, bytesPerPixel) }

/** The plan position of AR X/Z is `(tx, ty) + rotation * (x, z)`. */
internal fun Registration.captureAlignment(): CapturePlanAlignment {
    val origin = map(dev.datapagan.heatmap.Pt(0f, 0f))
    return CapturePlanAlignment(origin.x, origin.y, cosine, sine)
}

private fun Pose.capture() = CaptureTransform(tx(), ty(), tz(), qx(), qy(), qz(), qw())

private fun CameraIntrinsics.scaledTo(width: Int, height: Int): CaptureIntrinsics {
    val (w, h) = imageDimensions
    val x = width.toFloat() / w
    val y = height.toFloat() / h
    return CaptureIntrinsics(
        focalLength[0] * x,
        focalLength[1] * y,
        principalPoint[0] * x,
        principalPoint[1] * y,
    )
}

/** Depth images match the camera texture, not the CPU image, which may have another shape. */
internal fun Camera.depthIntrinsics(width: Int, height: Int) =
    textureIntrinsics.scaledTo(width, height)

private class ArFrame(val frame: Frame, val elapsedNs: Long, val segment: Int) {
    val camera: Camera = frame.camera

    fun geometry() = GeometryFrame(elapsedNs, frame.timestamp, segment, null)
}

private class PlaneShape(
    val center: CaptureTransform,
    val extentX: Float,
    val extentZ: Float,
    val polygon: FloatArray,
)

/** Records every new AR frame. GL thread only; images are copied and closed there. */
@Suppress("TooManyFunctions") // One function per source.
internal class ArFeed(val recording: Recording, encoder: VideoEncoderFactory = ::openEncoder) {
    private val video = VideoFeed(recording, encoder)
    private var lastFrameNs = 0L
    private val lastDepthNs = mutableMapOf<CaptureDepthKind, Long>()
    private var anchor: Anchor? = null
    private var segment = 0
    private var lastPointNs: Long? = null
    // Plane IDs hold within one segment.
    private val planeIds = mutableMapOf<Plane, Long>()
    private var planeSegment: Int? = null

    fun release() {
        anchor?.detach()
        anchor = null
    }

    /** [paint] draws the camera image alone, for the video. */
    fun frame(
        session: Session,
        frame: Frame,
        groundY: Float?,
        alignment: Registration?,
        paint: () -> Unit = {},
    ) {
        if (recording.stopped || frame.timestamp <= lastFrameNs) return
        lastFrameNs = frame.timestamp
        val now = SystemClock.elapsedRealtimeNanos()
        anchor(session, frame.camera)
        val f = ArFrame(frame, now, segment)
        record(CaptureStream.TRACKING) { tracking(f) }
        record(CaptureStream.LIGHT) { light(f) }
        record(CaptureStream.CAMERA_INTRINSICS) { intrinsics(f) }
        // The pose goes first, so that this frame's depth can link to it.
        record(CaptureStream.POSES) { pose(f, groundY, alignment) }
        record(CaptureStream.FEATURE_POINTS) { points(f) }
        record(CaptureStream.PLANES) { planes(session, f) }
        record(CaptureStream.RAW_DEPTH) {
            depth(f, CaptureDepthKind.RAW) { frame.acquireRawDepthImage16Bits() }
        }
        record(CaptureStream.SMOOTHED_DEPTH) {
            depth(f, CaptureDepthKind.SMOOTHED) { frame.acquireDepthImage16Bits() }
        }
        // Not with the monitor held, see VideoFeed.
        record(CaptureStream.VIDEO) { video.frame(frame, f.camera, now, f.segment, paint) }
    }

    private inline fun record(stream: CaptureStream, action: () -> Unit) {
        if (!recording.on(stream)) return
        runCatching(action).onFailure {
            // Depth is not ready for some frames; that is not a loss.
            if (it !is NotYetAvailableException) recording.fail(stream)
        }
    }

    /** One anchor per segment. A stopped anchor starts a new segment. */
    private fun anchor(session: Session, camera: Camera) {
        val lost = anchor?.trackingState == TrackingState.STOPPED
        if (camera.trackingState != TrackingState.TRACKING || (anchor != null && !lost)) return
        if (lost) {
            anchor?.detach()
            segment++
        }
        anchor = runCatching { session.createAnchor(camera.pose) }.getOrNull()
    }

    private fun tracking(f: ArFrame) =
        recording.aux(
            CaptureTrackingEvent(
                f.elapsedNs,
                f.frame.timestamp,
                f.segment,
                CaptureTracking.valueOf(f.camera.trackingState.name),
                f.camera.trackingFailureReason.takeIf { it != TrackingFailureReason.NONE }?.name,
            )
        )

    private fun light(f: ArFrame) {
        val estimate = f.frame.lightEstimate
        val valid = estimate.state == LightEstimate.State.VALID
        val color =
            if (valid)
                FloatArray(COLOR_CHANNELS).also { estimate.getColorCorrection(it, 0) }.toList()
            else null
        recording.aux(
            CaptureLight(
                f.elapsedNs,
                f.frame.timestamp,
                f.segment,
                valid,
                if (valid) estimate.pixelIntensity else null,
                color,
            )
        )
    }

    private fun intrinsics(f: ArFrame) {
        val camera = f.camera.imageIntrinsics
        val (width, height) = camera.imageDimensions
        recording.aux(
            CaptureCameraIntrinsics(
                f.elapsedNs,
                f.frame.timestamp,
                f.segment,
                width,
                height,
                camera.scaledTo(width, height),
            )
        )
    }

    private fun pose(f: ArFrame, groundY: Float?, alignment: Registration?) {
        val tracked = f.camera.trackingState == TrackingState.TRACKING
        recording.pose(
            CapturePose(
                f.elapsedNs,
                f.frame.timestamp,
                f.segment,
                CaptureTracking.valueOf(f.camera.trackingState.name),
                if (tracked) f.camera.pose.capture() else null,
                anchor
                    ?.takeIf { tracked && it.trackingState == TrackingState.TRACKING }
                    ?.pose
                    ?.capture(),
                groundY,
                alignment?.captureAlignment(),
            )
        )
    }

    private fun points(f: ArFrame) {
        f.frame.acquirePointCloud().use { cloud ->
            val pointNs = cloud.timestamp
            if (pointNs == lastPointNs) return
            val xyzc = cloud.points.duplicate().let { FloatArray(it.remaining()).also(it::get) }
            val ids = cloud.ids.duplicate().let { IntArray(it.remaining()).also(it::get) }
            val bytes = xyzc.size * Float.SIZE_BYTES + ids.size * Int.SIZE_BYTES
            recording.geometry(CaptureStream.FEATURE_POINTS, f.geometry(), bytes) {
                CaptureGeometry.Points(it, pointNs, xyzc, ids)
            }
            lastPointNs = pointNs
        }
    }

    /** All planes at the start of a segment, then each one whenever ARCore changes it. */
    private fun planes(session: Session, f: ArFrame) {
        val first = planeSegment != f.segment
        val planes =
            if (first) session.getAllTrackables(Plane::class.java)
            else f.frame.getUpdatedTrackables(Plane::class.java)
        if (first) {
            planeIds.clear()
            planeSegment = f.segment
        }
        planes.forEach { record(CaptureStream.PLANES) { plane(f, it) } }
    }

    private fun planeId(plane: Plane) = planeIds.getOrPut(plane) { planeIds.size.toLong() }

    private fun plane(f: ArFrame, plane: Plane) {
        val id = planeId(plane)
        val type = CapturePlaneType.valueOf(plane.type.name)
        val tracking = CaptureTracking.valueOf(plane.trackingState.name)
        val parent = plane.subsumedBy?.let(::planeId)
        val read = runCatching { shape(plane) }
        // A plane that is not tracked may have no shape left to read. A tracked one must.
        val shape =
            if (tracking == CaptureTracking.TRACKING) read.getOrThrow() else read.getOrNull()
        val polygon = shape?.polygon ?: FloatArray(0)
        recording.geometry(CaptureStream.PLANES, f.geometry(), polygon.size * Float.SIZE_BYTES) {
            CaptureGeometry.Plane(
                it,
                id,
                type,
                tracking,
                parent,
                shape?.center,
                shape?.extentX,
                shape?.extentZ,
                polygon,
            )
        }
    }

    private fun shape(plane: Plane): PlaneShape {
        val polygon = plane.polygon.duplicate()
        return PlaneShape(
            plane.centerPose.capture(),
            plane.extentX,
            plane.extentZ,
            FloatArray(polygon.remaining()).also(polygon::get),
        )
    }

    private fun depth(f: ArFrame, kind: CaptureDepthKind, acquire: () -> Image) {
        acquire().use { image ->
            if (image.timestamp == lastDepthNs[kind]) return
            val confidence =
                if (kind == CaptureDepthKind.RAW)
                    f.frame.acquireRawDepthConfidenceImage().use { it.packed(1) }
                else null
            recording.depth(
                CaptureDepth(
                    f.elapsedNs,
                    f.frame.timestamp,
                    image.timestamp,
                    null,
                    kind,
                    image.width,
                    image.height,
                    f.camera.depthIntrinsics(image.width, image.height),
                    image.packed(DEPTH_BYTES),
                    confidence,
                    f.segment,
                )
            )
            lastDepthNs[kind] = image.timestamp
        }
    }
}
