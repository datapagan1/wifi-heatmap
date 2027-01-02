package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.CandidateSourceIndex
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.CaptureEnd
import dev.datapagan.heatmap.capture.DEPTH_HEADER
import dev.datapagan.heatmap.capture.candidateObject
import dev.datapagan.heatmap.capture.candidateText
import dev.datapagan.heatmap.capture.checkCandidateSourceFingerprints
import dev.datapagan.heatmap.capture.indexNumber
import dev.datapagan.heatmap.capture.readCandidateIndexRows
import dev.datapagan.heatmap.capture.readFingerprintedText
import dev.datapagan.heatmap.capture.resolveCandidateFile
import dev.datapagan.heatmap.capture.validateCandidateSourceIndex
import java.io.File
import kotlinx.serialization.json.Json

private const val CAPTURE_META_BYTES = 16_384

internal data class RawConfidenceReplayCounts(val distinct: Long, val nonfresh: Long)

/**
 * The caller reserves the recording, consumes arrays synchronously and retains at most the previous
 * confidence array. Returns only counts. Do not use partial counts after a failed verification. No
 * pose, floor, geometric or thinning filter: this compares actual recorded raw samples. Keep
 * previous confidence only within this selected segment and never carry a stale image forward.
 */
@Suppress("LongMethod") // A single streaming validation and read, under the source reservation.
internal fun streamRawConfidence(
    root: File,
    source: CandidateSource,
    maxWorkingBytes: Long,
    checkpoint: () -> Unit,
    accept: (Int, Int, ShortArray, ByteArray) -> Unit,
): RawConfidenceReplayCounts {
    require(source.captureComplete && source.inputs == listOf("poses", "raw_depth"))
    require(maxWorkingBytes > 0)
    fun verify() {
        checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
        require(root.listFiles()?.map { it.name }?.toSet() == source.files.keys)
    }
    verify()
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
    require(completion.candidateText("reason") == CaptureEnd.STOPPED.name)
    val payload = resolveCandidateFile(root, "depth.bin")
    val bytes = source.files.getValue("depth.bin").bytes
    var offset = 0L
    var stamp = 0L
    var previousBytes = 0L
    var distinct = 0L
    var nonfresh = 0L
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
        require(record.offset == offset && record.end <= bytes) { "Invalid depth payload extent" }
        offset = record.end
        if (!raw || row.integer("segment") != source.segment) return@readCandidateIndexRows
        val time = row.integer("depth_ns")
        if (time <= stamp) {
            nonfresh++
            return@readCandidateIndexRows
        }
        stamp = time
        checkpoint()
        val pixels = record.readPixels(payload, maxWorkingBytes - previousBytes)
        accept(record.width, record.height, pixels.millimetres, requireNotNull(pixels.confidence))
        previousBytes = record.confidenceBytes
        distinct++
    }
    require(offset == bytes) { "Unindexed depth payload bytes" }
    require(distinct + nonfresh == source.observations.getValue("raw_depth"))
    verify()
    return RawConfidenceReplayCounts(distinct, nonfresh)
}
