package dev.datapagan.heatmap.capture

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComparisonPreviewDetailsTest {
    private fun result(engine: String, settings: String) =
        CandidateResult(
            engine,
            "test",
            Json.parseToJsonElement(settings).jsonObject,
            "partial",
            "recorded",
        )

    private val measured =
        CandidateArtifact(
            "wall_proposals",
            "plan.json",
            "derived_plan_candidate",
            "measured",
            emptyList(),
            CandidateDigest(0, "0".repeat(64)),
        )
    private val learned =
        measured.copy(
            evidence = "learned_assisted",
            models = listOf(CandidateModel("head", "1".repeat(64))),
        )

    @Test
    fun measuredRuleAndFrameCountDistinguishPriorComparisons() {
        val fixed =
            result(
                "android-measured-tsdf",
                """
{"experimental_unvalidated_geometry":true,
"engine_settings":{"min_weight_rule":"fixed",
"min_weight":"0.7"},
"selected_frames":9}
""",
            )
        assertEquals(
            listOf("Reported wall weighting: Fixed weight (0.70)", "Selected depth images: 9"),
            comparisonPreviewDetails(fixed, measured),
        )
        val median =
            result(
                "android-measured-tsdf",
                """
{"experimental_unvalidated_geometry":true,
"engine_settings":{"min_weight_rule":"median",
"min_weight":"1.4"},
"selected_frames":9}
""",
            )
        assertTrue(
            comparisonPreviewDetails(median, measured).first().contains("Median weight (1.40)")
        )
    }

    @Test
    fun learnedDetailsKeepDeclaredAssumptionsAndRejectImpossibleCounts() {
        val valid =
            result(
                "android-learned-depth-tsdf",
                """
{"experimental_unvalidated_geometry":true,
"selected_frames":25,
"integrated_frames":16,
"assumed_colour_matrix_frames":2,
"assumed_colour_range_frames":0,
"network_group_size":16,
"network_overlap":8}
""",
            )
        assertEquals(
            listOf(
                "Selected camera images: 25 · sent to TSDF: 16",
                "Reported colour assumptions: matrix 2/25 · range 0/25",
                "Network window: 16 · overlap: 8",
                "Declared model file hashes: 1",
            ),
            comparisonPreviewDetails(valid, learned),
        )
        val bad =
            result(
                "android-learned-depth-tsdf",
                """
{"experimental_unvalidated_geometry":true,
"selected_frames":2,
"integrated_frames":3,
"assumed_colour_matrix_frames":99,
"assumed_colour_range_frames":{},
"network_group_size":8,
"network_overlap":8}
""",
            )
        assertEquals(
            listOf("Selected camera images: 2", "Declared model file hashes: 1"),
            comparisonPreviewDetails(bad, learned),
        )
        assertTrue(comparisonPreviewDetails(valid, measured).isEmpty())
    }

    @Test
    fun ordinaryOrUnknownCandidateDoesNotClaimComparisonSettings() {
        assertTrue(
            comparisonPreviewDetails(result("android-measured-tsdf", "{}"), measured).isEmpty()
        )
        assertTrue(
            comparisonPreviewDetails(
                    result(
                        "unknown",
                        """
{"experimental_unvalidated_geometry":true}
""",
                    ),
                    measured,
                )
                .isEmpty()
        )
    }
}
