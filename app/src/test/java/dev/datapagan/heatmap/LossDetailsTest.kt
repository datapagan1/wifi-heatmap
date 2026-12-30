package dev.datapagan.heatmap

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LossDetailsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    // The unit of loss is a percent sign, which once ended up inside a format string.
    private fun openFloorWithLoss() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val samples =
            listOf(1f to 10f, 2f to 20f, 2f to 30f).map { (at, loss) ->
                Sample(p = Pt(at, at), rssi = -50, loss = loss)
            }
        val floor = Floor("Home", "Loss floor", surveys = listOf(Survey(samples = samples)))
        ui.runOnIdle { vm.save(floor) }
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
    }

    @Test
    fun cursorSaysLoss() {
        openFloorWithLoss()
        ui.onNodeWithText("Layers").performClick()
        ui.onNodeWithText("Loss").performScrollTo().performClick()
        val plan =
            ui.onNode(
                SemanticsMatcher("floor plan") { node ->
                    node.config
                        .getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
                        .any { it.startsWith("Floor plan") }
                }
            )
        for (said in listOf(" Loss 10.0 %.", " Loss average 25.0 % across 2 readings.")) {
            plan.performCustomAccessibilityActionWithLabel("Next reading")
            plan.assert(
                SemanticsMatcher("says $said") {
                    it.config[SemanticsProperties.StateDescription].endsWith(said)
                }
            )
        }
    }

    @Test
    fun detailsShowLoss() {
        openFloorWithLoss()
        ui.onNodeWithText("Details").performClick()
        ui.onNodeWithText("Loss · 20.0 % average").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Loss 10.0 %", substring = true).performScrollTo().assertIsDisplayed()
    }
}
