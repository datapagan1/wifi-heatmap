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
import org.junit.Assert.assertEquals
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
    private fun Bitmap.contrast(x: Float, y: Float): Double {
        // The plan is 10 by 10 meters, centered at 87% of the 200 pixel canvas.
        val cx = (100 + (x - 5) * 17.4f).toInt()
        val cy = (100 + (y - 5) * 17.4f).toInt()
        return (-7..7).maxOf { dx ->
            (-7..7).maxOf { dy ->
                ColorUtils.calculateContrast(getPixel(cx + dx, cy + dy), getPixel(100, 5))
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
}
