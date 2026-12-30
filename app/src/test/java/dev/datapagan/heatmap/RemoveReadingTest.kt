package dev.datapagan.heatmap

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
import dev.datapagan.heatmap.network.bindSsid
import java.io.StringWriter
import java.text.DateFormat
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class RemoveReadingTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun await(text: String) =
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }

    private fun tap(text: String, scroll: Boolean = true) {
        val node = ui.onNodeWithText(text)
        if (scroll) node.performScrollTo()
        node.assertIsDisplayed().performTouchInput { click() }
    }

    private fun removeSecondReadingAtSpot() {
        val first = Sample(Pt(0f, 0f), time = 1_000_000, rssi = -40)
        val second = Sample(Pt(0f, 0f), time = 2_000_000, rssi = -70)
        val elsewhere = Sample(Pt(1.5f, 1.5f), time = 3_000_000, rssi = -80)
        // The other survey holds an equal reading, which must survive.
        val other = Survey(samples = listOf(second))
        // A verified survey stays verified.
        val current = Survey(samples = listOf(first, second, elsewhere), ssid = "Home Wi-Fi")
        val floor =
            Floor(
                "Home",
                "Ground",
                // The plan is centred on the shared spot, so a centre tap hits it.
                origin = Pt(-2f, -2f),
                width = 4f,
                height = 4f,
                surveys = listOf(other, current),
            )
        await("New survey")
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()

        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        fun tapSpot() = canvas.performTouchInput { click(center) }
        tapSpot()
        await("Signal -40.0 dBm")
        tapSpot()
        await("Signal -70.0 dBm")
        tapSpot() // wraps around
        await("Signal -40.0 dBm")
        tapSpot()
        await("Signal -70.0 dBm")

        tap("Remove reading")
        ui.onNodeWithText(DateFormat.getDateTimeInstance().format(Date(second.time)))
            .assertIsDisplayed()
        ui.onNodeWithText("x 0.00 m, y 0.00 m").assertIsDisplayed()
        ui.onNodeWithText("Reading 2 of 2 at this spot").assertIsDisplayed()
        tap("Cancel", scroll = false)
        assertEquals(floor, vm.floors.value!!.single())

        tap("Remove reading")
        tap("Remove", scroll = false)
        val expected =
            floor.copy(surveys = listOf(other, current.copy(samples = listOf(first, elsewhere))))
        ui.waitUntil(5000) { vm.writes.value.isEmpty() }
        assertEquals(expected, vm.floors.value!!.single())
        ui.onNodeWithText("Remove reading").assertDoesNotExist()

        ui.onNodeWithText("Details").performClick()
        ui.onNodeWithText("Signal · -60.0 dBm average").performScrollTo().assertIsDisplayed()
        val out = StringWriter()
        csv(vm.floors.value!!.single().surveys.last(), false, out)
        assertTrue(out.toString().contains("\n${first.time},"))
        assertFalse(out.toString().contains("\n${second.time},"))

        val reopened = Maps(ui.activity.application)
        ui.waitUntil(5000) { reopened.floors.value != null }
        assertEquals(expected, reopened.floors.value!!.single())
    }

    @Test
    fun removingTheLastOlderReadingKeepsTheNetworkLabel() {
        val older = Survey(samples = listOf(Sample(Pt(0f, 0f), rssi = -70)))
        assertTrue(older.networkNotVerified && !older.hasUnverifiedReadings)
        await("New survey")
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val floor =
            Floor(
                "Home",
                "Ground",
                origin = Pt(-2f, -2f),
                width = 4f,
                height = 4f,
                surveys = listOf(older),
            )
        ui.runOnIdle { vm.save(floor) }
        await(floor.name)
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        tap("Remove reading")
        tap("Remove", scroll = false)
        val left = vm.floors.value!!.single().surveys.single()
        assertEquals(emptyList<Sample>(), left.samples)
        assertTrue(left.networkNotVerified)
        assertTrue(left.bindSsid("Home Wi-Fi").networkNotVerified)
    }

    @Test fun removesOnlyTheSelectedReading() = removeSecondReadingAtSpot()

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp")
    fun removesOnlyTheSelectedReadingOnSmallScreen() = removeSecondReadingAtSpot()
}
