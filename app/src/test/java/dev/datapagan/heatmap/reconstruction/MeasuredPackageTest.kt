package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.capture.CandidatePlanRead
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.candidateFixture
import dev.datapagan.heatmap.capture.fileDigest
import dev.datapagan.heatmap.capture.readCandidatePlan
import dev.datapagan.heatmap.capture.readFingerprintCheckedCandidate
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeasuredPackageTest {
    @get:Rule val folder = TemporaryFolder()

    private fun index(policy: ReplaySampling = ReplaySampling(.32, 20.0)): MeasuredReplayIndex {
        val (root, oldResult) = candidateFixture(folder)
        val source = readFingerprintCheckedCandidate(root, oldResult, 0).source
        return readMeasuredReplayIndex(
            root,
            source,
            CaptureDepthKind.RAW,
            ReplayBudget(20, 1_000_000),
            policy,
        )
    }

    private fun result(index: MeasuredReplayIndex) =
        MeasuredPackageResult(
            EngineResult(
                listOf(Wall(Pt(0f, 0f), Pt(2f, 0f)), Wall(Pt(0f, 1f), Pt(1f, 1f), door = true)),
                floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f),
                mapOf("pictures" to index.frameCount.toString(), "min_weight" to "1.4"),
            ),
            -2f,
            "test-v1",
        )

    @Test
    fun atomicMeasuredPackageMatchesReaderWithoutChangingSource() {
        val index = index()
        val out = folder.newFolder("out")
        val run = result(index)
        val published = publishMeasuredPackage(index, run, out) {}
        assertEquals(listOf(published), out.listFiles()!!.toList())
        val read =
            readCandidatePlan(index.root, published, 0) as CandidatePlanRead.FingerprintChecked
        assertEquals(index.source, read.manifest.source)
        assertEquals("partial", read.manifest.result.status)
        assertTrue(read.manifest.result.comparisonOnly)
        assertNotNull(read.manifest.result.coordinateFrame)
        assertEquals(1, read.plan.walls.size)
        assertEquals(1, read.plan.doors.size)
        val bytes = File(published, "surface.ply").readBytes()
        val header = bytes.decodeToString().substringBefore("end_header\n") + "end_header\n"
        assertTrue(header.contains("format binary_little_endian 1.0"))
        assertTrue(header.contains("element vertex 2"))
        val actual = FloatArray(6)
        ByteBuffer.wrap(bytes, header.encodeToByteArray().size, 24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asFloatBuffer()
            .get(actual)
        assertArrayEquals(run.result.surface, actual, 0f)
        index.verify {}
        // Same destination parent, but a second candidate never replaces a prior result.
        val next = publishMeasuredPackage(index, run, out) {}
        assertFalse(next == published)
        assertEquals(2, out.listFiles()!!.size)
    }

    @Test
    fun distanceOnlySelectionRecordsNoRotationThreshold() {
        val index = index(ReplaySampling(.32))
        val out = folder.newFolder("out")
        val published = publishMeasuredPackage(index, result(index), out) {}
        val manifest = readFingerprintCheckedCandidate(index.root, published, 0)
        assertEquals(
            JsonNull,
            manifest.result.settings.getValue("selection").jsonObject.getValue("rotation_deg"),
        )
    }

    @Test
    fun cancellationAndChangedSourceLeaveNoPublishedOrStagedArtifacts() {
        val index = index()
        val out = folder.newFolder("out")
        val run = result(index)
        assertThrows(InterruptedException::class.java) {
            publishMeasuredPackage(index, run, out) {
                if (out.listFiles()!!.isNotEmpty()) throw InterruptedException()
            }
        }
        assertTrue(out.listFiles()!!.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            publishMeasuredPackage(index, run, index.root) {}
        }
        File(index.root, "depth.bin").appendBytes(byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) {
            publishMeasuredPackage(index, run, out) {}
        }
        assertTrue(out.listFiles()!!.isEmpty())
    }

    @Test
    fun cancellationStorageFailureAndOutOfMemoryCleanStageAndAllowRetry() {
        val index = index()
        val out = folder.newFolder("out")
        val run = result(index)
        val previous = publishMeasuredPackage(index, run, out) {}
        val sourceBefore = snapshot(index.root)
        val previousBefore = snapshot(previous)
        assertTrue(
            readCandidatePlan(index.root, previous, 0) is CandidatePlanRead.FingerprintChecked
        )

        val failures =
            listOf(
                CancellationException("cancelled publication"),
                IOException("synthetic storage failure"),
                OutOfMemoryError("synthetic allocation failure"),
            )
        for (failure in failures) {
            val thrown =
                assertThrows(failure.javaClass) {
                    publishMeasuredPackage(index, run, out) {
                        val stage =
                            out.listFiles()!!.singleOrNull { it.name.startsWith(".pending-") }
                        if (stage != null && File(stage, "reconstruction.json").isFile)
                            throw failure
                    }
                }
            assertSame(failure, thrown)
            assertEquals(listOf(previous), out.listFiles()!!.toList())
            assertEquals(sourceBefore, snapshot(index.root))
            assertEquals(previousBefore, snapshot(previous))
            assertTrue(
                readCandidatePlan(index.root, previous, 0) is CandidatePlanRead.FingerprintChecked
            )
        }

        val retry = publishMeasuredPackage(index, run, out) {}
        assertFalse(retry == previous)
        assertEquals(setOf(previous, retry), out.listFiles()!!.toSet())
        assertEquals(sourceBefore, snapshot(index.root))
        assertEquals(previousBefore, snapshot(previous))
    }

    @Test
    fun malformedEngineOutputCannotPublish() {
        val index = index()
        val out = folder.newFolder("out")
        val run = result(index)
        val malformed =
            run.copy(
                result =
                    EngineResult(
                        run.result.walls,
                        floatArrayOf(Float.NaN, 1f, 2f),
                        run.result.settings,
                    )
            )
        assertThrows(IllegalArgumentException::class.java) {
            publishMeasuredPackage(index, malformed, out) {}
        }
        assertTrue(out.listFiles()!!.isEmpty())
    }

    private fun snapshot(root: File) =
        root.walkTopDown().filter(File::isFile).associate {
            it.relativeTo(root).invariantSeparatorsPath to fileDigest(it) {}
        }
}
