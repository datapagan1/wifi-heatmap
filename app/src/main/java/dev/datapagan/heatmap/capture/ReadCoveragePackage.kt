package dev.datapagan.heatmap.capture

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Source fingerprints, complete index counts, producer-reported RAW selection and exact row bytes.
 * This standalone reader never authenticates the producer, replays rays or accepts geometry.
 */
internal data class ReadCoveragePackage(
    val metadata: CoveragePackageMetadata,
    val sourceIndex: CandidateSourceIndex,
    val headerDigest: CandidateDigest,
    val band: Int,
    val counts: CoverageRowCounts,
)

/**
 * Only the two declared documents from this selected tree, using opaque provider IDs. A null
 * expected segment previews the declared segment; source identity and index checks remain.
 */
internal fun readCoveragePackage(
    source: File,
    tree: CandidateTree,
    expectedSegment: Long?,
    band: Int,
    checkpoint: () -> Unit = {},
): ReadCoveragePackage {
    val expected = setOf(COVERAGE_HEADER, COVERAGE_ROWS)
    val entries = snapshotCandidateTree(tree, expected, checkpoint)
    val header = entries.getValue(COVERAGE_HEADER)
    val bytes = readBoundedCandidateDocument(tree, header.id, CANDIDATE_METADATA_LIMIT, checkpoint)
    val digest = CandidateDigest(bytes.size.toLong(), candidateDocumentHash(bytes))
    val metadata = parseCoveragePackageMetadata(bytes.decodeToString(throwOnInvalidSequence = true))
    val segment = expectedSegment ?: metadata.source.segment
    checkCandidateSourceFingerprints(metadata.source, source, segment, checkpoint)
    val index = validateCandidateSourceIndex(source, metadata.source, checkpoint)
    val counts =
        tree.open(entries.getValue(COVERAGE_ROWS).id).use {
            readCoverageRows(it, metadata.rows, band, checkpoint)
        }
    checkCandidateSourceFingerprints(metadata.source, source, segment, checkpoint)
    verifyCandidateDocument(tree, header.id, digest, checkpoint)
    require(snapshotCandidateTree(tree, expected, checkpoint) == entries) {
        "Coverage package changed"
    }
    return ReadCoveragePackage(metadata, index, digest, band, counts)
}

// Provider exceptions are unavailable previews, never partial successes; cancellation propagates.
@Suppress("TooGenericExceptionCaught")
internal suspend fun previewCoverageRead(read: () -> ReadCoveragePackage): ReadCoveragePackage? =
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
