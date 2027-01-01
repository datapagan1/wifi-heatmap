package dev.datapagan.heatmap.capture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CandidateManifestTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun pythonCandidateFingerprintsMatch() {
        val (source, result) = candidateFixture(folder)
        val manifest = readFingerprintCheckedCandidate(source, result, 0)
        assertEquals("complete", manifest.result.status)
        assertEquals("recorded", manifest.result.poseBasis)
        assertEquals(listOf("poses", "raw_depth"), manifest.source.inputs)
        assertEquals(2, manifest.artifacts.size)
        assertTrue(manifest.artifacts.any { it.role == "derived_plan_candidate" })
        assertTrue(manifest.source.captureComplete)
    }

    @Test
    fun levelledV2ManifestRequiresExplicitSourceMatchingProperFrame() {
        val (source, result) = candidateFixture(folder)
        val file = File(result, "reconstruction.json")
        val v1 = file.readText()
        assertNull(parseCandidateManifest(v1).result.coordinateFrame)
        val frame =
            """"coordinate_frame": {
            "name": "gravity_aligned_anchor_relative_metres",
            "origin": "observed_anchor_origin",
            "level_from_anchor": [1,0,0,0,1,0,0,0,1],
            "max_up_deviation_deg": 0
        },"""
        val v2 =
            v1.replaceFirst("\"schema_version\": 1", "\"schema_version\": 2")
                .replaceFirst("\"result\": {", "\"result\": { $frame")
        file.writeText(v2)
        assertTrue(
            readFingerprintCheckedCandidate(source, result, 0).result.coordinateFrame!!.valid()
        )
        // A proper but arbitrary 90-degree yaw may not impersonate the specified shortest rotation.
        file.writeText(v2.replace("[1,0,0,0,1,0,0,0,1]", "[0,0,1,0,1,0,-1,0,0]"))
        assertThrows(IllegalArgumentException::class.java) {
            readFingerprintCheckedCandidate(source, result, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(v2.replace("[1,0,0,0,1,0,0,0,1]", "[-1,0,0,0,1,0,0,0,1]"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(
                v2.replace("\"max_up_deviation_deg\": 0", "\"max_up_deviation_deg\": 1.1")
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(
                v2.replaceFirst("\"schema_version\": 2", "\"schema_version\": 1")
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(
                v1.replaceFirst("\"schema_version\": 1", "\"schema_version\": 2")
            )
        }
    }

    @Test
    fun wrongSegmentAndChangedSourceFail() {
        val (source, result) = candidateFixture(folder)
        assertThrows(IllegalArgumentException::class.java) {
            readFingerprintCheckedCandidate(source, result, 1)
        }
        File(source, "depth.bin").appendBytes(byteArrayOf(0))
        assertThrows(IllegalArgumentException::class.java) {
            readFingerprintCheckedCandidate(source, result, 0)
        }
    }

    @Test
    fun changedArtifactOrUndeclaredFileFail() {
        val (source, result) = candidateFixture(folder)
        File(result, "plan.json").appendText(" ")
        assertThrows(IllegalArgumentException::class.java) {
            readFingerprintCheckedCandidate(source, result, 0)
        }
        File(result, "undeclared.png").writeText("extra")
        assertThrows(IllegalArgumentException::class.java) {
            readFingerprintCheckedCandidate(source, result, 0)
        }
    }

    @Test
    fun sourceAndArtifactNamesCannotEscapeOrChangeRole() {
        val (_, result) = candidateFixture(folder)
        val json = File(result, "reconstruction.json").readText()
        for (path in listOf("../capture/depth.bin", "/absolute", "a//b", "a/./b", "a\\b")) {
            assertFalse(safeCandidatePath(path))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(json.replace("plan.json", "../capture/depth.bin"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(json.replace("derived_plan_candidate", "appearance_only"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseCandidateManifest(
                json.replace("\"candidate_only\": true", "\"candidate_only\": false")
            )
        }
    }

    @Test
    fun cancellationPropagatesWithoutChangingContent() {
        val (source, result) = candidateFixture(folder)
        val before = File(result, "reconstruction.json").readBytes()
        assertThrows(InterruptedException::class.java) {
            readFingerprintCheckedCandidate(source, result, 0) { throw InterruptedException() }
        }
        assertTrue(before.contentEquals(File(result, "reconstruction.json").readBytes()))
    }
}
