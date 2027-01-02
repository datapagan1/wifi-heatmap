package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateIndexRow
import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.CandidateSourceIndex
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.CaptureEnd
import dev.datapagan.heatmap.capture.CaptureTracking
import dev.datapagan.heatmap.capture.DEPTH_HEADER
import dev.datapagan.heatmap.capture.POSE_HEADER
import dev.datapagan.heatmap.capture.candidateObject
import dev.datapagan.heatmap.capture.candidateText
import dev.datapagan.heatmap.capture.checkCandidateSourceFingerprints
import dev.datapagan.heatmap.capture.indexInteger
import dev.datapagan.heatmap.capture.indexNumber
import dev.datapagan.heatmap.capture.readCandidateIndexRows
import dev.datapagan.heatmap.capture.readFingerprintedText
import dev.datapagan.heatmap.capture.resolveCandidateFile
import dev.datapagan.heatmap.capture.validateCandidateSourceIndex
import java.io.File
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.sqrt
import kotlinx.serialization.json.Json

private const val CAPTURE_META_BYTES = 16_384
private const val ROTATION_AXES = 3
private const val POSE_COLUMNS = 4
private const val HALF_TURN_DEGREES = 180.0
private const val LATE_GROUND_WINDOW_NS = 30_000_000_000L
private const val ROUTE_GAP_NS = 250_000_000L
private const val ROUTE_STEP_M = .5
private const val ROUTE_COMPONENTS = 3
private const val MAX_EXACT_FLOAT_INTEGER = 16_777_216 // Preserve distinct route IDs in FloatArray.
private val TransformFields = listOf("x", "y", "z", "qx", "qy", "qz", "qw")

internal fun CandidateIndexRow.transform(prefix: String): ReplayPose? {
    if (!hasTransform(prefix)) return null
    return ReplayPose(
        TransformFields.map { requireNotNull(indexNumber(get(prefix + it))) }.toDoubleArray()
    )
}

private fun CandidateIndexRow.optionalInteger(field: String) =
    get(field).takeIf { it.isNotEmpty() }?.let(::indexInteger)

internal data class LinkedPose(
    val frameNs: Long?,
    val elapsedNs: Long,
    val tracked: Boolean,
    val camera: ReplayPose?,
    val anchor: ReplayPose?,
    val groundY: Double?,
    var stretch: Int? = null,
)

internal class ReplayRoute {
    private var last: DoubleArray? = null
    private var frame = 0L
    private var elapsed = 0L
    private var stretch = -1
    private var values = FloatArray(0)
    private var size = 0

    /** Exact-sized copy; callers never share mutable storage with the builder. */
    fun toFloatArray(): FloatArray = values.copyOf(size)

    private fun append(stretch: Float, x: Float, z: Float) {
        val needed = Math.addExact(size, ROUTE_COMPONENTS)
        if (needed > values.size) {
            val capacity =
                maxOf(needed.toLong(), values.size.toLong() * 2)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            values = values.copyOf(capacity)
        }
        values[size++] = stretch
        values[size++] = x
        values[size++] = z
    }

    fun gap() {
        last = null
    }

    fun add(position: DoubleArray, timestamp: Long, now: Long): Int? {
        if (timestamp <= frame || now <= elapsed) {
            gap()
            return null
        }
        val prior = last
        val continuous =
            prior != null &&
                timestamp - frame <= ROUTE_GAP_NS &&
                now - elapsed <= ROUTE_GAP_NS &&
                sqrt(
                    position.indices.sumOf {
                        (position[it] - prior[it]) * (position[it] - prior[it])
                    }
                ) <= ROUTE_STEP_M
        if (!continuous) stretch++
        require(stretch <= MAX_EXACT_FLOAT_INTEGER) { "Too many distinguishable route stretches" }
        append(stretch.toFloat(), position[0].toFloat(), position[2].toFloat())
        last = position
        frame = timestamp
        elapsed = now
        return stretch
    }
}

/** Shared exact source pose reader; the caller admits each retained record. */
internal fun readReplayPoses(
    root: File,
    source: CandidateSource,
    poses: MutableMap<Long, LinkedPose>,
    checkpoint: () -> Unit,
    admit: () -> Unit,
) {
    readCandidateIndexRows(
        resolveCandidateFile(root, "poses.csv"),
        POSE_HEADER,
        source.files.getValue("poses.csv"),
        checkpoint,
    ) { row ->
        if (row.integer("segment") == source.segment) {
            admit()
            poses[row.integer("id")] =
                LinkedPose(
                    row.optionalInteger("frame_ns"),
                    row.integer("elapsed_ns"),
                    row["tracking"] == CaptureTracking.TRACKING.name,
                    row.transform(""),
                    row.transform("anchor_"),
                    indexNumber(row["ground_y_m"]),
                )
        }
    }
}

/** Match measured replay's single fixed gravity frame, route and exact tracking gaps. */
internal fun levelReplayRoute(
    poses: Map<Long, LinkedPose>,
    route: ReplayRoute,
    checkpoint: () -> Unit,
): ReplayBasis {
    val basis = ReplayBasis.fromAnchors { consume ->
        for (pose in poses.values) {
            checkpoint()
            if (pose.tracked) pose.anchor?.let(consume)
        }
    }
    var previousId = -1L
    for ((id, pose) in poses) {
        checkpoint()
        if (id != previousId + 1) route.gap()
        previousId = id
        val timestamp = pose.frameNs?.takeIf { it > 0 }
        if (pose.tracked && pose.anchor != null && timestamp != null) {
            pose.stretch =
                route.add(
                    basis.level(requireNotNull(pose.camera).positionIn(pose.anchor)),
                    timestamp,
                    pose.elapsedNs,
                )
        } else route.gap()
    }
    return basis
}

/** Limits apply to in-memory index and working frame, not the size of the stored recording. */
internal data class ReplayBudget(val maxIndexRecords: Int, val maxFrameWorkingBytes: Long) {
    init {
        require(maxIndexRecords > 0 && maxFrameWorkingBytes > 0)
    }
}

/** Cached observed floor candidates, not an independently established floor. */
internal data class FloorObservations(
    val lastY: Double,
    val minY: Double,
    val maxY: Double,
    val lastElapsedNs: Long,
    val lateMinY: Double,
    val lateMaxY: Double,
)

/** Two bounded passes avoid retaining a boxed pair per ground observation. */
internal fun replayFloorObservations(
    poses: Map<Long, LinkedPose>,
    checkpoint: () -> Unit = {},
): FloorObservations? {
    var lastY = Double.NaN
    var lastTime = 0L
    var minY = Double.POSITIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    for (pose in poses.values) {
        checkpoint()
        val ground = pose.groundY
        if (!pose.tracked || pose.anchor == null || ground == null) continue
        val y = pose.anchor.floorOffset(ground)
        lastY = y
        lastTime = pose.elapsedNs
        minY = minOf(minY, y)
        maxY = maxOf(maxY, y)
    }
    if (lastY.isNaN()) return null
    val finalY = lastY
    // Keep the original inclusive late window, measured from the last eligible ground observation,
    // not the last pose (which might lack ground or tracking).
    var lateMin = finalY
    var lateMax = finalY
    for (pose in poses.values) {
        checkpoint()
        val ground = pose.groundY
        if (pose.elapsedNs < lastTime - LATE_GROUND_WINDOW_NS) continue
        if (pose.tracked && pose.anchor != null && ground != null) {
            val y = pose.anchor.floorOffset(ground)
            lateMin = minOf(lateMin, y)
            lateMax = maxOf(lateMax, y)
        }
    }
    return FloorObservations(finalY, minY, maxY, lastTime, lateMin, lateMax)
}

internal data class ReplayExclusions(
    val noPose: Long,
    val noAnchor: Long,
    val nonfresh: Long,
    val thinned: Long = 0,
    val invalidRoute: Long = 0,
)

/** Development-only frame selection; the source itself is never thinned or modified. */
internal data class ReplaySampling(
    val translationMetres: Double,
    val rotationDegrees: Double? = null,
) {
    init {
        require(translationMetres.isFinite() && translationMetres > 0)
        require(
            rotationDegrees == null ||
                (rotationDegrees.isFinite() &&
                    rotationDegrees > 0 &&
                    rotationDegrees <= HALF_TURN_DEGREES)
        )
    }
}

internal data class KeptView(val stretch: Int, val position: DoubleArray, val matrix: FloatArray)

internal fun KeptView.differs(other: KeptView, policy: ReplaySampling): Boolean {
    if (stretch != other.stretch) return true
    val distance =
        sqrt(
            position.indices.sumOf {
                (position[it] - other.position[it]) * (position[it] - other.position[it])
            }
        )
    // Trace of the relative proper rotation, independent of quaternion sign.
    val trace =
        (0 until ROTATION_AXES).sumOf { row ->
            (0 until ROTATION_AXES).sumOf { col ->
                (matrix[row * POSE_COLUMNS + col] * other.matrix[row * POSE_COLUMNS + col])
                    .toDouble()
            }
        }
    val angle = acos(((trace - 1) / 2).coerceIn(-1.0, 1.0)) * HALF_TURN_DEGREES / PI
    return distance >= policy.translationMetres ||
        (policy.rotationDegrees?.let { angle >= it } ?: false)
}

internal data class ReplayFrame(
    val id: Long,
    val payload: ReplayDepth,
    val anchorToCamera: FloatArray,
)

/**
 * The caller supplies verified source identity and an explicitly validated constant floor in the
 * selected gravity-aligned frame. No pose corrections or automatic floor inference occur here.
 */
internal data class ReplayMetadata(
    val exclusions: ReplayExclusions,
    val basis: ReplayBasis,
    val floorObservations: FloorObservations?,
    val sampling: ReplaySampling?,
)

internal class MeasuredReplayIndex(
    val source: CandidateSource,
    val root: File,
    private val descriptors: List<ReplayFrame>,
    private val route: FloatArray,
    private val budget: ReplayBudget,
    val metadata: ReplayMetadata,
) {
    private val depthModified = resolveCandidateFile(root, "depth.bin").lastModified()

    val frameCount
        get() = descriptors.size

    val frameWorkingBytes: Long
        get() = descriptors.maxOf { it.payload.workingBytes }

    /** [floorY] must be explicitly validated by the runner for this exact level frame. */
    fun engineInput(floorY: Float, checkpoint: () -> Unit): EngineInput {
        require(floorY.isFinite()) { "No validated floor height" }
        return EngineInput({ frames(checkpoint) }, floorY, route.copyOf())
    }

    private fun frames(checkpoint: () -> Unit): Sequence<DepthFrame> = sequence {
        val payload = resolveCandidateFile(root, "depth.bin")
        val expectedBytes = source.files.getValue("depth.bin").bytes
        require(payload.length() == expectedBytes && payload.lastModified() == depthModified) {
            "Depth payload changed since indexing"
        }
        for (frame in descriptors) {
            checkpoint()
            yield(frame.payload.read(payload, frame.anchorToCamera, budget.maxFrameWorkingBytes))
        }
        require(payload.length() == expectedBytes && payload.lastModified() == depthModified) {
            "Depth payload changed during replay"
        }
        // Runner must verify full source fingerprints after both passes, before publication.
    }

    fun verify(checkpoint: () -> Unit) = verifyReplaySource(source, root, checkpoint)
}

/**
 * The immutable capture is checked before reading the fingerprinted indices. One fixed segment
 * levelling rotation preserves original anchor-relative geometry.
 */
@Suppress("LongParameterList") // Explicit source, budget, optional policy and cancellation.
internal fun readMeasuredReplayIndex(
    root: File,
    source: CandidateSource,
    kind: CaptureDepthKind,
    budget: ReplayBudget,
    sampling: ReplaySampling? = null,
    checkpoint: () -> Unit = {},
): MeasuredReplayIndex {
    val stream = if (kind == CaptureDepthKind.RAW) "raw_depth" else "smoothed_depth"
    require(
        source.captureComplete && source.segment >= 0 && source.inputs == listOf("poses", stream)
    ) {
        "Select one completed metric capture and depth source"
    }
    verifyReplaySource(source, root, checkpoint)
    require(
        validateCandidateSourceIndex(root, source, checkpoint) ==
            CandidateSourceIndex.MATCHED_COMPLETE_INDEX
    )
    val completion =
        Json.parseToJsonElement(
                readFingerprintedText(
                    root,
                    "complete.json",
                    source.files.getValue("complete.json"),
                    CAPTURE_META_BYTES,
                    checkpoint,
                )
            )
            .candidateObject()
    require(completion.candidateText("reason") == CaptureEnd.STOPPED.name) {
        "Only normally stopped recordings are supported"
    }
    val builder = ReplayIndexBuilder(root, source, kind, budget, sampling)
    builder.readPoses(checkpoint)
    builder.readDepth(checkpoint)
    return builder.finish(checkpoint)
}

private fun verifyReplaySource(source: CandidateSource, root: File, checkpoint: () -> Unit) {
    checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
    require(root.listFiles()?.map { it.name }?.toSet() == source.files.keys) {
        "Unknown capture source files"
    }
}

private class ReplayIndexBuilder(
    private val root: File,
    private val source: CandidateSource,
    private val kind: CaptureDepthKind,
    private val budget: ReplayBudget,
    private val sampling: ReplaySampling?,
) {
    private val poses = LinkedHashMap<Long, LinkedPose>()
    private lateinit var basis: ReplayBasis
    private val route = ReplayRoute()
    private val depth = ArrayList<ReplayFrame>()
    private var lastStamp = 0L
    private var offset = 0L
    private var noPose = 0L
    private var noAnchor = 0L
    private var nonfresh = 0L
    private var thinned = 0L
    private var invalidRoute = 0L
    private var kept: KeptView? = null
    private val payloadSize = source.files.getValue("depth.bin").bytes

    private fun budgetCheck() {
        require(poses.size.toLong() + depth.size < budget.maxIndexRecords) {
            "Not enough working memory for this segment comparison; the recording is intact"
        }
    }

    fun readPoses(checkpoint: () -> Unit) {
        readReplayPoses(root, source, poses, checkpoint) { budgetCheck() }
        basis = levelReplayRoute(poses, route, checkpoint)
    }

    fun readDepth(checkpoint: () -> Unit) {
        readCandidateIndexRows(
            resolveCandidateFile(root, "depth.csv"),
            DEPTH_HEADER,
            source.files.getValue("depth.csv"),
            checkpoint,
        ) { row ->
            val raw = CaptureDepthKind.valueOf(row["kind"]) == CaptureDepthKind.RAW
            val record =
                ReplayDepth(
                    Math.toIntExact(row.integer("width")),
                    Math.toIntExact(row.integer("height")),
                    raw,
                    row.integer("offset"),
                    row.integer("depth_bytes"),
                    row.integer("confidence_bytes"),
                    listOf("fx", "fy", "cx", "cy")
                        .map { requireNotNull(indexNumber(row[it])).toFloat() }
                        .toFloatArray(),
                )
            require(record.offset == offset && record.end <= payloadSize) {
                "Invalid depth payload extent"
            }
            offset = record.end
            if (row.integer("segment") == source.segment && raw == (kind == CaptureDepthKind.RAW))
                addDepth(row, record)
        }
        require(offset == payloadSize) { "Unindexed depth payload bytes" }
    }

    private fun linkedPose(row: CandidateIndexRow): LinkedPose? {
        val link = row.optionalInteger("pose_id") ?: return null
        val pose = requireNotNull(poses[link]) { "Depth pose is not in the selected segment" }
        require(
            pose.tracked &&
                pose.camera != null &&
                pose.frameNs == row.integer("frame_ns") &&
                row.integer("frame_ns") > 0
        ) {
            "Depth frame does not match pose"
        }
        return pose
    }

    private fun addDepth(row: CandidateIndexRow, record: ReplayDepth) {
        val pose = linkedPose(row) // Even stale linked rows must agree with the native index.
        val stamp = row.integer("depth_ns")
        if (stamp <= lastStamp) {
            nonfresh++
            return
        }
        // First-seen image without a pose cannot become fresh on its later reprojection.
        lastStamp = stamp
        if (pose == null) noPose++
        else if (pose.anchor == null) noAnchor++
        else if (pose.stretch == null) invalidRoute++
        else {
            val stretch = requireNotNull(pose.stretch)
            val camera = requireNotNull(pose.camera)
            val matrix = camera.anchorToPinhole(pose.anchor, basis)
            val view = KeptView(stretch, basis.level(camera.positionIn(pose.anchor)), matrix)
            val prior = kept
            if (sampling != null && prior != null && !view.differs(prior, sampling)) {
                thinned++
                return
            }
            kept = view
            budgetCheck()
            depth.add(ReplayFrame(row.integer("id"), record, matrix))
        }
    }

    fun finish(checkpoint: () -> Unit): MeasuredReplayIndex {
        require(depth.isNotEmpty()) { "No fresh registered depth in the selected source" }
        return MeasuredReplayIndex(
            source,
            root,
            depth.toList(),
            route.toFloatArray(),
            budget,
            ReplayMetadata(
                ReplayExclusions(noPose, noAnchor, nonfresh, thinned, invalidRoute),
                basis,
                replayFloorObservations(poses, checkpoint),
                sampling,
            ),
        )
    }
}
