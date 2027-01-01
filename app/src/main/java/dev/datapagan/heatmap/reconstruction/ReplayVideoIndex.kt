package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.CandidateSourceIndex
import dev.datapagan.heatmap.capture.CaptureVideoCodec
import dev.datapagan.heatmap.capture.VIDEO_CLIP_HEADER
import dev.datapagan.heatmap.capture.VIDEO_HEADER
import dev.datapagan.heatmap.capture.checkCandidateSourceFingerprints
import dev.datapagan.heatmap.capture.hasAnnexBStart
import dev.datapagan.heatmap.capture.indexInteger
import dev.datapagan.heatmap.capture.indexNumber
import dev.datapagan.heatmap.capture.readCandidateIndexRows
import dev.datapagan.heatmap.capture.readFingerprintedText
import dev.datapagan.heatmap.capture.resolveCandidateFile
import dev.datapagan.heatmap.capture.validateCandidateSourceIndex
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private const val META_BYTES = 16_384
private const val PREFIX_BYTES = 5
private const val ANNEX_B_SHORT_START_BYTES = 3
private const val QUARTER_TURN = 90
private const val FULL_TURN = 360

/** Offsets and lengths only, never the encoded clip in memory. */
internal data class VideoRange(val offset: Long, val bytes: Int)

internal data class ReplayVideoClip(
    val id: Long,
    val segment: Long,
    val elapsedNs: Long,
    val codec: CaptureVideoCodec,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val configuration: VideoRange,
)

internal data class ReplayVideoUnit(
    val id: Long,
    val elapsedNs: Long,
    val frameNs: Long,
    val poseId: Long?,
    val ptsUs: Long,
    val keyFrame: Boolean,
    val intrinsics: FloatArray?,
    val payload: VideoRange,
)

internal data class ReplayVideoIndex(val clip: ReplayVideoClip, val units: List<ReplayVideoUnit>)

private fun RandomAccessFile.range(offset: Long, count: Long, expected: Long): VideoRange {
    require(
        offset == expected &&
            count > ANNEX_B_SHORT_START_BYTES &&
            count <= Int.MAX_VALUE &&
            count <= length() - offset
    ) {
        "Invalid video payload extent"
    }
    seek(offset)
    val prefix = ByteArray(minOf(PREFIX_BYTES.toLong(), count).toInt()).also(::readFully)
    require(hasAnnexBStart(prefix)) { "Missing Annex B start code" }
    return VideoRange(offset, count.toInt())
}

/**
 * Validate the complete recording's clip/access-unit structure and keep only a selected clip's
 * descriptors within a caller working-memory budget. The decoder still must resolve output PTS
 * exactly and the replay caller must join poses, check source identity again before publishing.
 */
@Suppress("LongParameterList") // Explicit source, clip and caller working memory budgets.
internal fun readReplayVideoIndex(
    root: File,
    source: CandidateSource,
    clipId: Long,
    maxIndexRecords: Int,
    maxUnitBytes: Int,
    checkpoint: () -> Unit = {},
): ReplayVideoIndex {
    require(clipId >= 0)
    return readReplayVideoIndices(root, source, clipId, maxIndexRecords, maxUnitBytes, checkpoint)
        .single()
}

/** Complete selected segment, one bounded descriptor budget across all of its clips. */
@Suppress("LongParameterList")
internal fun readReplayVideoIndices(
    root: File,
    source: CandidateSource,
    clipId: Long?,
    maxIndexRecords: Int,
    maxUnitBytes: Int,
    checkpoint: () -> Unit = {},
): List<ReplayVideoIndex> {
    require(source.captureComplete && source.inputs == listOf("poses", "video"))
    require((clipId == null || clipId >= 0) && maxIndexRecords > 0 && maxUnitBytes > 0)
    checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
    require(root.listFiles()?.map { it.name }?.toSet() == source.files.keys)
    require(
        validateCandidateSourceIndex(root, source, checkpoint) ==
            CandidateSourceIndex.MATCHED_COMPLETE_INDEX
    )
    val complete =
        Json.parseToJsonElement(
                readFingerprintedText(
                    root,
                    "complete.json",
                    source.files.getValue("complete.json"),
                    META_BYTES,
                    checkpoint,
                )
            )
            .jsonObject
    require(complete.getValue("reason").jsonPrimitive.content == "STOPPED")
    val start =
        Json.parseToJsonElement(
                readFingerprintedText(
                    root,
                    "manifest.json",
                    source.files.getValue("manifest.json"),
                    META_BYTES,
                    checkpoint,
                )
            )
            .jsonObject
            .getValue("start_elapsed_ns")
            .jsonPrimitive
            .long
    val end = complete.getValue("end_elapsed_ns").jsonPrimitive.long
    val reader = VideoIndexReader(root, source, maxIndexRecords, maxUnitBytes, checkpoint)
    val clips = reader.clips(start, end, complete.getValue("video_clip_count").jsonPrimitive.long)
    val selected = clips.filter {
        it.segment == source.segment && (clipId == null || it.id == clipId)
    }
    require(selected.isNotEmpty() && selected.all { it.configuration.bytes <= maxUnitBytes }) {
        "No compatible video clip in selected segment"
    }
    return reader.units(clips, selected, end, complete.getValue("video_count").jsonPrimitive.long)
}

private class VideoIndexReader(
    private val root: File,
    private val source: CandidateSource,
    private val maxIndexRecords: Int,
    private val maxUnitBytes: Int,
    private val checkpoint: () -> Unit,
) {
    fun clips(start: Long, end: Long, expectedCount: Long): List<ReplayVideoClip> {
        val clips = ArrayList<ReplayVideoClip>()
        RandomAccessFile(resolveCandidateFile(root, "video_config.bin"), "r").use { config ->
            var offset = 0L
            var previous = start
            val count =
                readCandidateIndexRows(
                    resolveCandidateFile(root, "video_clips.csv"),
                    VIDEO_CLIP_HEADER,
                    source.files.getValue("video_clips.csv"),
                    checkpoint,
                ) { row ->
                    require(clips.size < maxIndexRecords) {
                        "Video index exceeds working memory budget"
                    }
                    val elapsed = row.integer("elapsed_ns")
                    require(elapsed in previous..end)
                    val width = Math.toIntExact(row.integer("width"))
                    val height = Math.toIntExact(row.integer("height"))
                    val rotation = Math.toIntExact(row.integer("rotation_degrees"))
                    require(
                        width > 0 &&
                            height > 0 &&
                            rotation in 0 until FULL_TURN &&
                            rotation % QUARTER_TURN == 0
                    )
                    val range = config.range(row.integer("offset"), row.integer("bytes"), offset)
                    val clip =
                        ReplayVideoClip(
                            row.integer("id"),
                            row.integer("segment"),
                            elapsed,
                            CaptureVideoCodec.valueOf(row["codec"]),
                            width,
                            height,
                            rotation,
                            range,
                        )
                    clips.add(clip)
                    offset += range.bytes
                    previous = elapsed
                }
            require(offset == config.length() && count == expectedCount) {
                "Video configuration completion mismatch"
            }
        }
        return clips
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // One streamed packet validation.
    fun units(
        clips: List<ReplayVideoClip>,
        selected: List<ReplayVideoClip>,
        end: Long,
        expectedCount: Long,
    ): List<ReplayVideoIndex> {
        val byClip = selected.associate { it.id to ArrayList<ReplayVideoUnit>() }
        val pts = HashSet<Long>()
        var retained = 0L
        RandomAccessFile(resolveCandidateFile(root, "video.bin"), "r").use { video ->
            var offset = 0L
            var lastClip = -1L
            val count =
                readCandidateIndexRows(
                    resolveCandidateFile(root, "video.csv"),
                    VIDEO_HEADER,
                    source.files.getValue("video.csv"),
                    checkpoint,
                ) { row ->
                    val id = row.integer("clip_id")
                    require(id >= lastClip && id < clips.size)
                    val clip = clips[id.toInt()]
                    val elapsed = row.integer("elapsed_ns")
                    require(
                        row.integer("segment") == clip.segment &&
                            elapsed in
                                clip.elapsedNs..(clips.getOrNull(id.toInt() + 1)?.elapsedNs ?: end)
                    )
                    val key = row["key_frame"].toBooleanStrict()
                    require(id == lastClip || key) { "Clip does not start with a keyframe" }
                    val range = video.range(row.integer("offset"), row.integer("bytes"), offset)
                    val k = listOf("fx", "fy", "cx", "cy").map { indexNumber(row[it])?.toFloat() }
                    require(
                        k.all { it == null } ||
                            k.all { it != null && it.isFinite() } && k[0]!! > 0 && k[1]!! > 0
                    )
                    val timestamp = row.integer("pts_us")
                    val pose = row["pose_id"].takeIf(String::isNotEmpty)?.let(::indexInteger)
                    val frame = row.integer("frame_ns")
                    if (id != lastClip) pts.clear()
                    val units = byClip[id]
                    if (units != null) {
                        require(
                            clips.size.toLong() + retained < maxIndexRecords &&
                                range.bytes <= maxUnitBytes
                        ) {
                            "Video index or access unit exceeds working memory budget"
                        }
                        require(pts.add(timestamp)) { "Duplicate video presentation timestamp" }
                        retained++
                        units.add(
                            ReplayVideoUnit(
                                row.integer("id"),
                                elapsed,
                                frame,
                                pose,
                                timestamp,
                                key,
                                if (k[0] == null) null
                                else k.map { requireNotNull(it) }.toFloatArray(),
                                range,
                            )
                        )
                    }
                    offset += range.bytes
                    lastClip = id
                }
            require(offset == video.length() && count == expectedCount) {
                "Video payload completion mismatch"
            }
        }
        // A declared empty clip has no pictures and cannot become an inference group.
        val result = selected.mapNotNull { clip ->
            byClip.getValue(clip.id).takeIf { it.isNotEmpty() }?.let { ReplayVideoIndex(clip, it) }
        }
        require(result.isNotEmpty()) { "No camera access units in selected clip or segment" }
        return result
    }
}

/** Join actual decoder output presentation times only to access units already submitted. */
internal class ReplayVideoClock(private val index: ReplayVideoIndex) {
    private var submitted = 0
    private var lastOutput: Long? = null
    private val pending = HashMap<Long, ReplayVideoUnit>()

    /** Access units are fed in original byte/decode order, not sorted by timestamp. */
    fun submit(unit: ReplayVideoUnit) {
        require(index.units.getOrNull(submitted) === unit) { "Unexpected access unit submission" }
        require(pending.put(unit.ptsUs, unit) == null) {
            "Duplicate submitted presentation timestamp"
        }
        submitted++
    }

    fun resolve(ptsUs: Long): ReplayVideoUnit {
        require(lastOutput?.let { ptsUs > it } != false) {
            "Decoder presentation times not increasing"
        }
        val unit =
            requireNotNull(pending.remove(ptsUs)) { "Decoded image has no submitted access unit" }
        lastOutput = ptsUs
        return unit
    }

    fun finish() {
        require(submitted == index.units.size && pending.isEmpty()) {
            "Missing ${index.units.size - submitted + pending.size} of ${index.units.size} decoded camera images"
        }
    }
}
