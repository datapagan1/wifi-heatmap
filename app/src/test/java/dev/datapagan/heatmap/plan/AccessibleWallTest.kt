package dev.datapagan.heatmap.plan

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], fontScale = 2f, qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccessibleWallTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun addsWallAtLargeFontInPortrait() = addWall()

    @Test
    @Config(qualifiers = "en-rUS-w892dp-h412dp-land", fontScale = 2f)
    fun addsWallAtLargeFontInLandscape() = addWall()

    private fun addWall() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(Floor("Accessible home", "Ground")) }
        ui.onNodeWithText("Ground").performScrollTo().performClick()
        ui.onNodeWithText("Edit").performScrollTo().performClick()
        ui.onNodeWithText("Wall").performScrollTo().performClick()

        val plan = ui.onNodeWithContentDescription("Floor plan", substring = true)
        repeat(2) {
            val move =
                plan.fetchSemanticsNode().config[SemanticsActions.CustomActions].single {
                    it.label == "Right 25 centimeters"
                }
            ui.runOnIdle { assertTrue(move.action()) }
            val select = plan.fetchSemanticsNode().config[SemanticsActions.OnClick]
            assertEquals("Select cursor position", select.label)
            ui.runOnIdle { assertTrue(requireNotNull(select.action).invoke()) }
        }

        for (control in listOf("Undo", "Redo", "Clear point")) {
            ui.onNodeWithText(control).performScrollTo().assertIsDisplayed()
        }
        ui.waitUntil(5000) { vm.floors.value?.singleOrNull()?.walls?.size == 1 }
        assertEquals(
            Wall(Pt(6.25f, 4.5f), Pt(6.5f, 4.5f)),
            vm.floors.value!!.single().walls.single(),
        )
    }
}
