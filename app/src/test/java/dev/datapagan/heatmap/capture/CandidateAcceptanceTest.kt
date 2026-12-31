package dev.datapagan.heatmap.capture

import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.ReconstructionModel
import dev.datapagan.heatmap.Rejected
import dev.datapagan.heatmap.checkFloor
import dev.datapagan.heatmap.decodeFloor
import dev.datapagan.heatmap.parts
import dev.datapagan.heatmap.plan.withoutEstimates
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CandidateAcceptanceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun checked(): CandidatePlanRead.FingerprintChecked {
        val (source, root) = candidateFixture(folder)
        return readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
    }

    @Test
    fun copiesMetricWallsIntoNewFloorWithEmptySurvey() {
        val result = checked()
        val original = Floor("Home", "Ground")
        val floor = candidateFloor(result, listOf(original))
        checkFloor(floor)
        assertNotEquals(original.id, floor.id)
        assertNotEquals(original.surveys.single().id, floor.surveys.single().id)
        assertTrue(floor.surveys.single().samples.isEmpty())
        assertFalse(floor.image)
        val wall = floor.walls.single()
        assertTrue(wall.estimated)
        assertEquals(Pt(-.95f, -2f), wall.a)
        val next = candidateFloor(result, listOf(original, floor))
        assertNotEquals(floor.name, next.name)
        assertNotEquals(floor.id, next.id)
        assertEquals(floor.walls, next.walls)
        assertTrue(original.walls.isEmpty())
    }

    @Test
    fun partialPlanRetainsDoorOpeningAndEstimatedStatus() {
        val result = checked()
        fun span(low: Double, high: Double) =
            CandidateSpan(CandidateXZ(low, 0.0), CandidateXZ(high, 0.0))
        val partial =
            result.copy(
                manifest =
                    result.manifest.copy(result = result.manifest.result.copy(status = "partial")),
                plan = CandidatePlan(listOf(span(-2.0, 3.0)), listOf(span(0.0, 1.0)), null),
            )
        val floor = candidateFloor(partial, emptyList())
        assertTrue(floor.name.startsWith("Partial estimate"))
        assertTrue(floor.walls.all { it.estimated })
        assertTrue(floor.walls.withoutEstimates().isEmpty())
        assertEquals(3, floor.walls.size)
        assertEquals(Pt(0f, 0f), floor.walls.single { it.door }.a)
        assertFalse(floor.walls.any { it.blocks(Pt(.5f, -1f), Pt(.5f, 1f)) })
        assertTrue(floor.walls.any { it.blocks(Pt(-1f, -1f), Pt(-1f, 1f)) })
    }

    @Test
    fun retainsFullLearnedEvidenceInsteadOfConfirmingTheWalls() {
        val result = checked()
        val model = CandidateModel("test-depth", "ab".repeat(32))
        val learned =
            result.copy(
                manifest =
                    result.manifest.copy(
                        artifacts =
                            result.manifest.artifacts.map { artifact ->
                                if (artifact.kind == "wall_proposals")
                                    artifact.copy(
                                        evidence = "learned_assisted",
                                        models = listOf(model),
                                    )
                                else artifact
                            }
                    )
            )
        val origin = candidateFloor(learned, emptyList()).reconstructionOrigin!!
        assertEquals("learned_assisted", origin.evidence)
        assertEquals(listOf(ReconstructionModel(model.name, model.weightsSha256)), origin.models)
        assertEquals(
            learned.manifest.artifacts.single { it.kind == "wall_proposals" }.digest.sha256,
            origin.artifactSha256,
        )
        assertEquals(learned.manifest.source.segment, origin.segment)
    }

    @Test
    fun historicalFloorJsonAndInvalidProvenance() {
        val old = Floor("Home", "Ground")
        assertFalse("reconstructionOrigin" in Json.encodeToString(old))
        assertEquals(old, decodeFloor(old.parts()))
        val floor = candidateFloor(checked(), emptyList())
        val malformed =
            floor.copy(
                reconstructionOrigin =
                    floor.reconstructionOrigin!!.copy(artifactSha256 = "not-a-hash")
            )
        assertThrows(Rejected::class.java) { checkFloor(malformed) }
        assertThrows(IllegalArgumentException::class.java) { decodeFloor(malformed.parts()) }
    }

    @Test
    fun refusesRecoveredIncompleteAndNonWallCandidates() {
        val result = checked()
        val invalid =
            listOf(
                result.copy(sourceIndex = CandidateSourceIndex.RECOVERED_UNVERIFIED),
                result.copy(
                    manifest =
                        result.manifest.copy(
                            source = result.manifest.source.copy(captureComplete = false)
                        )
                ),
                result.copy(plan = result.plan.copy(walls = emptyList())),
                result.copy(
                    plan =
                        result.plan.copy(
                            walls =
                                listOf(CandidateSpan(CandidateXZ(0.0, 0.0), CandidateXZ(0.0, 0.0)))
                        )
                ),
            )
        invalid.forEach { value ->
            assertThrows(IllegalArgumentException::class.java) {
                candidateFloor(value, emptyList())
            }
        }
    }
}
