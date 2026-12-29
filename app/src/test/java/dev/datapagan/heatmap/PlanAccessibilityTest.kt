package dev.datapagan.heatmap

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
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
class PlanAccessibilityTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val canvas
        get() = ui.onNodeWithContentDescription("Floor plan", substring = true)

    private fun await(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun move(label: String) {
        val step =
            canvas.fetchSemanticsNode().config[SemanticsActions.CustomActions].single {
                it.label == label
            }
        ui.runOnIdle { assertTrue(step.action()) }
    }

    private fun cursorIs(description: String) = canvas.assert(hasStateDescription(description))

    @Test
    fun cursorActionsSelectAndCycleMeasuredPointsWithoutMeasuring() {
        await("New survey")
        val samples =
            listOf(
                Sample(Pt(1f, 1f), rssi = -70),
                Sample(Pt(1f, 1f), rssi = -60),
                Sample(Pt(2f, 1f), rssi = -50),
                Sample(Pt(3f, 1f), ping = 20f),
            )
        val floor = Floor("Accessible home", "Ground", surveys = listOf(Survey(samples = samples)))
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        cursorIs("Cursor at 6.00 meters, 4.50 meters. No Signal reading at this point.")

        move("Right 25 centimeters")
        cursorIs("Cursor at 6.25 meters, 4.50 meters. No Signal reading at this point.")
        val select = canvas.fetchSemanticsNode().config[SemanticsActions.OnClick]
        ui.runOnIdle { assertTrue(requireNotNull(select.action).invoke()) }
        ui.onNodeWithText("Measure").assertIsDisplayed()
        assertEquals(samples, vm.floors.value!!.single().surveys.single().samples)

        move("Next reading")
        cursorIs("Cursor at 1.00 meters, 1.00 meters. Signal average -65.0 dBm across 2 readings.")
        move("Next reading")
        cursorIs("Cursor at 2.00 meters, 1.00 meters. Signal -50.0 dBm.")
        move("Next reading")
        cursorIs("Cursor at 1.00 meters, 1.00 meters. Signal average -65.0 dBm across 2 readings.")
        move("Previous reading")
        cursorIs("Cursor at 2.00 meters, 1.00 meters. Signal -50.0 dBm.")
        assertEquals(samples, vm.floors.value!!.single().surveys.single().samples)

        ui.onNodeWithText("Fit").performClick()
        cursorIs("Cursor at 6.00 meters, 4.50 meters. No Signal reading at this point.")
    }
}
