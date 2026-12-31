package dev.datapagan.heatmap.capture

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private class TestCandidateTree(root: File) : CandidateTree {
    override val rootId = "root:opaque"
    private val files = mutableMapOf<String, File>()
    private val children = mutableMapOf<String, List<CandidateDocument>>()
    private val opened = mutableMapOf<String, Int>()
    var list: (String, List<CandidateDocument>) -> List<CandidateDocument> = { _, docs -> docs }
    var read: (String, Int, ByteArray) -> ByteArray = { _, _, bytes -> bytes }

    init {
        add(rootId, root)
    }

    private fun add(id: String, directory: File) {
        children[id] =
            directory
                .listFiles()!!
                .sortedBy { it.name }
                .map { file ->
                    val childId = "opaque:" + files.size
                    files[childId] = file
                    if (file.isDirectory) add(childId, file)
                    CandidateDocument(childId, file.name, file.isDirectory)
                }
    }

    override fun children(parent: String, visit: (CandidateDocument) -> Unit) =
        list(parent, children.getValue(parent)).forEach(visit)

    override fun open(id: String): InputStream {
        val count = opened.getOrDefault(id, 0) + 1
        opened[id] = count
        val file = files.getValue(id)
        return ByteArrayInputStream(read(file.name, count, file.readBytes()))
    }
}

class CandidateTreeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun pythonGoldenCanBeReadFromNestedOpaqueDocumentsWithoutCopying() {
        val (source, root) = candidateFixture(folder)
        val manifest = File(root, "reconstruction.json")
        val nested = File(root, "plans")
        assertTrue(nested.mkdir())
        assertTrue(File(root, "plan.json").renameTo(File(nested, "plan.json")))
        manifest.writeText(manifest.readText().replace("plan.json", "plans/plan.json"))
        val result =
            readCandidateTreePlan(source, TestCandidateTree(root), 0)
                as CandidatePlanRead.FingerprintChecked
        assertEquals(1, result.plan.walls.size)
        assertTrue(result.plan.doors.isEmpty())
        assertEquals(CandidateSourceIndex.MATCHED_COMPLETE_INDEX, result.sourceIndex)
        assertEquals(
            "plans/plan.json",
            result.manifest.artifacts.single { it.kind == "wall_proposals" }.path,
        )
    }

    @Test
    fun recordingSelectedPreviewVerifiesDeclaredSegmentAgainstTheIndex() {
        val (source, root) = candidateFixture(folder)
        val valid =
            readCandidateTreePlan(source, TestCandidateTree(root), expectedSegment = null)
                as CandidatePlanRead.FingerprintChecked
        assertEquals(0L, valid.manifest.source.segment)
        val manifest = File(root, "reconstruction.json")
        manifest.writeText(manifest.readText().replace("\"segment\": 0", "\"segment\": 1"))
        assertSame(
            CandidatePlanRead.Invalid,
            readCandidateTreePlan(source, TestCandidateTree(root), expectedSegment = null),
        )
    }

    @Test
    fun rejectsOversizedOrDeepArtifactPathsBeforeTreeTraversal() {
        val (source, root) = candidateFixture(folder)
        val manifest = File(root, "reconstruction.json")
        val original = manifest.readText()
        for (path in listOf("a/".repeat(64) + "plan.json", "x".repeat(4097), "é".repeat(2049))) {
            assertFalse(safeCandidatePath(path))
            manifest.writeText(original.replace("plan.json", path))
            val tree = TestCandidateTree(root)
            var listings = 0
            tree.list = { _, docs ->
                listings++
                docs
            }
            assertSame(CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 0))
            assertEquals(1, listings)
        }
        assertFalse(safeCandidatePath("name\u001f.json"))
        assertFalse(safeCandidatePath("name\u0085.json"))
        assertTrue(safeCandidatePath("a/".repeat(63) + "plan.json"))
        assertTrue(safeCandidatePath("é".repeat(2048)))
    }

    @Test
    fun providerTimeoutAndUnexpectedErrorsBecomeInvalidPreviewButCancellationPropagates() {
        val (source, root) = candidateFixture(folder)
        val tree = TestCandidateTree(root)
        for (error in
            listOf(
                SocketTimeoutException(),
                NullPointerException(),
                UnsupportedOperationException(),
            )) {
            tree.list = { _, _ -> throw error }
            assertSame(
                CandidatePlanRead.Invalid,
                runBlocking {
                    previewCandidateRead { readCandidateTreePlan(source, tree, 0) }
                },
            )
        }
        tree.list = { _, _ -> throw CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) {
            runBlocking { previewCandidateRead { readCandidateTreePlan(source, tree, 0) } }
        }
    }

    @Test
    fun wrongSegmentOrChangedSourceCannotLoad() {
        val (source, root) = candidateFixture(folder)
        val tree = TestCandidateTree(root)
        assertSame(CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 1))
        File(source, "depth.bin").appendBytes(byteArrayOf(42))
        assertSame(CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 0))
    }

    @Test
    fun treeRejectsUnexpectedEscapingDuplicateAndAliasedDocuments() {
        val (source, root) = candidateFixture(folder)
        val tree = TestCandidateTree(root)
        for (extra in
            listOf(
                CandidateDocument("extra", "unlisted.bin", false),
                CandidateDocument("extra", "../plan.json", false),
                CandidateDocument("extra", "unused", true),
                CandidateDocument("extra", "plan.json", false),
                CandidateDocument(tree.rootId, "plan.json", false),
            )) {
            tree.list = { _, docs -> docs + extra }
            assertSame(
                extra.name,
                CandidatePlanRead.Invalid,
                readCandidateTreePlan(source, tree, 0),
            )
        }
    }

    @Test
    fun changedPlanOrManifestOnSecondReadCannotBePreviewed() {
        val (source, root) = candidateFixture(folder)
        for (name in listOf("plan.json", "reconstruction.json")) {
            val tree = TestCandidateTree(root)
            tree.read = { path, count, bytes ->
                if (path == name && count == 2) bytes + byteArrayOf(32) else bytes
            }
            assertSame(name, CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 0))
        }
    }

    @Test
    fun disappearingOrReplacedDocumentIsRejectedAfterFingerprinting() {
        val (source, root) = candidateFixture(folder)
        val tree = TestCandidateTree(root)
        var listings = 0
        tree.list = { _, docs ->
            listings++
            if (listings == 3)
                docs.map {
                    if (it.name == "plan.json") it.copy(id = "changed") else it
                }
            else docs
        }
        assertSame(CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 0))
    }

    @Test
    fun artifactBytesAreBoundedByDeclaredLengthAndCancellationPropagates() {
        val (source, root) = candidateFixture(folder)
        val tree = TestCandidateTree(root)
        tree.read = { path, _, bytes -> if (path == "plan.json") bytes + byteArrayOf(0) else bytes }
        assertSame(CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 0))
        val cancelled = TestCandidateTree(root)
        cancelled.read = { path, _, bytes ->
            if (path == "plan.json") throw InterruptedIOException("cancelled")
            bytes
        }
        assertThrows(InterruptedIOException::class.java) {
            readCandidateTreePlan(source, cancelled, 0)
        }
    }
}
