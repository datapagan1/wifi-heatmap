package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.DEPTH_HEADER
import dev.datapagan.heatmap.capture.VIDEO_HEADER
import dev.datapagan.heatmap.capture.fileDigest
import dev.datapagan.heatmap.capture.readCandidateIndexRows
import dev.datapagan.heatmap.capture.resolveCandidateFile
import java.io.File

internal enum class ComparisonMethod {
    MEASURED_DEPTH,
    LEARNED_DEPTH,
    RAW_CONFIDENCE_DIAGNOSTIC,
}

internal data class ComparisonSegment(val id: Long, val methods: Set<ComparisonMethod>)

/**
 * Discovery only. A row is evidence of an available input, not proof of registered geometry or
 * supported decoding. The selected runner must independently fingerprint and validate the source. A
 * raw-only segment must be eligible for diagnostics even without a linked depth pose.
 */
internal fun comparisonSegments(
    root: File,
    maxSegments: Int,
    checkpoint: () -> Unit,
): List<ComparisonSegment> {
    require(maxSegments > 0)
    val segments = sortedMapOf<Long, MutableSet<ComparisonMethod>>()
    fun add(segment: Long, method: ComparisonMethod) {
        if (segment !in segments)
            require(segments.size < maxSegments) {
                "Too many segments for available working memory"
            }
        segments.getOrPut(segment) { mutableSetOf() }.add(method)
    }
    val depth = resolveCandidateFile(root, "depth.csv")
    readCandidateIndexRows(depth, DEPTH_HEADER, fileDigest(depth, checkpoint), checkpoint) { row ->
        when (CaptureDepthKind.valueOf(row["kind"])) {
            CaptureDepthKind.RAW ->
                add(row.integer("segment"), ComparisonMethod.RAW_CONFIDENCE_DIAGNOSTIC)
            CaptureDepthKind.SMOOTHED ->
                if (row["pose_id"].isNotEmpty())
                    add(row.integer("segment"), ComparisonMethod.MEASURED_DEPTH)
        }
    }
    if (File(root, "video.csv").exists()) {
        val video = resolveCandidateFile(root, "video.csv")
        readCandidateIndexRows(video, VIDEO_HEADER, fileDigest(video, checkpoint), checkpoint) { row
            ->
            if (
                row["pose_id"].isNotEmpty() &&
                    row.integer("frame_ns") > 0 &&
                    listOf("fx", "fy", "cx", "cy").all { row[it].isNotEmpty() }
            )
                add(row.integer("segment"), ComparisonMethod.LEARNED_DEPTH)
        }
    }
    return segments.map { (id, methods) -> ComparisonSegment(id, methods.toSet()) }
}
