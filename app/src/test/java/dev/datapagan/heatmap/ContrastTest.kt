package dev.datapagan.heatmap

import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import dev.datapagan.heatmap.plan.PlanCanvas
import dev.datapagan.heatmap.rendering.compare
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
class ContrastTest {
    @get:Rule val ui = createComposeRule()

    // The strongest contrast with the canvas found within a few pixels of a point on the plan.
    private fun Bitmap.contrast(x: Float, y: Float, bare: Pair<Float, Float> = 100f to 5f): Double {
        // The plan is 10 by 10 meters, centered at 87% of the 200 pixel canvas.
        val cx = (100 + (x - 5) * 17.4f).toInt()
        val cy = (100 + (y - 5) * 17.4f).toInt()
        return (-7..7).maxOf { dx ->
            (-7..7).maxOf { dy ->
                ColorUtils.calculateContrast(
                    getPixel(cx + dx, cy + dy),
                    getPixel(bare.first.toInt(), bare.second.toInt()),
                )
            }
        }
    }

    @Test
    fun doorsEstimatesAndStrongMarkersStandOutFromTheCanvas() {
        val theme = mutableStateOf("Light")
        val floor =
            Floor(
                "Home",
                "Ground",
                width = 10f,
                height = 10f,
                walls =
                    listOf(
                        Wall(Pt(1f, 2f), Pt(4f, 2f), door = true),
                        Wall(Pt(6f, 2f), Pt(9f, 2f), estimated = true),
                    ),
            )
        val survey = Survey(samples = listOf(Sample(Pt(5f, 8f), rssi = -40)))
        ui.setContent {
            HeatTheme(Prefs(theme = theme.value, dynamic = false)) {
                PlanCanvas(
                    Modifier.size(200.dp),
                    floor,
                    survey,
                    null,
                    null,
                    1f,
                    null,
                    false,
                    true,
                    Layer.Signal,
                    0,
                ) {}
            }
        }
        val faint = mutableListOf<String>()
        for (name in listOf("Light", "Dark", "OLED Black")) {
            ui.runOnIdle { theme.value = name }
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            if (name == "OLED Black" && image.getPixel(100, 5) != android.graphics.Color.BLACK)
                faint += "OLED canvas is not black"
            // A door this long has no swing line, only the line across the opening.
            listOf("door" to Pt(2.5f, 2f), "estimate" to Pt(7.5f, 2f), "marker" to Pt(5f, 8f))
                .forEach { (what, p) ->
                    val ratio = image.contrast(p.x, p.y)
                    if (ratio < 3) faint += "$name $what %.2f".format(ratio)
                }
        }
        assertEquals(emptyList<String>(), faint)
    }

    @Test
    fun stripesStandOutAtTheDefaultOpacity() {
        val floor = Floor("Home", "Ground", width = 10f, height = 10f)
        fun survey(rssi: Int) = Survey(samples = listOf(Sample(Pt(5f, 5f), rssi = rssi)))
        val before = survey(-50)
        val shown = mutableStateOf("Light" to -3)
        // Just past the limit, halfway and the full color change.
        val rasters = runBlocking {
            listOf(-3, -10, -20).associateWith {
                floor.compare(survey(-50 + it), before, Layer.Signal, 9f, 240)
            }
        }
        ui.setContent {
            HeatTheme(Prefs(theme = shown.value.first, dynamic = false)) {
                PlanCanvas(
                    Modifier.size(400.dp),
                    floor,
                    before,
                    null,
                    rasters.getValue(shown.value.second),
                    .72f,
                    null,
                    false,
                    false,
                    Layer.Signal,
                    0,
                    comparison = true,
                ) {}
            }
        }
        val faint = mutableListOf<String>()
        for (theme in listOf("Light", "OLED Black")) for (drop in rasters.keys) {
            ui.runOnIdle { shown.value = theme to drop }
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            // Every stretch of three stripe periods must show the pattern, not only the best one.
            val ratio =
                (80..280 step 20).minOf { start ->
                    val row = (start until start + 27).map { image.getPixel(it, 200) }
                    ColorUtils.calculateContrast(
                        row.maxBy(ColorUtils::calculateLuminance),
                        row.minBy(ColorUtils::calculateLuminance),
                    )
                }
            if (ratio < 3) faint += "$theme $drop dB %.2f".format(ratio)
        }
        assertEquals(emptyList<String>(), faint)
    }

    @Test
    fun marksStandOutOnBothSidesOfAnImportedPlan() {
        // White on the left. The black right half also stands for the OLED canvas around a plan.
        val plan = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        plan.eraseColor(android.graphics.Color.WHITE)
        for (x in 50..99) for (y in 0..99) plan.setPixel(x, y, android.graphics.Color.BLACK)
        fun row(y: Float) = listOf(1f, 6f).map { Wall(Pt(it, y), Pt(it + 3, y)) }
        val walls =
            row(2f) +
                row(4f).map { it.copy(door = true) } +
                row(6f).map { it.copy(estimated = true) }
        val floor = Floor("Home", "Ground", width = 10f, height = 10f, walls = walls)
        ui.setContent {
            HeatTheme(Prefs(theme = "OLED Black", dynamic = false)) {
                PlanCanvas(
                    Modifier.size(200.dp),
                    floor,
                    Survey(),
                    plan,
                    null,
                    1f,
                    null,
                    true,
                    true,
                    Layer.Signal,
                    0,
                    gap = row(8f),
                ) {}
            }
        }
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        val faint =
            listOf("wall" to 2f, "door" to 4f, "estimate" to 6f, "gap" to 8f).flatMap { (what, y) ->
                listOf("white" to 2.5f, "black" to 7.5f).mapNotNull { (side, x) ->
                    // Halfway between two rows there is no mark.
                    val ratio = image.contrast(x, y, 100 + (x - 5) * 17.4f to 100 + (y - 4) * 17.4f)
                    "$what on $side %.2f".format(ratio).takeIf { ratio < 3 }
                }
            }
        assertEquals(emptyList<String>(), faint)
        val grid = (20..180).maxOf { ColorUtils.calculateLuminance(image.getPixel(5, it)) }
        assertTrue("The grid should show around the plan", grid > .005)
    }
}
