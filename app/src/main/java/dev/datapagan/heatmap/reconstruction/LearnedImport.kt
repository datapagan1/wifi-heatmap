package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateModel
import dev.datapagan.heatmap.capture.fileDigest
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

private const val FIRST_BYTES = 125_959_483L
private const val SECOND_BYTES = 48_929_869L

/** Expected name, byte size, and SHA-256 hash for an imported file. */
internal data class VerifiedFileSpec(val name: String, val bytes: Long, val sha256: String) {
    fun file(folder: File) = File(folder, name)
}

/**
 * The only network files the app runs: Depth Anything 3 BASE, exported and made smaller as in
 * `docs/developer/reconstruction-learned-depth.md`. The first part is the one with low memory use.
 */
internal enum class NetworkPart(val upright: Boolean, val bytes: Long, val sha256: String) {
    UPRIGHT_FIRST(
        true,
        FIRST_BYTES,
        "e95c49344e15ccc0386e67970dbf8b4814a335dadcb1659d01fa3ce69adbe58b",
    ),
    UPRIGHT_SECOND(
        true,
        SECOND_BYTES,
        "b54acf2b8361cc43cb77c8e75231b8f5189c1136959aa2220f1116782eb47f35",
    ),
    SIDEWAYS_FIRST(
        false,
        FIRST_BYTES,
        "f19aa8469401d2f647af1ff9adcf09e5a2db17f7dd3c0decc510fc38547123ab",
    ),
    SIDEWAYS_SECOND(
        false,
        SECOND_BYTES,
        "7b8224c1b772df7901f30dda6475b9598867624609db5045639e0f6d3c99e303",
    );

    fun file(folder: File) = File(folder, "${name.lowercase()}.onnx")

    fun spec() = VerifiedFileSpec("${name.lowercase()}.onnx", bytes, sha256)
}

private fun InputStream.copyAtMost(most: Long, out: OutputStream, checkpoint: () -> Unit) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var size = 0L
    while (true) {
        checkpoint()
        val n = read(buffer)
        if (n < 0) return
        size += n
        require(size <= most) { "This is not one of the network files" }
        out.write(buffer, 0, n)
    }
}

private fun ensurePrivateDirectory(folder: File) {
    val path = folder.toPath()
    check(!Files.isSymbolicLink(path)) { "Network folder must be a regular directory" }
    check(folder.isDirectory || folder.mkdirs()) { "Could not create the folder for networks" }
    check(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        "Network folder must be a regular directory"
    }
}

/**
 * Copies one chosen file into private regular directory [folder] if it matches one of [specs].
 * Returns without replacing if a verified regular copy with the same hash is already present;
 * otherwise replaces any corrupted regular file atomically after a final [checkpoint]. Anything
 * else leaves nothing behind. Throw from [checkpoint] to cancel.
 */
internal fun importVerifiedFile(
    source: InputStream,
    folder: File,
    specs: List<VerifiedFileSpec>,
    checkpoint: () -> Unit,
): VerifiedFileSpec {
    require(specs.isNotEmpty()) { "No network specifications" }
    ensurePrivateDirectory(folder)
    val copy = File.createTempFile("import", null, folder)
    try {
        val most = specs.maxOf { it.bytes }
        copy.outputStream().use { out ->
            source.copyAtMost(most, out, checkpoint)
            out.flush()
            out.fd.sync()
        }
        val digest = fileDigest(copy, checkpoint)
        val matched = specs.find { it.sha256 == digest.sha256 && it.bytes == digest.bytes }
        requireNotNull(matched) { "This is not one of the network files" }
        val target = matched.file(folder)
        check(target.parentFile?.canonicalFile == folder.canonicalFile) {
            "Network file path must stay inside the network folder"
        }
        val targetPath = target.toPath()
        if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                "Network file path is not a regular file"
            }
            if (
                target.length() == matched.bytes &&
                    fileDigest(target, checkpoint).sha256 == matched.sha256
            ) {
                return matched
            }
        }
        checkpoint()
        Files.move(
            copy.toPath(),
            targetPath,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        return matched
    } finally {
        copy.delete()
    }
}

/**
 * Copies one chosen file into [folder], which is private to the app, if it is one of [parts]. The
 * names of files do not matter. Anything else leaves nothing behind. Throw from [checkpoint] to
 * cancel.
 */
internal fun importNetwork(
    source: InputStream,
    folder: File,
    parts: List<NetworkPart> = NetworkPart.entries,
    checkpoint: () -> Unit,
): NetworkPart {
    val imported = importVerifiedFile(source, folder, parts.map(NetworkPart::spec), checkpoint)
    return parts.first { it.spec() == imported }
}

/**
 * The parts that are present as regular files by name and size. [networkFiles] checks what is in
 * them.
 */
internal fun importedNetworks(folder: File): Set<NetworkPart> {
    if (!Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptySet()
    return NetworkPart.entries
        .filter { part ->
            val file = part.file(folder)
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                file.length() == part.bytes
        }
        .toSet()
}

/** Both parts for one shape, checked again each time because results name their hashes. */
internal fun networkFiles(folder: File, upright: Boolean, checkpoint: () -> Unit): NetworkFiles {
    val parts = NetworkPart.entries.filter { it.upright == upright }
    val shape = if (upright) "upright" else "sideways"
    check(importedNetworks(folder).containsAll(parts)) {
        "Import both network files for $shape pictures first"
    }
    for (part in parts) {
        val file = part.file(folder)
        check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "A network file for $shape pictures is damaged. Import it again"
        }
        check(fileDigest(file, checkpoint).sha256 == part.sha256) {
            "A network file for $shape pictures is damaged. Import it again"
        }
    }
    val (first, second) = parts.map { it.file(folder) }
    return NetworkFiles(
        first to second,
        parts.map { CandidateModel(it.file(folder).name, it.sha256) },
    )
}
