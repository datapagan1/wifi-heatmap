package dev.datapagan.heatmap.capture

import java.io.File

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

/** Only the two declared documents from this selected tree, using opaque provider IDs. */
internal fun readCoveragePackage(
    source: File,
    tree: CandidateTree,
    expectedSegment: Long,
    band: Int,
    checkpoint: () -> Unit = {},
): ReadCoveragePackage {
    val expected = setOf(COVERAGE_HEADER, COVERAGE_ROWS)
    val entries = snapshotCandidateTree(tree, expected, checkpoint)
    val header = entries.getValue(COVERAGE_HEADER)
    val bytes = readBoundedCandidateDocument(tree, header.id, CANDIDATE_METADATA_LIMIT, checkpoint)
    val digest = CandidateDigest(bytes.size.toLong(), candidateDocumentHash(bytes))
    val metadata = parseCoveragePackageMetadata(bytes.decodeToString(throwOnInvalidSequence = true))
    checkCandidateSourceFingerprints(metadata.source, source, expectedSegment, checkpoint)
    val index = validateCandidateSourceIndex(source, metadata.source, checkpoint)
    val counts =
        tree.open(entries.getValue(COVERAGE_ROWS).id).use {
            readCoverageRows(it, metadata.rows, band, checkpoint)
        }
    checkCandidateSourceFingerprints(metadata.source, source, expectedSegment, checkpoint)
    verifyCandidateDocument(tree, header.id, digest, checkpoint)
    require(snapshotCandidateTree(tree, expected, checkpoint) == entries) {
        "Coverage package changed"
    }
    return ReadCoveragePackage(metadata, index, digest, band, counts)
}
