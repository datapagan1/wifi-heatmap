package dev.datapagan.heatmap.capture

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class CoverageFixtureTree(
    var header: ByteArray,
    var rows: ByteArray,
) : CandidateTree {
    override val rootId = "opaque:root"
    private val headerDocument = CandidateDocument("opaque:h", COVERAGE_HEADER, false)
    private val rowDocument = CandidateDocument("opaque:r", COVERAGE_ROWS, false)
    var documents = listOf(headerDocument, rowDocument)
    var headerReads = 0
    var transform: (String, Int, ByteArray) -> ByteArray = { _, _, bytes -> bytes }

    override fun children(parent: String, visit: (CandidateDocument) -> Unit) {
        require(parent == rootId)
        documents.forEach(visit)
    }

    override fun open(id: String): InputStream {
        val bytes =
            when (id) {
                headerDocument.id -> transform(id, ++headerReads, header)
                rowDocument.id -> transform(id, 1, rows)
                else -> error("Unknown opaque ID")
            }
        return ByteArrayInputStream(bytes)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoveragePackageTest {
    @get:Rule val folder = TemporaryFolder()

    private fun resource(name: String) =
        requireNotNull(javaClass.getResourceAsStream("/coverage-v2/$name")).use { it.readBytes() }

    private fun tree() = CoverageFixtureTree(resource(COVERAGE_HEADER), resource(COVERAGE_ROWS))

    @Test
    fun hostGoldenPackageMatchesExactSourceAndBandCounts() {
        val (source, _) = candidateFixture(folder)
        val tree = tree()
        val read = readCoveragePackage(source, tree, null, 4)
        assertEquals(CandidateSourceIndex.MATCHED_COMPLETE_INDEX, read.sourceIndex)
        assertEquals(CoverageCellCounts(8, 212, 72, 1756), read.counts.all)
        assertEquals(CoverageCellCounts(0, 36, 16, 204), read.counts.band)
        assertEquals(listOf(0.0, 0.5), read.metadata.grid.height(4))
        assertEquals(128, read.metadata.minConfidence)
        assertEquals(0.15, read.metadata.marginMetres, 0.0)
        assertEquals(
            "422611e35c5fdbff784ef300611b7b98f5c7c7364ebd84dd7770cc55db69ad03",
            read.metadata.rows.digest.sha256,
        )
        assertEquals(2, tree.headerReads)
    }

    @Test
    fun rejectsWrongTypesSourceKindCoordinatesAndDuplicateFields() {
        val text = resource(COVERAGE_HEADER).decodeToString()
        val bad =
            listOf(
                text.replace("\"schema_version\":2", "\"schema_version\":2.0"),
                text.replace("\"pictures\":1", "\"pictures\":true"),
                text.replace("\"source_kind\":\"RAW\"", "\"source_kind\":\"SMOOTHED\""),
                text.replace("\"count_basis\":\"pictures\"", "\"count_basis\":\"rays\""),
                text.replace("\"shape_xyz\":[16,8,16]", "\"shape_xyz\":[2147483647,8,16]"),
                text.replace(
                    "\"spacing_xyz_m\":[0.25,0.5,0.25]",
                    "\"spacing_xyz_m\":[0.25,0.5,0.5]",
                ),
                text.replace("\"min_raw_confidence\":128", "\"min_raw_confidence\":256"),
                text.replace("\"endpoint_axial_margin_m\":0.15", "\"endpoint_axial_margin_m\":0"),
                text.replace("\"selected\":1", "\"selected\":true"),
                text.replace("\"raw_depth\":1", "\"raw_depth\":true"),
                "{\"schema_version\":2," + text.drop(1),
                "{\"schema_\\u0076ersion\":2," + text.drop(1),
            )
        for (mutated in bad) {
            require(mutated != text)
            assertThrows(Exception::class.java) { parseCoveragePackageMetadata(mutated) }
        }
    }

    @Test
    fun providerFailureInPreviewDoesNotSwallowCancellation() {
        assertNull(runBlocking { previewCoverageRead { throw NullPointerException("provider") } })
        assertThrows(CancellationException::class.java) {
            runBlocking { previewCoverageRead { throw CancellationException("cancelled") } }
        }
    }

    @Test
    fun sourceAndProviderMutationsAreRejected() {
        val (source, _) = candidateFixture(folder)
        val tree = tree()
        assertThrows(IllegalArgumentException::class.java) {
            readCoveragePackage(source, tree, 1, 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readCoveragePackage(source, tree(), 0, 8)
        }
        val tampered = tree()
        tampered.rows[0] = '9'.code.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            readCoveragePackage(source, tampered, 0, 4)
        }
        val changed = tree()
        changed.transform = { id, read, bytes ->
            if (id == "opaque:h" && read == 2) bytes + byteArrayOf(32) else bytes
        }
        assertThrows(IllegalArgumentException::class.java) {
            readCoveragePackage(source, changed, 0, 4)
        }
        val changedSource = tree()
        changedSource.transform = { id, _, bytes ->
            if (id == "opaque:r") File(source, "depth.bin").appendBytes(byteArrayOf(42))
            bytes
        }
        assertThrows(IllegalArgumentException::class.java) {
            readCoveragePackage(source, changedSource, 0, 4)
        }
    }

    @Test
    fun treeCannotAliasOrHideExtraDocuments() {
        val (source, _) = candidateFixture(folder)
        val tree = tree()
        for (extra in
            listOf(
                CandidateDocument("opaque:x", "extra", false),
                CandidateDocument("opaque:h", "extra", false),
                CandidateDocument("opaque:root", COVERAGE_ROWS, false),
            )) {
            tree.documents =
                listOf(
                    CandidateDocument("opaque:h", COVERAGE_HEADER, false),
                    CandidateDocument("opaque:r", COVERAGE_ROWS, false),
                    extra,
                )
            assertThrows(IllegalArgumentException::class.java) {
                readCoveragePackage(source, tree, 0, 4)
            }
        }
    }

    @Test
    fun recoveredCaptureCannotBeClaimedAsCompleteIndex() {
        val (source, _) = candidateFixture(folder)
        val tree = tree()
        val data = tree.header.decodeToString()
        val metadata = parseCoveragePackageMetadata(data)
        val complete = metadata.source.files.getValue("complete.json")
        val removed =
            "\"complete.json\":{\"bytes\":${complete.bytes},\"sha256\":\"${complete.sha256}\"},"
        require(removed in data)
        tree.header =
            data
                .replace(removed, "")
                .replace("\"capture_complete\":true", "\"capture_complete\":false")
                .encodeToByteArray()
        require(File(source, "complete.json").delete())
        val result = readCoveragePackage(source, tree, 0, 4)
        assertEquals(CandidateSourceIndex.RECOVERED_UNVERIFIED, result.sourceIndex)
    }
}
