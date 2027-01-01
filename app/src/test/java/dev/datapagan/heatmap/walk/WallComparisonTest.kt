package dev.datapagan.heatmap.walk

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import org.junit.Assert.assertEquals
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
            MaterialTheme { WallComparisonDialog(choices, route, false, { saved = it }, {}) }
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
                    true,
                    { error("Unexpected save") },
                    { error("Unexpected continue") },
                )
            }
        }
        ui.onNodeWithText("Save selected plan").assertIsNotEnabled()
        ui.onNodeWithText("Continue scanning").assertIsNotEnabled()
    }

    @Test
    fun continuingNeverSaves() {
        var continues = 0
        ui.setContent {
            MaterialTheme {
                WallComparisonDialog(
                    choices,
                    route,
                    false,
                    { error("Unexpected save") },
                    { continues++ },
                )
            }
        }
        ui.onNodeWithText("Continue scanning").performClick()
        ui.runOnIdle { assertEquals(1, continues) }
    }
}
