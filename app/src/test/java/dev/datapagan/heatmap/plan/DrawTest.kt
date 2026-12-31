package dev.datapagan.heatmap.plan

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.room
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DrawTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val vm
        get() = ViewModelProvider(ui.activity)[Maps::class.java]

    private val plan
        get() = ui.onNodeWithContentDescription("Floor plan", substring = true)

    private val walls
        get() = ui.runOnIdle { vm.floors.value!!.single().walls }

    private val square = room(Pt(2f, 2f), Pt(6f, 6f))

    private fun press(text: String) {
        ui.onNodeWithText(text).performScrollTo().performClick()
    }

    private fun open(walls: List<Wall> = emptyList()) {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.runOnIdle { vm.save(Floor("Home", "Ground", walls = walls)) }
        press("Ground")
        press("Edit")
    }

    // The default plan of 12 by 9 metres, before any pan or zoom.
    private fun at(x: Float, y: Float): Offset {
        val size = plan.fetchSemanticsNode().size
        val scale = .87f * minOf(size.width / 12f, size.height / 9f)
        return Offset(size.width / 2f + (x - 6f) * scale, size.height / 2f + (y - 4.5f) * scale)
    }

    private fun drag(from: Offset, to: Offset) {
        plan.performTouchInput {
            down(from)
            for (step in 1..5) moveTo(from + (to - from) * (step / 5f))
            up()
        }
        ui.waitForIdle()
    }

    private fun corners() = walls.flatMap { listOf(it.a, it.b) }.toSet()

    @Test
    fun dragDrawsAWallThatUndoRemovesInOneStep() {
        open()
        press("Wall")
        drag(at(2f, 2f), at(5.1f, 2.1f))
        assertEquals(listOf(Wall(Pt(2f, 2f), Pt(5f, 2f))), walls)
        // The next wall starts at the first one's end.
        drag(at(5.2f, 2.2f), at(5.1f, 5f))
        assertEquals(Wall(Pt(5f, 2f), Pt(5f, 5f)), walls.last())
        press("Undo")
        assertEquals(1, walls.size)
        press("Undo")
        assertEquals(0, walls.size)
    }

    @Test
    fun orangeWallsGoInOneStepAndTheRestStays() {
        val drawn = Wall(Pt(1f, 1f), Pt(5f, 1f))
        val between = Wall(Pt(3f, 4f), Pt(4f, 4f), door = true)
        val alone = Wall(Pt(7f, 7f), Pt(8f, 7f), door = true)
        val guessed =
            listOf(
                Wall(Pt(1f, 1f), Pt(4f, 3f), estimated = true),
                Wall(Pt(1f, 4f), Pt(3f, 4f), estimated = true),
                Wall(Pt(4f, 4f), Pt(6f, 4f), estimated = true),
            )
        val before = listOf(drawn, between, alone) + guessed
        open(before)
        val readings = ui.runOnIdle {
            val floor = vm.floors.value!!.single()
            val survey = Survey("Walk", samples = listOf(Sample(Pt(2f, 2f), rssi = -50)))
            vm.save(floor.copy(surveys = listOf(survey)))
            survey.samples
        }
        press("Delete all 3 orange walls")
        // The door that stood in an orange wall goes with it.
        assertEquals(listOf(drawn, alone), walls)
        assertEquals(readings, ui.runOnIdle { vm.floors.value!!.single().surveys.single().samples })
        ui.onNodeWithText("orange", substring = true, ignoreCase = true).assertExists()
        press("Undo")
        assertEquals(before, walls)
    }

    @Test
    fun secondFingerCancelsTheWallAndZooms() {
        open()
        press("Wall")
        val a = at(2f, 2f)
        val b = at(5f, 2f)
        plan.performTouchInput {
            down(0, a)
            moveTo(0, b)
            down(1, at(6f, 6f))
            moveTo(1, at(9f, 8f))
            up(1)
            moveTo(0, at(4f, 6f))
            up(0)
        }
        assertEquals(0, walls.size)
    }

    @Test
    fun selectedRoomIsMovedResizedSizedAndDeleted() {
        open(square)
        press("Select")
        plan.performTouchInput { click(at(4f, 4f)) }
        ui.onNodeWithText("Room selected · 4.00 m × 4.00 m").performScrollTo().assertIsDisplayed()
        drag(at(4f, 4f), at(5f, 5f))
        assertEquals(room(Pt(3f, 3f), Pt(7f, 7f)).flatMap { listOf(it.a, it.b) }.toSet(), corners())
        drag(at(7f, 7f), at(8f, 6f))
        assertEquals(room(Pt(3f, 3f), Pt(8f, 6f)).flatMap { listOf(it.a, it.b) }.toSet(), corners())
        press("Delete room")
        assertEquals(0, walls.size)
        press("Undo")
        assertEquals(4, walls.size)
    }

    @Test
    fun cornerMovesByTapsAndEmptyDragOnlyPans() {
        open(listOf(Wall(Pt(2f, 2f), Pt(6f, 2f))))
        press("Select")
        drag(at(9f, 7f), at(8f, 6f))
        assertEquals(1, walls.size)
        ui.onNodeWithText("Fit").performClick()
        plan.performTouchInput { click(at(4f, 2f)) }
        plan.performTouchInput { click(at(6f, 2f)) }
        plan.performTouchInput { click(at(6f, 5f)) }
        assertEquals(listOf(Wall(Pt(2f, 2f), Pt(6f, 5f))), walls)
    }
}
