package dev.datapagan.heatmap.capture

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CandidateSourceIndexTest {
    @get:Rule val folder = TemporaryFolder()

    private fun editSourceManifest(root: File, edit: (MutableMap<String, JsonElement>) -> Unit) {
        val file = File(root, "reconstruction.json")
        val manifest = Json.parseToJsonElement(file.readText()).jsonObject.toMutableMap()
        val source = manifest.getValue("source").jsonObject.toMutableMap()
        edit(source)
        manifest["source"] = JsonObject(source)
        file.writeText(JsonObject(manifest).toString())
    }

    private fun rehash(sourceDir: File, root: File, name: String) {
        val file = File(sourceDir, name)
        val hash =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
        editSourceManifest(root) { source ->
            val files = source.getValue("files").jsonObject.toMutableMap()
            files[name] =
                JsonObject(
                    mapOf("bytes" to JsonPrimitive(file.length()), "sha256" to JsonPrimitive(hash))
                )
            source["files"] = JsonObject(files)
        }
    }

    @Test
    fun completeNativeIndicesMatchGoldenCandidate() {
        val (source, root) = candidateFixture(folder)
        val manifest = readFingerprintCheckedCandidate(source, root, 0)
        assertEquals(
            CandidateSourceIndex.MATCHED_COMPLETE_INDEX,
            validateCandidateSourceIndex(source, manifest.source),
        )
        assertEquals(2L, manifest.source.observations["poses"])
        assertEquals(1L, manifest.source.observations["raw_depth"])
        assertEquals(0L, manifest.source.observations["smoothed_depth"])
        assertEquals(1L, manifest.source.observations["video"])
        assertEquals(1L, manifest.source.observations["feature_points"])
        assertEquals(1L, manifest.source.observations["planes"])
        assertThrows(CancellationException::class.java) {
            validateCandidateSourceIndex(source, manifest.source) { throw CancellationException() }
        }
    }

    @Test
    fun validFingerprintsCannotForgeAnySelectedObservationCount() {
        for (stream in
            listOf("poses", "raw_depth", "smoothed_depth", "video", "feature_points", "planes")) {
            val (source, root) = candidateFixture(folder)
            editSourceManifest(root) { meta ->
                val counts = meta.getValue("segment_observations").jsonObject.toMutableMap()
                counts[stream] = JsonPrimitive(7)
                meta["segment_observations"] = JsonObject(counts)
            }
            readFingerprintCheckedCandidate(source, root, 0)
            assertSame(stream, CandidatePlanRead.Invalid, readCandidatePlan(source, root, 0))
        }
    }

    @Test
    fun claimedSegmentMustActuallyHaveTrackedAnchoredObservations() {
        val (source, root) = candidateFixture(folder)
        editSourceManifest(root) { it["segment"] = JsonPrimitive(1) }
        readFingerprintCheckedCandidate(source, root, 1)
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(source, root, 1))
    }

    @Test
    fun anchorLossAndMalformedIndexAreRefusedEvenWhenRehashed() {
        val (source, root) = candidateFixture(folder)
        val poses = File(source, "poses.csv")
        val rows = poses.readLines().toMutableList()
        val fields = rows[2].split(',').toMutableList()
        for (index in 12..18) fields[index] = ""
        rows[2] = fields.joinToString(",")
        poses.writeText(rows.joinToString("\n", postfix = "\n"))
        rehash(source, root, "poses.csv")
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(source, root, 0))
        val (other, second) = candidateFixture(folder)
        val depth = File(other, "depth.csv")
        depth.writeText(depth.readText().replaceFirst("\n0,", "\n2,"))
        rehash(other, second, "depth.csv")
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(other, second, 0))
        val (third, thirdRoot) = candidateFixture(folder)
        val planes = File(third, "planes.csv")
        planes.appendText("0".repeat(4097) + "\n")
        rehash(third, thirdRoot, "planes.csv")
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(third, thirdRoot, 0))
    }

    @Test
    fun forgedCompletionAndInactiveSourceAreRefused() {
        val (source, root) = candidateFixture(folder)
        val marker = File(source, "complete.json")
        val data = Json.parseToJsonElement(marker.readText()).jsonObject.toMutableMap()
        data["pose_count"] = JsonPrimitive(3)
        marker.writeText(JsonObject(data).toString())
        rehash(source, root, "complete.json")
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(source, root, 0))
        val (other, second) = candidateFixture(folder)
        val manifest = File(other, "manifest.json")
        val meta = Json.parseToJsonElement(manifest.readText()).jsonObject.toMutableMap()
        val streams = meta.getValue("streams").jsonObject.toMutableMap()
        streams["raw_depth"] = JsonPrimitive("DISABLED")
        meta["streams"] = JsonObject(streams)
        manifest.writeText(JsonObject(meta).toString())
        rehash(other, second, "manifest.json")
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(other, second, 0))
    }

    @Test
    fun recoveredSourceExplicitlyRemainsUnverified() {
        val (source, root) = candidateFixture(folder)
        File(source, "complete.json").delete()
        editSourceManifest(root) { meta ->
            meta["capture_complete"] = JsonPrimitive(false)
            val files = meta.getValue("files").jsonObject.toMutableMap()
            files.remove("complete.json")
            meta["files"] = JsonObject(files)
        }
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        assertEquals(CandidateSourceIndex.RECOVERED_UNVERIFIED, checked.sourceIndex)
    }
}
