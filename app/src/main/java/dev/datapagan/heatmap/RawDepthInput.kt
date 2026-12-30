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

/** One fresh raw image's sampled world-space endpoints. Never persisted; processing is local. */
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

/**
 * Reads matched images at the fresh pose on the GL thread. The ray traversal is on a single worker,
 * with at most one frame in flight, so dense depth cannot stall the camera callback.
 */
internal class RawDepthInput(private val evidence: DepthEvidence) {
    private val worker = EvidenceWorker()
    private var lastTimestamp = 0L
    private var lastCapture = 0L
    private var phase = 0
    @Volatile private var ground: Float? = null
    @Volatile
    var busySkips = 0L
        private set

    @Volatile private var usedImages = 0L

    @Volatile
    var oldImages = 0L
        private set

    @Volatile
    var unavailableImages = 0L
        private set

    @Volatile private var lagNs = 0L

    /** How far the used images were behind their camera frames on average. */
    val lagMs
        get() = lagNs / usedImages.coerceAtLeast(1) / NS_PER_MS

    fun resume() {
        lastCapture = 0
    }

    fun observeFloor(y: Float) {
        ground = y
    }

    fun capture(frame: Frame, camera: Camera, pose: Pose, now: Long) {
        if (!canCapture(now)) return
        try {
            var stamp = 0L
            val input =
                frame.acquireRawDepthImage16Bits().use { raw ->
                    if (!freshRawDepth(raw.timestamp, lastTimestamp)) {
                        oldImages++
                        return
                    }
                    stamp = raw.timestamp
                    frame.acquireRawDepthConfidenceImage().use { confidence ->
                        require(raw.width == confidence.width && raw.height == confidence.height)
                        read(raw, confidence, camera, pose)
                    }
                }
            val accepted = worker.offer {
                try {
                    input.integrate(evidence)
                } catch (_: Exception) {
                    evidence.discardFrame()
                }
            }
            if (accepted) {
                // Only now is the image used; until then it is tried again with the next frame.
                lastTimestamp = stamp
                lagNs += frame.timestamp - stamp
                usedImages++
                lastCapture = now
            } else busySkips++
        } catch (_: NotYetAvailableException) {
            // Normal while initializing; no partial frame was integrated.
            unavailableImages++
        } catch (_: Exception) {
            evidence.discardFrame()
        }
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

    private fun read(raw: Image, confidence: Image, camera: Camera, pose: Pose): EvidenceFrame {
        val depth = raw.pixels(2)
        val certainty = confidence.pixels(1)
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
        phase %= stride * stride
        for (row in phase / stride until raw.height step stride) for (col in
            phase % stride until raw.width step stride) {
            val mm = depth.sample(row, col)
            val trusted = certainty.sample(row, col)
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
        phase++
        return EvidenceFrame(origin, ground, rays, used, rejected)
    }
}

private fun Image.pixels(bytes: Int) =
    planes[0].let { DepthPixels(it.buffer, width, height, it.rowStride, it.pixelStride, bytes) }
