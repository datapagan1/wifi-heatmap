package dev.datapagan.heatmap

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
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
class RecreateEditTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val vm
        get() = ViewModelProvider(ui.activity)[Maps::class.java]

    private val walls
        get() = vm.floors.value!!.first().walls.size

    private fun await(text: String) =
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }

    private fun press(text: String) = ui.onNodeWithText(text).performScrollTo().performClick()

    private fun button(text: String) = ui.onNodeWithText(text).performScrollTo()

    private fun tapPlan(at: Float) =
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(Offset(center.x * at, center.y * at))
        }

    private fun recreate() {
        ui.activityRule.scenario.recreate()
        await("Room")
    }

    private fun draw() {
        await("New survey")
        disableTestArCoreService(ui.activity.application)
        press("New survey")
        press("Draw")
        press("Continue")
        await("Room")
    }

    @Test
    fun firstPointSurvivesRecreation() {
        draw()
        tapPlan(.5f)
        recreate()
        tapPlan(1.5f)
        assertEquals(4, walls)
        button("Undo").assertIsEnabled()
    }

    @Test
    fun historySurvivesRecreation() {
        draw()
        tapPlan(.5f)
        tapPlan(1.5f)
        recreate()
        press("Undo")
        assertEquals(0, walls)
        recreate()
        press("Redo")
        assertEquals(4, walls)
    }

    // The initial Draw floor is 12 × 9 m and the canvas fits it at 87%.
    // All four taps deliberately miss the 25 cm lattice by less than half a step.
    private fun tapMeters(x: Float, y: Float) =
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            val k = .87f * minOf(center.x * 2 / 12f, center.y * 2 / 9f)
            click(center + Offset((x - 6f) * k, (y - 4.5f) * k))
        }

    @Test
    fun offGridAdjacentRoomsSnapAndShareOneWall() {
        draw()
        tapMeters(2.55f, 2.56f)
        tapMeters(5.55f, 5.56f)
        tapMeters(5.45f, 2.45f)
        tapMeters(8.44f, 5.44f)
        val a = Pt(2.5f, 2.5f)
        val b = Pt(5.5f, 2.5f)
        val c = Pt(8.5f, 2.5f)
        val d = Pt(2.5f, 5.5f)
        val e = Pt(5.5f, 5.5f)
        val f = Pt(8.5f, 5.5f)
        val expected =
            setOf(
                setOf(a, b),
                setOf(b, e),
                setOf(e, d),
                setOf(d, a),
                setOf(b, c),
                setOf(c, f),
                setOf(f, e),
            )
        ui.runOnIdle {
            val actual = vm.floors.value!!.first().walls
            assertEquals(7, actual.size)
            assertEquals(expected, actual.map { setOf(it.a, it.b) }.toSet())
            assertEquals(1, actual.count { setOf(it.a, it.b) == setOf(b, e) })
        }
    }

    @Test
    fun anotherFloorStartsClean() {
        draw()
        val other = Floor("Home", "Upstairs")
        ui.runOnIdle { vm.save(other) }
        tapPlan(.5f)
        tapPlan(1.5f)
        tapPlan(.5f)
        recreate()
        await("First point set.")
        button("Undo").assertIsEnabled()

        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        press(other.name)
        press("Edit")
        button("Undo").assertIsNotEnabled()
        ui.onNodeWithText("First point set.", substring = true).assertDoesNotExist()
    }
}
