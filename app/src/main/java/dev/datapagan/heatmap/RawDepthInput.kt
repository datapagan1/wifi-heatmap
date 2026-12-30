package dev.datapagan.heatmap

import android.media.Image
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.exceptions.NotYetAvailableException
import dev.datapagan.heatmap.capture.depthIntrinsics
import kotlin.math.ceil
import kotlin.math.sqrt

private const val EVIDENCE_INTERVAL_MS = 350L
private const val MIN_STRIDE = 2
private const val MAX_SAMPLES = 4800f
private const val MM_PER_METRE = 1000f
private const val PIXEL_CENTRE = .5f
private const val AXES = 3
private const val RAY_STRIDE = 4
private const val NS_PER_MS = 1_000_000
private const val PERCENT = 100

/** One fresh depth image's sampled world-space endpoints. Never persisted; processing is local. */
private class EvidenceFrame(
    val origin: EvidencePoint,
    val floor: Float?,
    val rays: FloatArray,
    val used: Int,
    val rejected: Int,
) {
    fun integrate(evidence: DepthEvidence) {
        evidence.updateFloor(floor)
        evidence.reject(rejected)
        for (i in 0 until used step RAY_STRIDE) {
            evidence.add(
                origin,
                EvidencePoint(rays[i], rays[i + 1], rays[i + 2]),
                rays[i + RAY_STRIDE - 1].toInt(),
            )
        }
        evidence.finishFrame()
    }
}

/** What one kind of depth image contributed. The images of a frame are tried independently. */
internal class DepthSource(private val name: String) {
    private var last = 0L
    @Volatile private var images = 0L
    @Volatile private var old = 0L
    @Volatile private var unavailable = 0L
    @Volatile private var lagNs = 0L
    @Volatile private var usable = 0L
    @Volatile private var sampled = 0L

    fun fresh(timestamp: Long) = freshDepth(timestamp, last).also { if (!it) old++ }

    fun missing() {
        unavailable++
    }

    /** Only now is the image used; until then it is tried again with the next frame. */
    fun used(timestamp: Long, frameTimestamp: Long, usablePixels: Int, pixels: Int) {
        last = timestamp
        lagNs += frameTimestamp - timestamp
        usable += usablePixels
        sampled += pixels
        images++
    }

    override fun toString() =
        "$name: $images images, ${usable * PERCENT / sampled.coerceAtLeast(1)}% of pixels usable, " +
            "$old old, $unavailable unavailable, " +
            "${lagNs / images.coerceAtLeast(1) / NS_PER_MS} ms behind camera"
}

/**
 * Reads depth images at the fresh pose on the GL thread. Raw depth is accurate but leaves blank
 * walls empty, so smoothed depth, which fills them, is added as a second and weaker source. The ray
 * traversal is on a single worker, with at most one frame in flight, so dense depth cannot stall
 * the camera callback.
 */
internal class RawDepthInput(private val evidence: DepthEvidence) {
    private val worker = EvidenceWorker()
    private val raw = DepthSource("Raw")
    private val smoothed = DepthSource("Smoothed")
    private var lastCapture = 0L
    private var phase = 0
    @Volatile private var ground: Float? = null
    @Volatile private var busySkips = 0L

    val report
        get() = "${evidence.report} · $busySkips busy skips\n$raw\n$smoothed"

    fun resume() {
        lastCapture = 0
    }

    fun observeFloor(y: Float) {
        ground = y
    }

    fun capture(frame: Frame, camera: Camera, pose: Pose, now: Long) {
        if (!canCapture(now)) return
        val inputs =
            listOfNotNull(
                acquire(raw, frame::acquireRawDepthImage16Bits) { depth ->
                    frame.acquireRawDepthConfidenceImage().use { read(depth, it, camera, pose) }
                },
                acquire(smoothed, frame::acquireDepthImage16Bits) { read(it, null, camera, pose) },
            )
        if (inputs.isEmpty()) return
        phase++ // once for both images, or each would only ever see half of the lattice
        val accepted = worker.offer {
            for ((_, _, input) in inputs) try {
                input.integrate(evidence)
            } catch (_: Exception) {
                evidence.discardFrame()
            }
        }
        if (accepted) {
            for ((source, stamp, input) in inputs) {
                val usable = input.used / RAY_STRIDE
                source.used(stamp, frame.timestamp, usable, usable + input.rejected)
            }
            lastCapture = now
        } else busySkips++
    }

    private fun acquire(
        source: DepthSource,
        image: () -> Image,
        read: (Image) -> EvidenceFrame,
    ): Triple<DepthSource, Long, EvidenceFrame>? =
        try {
            image().use {
                if (source.fresh(it.timestamp)) Triple(source, it.timestamp, read(it)) else null
            }
        } catch (_: NotYetAvailableException) {
            // Normal while initializing; no partial frame was integrated.
            source.missing()
            null
        } catch (_: Exception) {
            evidence.discardFrame()
            null
        }

    private fun canCapture(now: Long): Boolean =
        when {
            now - lastCapture < EVIDENCE_INTERVAL_MS -> false
            worker.busy -> {
                busySkips++
                false
            }
            else -> true
        }

    /** Called off-main after the GL thread has stopped offering frames. */
    fun awaitIdle() {
        worker.awaitIdle()
    }

    /** Call after awaitIdle, while the GL thread is paused. */
    fun snapshot() = evidence.snapshot(ground)

    fun release() {
        worker.release()
    }

    private fun read(raw: Image, confidence: Image?, camera: Camera, pose: Pose): EvidenceFrame {
        require(
            confidence == null || raw.width == confidence.width && raw.height == confidence.height
        )
        val depth = raw.pixels(2)
        val certainty = confidence?.pixels(1)
        val lens = camera.depthIntrinsics(raw.width, raw.height)
        val origin = EvidencePoint(pose.tx(), pose.ty(), pose.tz())
        val stride =
            ceil(sqrt(raw.width.toDouble() * raw.height / MAX_SAMPLES))
                .toInt()
                .coerceAtLeast(MIN_STRIDE)
        val rows = (raw.height + stride - 1) / stride
        val cols = (raw.width + stride - 1) / stride
        val rays = FloatArray(rows * cols * RAY_STRIDE)
        val v = FloatArray(AXES)
        val world = FloatArray(AXES)
        var used = 0
        var rejected = 0
        // Cycle the sampling lattice so a sparse valid pixel pattern is not missed every time.
        val phase = phase % (stride * stride)
        for (row in phase / stride until raw.height step stride) for (col in
            phase % stride until raw.width step stride) {
            val mm = depth.sample(row, col)
            // Smoothed depth has no confidence of its own; the lowest accepted one makes it weaker.
            val trusted = certainty?.sample(row, col) ?: EVIDENCE_MIN_CONFIDENCE
            if (mm == 0 || trusted < EVIDENCE_MIN_CONFIDENCE) {
                rejected++
                continue
            }
            val z = mm / MM_PER_METRE
            v[0] = (col + PIXEL_CENTRE - lens.cx) * z / lens.fx
            v[1] = -(row + PIXEL_CENTRE - lens.cy) * z / lens.fy
            v[2] = -z
            pose.transformPoint(v, 0, world, 0)
            for (value in world) rays[used++] = value
            rays[used++] = trusted.toFloat()
        }
        return EvidenceFrame(origin, ground, rays, used, rejected)
    }
}

private fun Image.pixels(bytes: Int) =
    planes[0].let { DepthPixels(it.buffer, width, height, it.rowStride, it.pixelStride, bytes) }
