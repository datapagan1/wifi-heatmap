package dev.datapagan.heatmap.capture

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private const val CAPTURE_META_BYTES = 16_384

/**
 * This checks the selected source indices, not every binary payload, auxiliary record or pose link.
 * Recovered recordings need an explicit valid-prefix reader before claiming even index agreement.
 */
internal enum class CandidateSourceIndex {
    MATCHED_COMPLETE_INDEX,
    RECOVERED_UNVERIFIED,
}

private val OptionalIndexStreams =
    setOf(CaptureStream.FEATURE_POINTS, CaptureStream.PLANES, CaptureStream.VIDEO)

private class SelectedIndex(private val source: CandidateSource, private val streams: JsonObject) {
    val counts = source.observations.keys.associateWith { 0L }.toMutableMap()

    fun enabled(name: String) {
        require(streams.getValue(name).candidateString() == CaptureStreamState.ENABLED.name) {
            "Index row in inactive stream"
        }
    }

    fun add(row: CandidateIndexRow, name: String) {
        enabled(name)
        if (row.integer("segment") == source.segment) {
            counts[name] = Math.addExact(counts.getValue(name), 1)
        }
    }

    fun pose(row: CandidateIndexRow) {
        enabled("poses")
        val tracking = row["tracking"]
        require(CaptureTracking.entries.any { it.name == tracking })
        val camera = row.hasTransform("")
        val anchor = row.hasTransform("anchor_")
        require(camera == (tracking == CaptureTracking.TRACKING.name) && (camera || !anchor))
        if (camera && anchor) add(row, "poses")
        else row.integer("segment") // Validate even untracked rows.
    }

    fun depth(row: CandidateIndexRow) {
        val name =
            when (row["kind"]) {
                CaptureDepthKind.RAW.name -> "raw_depth"
                CaptureDepthKind.SMOOTHED.name -> "smoothed_depth"
                else -> error("Unknown depth source")
            }
        add(row, name)
    }
}

private data class CaptureIndexMetadata(
    val streams: JsonObject,
    val start: Long,
    val end: Long,
    val completion: JsonObject,
)

private fun metadata(
    root: File,
    source: CandidateSource,
    checkpoint: () -> Unit,
): CaptureIndexMetadata {
    fun json(name: String) =
        Json.parseToJsonElement(
                readFingerprintedText(
                    root,
                    name,
                    source.files.getValue(name),
                    CAPTURE_META_BYTES,
                    checkpoint,
                )
            )
            .candidateObject()
    val manifest = json("manifest.json")
    require(manifest.candidateInteger("schema_version") == CAPTURE_VERSION.toLong())
    require(CaptureMode.entries.any { it.name == manifest.candidateText("mode") })
    val streams = manifest.getValue("streams").candidateObject()
    val known = CaptureStream.entries.map { it.wire }.toSet()
    val required = CaptureStream.entries.filterNot { it in OptionalIndexStreams }.map { it.wire }
    require(known.containsAll(streams.keys) && streams.keys.containsAll(required))
    require(
        streams.values.all { state ->
            CaptureStreamState.entries.any { it.name == state.candidateString() }
        }
    )
    val start = manifest.candidateInteger("start_elapsed_ns")
    val completion = json("complete.json")
    require(CaptureEnd.entries.any { it.name == completion.candidateText("reason") })
    val end = completion.candidateInteger("end_elapsed_ns")
    require(end >= start)
    return CaptureIndexMetadata(streams, start, end, completion)
}

private data class IndexSpec(
    val file: String,
    val header: String,
    val stream: String,
    val completionKey: String?,
)

private val IndexSpecs =
    listOf(
        IndexSpec("poses.csv", POSE_HEADER, "poses", "pose_count"),
        IndexSpec("depth.csv", DEPTH_HEADER, "depth", "depth_count"),
        IndexSpec("video.csv", VIDEO_HEADER, "video", "video_count"),
        IndexSpec("feature_points.csv", POINT_HEADER, "feature_points", null),
        IndexSpec("planes.csv", PLANE_HEADER, "planes", null),
    )

private fun captureEntries(root: File): List<File> {
    require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Invalid local capture" }
    return requireNotNull(root.listFiles()).toList().also { entries ->
        require(entries.all { it.name in CandidateSourceNames }) { "Unknown capture source files" }
    }
}

/** Verify and derive complete capture identity for the local reconstruction runner. */
internal fun deriveCompleteCandidateSource(
    root: File,
    segment: Long,
    inputs: List<String>,
    checkpoint: () -> Unit = {},
): CandidateSource {
    require(
        segment >= 0 &&
            inputs == inputs.distinct().sorted() &&
            inputs.size > 1 &&
            "poses" in inputs &&
            CandidateInputNames.containsAll(inputs)
    )
    val files = captureEntries(root).associate { it.name to fileDigest(it, checkpoint) }
    require("complete.json" in files) { "Recording is not complete" }
    val stub =
        CandidateSource(segment, true, inputs, CandidateInputNames.associateWith { 0L }, files)
    val source = stub.copy(observations = observedSourceCounts(root, stub, checkpoint))
    require(inputs.all { source.observations.getValue(it) > 0 }) {
        "Selected segment lacks required inputs"
    }
    checkCandidateSourceFingerprints(source, root, segment, checkpoint)
    require(captureEntries(root).map { it.name }.toSet() == files.keys) {
        "Capture file set changed"
    }
    return source
}

/**
 * Compare actual complete native indices against the selected candidate segment and marker totals.
 */
internal fun validateCandidateSourceIndex(
    root: File,
    source: CandidateSource,
    checkpoint: () -> Unit = {},
): CandidateSourceIndex {
    if (!source.captureComplete) return CandidateSourceIndex.RECOVERED_UNVERIFIED
    require(observedSourceCounts(root, source, checkpoint) == source.observations) {
        "Selected segment observations differ"
    }
    return CandidateSourceIndex.MATCHED_COMPLETE_INDEX
}

private fun observedSourceCounts(
    root: File,
    source: CandidateSource,
    checkpoint: () -> Unit,
): Map<String, Long> {
    val meta = metadata(root, source, checkpoint)
    val selected = SelectedIndex(source, meta.streams)
    source.inputs.forEach(selected::enabled)
    for (spec in IndexSpecs) {
        checkpoint()
        val required = spec.stream == "depth" || spec.stream in meta.streams
        if (!required) {
            require(spec.file !in source.files) { "Undeclared index stream" }
            continue
        }
        val count =
            readCandidateIndexRows(
                resolveCandidateFile(root, spec.file),
                spec.header,
                source.files.getValue(spec.file),
                checkpoint,
            ) { row ->
                require(row.integer("elapsed_ns") in meta.start..meta.end)
                when (spec.stream) {
                    "poses" -> selected.pose(row)
                    "depth" -> selected.depth(row)
                    else -> selected.add(row, spec.stream)
                }
            }
        val markerCount =
            spec.completionKey?.let(meta.completion::candidateInteger)
                ?: meta.completion
                    .getValue("geometry_counts")
                    .candidateObject()
                    .candidateInteger(spec.stream)
        require(markerCount == count) { "Capture index completion mismatch" }
    }
    return selected.counts.toMap()
}
