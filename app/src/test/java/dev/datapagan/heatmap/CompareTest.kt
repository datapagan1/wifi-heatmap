package dev.datapagan.heatmap

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.rendering.Raster
import dev.datapagan.heatmap.rendering.STRIPE_INK
import dev.datapagan.heatmap.rendering.compare
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val BETTER = 0xff2166ac.toInt()
private const val SLIGHTLY_BETTER = 0xff67a9cf.toInt()
private const val SAME = 0xfff7f7f7.toInt()
private const val WORSE = 0xff9c4a06.toInt()
private const val BLANK = 0
private const val MARKER_HINT = "Tap a marker to inspect. Blank areas have no estimate."
private const val COMPARE_HINT =
    "Stripes mark larger drops in quality, not every drop. " +
        "Blank areas are not covered by both surveys."

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompareTest {
    // Four by two pixels, one per square meter.
    private val floor = Floor("Fixture", "Grid", width = 4f, height = 2f)

    private fun signal(x: Float, rssi: Int) = Sample(Pt(x, .5f), rssi = rssi)

    private fun compare(
        before: List<Sample>,
        after: List<Sample>,
        layer: Layer = Layer.Signal,
        f: Floor = floor,
        radius: Float = .6f,
    ) = runBlocking {
        f.compare(Survey(samples = after), Survey(samples = before), layer, radius, 4)
    }

    private fun Raster.top(x: Int) = image.getPixel(x, 0)

    @Test
    fun coloursShowDirectionAndSizeOfTheChange() {
        val same = listOf(signal(.5f, -60))
        assertEquals(SAME, compare(same, same).top(0))
        assertEquals(BETTER, compare(listOf(signal(.5f, -70)), listOf(signal(.5f, -50))).top(0))
        assertEquals(WORSE, compare(listOf(signal(.5f, -50)), listOf(signal(.5f, -70))).top(0))
        assertEquals(
            SLIGHTLY_BETTER,
            compare(listOf(signal(.5f, -60)), listOf(signal(.5f, -50))).top(0),
        )
    }

    @Test
    fun onlyWorseAreasAreStriped() {
        fun striped(before: Int, after: Int): Float {
            val old = Survey(samples = listOf(signal(2f, before)))
            val new = Survey(samples = listOf(signal(2f, after)))
            val image = runBlocking { floor.compare(new, old, Layer.Signal, 5f, 240) }.image
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return pixels.count { it == STRIPE_INK } / pixels.size.toFloat()
        }
        assertEquals(.33f, striped(-50, -70), .05f)
        assertEquals(.33f, striped(-50, -53), .05f)
        assertEquals(0f, striped(-50, -51), 0f)
        assertEquals(0f, striped(-50, -50), 0f)
        assertEquals(0f, striped(-70, -50), 0f)
        assertTrue(Layer.Ping.striped(5f))
        assertFalse(Layer.Ping.striped(-40f))
        assertFalse(Layer.Ping.striped(3f))
    }

    @Test
    fun lowerLatencyIsBetter() {
        val slow = listOf(Sample(Pt(.5f, .5f), ping = 50f))
        val fast = listOf(Sample(Pt(.5f, .5f), ping = 10f))
        assertEquals(BETTER, compare(slow, fast, Layer.Ping).top(0))
        assertEquals(WORSE, compare(fast, slow, Layer.Ping).top(0))
    }

    @Test
    fun areaMissingFromEitherSurveyIsTransparent() {
        val one = listOf(signal(.5f, -60))
        val both = one + signal(3.5f, -60)
        for (raster in listOf(compare(one, both), compare(both, one))) {
            assertEquals(SAME, raster.top(0))
            assertEquals(BLANK, raster.top(3))
            assertFalse(raster.blank)
        }
    }

    @Test
    fun wallsBlockEachSurveysEstimate() {
        val walled = floor.copy(walls = listOf(Wall(Pt(1f, 0f), Pt(1f, 2f))))
        val left = listOf(signal(.5f, -60))
        val raster = compare(left, left + signal(1.5f, -60), f = walled, radius = 3f)
        assertEquals(SAME, raster.top(0))
        assertEquals(BLANK, raster.top(1))
    }

    @Test
    fun noCommonCoverageIsReported() {
        val raster = compare(listOf(signal(.5f, -60)), listOf(signal(3.5f, -60)))
        assertTrue(raster.blank)
        for (x in 0..3) assertEquals(BLANK, raster.top(x))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompareUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun await(text: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    // Chips can be scrolled out of the panel; performScrollTo only scrolls their own row.
    private fun press(text: String) =
        ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)

    // The cursor starts at the center of the plan, where both readings are.
    private fun selectCenter() =
        ui.onNodeWithContentDescription("Floor plan", substring = true)
            .performSemanticsAction(SemanticsActions.OnClick)

    private fun shown(text: String) = ui.onNodeWithText(text).performScrollTo().assertIsDisplayed()

    private fun gone(text: String) = ui.onNodeWithText(text).assertDoesNotExist()

    @Test
    fun comparesWithAnEarlierSurveyOnlyInLayers() {
        await("New survey")
        val before =
            Survey(
                samples = listOf(Sample(Pt(6f, 4.5f), rssi = -70, frequency = 5180)),
                ssid = "old",
            )
        val after =
            Survey(
                samples = listOf(Sample(Pt(6f, 4.5f), rssi = -50, frequency = 2412)),
                ssid = "new",
            )
        val floor = Floor("Compare home", "Ground", surveys = listOf(before, after))
        val maps = ViewModelProvider(ui.activity)[Maps::class.java]
        maps.save(floor)
        await(floor.name)
        press(floor.name)
        press("Layers")
        shown("-90 dBm")
        selectCenter()
        gone(MARKER_HINT)
        press("#1")
        shown(COMPARE_HINT)
        val plan = ui.onNodeWithContentDescription("Floor plan", substring = true)
        plan.assert(
            hasStateDescription("Estimated comparison. Individual readings cannot be selected.")
        )
        val config = plan.fetchSemanticsNode().config
        assertFalse(config.contains(SemanticsActions.OnClick))
        assertFalse(config.contains(SemanticsActions.CustomActions))
        plan.performTouchInput { click(center) }
        shown(COMPARE_HINT)

        shown("Estimated change from survey #1 to #2")
        shown("Worse -20 dB")
        shown("No change")
        shown("Better +20 dB")
        shown("Bands differ. This survey: 2.4 GHz. Survey #1: 5 GHz.")
        shown("These surveys are of different Wi-Fi networks.")
        gone("-90 dBm")
        gone("Show points")

        press("Survey")
        shown("-90 dBm")
        gone("Estimated change from survey #1 to #2")

        press("Layers")
        press("Ping")
        await("No area is covered by both surveys on this layer.")
        shown("Worse +40 ms")
        shown("Better -40 ms")

        maps.save(floor.copy(surveys = listOf(before.copy(ssid = null), after)))
        await("Network not verified. These surveys may be of different Wi-Fi networks.")

        maps.save(floor.copy(surveys = listOf(after)))
        await("Show points")
        gone("Compare with")
        gone("No area is covered by both surveys on this layer.")
    }
}
