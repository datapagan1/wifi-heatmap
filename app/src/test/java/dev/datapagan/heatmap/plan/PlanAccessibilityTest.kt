package dev.datapagan.heatmap.plan

import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasStateDescription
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

    // The ring is black outside white. White also shows on the OLED Black canvas, a theme that
    // another test can leave behind.
    private fun whitePixels(): Int {
        val bitmap = canvas.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.count { it == Color.WHITE }
    }

    @Test
    fun touchClearsCursorRingAfterSwitchingSurveysWithSameBounds() {
        await("New survey")
        val earlier = Survey(samples = listOf(Sample(Pt(2f, 1f), rssi = -70)))
        val later = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -50)))
        val floor = Floor("Two surveys", "Ground", surveys = listOf(earlier, later))
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        // Start the pointer handler before switching; otherwise the stale state is not captured.
        canvas.performTouchInput { click(center) }
        ui.onNodeWithText("Details").performScrollTo().performClick()
        ui.onNodeWithText("#1").performScrollTo().performClick()
        cursorIs("Cursor at 6.00 meters, 4.50 meters. No Signal reading at this point.")
        val hidden = whitePixels()
        move("Next reading")
        cursorIs("Cursor at 2.00 meters, 1.00 meters. Signal -70.0 dBm.")
        val visible = whitePixels()
        assertTrue("The ring should be visible", visible > hidden)
        canvas.performTouchInput { click(center) }
        assertTrue("Touch must clear the ring on the new survey", whitePixels() < visible)
    }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w412dp-h892dp")
    fun nextReadingTracksDownloadAndUploadIndependently() {
        await("New survey")
        val samples =
            listOf(
                Sample(Pt(1f, 1f), down = 24f),
                Sample(Pt(2f, 1f), up = 17f),
            )
        val floor = Floor("Speed home", "Ground", surveys = listOf(Survey(samples = samples)))
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Layers").performScrollTo().performClick()
        ui.onNodeWithText("Download").performScrollTo().performClick()

        move("Next reading")
        cursorIs("Cursor at 1.00 meters, 1.00 meters. Download 24.0 Mbps.")
        ui.onNodeWithText("Upload").performScrollTo().performClick()
        cursorIs("Cursor at 1.00 meters, 1.00 meters. No Upload reading at this point.")
        move("Next reading")
        cursorIs("Cursor at 2.00 meters, 1.00 meters. Upload 17.0 Mbps.")
        // Wrapping must skip the download-only point.
        move("Next reading")
        cursorIs("Cursor at 2.00 meters, 1.00 meters. Upload 17.0 Mbps.")
        assertEquals(samples, vm.floors.value!!.single().surveys.single().samples)
    }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w412dp-h892dp")
    fun inspectsPingThroughAccessibilityAtLargeFontInPortrait() = inspectPing()

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w892dp-h412dp-land")
    fun inspectsPingThroughAccessibilityAtLargeFontInLandscape() = inspectPing()

    private fun inspectPing() {
        await("New survey")
        val samples = listOf(Sample(Pt(1f, 1f), rssi = -60, ping = 35f))
        val floor = Floor("Ping home", "Ground", surveys = listOf(Survey(samples = samples)))
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Layers").performScrollTo().performClick()
        ui.onNodeWithText("Ping").performScrollTo().performClick()
        ui.onNodeWithText("Survey").performScrollTo().performClick()

        move("Next reading")
        cursorIs("Cursor at 1.00 meters, 1.00 meters. Ping 35.0 ms.")
        val select = canvas.fetchSemanticsNode().config[SemanticsActions.OnClick]
        ui.runOnIdle { assertTrue(requireNotNull(select.action).invoke()) }

        ui.onNodeWithText("Ping 35.0 ms", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Measure").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Fit").assertIsDisplayed()
        assertEquals(samples, vm.floors.value!!.single().surveys.single().samples)
    }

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
