package dev.datapagan.heatmap

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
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

    @Test
    fun pendingCalibrationAndEnteredLengthSurviveRecreation() {
        draw()
        val before = vm.floors.value!!.single().width
        press("Scale")
        tapPlan(.5f)
        tapPlan(1.5f)
        await("Actual length")
        ui.onNode(hasSetTextAction()).performTextReplacement("3.25")
        ui.activityRule.scenario.recreate()
        await("Actual length")
        val entered =
            ui.onNode(hasSetTextAction())
                .fetchSemanticsNode()
                .config[SemanticsProperties.EditableText]
        assertEquals("3.25", entered.text)
        ui.onNodeWithText("Apply").performClick()
        ui.waitUntil(5000) { vm.writes.value.isEmpty() }
        assertTrue(vm.floors.value!!.single().width != before)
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
