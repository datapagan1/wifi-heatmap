package dev.datapagan.heatmap

import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the pictures in docs/images from simulated data. Skipped unless recording: `./gradlew
 * testDebugUnitTest --tests '*DocsImagesTest' -PrecordScreens=true`
 */
// Below Android 12 there are no wallpaper colors, so the app shows its own light green.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "en-rUS-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DocsImagesTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun onlyWhenRecording() = assumeTrue(System.getProperty("roborazzi.test.record") == "true")
    }

    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    // A 9 by 9 meter home: two rooms above a hall, three below it.
    private val outline =
        listOf(Pt(0f, 0f), Pt(9f, 0f), Pt(9f, 9f), Pt(0f, 9f), Pt(0f, 0f)).zipWithNext { a, b ->
            Wall(a, b)
        }
    private val inner =
        listOf(
            Wall(Pt(5f, 0f), Pt(5f, 4.5f)),
            Wall(Pt(0f, 4.5f), Pt(9f, 4.5f)),
            Wall(Pt(0f, 5.75f), Pt(9f, 5.75f)),
            Wall(Pt(3.75f, 5.75f), Pt(3.75f, 9f)),
            Wall(Pt(5.75f, 5.75f), Pt(5.75f, 9f)),
        )

    private fun List<Wall>.withDoors(vararg at: Pt) =
        at.fold(this) { walls, p -> walls.insertDoor(p) }

    private val walls =
        (outline + inner).withDoors(
            Pt(9f, 5.1f),
            Pt(2.5f, 4.5f),
            Pt(7f, 4.5f),
            Pt(2f, 5.75f),
            Pt(4.75f, 5.75f),
            Pt(7f, 5.75f),
        )

    // Signal falls with distance from the router and with every wall on the way.
    private fun survey(router: Pt) =
        Survey(
            ssid = "Home Wi-Fi",
            samples =
                listOf(
                        Pt(1f, 1f),
                        Pt(3.75f, 1.25f),
                        Pt(1.25f, 3.25f),
                        Pt(3.5f, 3.25f),
                        Pt(6.25f, 1.25f),
                        Pt(8f, 2f),
                        Pt(6.5f, 3.5f),
                        Pt(1f, 5f),
                        Pt(3.25f, 5.25f),
                        Pt(5.5f, 5f),
                        Pt(7.75f, 5.25f),
                        Pt(1f, 6.75f),
                        Pt(2.75f, 8f),
                        Pt(4.75f, 7.25f),
                        Pt(6.75f, 6.75f),
                        Pt(8f, 8f),
                    )
                    .map { p ->
                        val loss =
                            24 * log10(max(1f, (p - router).length())) +
                                6 * walls.count { it.blocks(router, p) }
                        Sample(
                            p,
                            rssi = (-38 - loss).roundToInt(),
                            frequency = 5180,
                            link = 433,
                            apIdentityAvailable = true,
                        )
                    },
        )

    private val before = survey(router = Pt(1.5f, 1.5f))
    private val after = survey(router = Pt(6.5f, 6.5f))

    private fun home(walls: List<Wall>, vararg surveys: Survey) =
        Floor(
            "Example home",
            "Example floor",
            width = 9f,
            height = 9f,
            walls = walls,
            surveys = surveys.toList().ifEmpty { listOf(Survey(ssid = "Home Wi-Fi")) },
        )

    private fun await(text: String) =
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }

    // Works for controls that are scrolled out of the panel.
    private fun press(text: String) =
        ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)

    private fun save(floor: Floor) {
        await("New survey")
        ui.runOnIdle { ViewModelProvider(ui.activity)[Maps::class.java].save(floor) }
    }

    private fun open(floor: Floor) {
        save(floor)
        await(floor.name)
        press(floor.name)
        await("Fit")
    }

    private val plan
        get() = ui.onNodeWithContentDescription("Floor plan", substring = true)

    // Where PlanCanvas draws a point of a 9 by 9 meter floor.
    private fun at(p: Pt, width: Int, height: Int): Offset {
        val k = .87f * min(width, height) / 9
        return Offset(width / 2f + (p.x - 4.5f) * k, height / 2f + (p.y - 4.5f) * k)
    }

    private fun tap(p: Pt) = plan.performTouchInput { click(at(p, width, height)) }

    // The heatmap is computed in the background.
    private fun awaitHeat() =
        ui.waitUntil(15000) {
            val image = plan.captureToImage().asAndroidBitmap()
            val spot = at(Pt(7.3f, 7.4f), image.width, image.height)
            val pixel = image.getPixel(spot.x.toInt(), spot.y.toInt())
            // The bare canvas and its grid are nearly gray; the heatmap is not.
            val channels = listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            channels.max() - channels.min() > 30
        }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun capture(name: String) = captureScreenRoboImage("../docs/images/$name.png")

    @Test
    fun plan() {
        // Everything but the study, whose first corner has just been tapped.
        val corner = Pt(5.75f, 5.75f)
        val drawn =
            listOf(Pt(5.75f, 9f), Pt(0f, 9f), Pt(0f, 0f), Pt(9f, 0f), Pt(9f, 5.75f)).zipWithNext {
                a,
                b ->
                Wall(a, b)
            } + inner
        open(
            home(
                drawn.withDoors(
                    Pt(9f, 5.1f),
                    Pt(2.5f, 4.5f),
                    Pt(7f, 4.5f),
                    Pt(2f, 5.75f),
                    Pt(4.75f, 5.75f),
                )
            )
        )
        press("Edit")
        tap(corner)
        await("First point set.")
        capture("plan")
    }

    @Test
    fun measure() {
        open(home(walls, after))
        awaitHeat()
        tap(Pt(3.25f, 5.25f))
        await("Remove reading")
        capture("measure")
    }

    @Test
    fun compare() {
        open(home(walls, before, after))
        press("Layers")
        press("#1")
        await("Stripes mark")
        awaitHeat()
        capture("compare")
    }

    // Taller, so the last note under the question is not cut in half.
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h980dp-xhdpi")
    fun gap() {
        val scanned = walls.flatMap {
            if (it.a == Pt(0f, 0f) && it.b == Pt(9f, 0f))
                listOf(Wall(it.a, Pt(2f, 0f)), Wall(Pt(2.9f, 0f), it.b))
            else listOf(it)
        }
        open(home(scanned.map { it.copy(estimated = true) }))
        press("Edit")
        await("Is it a wall or an opening?")
        capture("gap")
    }

    // The app shows nothing behind this dialog, so a small window keeps the picture compact.
    // It is wider than the dialog's limit because Robolectric adds no side margins.
    @Test
    @Config(qualifiers = "en-rUS-w592dp-h400dp-xhdpi")
    fun recovery() {
        save(home(walls).copy(walkDraft = WalkDraft(after)))
        await("Recover interrupted walk?")
        capture("recovery")
    }
}
