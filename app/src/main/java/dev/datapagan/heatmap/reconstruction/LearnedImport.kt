package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateModel
import dev.datapagan.heatmap.capture.fileDigest
import java.io.File
import java.io.InputStream
import java.io.OutputStream

private const val FIRST_BYTES = 125_959_483L
private const val SECOND_BYTES = 48_929_869L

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
    check(folder.isDirectory || folder.mkdirs()) { "Could not create the folder for networks" }
    val copy = File.createTempFile("import", null, folder)
    try {
        val most = parts.maxOf { it.bytes }
        copy.outputStream().use { source.copyAtMost(most, it, checkpoint) }
        val digest = fileDigest(copy, checkpoint)
        val part = parts.find { it.sha256 == digest.sha256 && it.bytes == digest.bytes }
        requireNotNull(part) { "This is not one of the network files" }
        check(copy.renameTo(part.file(folder))) { "Could not keep the network file" }
        return part
    } finally {
        copy.delete()
    }
}

/** The parts that are there by name and size. [networkFiles] checks what is in them. */
internal fun importedNetworks(folder: File): Set<NetworkPart> =
    NetworkPart.entries.filter { it.file(folder).length() == it.bytes }.toSet()

/** Both parts for one shape, checked again each time because results name their hashes. */
internal fun networkFiles(folder: File, upright: Boolean, checkpoint: () -> Unit): NetworkFiles {
    val parts = NetworkPart.entries.filter { it.upright == upright }
    val shape = if (upright) "upright" else "sideways"
    check(importedNetworks(folder).containsAll(parts)) {
        "Import both network files for $shape pictures first"
    }
    for (part in parts) check(fileDigest(part.file(folder), checkpoint).sha256 == part.sha256) {
        "A network file for $shape pictures is damaged. Import it again"
    }
    val (first, second) = parts.map { it.file(folder) }
    return NetworkFiles(
        first to second,
        parts.map { CandidateModel(it.file(folder).name, it.sha256) },
    )
}
