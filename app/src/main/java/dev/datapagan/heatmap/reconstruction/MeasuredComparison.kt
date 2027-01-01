package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.DEPTH_HEADER
import dev.datapagan.heatmap.capture.deriveCompleteCandidateSource
import dev.datapagan.heatmap.capture.fileDigest
import dev.datapagan.heatmap.capture.readCandidateIndexRows
import dev.datapagan.heatmap.capture.resolveCandidateFile
import java.io.File

// Host 60k actual-pose synthetic replay sampled ~1123 B/pose peak (128 MiB JVM).
// ART and less-thinned captures differ; reserve extra for temporary allocations.
private const val METADATA_BYTES_PER_RECORD = 2048L
private const val HEADROOM_SHARE = 4L
private const val ROUTE_VALUES = 3
private const val FIXED_WEIGHT = .7f
private const val COMPARISON_TRANSLATION_M = .30
private const val COMPARISON_ROTATION_DEG = 20.0
private val COMPARISON_SAMPLING = ReplaySampling(COMPARISON_TRANSLATION_M, COMPARISON_ROTATION_DEG)

internal enum class MeasuredWeightRule(val least: Float?) {
    MEDIAN(null),
    FIXED(FIXED_WEIGHT),
}

/** A dynamic replay working-memory budget, never a limit on the saved recording. */
internal fun comparisonReplayBudget(available: MeasuredMemoryAvailable): ReplayBudget {
    val headroom = minOf(available.systemHeadroomBytes, available.javaHeadroomBytes)
    check(!available.systemLowMemory && headroom >= HEADROOM_SHARE * METADATA_BYTES_PER_RECORD) {
        "Not enough available memory to index this recording"
    }
    val perStage = headroom / HEADROOM_SHARE
    return ReplayBudget(
        (perStage / METADATA_BYTES_PER_RECORD).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        perStage,
    )
}

/**
 * Reserve the app-private source before calling; metadata and a constant floor need confirmation.
 */
internal fun prepareMeasuredComparison(
    recording: File,
    segment: Long,
    kind: CaptureDepthKind,
    budget: ReplayBudget,
    checkpoint: () -> Unit,
): MeasuredReplayIndex {
    val stream = if (kind == CaptureDepthKind.RAW) "raw_depth" else "smoothed_depth"
    val source =
        deriveCompleteCandidateSource(recording, segment, listOf("poses", stream), checkpoint)
    return readMeasuredReplayIndex(recording, source, kind, budget, COMPARISON_SAMPLING, checkpoint)
}

/** Run and publish only a new comparison package; no normal floor or saved recording changes. */
@Suppress(
    "LongParameterList"
) // Explicit floor/rule and output, independently sampled admission and cancellation.
internal fun runMeasuredComparison(
    index: MeasuredReplayIndex,
    floorY: Float,
    rule: MeasuredWeightRule,
    outputParent: File,
    engineVersion: String,
    available: () -> MeasuredMemoryAvailable,
    checkpoint: () -> Unit,
    step: (Int) -> Unit,
): File {
    val input = index.engineInput(floorY, checkpoint)
    val result =
        measuredDepth(
            input,
            least = rule.least,
            admit = { bounds ->
                checkpoint()
                requireMeasuredMemory(
                    estimateMeasuredMemory(
                        MeasuredMemoryInput(
                            bounds,
                            VOXEL_M,
                            MAX_CELLS,
                            MAX_POINTS,
                            input.route.size / ROUTE_VALUES,
                            index.frameWorkingBytes,
                        )
                    ),
                    available(),
                )
            },
        ) { count ->
            checkpoint()
            step(count)
        }
    return publishMeasuredPackage(
        index,
        MeasuredPackageResult(result, floorY, engineVersion),
        outputParent,
        checkpoint,
    )
}

private const val FLOOR_VARIATION_M = .10

/** Only a discovery hint; the selected segment is independently fingerprinted and validated. */
internal fun measuredSegments(root: File, maxSegments: Int, checkpoint: () -> Unit): List<Long> {
    require(maxSegments > 0)
    val segments = sortedSetOf<Long>()
    val depth = resolveCandidateFile(root, "depth.csv")
    readCandidateIndexRows(depth, DEPTH_HEADER, fileDigest(depth, checkpoint), checkpoint) { row ->
        if (row["kind"] == CaptureDepthKind.SMOOTHED.name && row["pose_id"].isNotEmpty()) {
            segments.add(row.integer("segment"))
            require(segments.size <= maxSegments) {
                "Too many segments for available working memory"
            }
        }
    }
    return segments.toList()
}

internal fun confirmedFloor(observations: FloorObservations?): Float? =
    observations
        ?.takeIf {
            it.lastY.isFinite() &&
                it.lateMaxY.isFinite() &&
                it.lateMinY.isFinite() &&
                it.lateMaxY - it.lateMinY in 0.0..FLOOR_VARIATION_M
        }
        ?.lastY
        ?.toFloat()
        ?.takeIf { it.isFinite() }
