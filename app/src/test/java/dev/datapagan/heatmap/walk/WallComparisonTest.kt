package dev.datapagan.heatmap.walk

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.Wall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WallComparisonTest {
    @get:Rule val ui = createComposeRule()

    private val raw = Wall(Pt(-2f, 0f), Pt(2f, 0f))
    private val surface = Wall(Pt(2f, 0f), Pt(2f, 6f))
    private val route = listOf(Pt(-3f, 1f), Pt(3f, 1f))
    private val choices =
        listOf(
            WalkWallChoice("Combined", listOf(raw, surface), "1 raw · 1 surface"),
            WalkWallChoice("Surfaces", listOf(surface), "1 surface"),
            WalkWallChoice("Depth", emptyList(), "0 depth"),
        )

    @Test
    fun commonBoundsIncludeAllOptionsAndRoute() {
        val bounds = requireNotNull(comparisonBounds(choices, route))
        assertEquals(Pt(-3f, 0f), bounds.lo)
        assertEquals(Pt(3f, 6f), bounds.hi)
        assertEquals(10f, bounds.scale(60f, 120f), 0f)
        assertNull(comparisonBounds(emptyList(), emptyList()))
        assertTrue(
            requireNotNull(comparisonBounds(emptyList(), listOf(Pt(1f, 1f))))
                .scale(60f, 60f)
                .isFinite()
        )
    }

    @Test
    fun switchingDoesNotSaveAndEmptyChoiceStaysSelectable() {
        var saved: WalkWallChoice? = null
        ui.setContent {
            MaterialTheme {
                WallComparisonDialog(choices, route, ComparisonStatus.READY, { saved = it }, {})
            }
        }
        ui.onNodeWithText("Combined").assertIsSelected()
        ui.onNodeWithText("1 raw · 1 surface").assertIsDisplayed()
        ui.onNodeWithText("Surfaces").performClick().assertIsSelected()
        ui.onNodeWithText("1 surface").assertIsDisplayed()
        ui.onNodeWithText("Depth").performClick()
        ui.onNodeWithText("No wall estimates in this option.").assertIsDisplayed()
        ui.runOnIdle { assertNull(saved) }
        ui.onNodeWithText("Save selected plan").performClick()
        ui.runOnIdle { assertSame(choices[2], saved) }
    }

    @Test
    @Config(qualifiers = "w732dp-h360dp-land-mdpi")
    fun busyComparisonDisablesBothActions() {
        ui.setContent {
            MaterialTheme {
                WallComparisonDialog(
                    choices,
                    route,
                    ComparisonStatus.SAVING,
                    { error("Unexpected save") },
                    { error("Unexpected continue") },
                )
            }
        }
        ui.onNodeWithText("Save selected plan").assertIsNotEnabled()
        ui.onNodeWithText("Continue scanning").assertIsNotEnabled()
    }

    @Test
    fun selectedWallsAreTheOnlyGeometryChangedOnSave() {
        val sample = Sample(route.first(), rssi = -52)
        val survey = Survey(samples = listOf(sample), geometry = true)
        val floor = Floor("Home", "Test", walls = listOf(raw))
        val finished = FinishedWalk(survey, Registration.identity, 0f, route, choices)
        for (choice in choices) {
            val recovered = finished.draft(choice, false).recover(floor)
            assertEquals(choice.walls, recovered.walls)
            assertEquals(survey, recovered.surveys.last())
            assertNull(recovered.walkDraft)
        }
        assertEquals(floor.walls, finished.draft(choices[1], true).recover(floor).walls)
    }

    @Test
    fun interruptedComparisonRecoversCombinedWithoutClaimingCloud() {
        val sample = Sample(route.first(), rssi = -52)
        val survey = Survey(samples = listOf(sample), geometry = true)
        val prior = Survey(samples = listOf(Sample(Pt(8f, 9f), rssi = -65)))
        val floor = Floor("Home", "Test", walls = listOf(raw), surveys = listOf(prior))
        val finished = FinishedWalk(survey, Registration.identity, 0f, route, choices)
        val unfinished = floor.copy(walkDraft = finished.recoveryDraft())
        assertEquals(floor.walls, unfinished.walls)
        assertEquals(listOf(prior), unfinished.surveys)
        val draft = requireNotNull(unfinished.walkDraft)
        assertNotNull(draft.walls)
        assertEquals(choices.first().walls, draft.walls)
        assertFalse(draft.survey.geometry)
        val kept = draft.recover(unfinished)
        assertEquals(choices.first().walls, kept.walls)
        assertEquals(listOf(prior, survey.copy(geometry = false)), kept.surveys)
        assertNull(kept.walkDraft)
        assertEquals(floor, unfinished.copy(walkDraft = null))
    }

    @Test
    fun failedSaveRetainsSelectionAndAllowsRetry() {
        val failed = mutableStateOf(false)
        var attempts = 0
        ui.setContent {
            MaterialTheme {
                WallComparisonDialog(
                    choices,
                    route,
                    if (failed.value) ComparisonStatus.FAILED else ComparisonStatus.READY,
                    { choice ->
                        assertSame(choices[1], choice)
                        attempts++
                        failed.value = true
                    },
                    {},
                )
            }
        }
        ui.onNodeWithText("Surfaces").performClick()
        ui.onNodeWithText("Save selected plan").performClick()
        ui.onNodeWithText("Surfaces").assertIsSelected()
        ui.onNodeWithText("Save selected plan").performClick()
        ui.runOnIdle { assertEquals(2, attempts) }
    }

    @Test
    fun continuingNeverSaves() {
        var continues = 0
        ui.setContent {
            MaterialTheme {
                WallComparisonDialog(
                    choices,
                    route,
                    ComparisonStatus.READY,
                    { error("Unexpected save") },
                    { continues++ },
                )
            }
        }
        ui.onNodeWithText("Continue scanning").performClick()
        ui.runOnIdle { assertEquals(1, continues) }
    }
}
