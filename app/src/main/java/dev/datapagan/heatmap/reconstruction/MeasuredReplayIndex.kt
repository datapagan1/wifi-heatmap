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
import kotlin.math.sqrt
import kotlinx.serialization.json.Json

private const val CAPTURE_META_BYTES = 16_384
private const val ROUTE_GAP_NS = 250_000_000L
private const val ROUTE_STEP_M = .5
private const val MAX_STRETCH = 999 // Matches the current engine route range check.
private val TransformFields = listOf("x", "y", "z", "qx", "qy", "qz", "qw")

private fun CandidateIndexRow.transform(prefix: String): ReplayPose? {
    if (!hasTransform(prefix)) return null
    return ReplayPose(
        TransformFields.map { requireNotNull(indexNumber(get(prefix + it))) }.toDoubleArray()
    )
}

private fun CandidateIndexRow.optionalInteger(field: String) =
    get(field).takeIf { it.isNotEmpty() }?.let(::indexInteger)

private data class LinkedPose(
    val frameNs: Long?,
    val elapsedNs: Long,
    val tracked: Boolean,
    val camera: ReplayPose?,
    val anchor: ReplayPose?,
)

private class ReplayRoute {
    private var last: DoubleArray? = null
    private var frame = 0L
    private var elapsed = 0L
    private var stretch = -1
    val values = ArrayList<Float>()

    fun gap() {
        last = null
    }

    fun add(position: DoubleArray, timestamp: Long, now: Long) {
        if (timestamp <= frame || now <= elapsed) {
            gap()
            return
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
        require(stretch < MAX_STRETCH) { "Too many route stretches for this engine" }
        values.add(stretch.toFloat())
        values.add(position[0].toFloat())
        values.add(position[2].toFloat())
        last = position
        frame = timestamp
        elapsed = now
    }
}

/** Limits apply to in-memory index and working frame, not the size of the stored recording. */
internal data class ReplayBudget(val maxIndexRecords: Int, val maxFrameWorkingBytes: Long) {
    init {
        require(maxIndexRecords > 0 && maxFrameWorkingBytes > 0)
    }
}

internal data class ReplayExclusions(val noPose: Long, val noAnchor: Long, val nonfresh: Long)

internal data class ReplayFrame(
    val id: Long,
    val payload: ReplayDepth,
    val anchorToCamera: FloatArray,
)

/**
 * The caller supplies verified source identity and an explicitly validated constant floor in the
 * selected upright anchor. No pose corrections or automatic floor inference occur here.
 */
internal class MeasuredReplayIndex
internal constructor(
    private val source: CandidateSource,
    private val root: File,
    private val descriptors: List<ReplayFrame>,
    private val route: FloatArray,
    private val budget: ReplayBudget,
    val exclusions: ReplayExclusions,
) {
    val frameCount
        get() = descriptors.size

    /** [floorY] must be explicitly validated by the runner for this exact upright anchor. */
    fun engineInput(floorY: Float, checkpoint: () -> Unit): EngineInput {
        require(floorY.isFinite()) { "No validated floor height" }
        return EngineInput({ frames(checkpoint) }, floorY, route.copyOf())
    }

    private fun frames(checkpoint: () -> Unit): Sequence<DepthFrame> = sequence {
        verify(checkpoint)
        val payload = resolveCandidateFile(root, "depth.bin")
        for (frame in descriptors) {
            checkpoint()
            yield(frame.payload.read(payload, frame.anchorToCamera, budget.maxFrameWorkingBytes))
        }
        // If a consumer cancels early no result may be published. A successful pass verifies again.
        verify(checkpoint)
    }

    fun verify(checkpoint: () -> Unit) =
        checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
}

/**
 * The immutable capture is checked both before building and after reading the indices. This is a
 * conservative first slice: existing tilted anchors are ineligible, not corrected.
 */
internal fun readMeasuredReplayIndex(
    root: File,
    source: CandidateSource,
    kind: CaptureDepthKind,
    budget: ReplayBudget,
    checkpoint: () -> Unit = {},
): MeasuredReplayIndex {
    val stream = if (kind == CaptureDepthKind.RAW) "raw_depth" else "smoothed_depth"
    require(
        source.captureComplete && source.segment >= 0 && source.inputs == listOf("poses", stream)
    ) {
        "Select one completed metric capture and depth source"
    }
    checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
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
    val builder = ReplayIndexBuilder(root, source, kind, budget)
    builder.readPoses(checkpoint)
    builder.readDepth(checkpoint)
    checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
    return builder.finish()
}

private class ReplayIndexBuilder(
    private val root: File,
    private val source: CandidateSource,
    private val kind: CaptureDepthKind,
    private val budget: ReplayBudget,
) {
    private val poses = HashMap<Long, LinkedPose>()
    private val route = ReplayRoute()
    private val depth = ArrayList<ReplayFrame>()
    private var lastStamp = 0L
    private var offset = 0L
    private var noPose = 0L
    private var noAnchor = 0L
    private var nonfresh = 0L
    private val payloadSize = source.files.getValue("depth.bin").bytes

    private fun budgetCheck() {
        require(poses.size.toLong() + depth.size < budget.maxIndexRecords) {
            "Replay metadata exceeds working memory budget"
        }
    }

    fun readPoses(checkpoint: () -> Unit) {
        readCandidateIndexRows(
            resolveCandidateFile(root, "poses.csv"),
            POSE_HEADER,
            source.files.getValue("poses.csv"),
            checkpoint,
        ) { row ->
            if (row.integer("segment") != source.segment) route.gap() else addPose(row)
        }
    }

    private fun addPose(row: CandidateIndexRow) {
        budgetCheck()
        val tracked = row["tracking"] == CaptureTracking.TRACKING.name
        val camera = row.transform("")
        val anchor = row.transform("anchor_")
        val pose =
            LinkedPose(
                row.optionalInteger("frame_ns"),
                row.integer("elapsed_ns"),
                tracked,
                camera,
                anchor,
            )
        poses[row.integer("id")] = pose
        val timestamp = pose.frameNs?.takeIf { it > 0 }
        if (camera != null && anchor != null && timestamp != null) {
            anchor.requireUpright()
            route.add(camera.positionIn(anchor), timestamp, pose.elapsedNs)
        } else route.gap()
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
        else {
            pose.anchor.requireUpright()
            budgetCheck()
            depth.add(
                ReplayFrame(
                    row.integer("id"),
                    record,
                    requireNotNull(pose.camera).anchorToPinhole(pose.anchor),
                )
            )
        }
    }

    fun finish(): MeasuredReplayIndex {
        require(depth.isNotEmpty()) { "No fresh registered depth in the selected source" }
        return MeasuredReplayIndex(
            source,
            root,
            depth.toList(),
            route.values.toFloatArray(),
            budget,
            ReplayExclusions(noPose, noAnchor, nonfresh),
        )
    }
}
