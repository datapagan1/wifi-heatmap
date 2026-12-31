package dev.datapagan.heatmap.capture

import java.io.ByteArrayInputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CoverageRowsTest {
    private val shape = CoverageShape(2, 2, 2)

    private fun spec(data: ByteArray, rows: Int, pictures: Long = 2) =
        CoverageRowsSpec(
            shape,
            pictures,
            rows,
            CandidateDigest(data.size.toLong(), candidateDocumentHash(data)),
        )

    @Test
    fun statesAndBandUseTheSameLinearIndicesAsHost() {
        val data = "0,1,1\n3,0,2\n4,1,0\n".encodeToByteArray()
        val actual = readCoverageRows(ByteArrayInputStream(data), spec(data, 3), 0)
        assertEquals(CoverageCellCounts(1, 1, 1, 5), actual.all)
        assertEquals(CoverageCellCounts(1, 0, 1, 2), actual.band)
        val empty = byteArrayOf()
        assertEquals(
            CoverageCellCounts(0, 0, 0, 8),
            readCoverageRows(ByteArrayInputStream(empty), spec(empty, 0), 0).all,
        )
    }

    @Test
    fun malformedRowsCannotPassEvenWithMatchingDigest() {
        val bad =
            listOf(
                "00,1,0\n",
                "-1,1,0\n",
                "0,1,0\r\n",
                "0,1,0",
                "0,0,0\n",
                "8,1,0\n",
                "0,3,0\n",
                "1,1,0\n0,1,0\n",
                "0,1,0\n0,1,0\n",
                "0,9223372036854775808,0\n",
                "0,1,0\n\n",
            )
        for (row in bad) {
            val data = row.encodeToByteArray()
            assertThrows(row, IllegalArgumentException::class.java) {
                readCoverageRows(
                    ByteArrayInputStream(data),
                    spec(data, row.count { it == '\n' }),
                    0,
                )
            }
        }
    }

    @Test
    fun byteLengthCountHashAndCancellationAreChecked() {
        val data = "0,1,0\n1,0,1\n".encodeToByteArray()
        val exact = spec(data, 2)
        for (bad in
            listOf(
                exact.copy(count = 1),
                exact.copy(digest = exact.digest.copy(bytes = exact.digest.bytes - 1)),
                exact.copy(digest = exact.digest.copy(bytes = exact.digest.bytes + 1)),
                exact.copy(digest = exact.digest.copy(sha256 = "0".repeat(64))),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                readCoverageRows(ByteArrayInputStream(data), bad, 0)
            }
        }
        var called = 0
        assertThrows(CancellationException::class.java) {
            readCoverageRows(ByteArrayInputStream(data), exact, 0) {
                if (++called == 2) throw CancellationException()
            }
        }
    }

    @Test
    fun tallSparseGridAndLongCountsAreBoundedWithoutAllocatingGrid() {
        val data = "1999999,9223372036854775807,0\n".encodeToByteArray()
        val spec =
            CoverageRowsSpec(
                CoverageShape(1, 2_000_000, 1),
                Long.MAX_VALUE,
                1,
                CandidateDigest(data.size.toLong(), candidateDocumentHash(data)),
            )
        val result = readCoverageRows(ByteArrayInputStream(data), spec, 1_999_999)
        assertEquals(CoverageCellCounts(1, 0, 0, 1_999_999), result.all)
        assertEquals(CoverageCellCounts(1, 0, 0, 0), result.band)
        assertThrows(IllegalArgumentException::class.java) {
            CoverageShape(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
        }
    }
}
