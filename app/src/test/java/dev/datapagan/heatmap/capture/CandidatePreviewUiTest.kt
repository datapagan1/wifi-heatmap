package dev.datapagan.heatmap.capture

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.datapagan.heatmap.PageColumn
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CandidatePreviewUiTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun candidateIsReadOnlyAndRecoveredWarningAndExtentAreVisible() {
        val (source, root) = candidateFixture(folder)
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        val recovered = checked.copy(sourceIndex = CandidateSourceIndex.RECOVERED_UNVERIFIED)
        ui.setContent { MaterialTheme { PageColumn { CandidatePlanContent(recovered) } } }
        ui.onNodeWithText("Estimated plan, not confirmed").assertIsDisplayed()
        ui.onNodeWithText("Recovered source: selected indices are unverified.")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Candidate extent:", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithContentDescription("Estimated plan in anchor X/Z coordinates")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Observation coverage: unknown.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Apply").assertDoesNotExist()
        ui.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test
    fun savingRequiresExplicitConfirmation() {
        val (source, root) = candidateFixture(folder)
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        var saves = 0
        ui.setContent {
            MaterialTheme { PageColumn { CandidateAcceptanceAction(checked, true) { saves++ } } }
        }
        ui.onNodeWithText("Save as new editable floor").performScrollTo().performClick()
        ui.onNodeWithText("Save a separate estimated floor?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(0, saves) }
        ui.onNodeWithText("Save as new editable floor").performClick()
        ui.onNodeWithText("Save new floor").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(1, saves) }
    }

    @Test
    fun unvalidatedComparisonCannotStartSave() {
        val (source, root) = candidateFixture(folder)
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        val result = checked.manifest.result
        val comparison =
            checked.copy(
                manifest =
                    checked.manifest.copy(
                        result =
                            result.copy(
                                settings =
                                    JsonObject(
                                        result.settings +
                                            ("experimental_unvalidated_geometry" to
                                                JsonPrimitive(true))
                                    )
                            )
                    )
            )
        ui.setContent {
            MaterialTheme {
                PageColumn {
                    CandidateAcceptanceAction(comparison, true) { error("Unexpected save") }
                }
            }
        }
        ui.onNodeWithText("Comparison only:", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Save as new editable floor").assertDoesNotExist()
    }

    @Test
    fun verifiedComparisonPreviewShowsDeclaredMethodAndFrames() {
        val (source, root) = candidateFixture(folder)
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        val comparison =
            checked.copy(
                manifest =
                    checked.manifest.copy(
                        result =
                            checked.manifest.result.copy(
                                engine = "android-measured-tsdf",
                                settings =
                                    JsonObject(
                                        mapOf(
                                            "experimental_unvalidated_geometry" to
                                                JsonPrimitive(true),
                                            "selected_frames" to JsonPrimitive(9),
                                            "engine_settings" to
                                                JsonObject(
                                                    mapOf(
                                                        "min_weight_rule" to JsonPrimitive("fixed"),
                                                        "min_weight" to JsonPrimitive("0.7"),
                                                    )
                                                ),
                                        )
                                    ),
                            )
                    )
            )
        ui.setContent { MaterialTheme { PageColumn { CandidatePlanContent(comparison) } } }
        ui.onNodeWithText("Reported wall weighting: Fixed weight (0.70)")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Selected depth images: 9").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Estimated plan, not confirmed").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun recoveredSourceCannotStartSave() {
        val (source, root) = candidateFixture(folder)
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        val recovered = checked.copy(sourceIndex = CandidateSourceIndex.RECOVERED_UNVERIFIED)
        ui.setContent {
            MaterialTheme {
                PageColumn {
                    CandidateAcceptanceAction(recovered, true) { error("Unexpected save") }
                }
            }
        }
        ui.onNodeWithText("This candidate cannot be saved as an editable floor.")
            .assertIsDisplayed()
        ui.onNodeWithText("Save as new editable floor").assertDoesNotExist()
    }

    @Test
    fun evidencePagerShowsSurfaceFreeCountsWithoutCallingThemConfidence() {
        val (source, root) = candidateFixture(folder)
        val checked = readCandidatePlan(source, root, 0) as CandidatePlanRead.FingerprintChecked
        val coverage =
            CandidateCoverage(
                0.0,
                listOf(0.0, 1.0, 2.0),
                "recorded_depth",
                "pictures",
                listOf(
                    CandidateWallCoverage(
                        0,
                        0.0,
                        1.0,
                        listOf(CandidateHeightEvidence(2, 0), CandidateHeightEvidence(1, 3)),
                    )
                ),
            )
        val withCoverage = checked.copy(plan = checked.plan.copy(coverage = coverage))
        ui.setContent { MaterialTheme { PageColumn { CandidatePlanContent(withCoverage) } } }
        ui.onNodeWithText("Surface: 2 · free space: 0").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Higher band").performScrollTo().performClick()
        ui.onNodeWithText("Surface: 1 · free space: 3").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Reported counts, not confidence", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }
}
