package dev.datapagan.heatmap

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BandFilterUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun await(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun press(text: String) = ui.onNodeWithText(text).performScrollTo().performClick()

    @Test
    fun filtersMapAndDetailsByBandAndResetsForAnotherSurvey() {
        await("New survey")
        val first =
            Survey(
                samples =
                    listOf(
                        Sample(Pt(1f, 1f), rssi = -60, frequency = 2412),
                        Sample(Pt(2f, 1f), rssi = -45, frequency = 5180),
                    )
            )
        val second =
            Survey(
                samples =
                    listOf(
                        Sample(Pt(1f, 1f), rssi = -62, frequency = 2437),
                        Sample(Pt(2f, 1f), rssi = -47, frequency = 5200),
                    )
            )
        val floor = Floor("Band home", "Ground", surveys = listOf(second, first))
        ViewModelProvider(ui.activity)[Maps::class.java].save(floor)
        await(floor.name)
        press(floor.name)
        press("Layers")
        press("5 GHz")
        await("1 reading · 5 GHz")
        ui.onNodeWithText("1 reading · 5 GHz").assertIsDisplayed()
        ui.onNodeWithContentDescription("Floor plan, 1 readings", substring = true)
            .assertIsDisplayed()

        press("Ping")
        ui.onNodeWithText("No 5 GHz readings on this layer yet.")
            .performScrollTo()
            .assertIsDisplayed()

        press("Details")
        ui.onNodeWithText("1 reading · 5 GHz", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Signal -45.0 dBm", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Signal -60.0 dBm", substring = true).assertDoesNotExist()

        // The survey chips are inside a horizontal row nested in the vertical Details
        // panel. Scroll the parent back to its section before performing the real tap.
        ui.onNodeWithText("Surveys · Band home").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("#1").performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithText("Survey").assertIsSelected().assertIsDisplayed()
        ui.onNodeWithContentDescription("Floor plan, 2 readings", substring = true)
            .assertIsDisplayed()
        ui.onNodeWithText("Details").assertIsDisplayed().performClick()
        ui.onNodeWithText("2 readings", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Signal -62.0 dBm", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Signal -47.0 dBm", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }
}
