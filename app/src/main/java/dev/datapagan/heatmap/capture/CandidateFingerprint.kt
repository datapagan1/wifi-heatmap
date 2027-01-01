package dev.datapagan.heatmap.capture

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

private const val CANDIDATE_BUFFER_BYTES = 65_536
private const val BYTE_MASK = 0xff

private fun attributes(file: File) =
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

internal fun fileDigest(file: File, checkpoint: () -> Unit): CandidateDigest {
    val before = attributes(file)
    require(before.isRegularFile) { "Not a regular local file" }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(CANDIDATE_BUFFER_BYTES)
    var total = 0L
    file.inputStream().use { input ->
        while (true) {
            checkpoint()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
            total = Math.addExact(total, count.toLong())
        }
    }
    val after = attributes(file)
    require(
        after.isRegularFile &&
            total == before.size() &&
            total == after.size() &&
            before.lastModifiedTime() == after.lastModifiedTime() &&
            before.fileKey() == after.fileKey()
    ) {
        "File changed during verification"
    }
    return CandidateDigest(
        total,
        digest.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) },
    )
}

private fun regularDirectory(file: File) {
    require(attributes(file).isDirectory) { "Not a regular local directory" }
}

private fun packagePaths(root: File, expected: Set<String>, checkpoint: () -> Unit): Set<String> {
    val files = mutableSetOf<String>()
    val pending = ArrayDeque<File>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        val directory = pending.removeFirst()
        regularDirectory(directory)
        for (file in requireNotNull(directory.listFiles())) {
            checkpoint()
            val attrs = attributes(file)
            require(!attrs.isSymbolicLink) { "Symbolic link in package" }
            val path = file.relativeTo(root).invariantSeparatorsPath
            if (attrs.isDirectory) {
                require(expected.any { it.startsWith("$path/") }) { "Undeclared package directory" }
                pending.add(file)
            } else {
                require(attrs.isRegularFile && path in expected) { "Undeclared package file" }
                files.add(path)
            }
        }
    }
    return files
}

internal fun resolveCandidateFile(root: File, path: String): File {
    require(safeCandidatePath(path))
    val parts = path.split('/')
    var directory = root
    for (part in parts.dropLast(1)) {
        directory = File(directory, part)
        regularDirectory(directory)
    }
    val file = File(directory, parts.last())
    require(file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
    return file
}

internal fun checkCandidateSourceFileSet(source: File, expected: CandidateSource) {
    regularDirectory(source)
    val actual =
        requireNotNull(source.listFiles())
            .filter { it.name in CandidateSourceNames }
            .map { it.name }
            .toSet()
    require(actual == expected.files.keys) { "Source file set differs" }
}

internal fun checkCandidateSourceFingerprints(
    expected: CandidateSource,
    source: File,
    expectedSegment: Long,
    checkpoint: () -> Unit,
) {
    require(expected.segment == expectedSegment) { "Unexpected source segment" }
    checkCandidateSourceFileSet(source, expected)
    for ((name, digest) in expected.files) {
        require(name in CandidateSourceNames)
        require(fileDigest(File(source, name), checkpoint) == digest) { "Source digest differs" }
    }
}

/**
 * Check local file identity against declared metadata, but not the validity of the capture rows or
 * the geometry. A separate validator must verify actual selected-segment observations and plan
 * contents before preview or acceptance. [checkpoint] may throw on cancellation.
 */
internal fun checkCandidateFingerprints(
    manifest: CandidateManifest,
    source: File,
    packageRoot: File,
    expectedSegment: Long,
    checkpoint: () -> Unit = {},
) {
    require(manifest.source.segment == expectedSegment) { "Unexpected source segment" }
    regularDirectory(source)
    regularDirectory(packageRoot)
    val sourcePath = source.canonicalFile.toPath()
    val resultPath = packageRoot.canonicalFile.toPath()
    require(!sourcePath.startsWith(resultPath) && !resultPath.startsWith(sourcePath))
    checkCandidateSourceFingerprints(manifest.source, source, expectedSegment, checkpoint)
    checkCandidateCoordinateFrame(source, manifest, checkpoint)
    val expectedPaths = manifest.artifacts.map { it.path }.toSet() + "reconstruction.json"
    require(packagePaths(packageRoot, expectedPaths, checkpoint) == expectedPaths) {
        "Package file set differs"
    }
    for (artifact in manifest.artifacts) {
        require(safeCandidatePath(artifact.path))
        require(
            fileDigest(resolveCandidateFile(packageRoot, artifact.path), checkpoint) ==
                artifact.digest
        ) {
            "Artifact digest differs"
        }
    }
    checkCandidateSourceFileSet(source, manifest.source)
    require(packagePaths(packageRoot, expectedPaths, checkpoint) == expectedPaths)
}

internal const val CANDIDATE_METADATA_LIMIT =
    1_048_576 // Manifest metadata only, not recording data.

/** Read the package manifest itself and bind its fingerprint to the whole check. */
internal fun readFingerprintCheckedCandidate(
    source: File,
    packageRoot: File,
    expectedSegment: Long,
    checkpoint: () -> Unit = {},
): CandidateManifest {
    regularDirectory(packageRoot)
    val file = File(packageRoot, "reconstruction.json")
    val before = attributes(file)
    require(before.isRegularFile && before.size() <= CANDIDATE_METADATA_LIMIT)
    val buffer = ByteArray(CANDIDATE_METADATA_LIMIT + 1)
    val content =
        file.inputStream().use { input ->
            var size = 0
            while (size < buffer.size) {
                checkpoint()
                val read = input.read(buffer, size, buffer.size - size)
                if (read < 0) break
                size += read
            }
            require(size <= CANDIDATE_METADATA_LIMIT) { "Manifest metadata exceeds bound" }
            buffer.copyOf(size)
        }
    val expected = MessageDigest.getInstance("SHA-256").digest(content)
    val manifest = parseCandidateManifest(content.decodeToString(throwOnInvalidSequence = true))
    checkCandidateFingerprints(manifest, source, packageRoot, expectedSegment, checkpoint)
    val expectedHash = expected.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
    require(fileDigest(file, checkpoint) == CandidateDigest(content.size.toLong(), expectedHash)) {
        "Manifest changed during verification"
    }
    return manifest
}

internal fun readFingerprintedText(
    root: File,
    path: String,
    expected: CandidateDigest,
    maxBytes: Int,
    checkpoint: () -> Unit,
): String {
    require(expected.bytes in 1..maxBytes.toLong()) { "Candidate metadata exceeds bound" }
    val file = resolveCandidateFile(root, path)
    // The fingerprint was checked by the package validator; retain and verify the exact bytes
    // parsed now rather than trusting a subsequent read from a mutable path.
    require(
        java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
    )
    val content = ByteArray(expected.bytes.toInt())
    file.inputStream().use { input ->
        var offset = 0
        while (offset < content.size) {
            checkpoint()
            val n =
                input.read(content, offset, minOf(CANDIDATE_BUFFER_BYTES, content.size - offset))
            require(n > 0) { "Candidate metadata changed during read" }
            offset += n
        }
        require(input.read() == -1) { "Candidate metadata changed during read" }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(content)
    val hash = digest.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
    require(hash == expected.sha256) { "Candidate metadata changed during read" }
    return content.decodeToString(throwOnInvalidSequence = true)
}
