package dev.datapagan.heatmap.capture

import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

internal const val COVERAGE_MAX_CELLS = 2_000_000
private const val MAX_ROW_BYTES = 60
private const val BYTE_MASK = 255
private const val DECIMAL_BASE = 10
private const val OBSERVED_STATES = 3

internal data class CoverageShape(val nx: Int, val ny: Int, val nz: Int) {
    init {
        require(nx > 0 && ny > 0 && nz > 0 && nx <= COVERAGE_MAX_CELLS / ny / nz)
    }

    val capacity: Int
        get() = nx * ny * nz
}

internal data class CoverageRowsSpec(
    val shape: CoverageShape,
    val pictures: Long,
    val count: Int,
    val digest: CandidateDigest,
) {
    init {
        require(pictures > 0 && count in 0..shape.capacity)
        require(digest.bytes in 0..count.toLong() * MAX_ROW_BYTES)
        digest.sha256.candidateHash()
    }
}

internal data class CoverageCellCounts(
    val surface: Int,
    val free: Int,
    val conflicting: Int,
    val unknown: Int,
)

internal data class CoverageRowCounts(val all: CoverageCellCounts, val band: CoverageCellCounts)

private fun IntArray.counts(capacity: Int) =
    CoverageCellCounts(this[0], this[1], this[2], capacity - sum())

private class CoverageRowReader(private val input: InputStream, private val declaredBytes: Long) {
    var bytes = 0L
        private set

    fun next(): Int {
        val value = input.read()
        if (value >= 0) {
            require(bytes < declaredBytes) { "Unexpected trailing bytes" }
            bytes++
        }
        return value
    }

    fun number(first: Int, separator: Int): Long {
        require(first in '0'.code..'9'.code)
        var value = (first - '0'.code).toLong()
        var c = next()
        while (c in '0'.code..'9'.code) {
            val digit = c - '0'.code
            require(first != '0'.code && value <= (Long.MAX_VALUE - digit) / DECIMAL_BASE)
            value = value * DECIMAL_BASE + digit
            c = next()
        }
        require(c == separator)
        return value
    }
}

/** Parse the exact hashed ASCII bytes with bounded buffering and two state counters. */
internal fun readCoverageRows(
    input: InputStream,
    spec: CoverageRowsSpec,
    band: Int,
    checkpoint: () -> Unit = {},
): CoverageRowCounts {
    require(band in 0 until spec.shape.ny)
    val digest = MessageDigest.getInstance("SHA-256")
    val stream = CoverageRowReader(DigestInputStream(input.buffered(), digest), spec.digest.bytes)
    var previous = -1L
    var rows = 0
    val all = IntArray(OBSERVED_STATES)
    val selected = IntArray(OBSERVED_STATES)
    while (true) {
        checkpoint()
        val first = stream.next()
        if (first < 0) break
        val index = stream.number(first, ','.code)
        val surface = stream.number(stream.next(), ','.code)
        val free = stream.number(stream.next(), '\n'.code)
        require(index > previous && index < spec.shape.capacity)
        require(surface <= spec.pictures && free <= spec.pictures && (surface > 0 || free > 0))
        require(rows < spec.count)
        rows++
        previous = index
        val state = if (surface > 0 && free > 0) 2 else if (surface > 0) 0 else 1
        all[state]++
        if (index / spec.shape.nz % spec.shape.ny == band.toLong()) selected[state]++
    }
    require(rows == spec.count && stream.bytes == spec.digest.bytes)
    val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
    require(hash == spec.digest.sha256)
    return CoverageRowCounts(
        all.counts(spec.shape.capacity),
        selected.counts(spec.shape.nx * spec.shape.nz),
    )
}
