package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.capture.CandidateModel
import dev.datapagan.heatmap.capture.CandidatePlanRead
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.candidateFixture
import dev.datapagan.heatmap.capture.readCandidatePlan
import dev.datapagan.heatmap.capture.readFingerprintCheckedCandidate
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LearnedPackageTest {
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
    fun learnedPackageKeepsActualModelAndAssumptionProvenanceDistinct() {
        val index = index()
        val out = folder.newFolder("learned")
        val run = result(index)
        val models =
            listOf(
                CandidateModel("encoder", "a".repeat(64)),
                CandidateModel("decoder", "b".repeat(64)),
            )
        val provenance =
            LearnedPackageProvenance(
                index.root,
                index.source.copy(inputs = listOf("poses", "video")),
                index.metadata.basis,
                ReplaySampling(.20, 15.0),
                index.metadata.floorObservations,
                models,
                1,
                1,
                25,
                8,
                1,
                0,
            )
        val learned = LearnedPackageResult(run.result, run.floorY, run.engineVersion)
        val path = publishLearnedPackage(provenance, learned, out) {}
        val read = readCandidatePlan(index.root, path, 0) as CandidatePlanRead.FingerprintChecked
        assertEquals(listOf("poses", "video"), read.manifest.source.inputs)
        assertTrue(read.manifest.result.comparisonOnly)
        assertEquals("partial", read.manifest.result.status)
        assertEquals("recorded", read.manifest.result.poseBasis)
        assertEquals("android-learned-depth-tsdf", read.manifest.result.engine)
        assertTrue(
            read.manifest.artifacts.all { it.evidence == "learned_assisted" && it.models == models }
        )
        assertEquals(
            JsonPrimitive(1),
            read.manifest.result.settings["assumed_colour_matrix_frames"],
        )
        assertEquals(JsonPrimitive(0), read.manifest.result.settings["assumed_colour_range_frames"])
        val measured = publishMeasuredPackage(index, run, out) {}
        val other = readFingerprintCheckedCandidate(index.root, measured, 0)
        assertTrue(other.artifacts.all { it.evidence == "measured" && it.models.isEmpty() })
        refusesInvalidLearnedProvenance(provenance, learned, out)
        assertEquals(2, out.listFiles()!!.size)
        File(index.root, "video.bin").appendBytes(byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) {
            publishLearnedPackage(provenance, learned, out) {}
        }
        assertEquals(2, out.listFiles()!!.size)
    }

    private fun refusesInvalidLearnedProvenance(
        provenance: LearnedPackageProvenance,
        learned: LearnedPackageResult,
        out: File,
    ) {
        // Bad counts, absent/bad model fingerprints & capture changes cannot publish new output.
        for (invalid in
            listOf(
                provenance.copy(models = emptyList()),
                provenance.copy(models = listOf(CandidateModel("bad", "not-a-hash"))),
                provenance.copy(integratedFrames = 0),
                provenance.copy(assumedRangeFrames = 2),
                provenance.copy(groupSize = 8, overlap = 8),
                provenance.copy(
                    source = provenance.source.copy(inputs = listOf("poses", "raw_depth"))
                ),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                publishLearnedPackage(invalid, learned, out) {}
            }
        }
    }
}
