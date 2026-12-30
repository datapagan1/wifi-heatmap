package dev.datapagan.heatmap.capture

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.DigestInputStream
import java.security.MessageDigest

private const val INDEX_LINE_BYTES = 4096 // Existing host capture format, per row only.
private const val LF = 10
private const val ASCII_FIRST = 32
private const val ASCII_LAST = 126
private const val BYTE_MASK = 0xff

private class IndexLines(private val input: InputStream) {
    private val buffer = ByteArray(INDEX_LINE_BYTES)
    var bytes = 0L
        private set

    fun next(): String? {
        var length = 0
        while (true) {
            val value = input.read()
            if (value == -1) {
                require(length == 0) { "Incomplete capture index row" }
                return null
            }
            bytes = Math.addExact(bytes, 1)
            if (value == LF) return buffer.decodeToString(0, length, throwOnInvalidSequence = true)
            require(length < buffer.size - 1) { "Capture index row too large" }
            require(value in ASCII_FIRST..ASCII_LAST && value != '"'.code) {
                "Invalid capture index character"
            }
            buffer[length++] = value.toByte()
        }
    }
}

internal fun indexInteger(value: String): Long {
    require(value.isNotEmpty() && value.all { it in '0'..'9' }) { "Invalid capture index integer" }
    return requireNotNull(value.toLongOrNull())
}

internal fun indexNumber(value: String): Double? {
    if (value.isEmpty()) return null
    return requireNotNull(value.toDoubleOrNull()).also { require(it.isFinite()) }
}

internal class CandidateIndexRow(
    private val fields: List<String>,
    private val header: Map<String, Int>,
) {
    operator fun get(name: String): String = fields[header.getValue(name)]

    fun integer(name: String) = indexInteger(get(name))

    fun hasTransform(prefix: String): Boolean {
        val values =
            listOf("x", "y", "z", "qx", "qy", "qz", "qw").map { indexNumber(get(prefix + it)) }
        require(values.all { it == null } || values.all { it != null }) {
            "Partial capture transform"
        }
        return values.first() != null
    }
}

/** Verify exact line endings, headers, IDs, total bytes and SHA of the actual streamed index. */
internal fun readCandidateIndexRows(
    file: File,
    headerLine: String,
    expected: CandidateDigest,
    checkpoint: () -> Unit,
    consume: (CandidateIndexRow) -> Unit,
): Long {
    require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
    val digest = MessageDigest.getInstance("SHA-256")
    val expectedHeader = headerLine.removeSuffix("\n")
    val header = expectedHeader.split(',').withIndex().associate { it.value to it.index }
    var rows = 0L
    DigestInputStream(file.inputStream(), digest).buffered().use { input ->
        val lines = IndexLines(input)
        require(lines.next() == expectedHeader) { "Invalid capture index header" }
        while (true) {
            checkpoint()
            val fields = lines.next()?.split(',') ?: break
            require(fields.size == header.size) { "Wrong capture index row size" }
            val row = CandidateIndexRow(fields, header)
            require(row.integer("id") == rows) { "Non-contiguous capture index IDs" }
            consume(row)
            rows = Math.addExact(rows, 1)
        }
        require(lines.bytes == expected.bytes) { "Capture index changed during verification" }
    }
    val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
    require(hash == expected.sha256) { "Capture index changed during verification" }
    return rows
}
