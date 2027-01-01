package dev.datapagan.heatmap.evidence

import android.media.Image
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import dev.datapagan.heatmap.capture.depthIntrinsics
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.sqrt

private const val EVIDENCE_INTERVAL_MS = 350L
private const val MIN_STRIDE = 2
private const val MAX_SAMPLES = 4800f
private const val MM_PER_METRE = 1000f
private const val PIXEL_CENTRE = .5f
private const val AXES = 3
private const val RAY_STRIDE = 4
private const val NS_PER_MS = 1_000_000
private const val MIN_HORIZONTAL_AXIS = .1
private const val DEGREES_PER_RADIAN = 180.0 / Math.PI

/** Shared wall cadence starts on admission. Unavailable and stale images do not advance it. */
internal fun wallDepthDue(now: Long, lastAdmission: Long) =
    now - lastAdmission >= EVIDENCE_INTERVAL_MS

/** One fresh depth image's sampled world-space endpoints. Never persisted; processing is local. */
internal class EvidenceFrame(
    val origin: EvidencePoint,
    val rays: FloatArray,
    val used: Int,
    val rejected: Int,
    val lowConfidence: Int = 0,
    val bins: Pair<DepthBin, DepthBin>? = null,
) {
    fun integrate(evidence: DepthEvidence): Boolean {
        evidence.reject(rejected, lowConfidence)
        for (i in 0 until used step RAY_STRIDE) {
            evidence.add(
                origin,
                EvidencePoint(rays[i], rays[i + 1], rays[i + 2]),
                rays[i + RAY_STRIDE - 1].toInt(),
            )
        }
        return evidence.finishFrame()
    }
}

/**
 * One kind of depth image, with its own evidence. The images of a frame are tried independently.
 */
internal class DepthSource(
    private val name: String,
    val evidence: DepthEvidence = DepthEvidence(),
) {
    val acquisition = DepthAcquisitionStats()
    private var last = 0L
    @Volatile private var attempts = 0L
    @Volatile private var readErrors = 0L
    @Volatile private var declined = 0L
    @Volatile private var missingConfidence = 0L
    @Volatile private var used = 0L
    @Volatile private var old = 0L
    @Volatile private var unavailable = 0L
    @Volatile private var lagNs = 0L

    var result = DepthResult.UNAVAILABLE
        private set

    fun <T> acquire(read: () -> T): T? {
        attempt()
        return try {
            read()
        } catch (_: NotYetAvailableException) {
            missing()
            null
        } catch (_: ResourceExhaustedException) {
            readError(DepthResult.EXHAUSTED)
        } catch (_: Exception) {
            readError(DepthResult.ERROR)
        }
    }

    fun attempt() {
        result = DepthResult.UNAVAILABLE
        attempts++
        acquisition.attempt()
    }

    private fun readError(reason: DepthResult): Nothing? {
        result = reason
        readErrors++
        evidence.discardFrame()
        return null
    }

    fun declined() {
        result = DepthResult.DECLINED
        declined++
    }

    fun missingConfidence() {
        result = DepthResult.CONFIDENCE
        missingConfidence++
    }

    fun fresh(timestamp: Long) =
        freshDepth(timestamp, last).also {
            if (!it) {
                old++
                result = DepthResult.STALE
            }
        }

    fun missing() {
        unavailable++
    }

    /** Only now is the image used; until then it is tried again with the next frame. */
    fun used(timestamp: Long, frameTimestamp: Long, now: Long) {
        result = DepthResult.ADMITTED
        acquisition.accepted(now)
        last = timestamp
        lagNs += frameTimestamp - timestamp
        used++
    }

    override fun toString() =
        "$name ${evidence.report} · $old old/reprojected images · $unavailable unavailable · " +
            "${lagNs / used.coerceAtLeast(1) / NS_PER_MS} ms behind camera\n" +
            "Acquisition attempts: $attempts · read errors: $readErrors · declined: $declined" +
            " · missing confidence (subset): $missingConfidence\n" +
            acquisition.report()
}

/** Every source sees every floor, or their heights could differ once one of them misses images. */
internal fun List<DepthSource>.integrate(
    floor: Float?,
    inputs: List<Pair<DepthSource, EvidenceFrame>>,
) {
    for (source in this) source.evidence.updateFloor(floor)
    for ((source, input) in inputs) try {
        val before = source.evidence.cellCount
        val contributed = input.integrate(source.evidence)
        input.bins?.let {
            source.acquisition.integrated(it, source.evidence.cellCount - before, contributed)
        }
    } catch (_: Exception) {
        source.evidence.discardFrame()
    }
}

/**
 * Reads depth images at the fresh pose on the GL thread. Raw depth is accurate but leaves blank
 * walls empty, so smoothed depth, which fills them, is a second and weaker source. The ray
 * traversal is on a single worker, with at most one frame in flight, so dense depth cannot stall
 * the camera callback.
 */
internal class RawDepthInput {
    val outage = DepthOutage()
    private val worker = EvidenceWorker()
    private val floorStats = FloorObservationStats()
    private val raw = DepthSource("Raw")
    private val smoothed = DepthSource("Smoothed")
    private var lastCapture = 0L
    private var phase = 0
    @Volatile private var ground: Float? = null
    @Volatile private var busySkips = 0L
    @Volatile private var intervalSkips = 0L
    /** Snapshot at the last eligible callback; any admitted wall-depth source resets it. */
    @Volatile
    var depthAgeMs: Long? = null
        private set

    /** What the exact and the smoothed depth have reached so far, apart. */
    val seen
        get() = raw.evidence.seen to smoothed.evidence.seen

    val report: String
        get() {
            val floors = floorStats.report
            return "$raw\n$smoothed\nDepth worker: $busySkips busy skips · " +
                "$intervalSkips interval skips · ${worker.report}" +
                if (floors.isNotEmpty()) "\n$floors" else ""
        }

    val details
        get() =
            outage.report +
                "\n" +
                "Depth snapshot · integration may still be in flight\n" +
                "Raw · ${raw.acquisition.binsReport()}\nSmoothed · ${smoothed.acquisition.binsReport()}"

    fun gap(reason: DepthBreak, resetThrottle: Boolean) {
        outage.gap(reason)
        depthAgeMs = null
        raw.acquisition.gap()
        smoothed.acquisition.gap()
        if (resetThrottle) lastCapture = 0
    }

    fun observeFloor(now: Long, y: Float?) {
        floorStats.poll(now, y)
        if (y != null) ground = y
    }

    fun capture(frame: Frame, camera: Camera, pose: Pose, now: Long): Boolean {
        val axis = pose.zAxis
        val yaw =
            if (hypot(axis[0].toDouble(), axis[2].toDouble()) >= MIN_HORIZONTAL_AXIS)
                (atan2(axis[0].toDouble(), axis[2].toDouble()) * DEGREES_PER_RADIAN).toFloat()
            else Float.NaN
        raw.acquisition.observe(now, pose.tx(), pose.tz(), yaw)
        smoothed.acquisition.observe(now, pose.tx(), pose.tz(), yaw)
        depthAgeMs =
            listOfNotNull(raw.acquisition.ageMs(), smoothed.acquisition.ageMs()).minOrNull()
        skip(now)?.let {
            outage.observe(now, it, it)
            return false
        }
        val inputs =
            listOfNotNull(
                acquire(raw, frame::acquireRawDepthImage16Bits) { depth ->
                    val confidence =
                        try {
                            frame.acquireRawDepthConfidenceImage()
                        } catch (e: NotYetAvailableException) {
                            raw.missingConfidence()
                            throw e
                        }
                    confidence.use { read(depth, it, camera, pose, raw) }
                },
                acquire(smoothed, frame::acquireDepthImage16Bits) {
                    read(it, null, camera, pose, smoothed)
                },
            )
        if (inputs.isNotEmpty()) offer(inputs, frame.timestamp, now)
        outage.observe(now, raw.result, smoothed.result)
        return true
    }

    private fun offer(
        inputs: List<Triple<DepthSource, Long, EvidenceFrame>>,
        frameTimestamp: Long,
        now: Long,
    ) {
        phase++ // once for both images, or each would only ever see half of the lattice
        val floor = ground
        val accepted = worker.offer {
            listOf(raw, smoothed).integrate(floor, inputs.map { it.first to it.third })
        }
        if (accepted) {
            floorStats.admitted(now)
            for ((source, stamp, _) in inputs) source.used(stamp, frameTimestamp, now)
            lastCapture = now
            depthAgeMs = 0
        } else {
            busySkips++
            for ((source, _, _) in inputs) source.declined()
        }
    }

    private fun acquire(
        source: DepthSource,
        image: () -> Image,
        read: (Image) -> EvidenceFrame,
    ): Triple<DepthSource, Long, EvidenceFrame>? {
        return source.acquire {
            image().use {
                if (source.fresh(it.timestamp)) Triple(source, it.timestamp, read(it)) else null
            }
        }
    }

    private fun skip(now: Long): DepthResult? =
        when {
            !wallDepthDue(now, lastCapture) -> {
                intervalSkips++
                DepthResult.INTERVAL
            }
            worker.busy -> {
                busySkips++
                DepthResult.BUSY
            }
            else -> null
        }

    /** Called off-main after the GL thread has stopped offering frames. */
    fun awaitIdle() {
        worker.awaitIdle()
    }

    /** The raw and the smoothed cells. Call after awaitIdle, while the GL thread is paused. */
    fun snapshots() = raw.evidence.snapshot(ground) to smoothed.evidence.snapshot(ground)

    fun release() {
        worker.release()
    }

    private fun read(
        raw: Image,
        confidence: Image?,
        camera: Camera,
        pose: Pose,
        source: DepthSource,
    ): EvidenceFrame {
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
        var lowConfidence = 0
        // Cycle the sampling lattice so a sparse valid pixel pattern is not missed every time.
        val phase = phase % (stride * stride)
        for (row in phase / stride until raw.height step stride) for (col in
            phase % stride until raw.width step stride) {
            val mm = depth.sample(row, col)
            // Smoothed depth has no confidence of its own; the lowest accepted one makes it weaker.
            val trusted = certainty?.sample(row, col) ?: EVIDENCE_MIN_CONFIDENCE
            val missing = mm == 0
            val untrusted = !missing && trusted < EVIDENCE_MIN_CONFIDENCE
            if (missing) rejected++
            if (untrusted) lowConfidence++
            if (missing || untrusted) continue
            val z = mm / MM_PER_METRE
            v[0] = (col + PIXEL_CENTRE - lens.cx) * z / lens.fx
            v[1] = -(row + PIXEL_CENTRE - lens.cy) * z / lens.fy
            v[2] = -z
            pose.transformPoint(v, 0, world, 0)
            for (value in world) rays[used++] = value
            rays[used++] = trusted.toFloat()
        }
        return EvidenceFrame(origin, rays, used, rejected, lowConfidence, source.acquisition.bins)
    }
}

private fun Image.pixels(bytes: Int) =
    planes[0].let { DepthPixels(it.buffer, width, height, it.rowStride, it.pixelStride, bytes) }
