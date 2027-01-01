package dev.datapagan.heatmap.capture

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Document IDs are opaque and only supplied by the selected tree, never by a manifest path. */
internal data class CandidateDocument(val id: String, val name: String, val directory: Boolean)

internal interface CandidateTree {
    val rootId: String

    fun children(parent: String, visit: (CandidateDocument) -> Unit)

    fun open(id: String): InputStream
}

private const val TREE_BUFFER_BYTES = 65_536
private const val BYTE_MASK = 255
private const val ROOT_MANIFEST = "reconstruction.json"

private fun CandidateDocument.safeName() =
    name.isNotEmpty() &&
        name != "." &&
        name != ".." &&
        name.none { it == '/' || it == '\\' || it.isISOControl() }

private fun manifestDocument(tree: CandidateTree, checkpoint: () -> Unit): CandidateDocument {
    var manifest: CandidateDocument? = null
    tree.children(tree.rootId) { entry ->
        checkpoint()
        require(entry.safeName())
        if (entry.name == ROOT_MANIFEST) {
            require(manifest == null && !entry.directory)
            manifest = entry
        }
    }
    return requireNotNull(manifest) { "Candidate manifest missing" }
}

private data class TreeDirectory(val id: String, val prefix: String)

internal fun snapshotCandidateTree(
    tree: CandidateTree,
    expected: Set<String>,
    checkpoint: () -> Unit,
): Map<String, CandidateDocument> {
    val entries = mutableMapOf<String, CandidateDocument>()
    val ids = mutableSetOf(tree.rootId)
    val pending = ArrayDeque<TreeDirectory>()
    pending.add(TreeDirectory(tree.rootId, ""))
    while (pending.isNotEmpty()) {
        val dir = pending.removeFirst()
        tree.children(dir.id) { entry ->
            checkpoint()
            require(entry.safeName() && ids.add(entry.id)) { "Invalid or aliased document" }
            val path = dir.prefix + entry.name
            require(entries.put(path, entry) == null) { "Duplicate document name" }
            if (entry.directory) {
                val prefix = "$path/"
                require(expected.any { it.startsWith(prefix) }) { "Unexpected directory" }
                pending.add(TreeDirectory(entry.id, prefix))
            } else require(path in expected) { "Unexpected document" }
        }
    }
    require(entries.filterValues { !it.directory }.keys == expected) { "Incomplete package" }
    return entries
}

internal fun candidateDocumentHash(content: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(content).hex()

private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

internal fun verifyCandidateDocument(
    tree: CandidateTree,
    id: String,
    expected: CandidateDigest,
    checkpoint: () -> Unit,
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(TREE_BUFFER_BYTES)
    var total = 0L
    tree.open(id).use { input ->
        while (true) {
            checkpoint()
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0) { "Document did not make progress" }
            require(n.toLong() <= expected.bytes - total) { "Document size differs" }
            total += n
            digest.update(buffer, 0, n)
        }
    }
    require(total == expected.bytes && digest.digest().hex() == expected.sha256) {
        "Document digest differs"
    }
}

internal fun readBoundedCandidateDocument(
    tree: CandidateTree,
    id: String,
    limit: Int,
    checkpoint: () -> Unit,
): ByteArray {
    val bytes = ByteArray(limit + 1)
    var size = 0
    tree.open(id).use { input ->
        while (size < bytes.size) {
            checkpoint()
            val n = input.read(bytes, size, minOf(TREE_BUFFER_BYTES, bytes.size - size))
            if (n < 0) break
            require(n > 0) { "Document did not make progress" }
            size += n
        }
    }
    require(size <= limit) { "Candidate metadata exceeds bound" }
    return bytes.copyOf(size)
}

private data class CheckedTree(
    val manifest: CandidateManifest,
    val entries: Map<String, CandidateDocument>,
    val manifestDigest: CandidateDigest,
)

private fun checkTree(
    source: File,
    tree: CandidateTree,
    expectedSegment: Long?,
    checkpoint: () -> Unit,
): CheckedTree {
    val document = manifestDocument(tree, checkpoint)
    val bytes =
        readBoundedCandidateDocument(tree, document.id, CANDIDATE_METADATA_LIMIT, checkpoint)
    val manifest = parseCandidateManifest(bytes.decodeToString(throwOnInvalidSequence = true))
    checkCandidateSourceFingerprints(
        manifest.source,
        source,
        expectedSegment ?: manifest.source.segment,
        checkpoint,
    )
    checkCandidateCoordinateFrame(source, manifest, checkpoint)
    val expected = manifest.artifacts.map { it.path }.toSet() + ROOT_MANIFEST
    val entries = snapshotCandidateTree(tree, expected, checkpoint)
    require(entries.getValue(ROOT_MANIFEST) == document) { "Manifest moved during verification" }
    for (artifact in manifest.artifacts) {
        verifyCandidateDocument(
            tree,
            entries.getValue(artifact.path).id,
            artifact.digest,
            checkpoint,
        )
    }
    return CheckedTree(
        manifest,
        entries,
        CandidateDigest(bytes.size.toLong(), candidateDocumentHash(bytes)),
    )
}

private fun treePlan(
    source: File,
    tree: CandidateTree,
    expectedSegment: Long?,
    checkpoint: () -> Unit,
): CandidatePlanRead {
    val checked = checkTree(source, tree, expectedSegment, checkpoint)
    val manifest = checked.manifest
    val artifact = manifest.artifacts.singleOrNull { it.kind == "wall_proposals" }
    val result =
        if (artifact == null) CandidatePlanRead.NoMetricPlan
        else {
            require(artifact.digest.bytes in 1..MAX_PLAN_METADATA_BYTES.toLong())
            val content =
                readBoundedCandidateDocument(
                    tree,
                    checked.entries.getValue(artifact.path).id,
                    artifact.digest.bytes.toInt(),
                    checkpoint,
                )
            require(
                CandidateDigest(content.size.toLong(), candidateDocumentHash(content)) ==
                    artifact.digest
            )
            val plan =
                parseCandidatePlan(
                    content.decodeToString(throwOnInvalidSequence = true),
                    manifest,
                    artifact,
                )
            val index = validateCandidateSourceIndex(source, manifest.source, checkpoint)
            CandidatePlanRead.FingerprintChecked(manifest, plan, index)
        }
    checkCandidateSourceFileSet(source, manifest.source)
    verifyCandidateDocument(
        tree,
        checked.entries.getValue(ROOT_MANIFEST).id,
        checked.manifestDigest,
        checkpoint,
    )
    val expected = manifest.artifacts.map { it.path }.toSet() + ROOT_MANIFEST
    require(snapshotCandidateTree(tree, expected, checkpoint) == checked.entries) {
        "Package changed"
    }
    return result
}

/** Read-only verification; a null expected segment means preview the declared segment. */
internal fun readCandidateTreePlan(
    source: File,
    tree: CandidateTree,
    expectedSegment: Long?,
    checkpoint: () -> Unit = {},
): CandidatePlanRead = candidatePlanRead {
    treePlan(source, tree, expectedSegment, checkpoint)
}
