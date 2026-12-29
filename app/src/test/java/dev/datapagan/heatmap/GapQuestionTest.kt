package dev.datapagan.heatmap

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
class GapQuestionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val vm
        get() = ViewModelProvider(ui.activity)[Maps::class.java]

    private val walls
        get() = vm.floors.value!!.first().walls

    private fun await(text: String) =
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }

    private fun press(text: String) = ui.onNodeWithText(text).performScrollTo().performClick()

    private fun question() = ui.onNodeWithText("Is it a wall or an opening?", substring = true)

    private fun edit(scanned: List<Wall>) {
        await("New survey")
        ui.runOnIdle { vm.save(Floor("Home", "Scanned", walls = scanned)) }
        await("Scanned")
        press("Scanned")
        press("Edit")
    }

    @Test
    fun missingCornerTakesTwoWallsOrNone() {
        val b = Pt(4f, 0f)
        val c = Pt(4f, 3f)
        val d = Pt(0f, 3f)
        val cut = Pt(3f, 0f)
        val rise = Pt(4f, 1f)
        val scanned =
            listOf(Wall(Pt(0f, 0f), cut), Wall(rise, c), Wall(c, d), Wall(d, Pt(0f, 0f))).map {
                it.copy(estimated = true)
            }
        edit(scanned)
        await("Corner missing here.")
        ui.onNodeWithText("Add opening").assertDoesNotExist()

        press("Add walls")
        val legs = listOf(Wall(cut, b, estimated = true), Wall(rise, b, estimated = true))
        assertEquals(scanned + legs, walls)

        press("Undo")
        assertEquals(scanned, walls)
        ui.onNodeWithText("Corner missing here.", substring = true).assertExists()

        press("Leave gap")
        ui.onNodeWithText("Corner missing here.", substring = true).assertDoesNotExist()
        assertEquals(scanned, walls)
    }

    @Test
    fun gapIsFilledOnlyByChoice() {
        val a = Pt(0f, 0f)
        val b = Pt(4f, 0f)
        val c = Pt(4f, 3f)
        val d = Pt(0f, 3f)
        val left = Pt(1.5f, 0f)
        val right = Pt(2.4f, 0f)
        val scanned =
            listOf(Wall(a, left), Wall(right, b), Wall(b, c), Wall(c, d), Wall(d, a)).map {
                it.copy(estimated = true)
            }
        edit(scanned)
        await("Gap 0.90 m wide.")

        press("Add opening")
        assertEquals(scanned + Wall(left, right, door = true, estimated = true), walls)
        question().assertDoesNotExist()

        press("Undo")
        assertEquals(scanned, walls)
        question().assertExists()

        press("Add wall")
        assertEquals(scanned + Wall(left, right, estimated = true), walls)

        press("Undo")
        press("Leave gap")
        question().assertDoesNotExist()
        assertEquals(scanned, walls)
        ui.activityRule.scenario.recreate()
        await("Redo")
        question().assertDoesNotExist()
        assertEquals(scanned, walls)
    }
}
