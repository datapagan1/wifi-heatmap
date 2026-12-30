package dev.datapagan.heatmap.capture

import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CandidatePlanTest {
    @get:Rule val folder = TemporaryFolder()

    private val oneWall = """ "walls_xz_m": [[[0,0],[2,0]]], "doors_xz_m":[] """

    private val coverage =
        """
        "coverage": {
          "schema_version":1,
          "floor_y_m":0,
          "height_edges_m":[0,1,2],
          "observation_basis":"recorded_depth",
          "count_basis":"cells",
          "wall_spans":[
            {"wall_index":0,"start_fraction":0,"end_fraction":0.5,
             "bands":[{"surface_count":2,"free_space_count":0},
                      {"surface_count":0,"free_space_count":0}]},
            {"wall_index":0,"start_fraction":0.5,"end_fraction":1,
             "bands":[{"surface_count":0,"free_space_count":4},
                      {"surface_count":1,"free_space_count":2}]}
          ]
        }
        """
            .trimIndent()

    private fun rewritePlan(root: File, json: String) {
        val plan = File(root, "plan.json")
        plan.writeText(json)
        val hash =
            MessageDigest.getInstance("SHA-256").digest(plan.readBytes()).joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
        val manifest = File(root, "reconstruction.json")
        val data = Json.parseToJsonElement(manifest.readText()).jsonObject.toMutableMap()
        data["artifacts"] =
            JsonArray(
                data.getValue("artifacts").jsonArray.map { element ->
                    val artifact = element.jsonObject
                    if (artifact.getValue("kind").jsonPrimitive.content != "wall_proposals")
                        artifact
                    else
                        JsonObject(
                            artifact.toMutableMap().apply {
                                put("bytes", JsonPrimitive(plan.length()))
                                put("sha256", JsonPrimitive(hash))
                            }
                        )
                }
            )
        manifest.writeText(JsonObject(data).toString())
    }

    @Test
    fun pythonCandidateLoadsWithoutInventingCoverageOrDoors() {
        val (source, root) = candidateFixture(folder)
        val original = File(root, "plan.json").readBytes()
        val result = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        assertEquals(1, result.plan.walls.size)
        assertTrue(result.plan.doors.isEmpty())
        assertNull(result.plan.coverage)
        assertEquals(-.95, result.plan.walls.single().from.x, .00001)
        assertEquals(-2.0, result.plan.walls.single().from.z, .00001)
        assertTrue(original.contentEquals(File(root, "plan.json").readBytes()))
        assertEquals("recorded", result.manifest.result.poseBasis)
        assertEquals(CandidateSourceIndex.MATCHED_COMPLETE_INDEX, result.sourceIndex)
    }

    @Test
    fun validFingerprintDoesNotMakeInvalidPlanGeometryValid() {
        val (source, root) = candidateFixture(folder)
        val malformed =
            listOf(
                """{"walls_xz_m":[[[0,0],[0,0]]],"doors_xz_m":[]}""",
                """{"walls_xz_m":[[[0,0],[2,0]],[[2,0],[0,0]]],"doors_xz_m":[]}""",
                """{"walls_xz_m":[[[0,0],[1e999,0]]],"doors_xz_m":[]}""",
                """{"walls_xz_m":[[[0,0],["2",0]]],"doors_xz_m":[]}""",
                """{"walls_xz_m":[[[0,0],[2,0,1]]],"doors_xz_m":[]}""",
                """{"walls_xz_m":[]}""",
                """{"walls_xz_m":[[[0,0],[2,0]]],"doors_xz_m":null}""",
            )
        for (plan in malformed) {
            rewritePlan(root, plan)
            assertSame(plan, CandidatePlanRead.Invalid, readCandidatePlan(source, root, 0))
        }
    }

    @Test
    fun surfaceFreeSpaceConflictAndUnknownRemainDistinct() {
        val (source, root) = candidateFixture(folder)
        rewritePlan(root, "{$oneWall,$coverage}")
        val result = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        val parsed = requireNotNull(result.plan.coverage)
        assertEquals(listOf(0.0, 1.0, 2.0), parsed.heightEdges)
        assertEquals("recorded_depth", parsed.observationBasis)
        assertEquals("cells", parsed.countBasis)
        assertEquals(
            listOf(
                CandidateCoverageState.SURFACE_EVIDENCE,
                CandidateCoverageState.UNKNOWN,
                CandidateCoverageState.FREE_SPACE_EVIDENCE,
                CandidateCoverageState.CONFLICTING,
            ),
            parsed.spans.flatMap { span -> span.bands.map { it.state } },
        )
        assertEquals(1, result.plan.walls.size)
        assertTrue(result.plan.doors.isEmpty())
        // One picture reports a band once even if it includes many correlated depth rays.
        rewritePlan(root, "{$oneWall,${coverage.replace("\"cells\"", "\"pictures\"")}}")
        val pictures = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        assertEquals("pictures", pictures.plan.coverage?.countBasis)
    }

    @Test
    fun coverageCannotInventAnotherWallOrOverlappingClaims() {
        val (source, root) = candidateFixture(folder)
        val malformed =
            listOf(
                coverage.replace("\"wall_index\":0", "\"wall_index\":1"),
                coverage.replace("\"start_fraction\":0.5", "\"start_fraction\":0.4"),
                coverage.replace("[0,1,2]", "[0,2,1]"),
                coverage.replace("[0,1,2]", "[0,1]"),
                coverage.replace("\"surface_count\":2", "\"surface_count\":-1"),
                coverage.replace(
                    "\"observation_basis\":\"recorded_depth\"",
                    "\"observation_basis\":\"unknown\"",
                ),
            )
        for (bad in malformed) {
            rewritePlan(root, "{$oneWall,$bad}")
            assertSame(bad, CandidatePlanRead.Invalid, readCandidatePlan(source, root, 0))
        }
    }

    @Test
    fun appearanceAndSurfaceWithoutPlanAreNotConvertedToWalls() {
        val (source, root) = candidateFixture(folder)
        val file = File(root, "reconstruction.json")
        val data = Json.parseToJsonElement(file.readText()).jsonObject.toMutableMap()
        data["artifacts"] =
            JsonArray(
                data.getValue("artifacts").jsonArray.filter {
                    it.jsonObject.getValue("kind").jsonPrimitive.content != "wall_proposals"
                }
            )
        File(root, "plan.json").delete()
        file.writeText(JsonObject(data).toString())
        assertSame(CandidatePlanRead.NoMetricPlan, readCandidatePlan(source, root, 0))
        val surfaces = data.getValue("artifacts").jsonArray
        data["artifacts"] =
            JsonArray(
                surfaces.map {
                    JsonObject(
                        it.jsonObject.toMutableMap().apply {
                            put("kind", JsonPrimitive("gaussian_splat"))
                            put("role", JsonPrimitive("appearance_only"))
                        }
                    )
                }
            )
        file.writeText(JsonObject(data).toString())
        assertSame(CandidatePlanRead.NoMetricPlan, readCandidatePlan(source, root, 0))
    }

    @Test
    fun failedPackageCheckHasOneOutcomeButCancellationPropagates() {
        val (source, root) = candidateFixture(folder)
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(source, root, 1))
        assertThrows(CancellationException::class.java) {
            readCandidatePlan(source, root, 0) { throw CancellationException() }
        }
        assertThrows(InterruptedException::class.java) {
            readCandidatePlan(source, root, 0) { throw InterruptedException() }
        }
        File(root, "plan.json").appendText(" ")
        assertSame(CandidatePlanRead.Invalid, readCandidatePlan(source, root, 0))
    }

    @Test
    fun interruptedIoIsNotAnInvalidPackage() {
        val (source, root) = candidateFixture(folder)
        assertThrows(InterruptedIOException::class.java) {
            readCandidatePlan(source, root, 0) { throw InterruptedIOException() }
        }
    }
}
