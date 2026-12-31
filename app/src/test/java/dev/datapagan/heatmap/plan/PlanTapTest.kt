package dev.datapagan.heatmap.plan

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Taps must act on the current floor and readings, not those from when the plan was opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlanTapTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val vm
        get() = ViewModelProvider(ui.activity)[Maps::class.java]

    private val plan
        get() = ui.onNodeWithContentDescription("Floor plan", substring = true)

    // The cursor starts here, at the center of the plan.
    private val center = Sample(Pt(6f, 4.5f), rssi = -51, frequency = 5180)
    private val corner = Sample(Pt(1f, 1f), rssi = -62, frequency = 2412)

    private fun await(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun press(text: String) {
        ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun tap() {
        plan.performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun move(label: String) {
        val step =
            plan.fetchSemanticsNode().config[SemanticsActions.CustomActions].single {
                it.label == label
            }
        ui.runOnIdle { step.action() }
    }

    private fun centerSelected(times: Int) {
        ui.onAllNodesWithText("Signal -51.0 dBm", substring = true).assertCountEquals(times)
    }

    private fun open(vararg samples: Sample): Floor {
        await("New survey")
        val floor =
            Floor("Tap home", "Ground", surveys = listOf(Survey(samples = samples.toList())))
        vm.save(floor)
        await(floor.name)
        press(floor.name)
        plan.assertExists() // drawn once with the first data
        return floor
    }

    @Test
    fun secondWallKeepsTheFirst() {
        open()
        press("Edit")
        press("Wall")
        repeat(2) {
            tap()
            move("Right 25 centimeters")
            tap()
            move("Down 25 centimeters")
        }
        ui.runOnIdle { assertEquals(2, vm.floors.value!!.single().walls.size) }
    }

    @Test
    fun readingHiddenByTheBandFilterIsNotSelected() {
        open(center, corner)
        press("Layers")
        press("2.4 GHz")
        tap()
        centerSelected(0)
    }

    @Test
    fun newReadingCanBeSelected() {
        val floor = open(corner)
        vm.save(
            floor.copy(surveys = floor.surveys.map { it.copy(samples = listOf(corner, center)) })
        )
        tap()
        centerSelected(1)
    }
}
