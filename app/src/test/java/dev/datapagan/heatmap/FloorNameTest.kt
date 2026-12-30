package dev.datapagan.heatmap

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
class FloorNameTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun suggestsTheFirstUnusedNumber() {
        fun named(vararg names: String) = names.map { Floor("Home", it) }.freeFloorName("Home")
        assertEquals("Floor 1", named())
        assertEquals("Floor 1", named("Floor 2")) // after deleting Floor 1
        assertEquals("Floor 3", named("Floor 1", "Attic", "Floor 2"))
        assertEquals("Floor 1", listOf(Floor("Office", "Floor 1")).freeFloorName("Home"))
    }

    @Test
    fun suggestionFollowsThePropertyUntilANameIsTyped() {
        disableTestArCoreService(ui.activity.application)
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle {
            vm.save(Floor("Home", "Floor 2"))
            vm.save(Floor("Office", "Floor 1"))
        }
        ui.waitUntil(15000) { vm.floors.value?.size == 2 }
        ui.onNodeWithText("New survey").performClick()
        val field = ui.onNodeWithText("Floor")
        fun choose(property: String) =
            ui.onNode(hasText(property) and !hasSetTextAction()).performClick()
        choose("Home")
        field.assertTextContains("Floor 1")
        choose("Office")
        field.assertTextContains("Floor 2")
        ui.onNodeWithText("Property").performTextReplacement("Home ")
        field.assertTextContains("Floor 1")
        field.performTextReplacement("Attic")
        choose("Office")
        field.assertTextContains("Attic")
    }
}
