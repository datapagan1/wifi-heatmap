package dev.datapagan.heatmap

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.datapagan.heatmap.plan.Legend
import dev.datapagan.heatmap.plan.PlanCanvas
import dev.datapagan.heatmap.rendering.heat
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp-mdpi")
class VisualTest {
    @get:Rule val ui = createComposeRule()

    private fun capture(name: String) {
        ui.onRoot()
            .captureToImage()
            .asAndroidBitmap()
            .captureRoboImage("src/test/screenshots/$name.png")
    }

    private fun home(name: String, theme: String, font: Float = 1f, dynamic: Boolean = false) {
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                HeatTheme(Prefs(theme = theme, dynamic = dynamic)) {
                    Surface(Modifier.fillMaxSize()) { Home(emptyList(), {}, {}, {}) }
                }
            }
        }
        ui.onNodeWithText("New survey").assertIsDisplayed()
        capture(name)
    }

    @Test fun light() = home("light", "Light")

    @Test fun dark() = home("dark", "Dark")

    @Test fun oled() = home("oled", "OLED Black")

    @Test fun dynamic() = home("dynamic", "Light", dynamic = true)

    @Test fun largeType() = home("large-type", "Light", font = 1.5f)

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi") fun small() = home("small", "Light")

    @Test @Config(qualifiers = "en-rUS-w800dp-h1200dp-mdpi") fun tablet() = home("tablet", "Light")

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h412dp-land-mdpi")
    fun landscapeHeatmap() {
        val samples =
            listOf(
                Sample(Pt(2f, 2f), rssi = -45, frequency = 5180),
                Sample(Pt(4f, 3f), rssi = -65, frequency = 2412),
                Sample(Pt(7f, 3f), rssi = -84, frequency = 2412),
            )
        val s = Survey(samples = samples)
        val f =
            Floor(
                "Example",
                "Ground",
                width = 10f,
                height = 5f,
                walls = listOf(Wall(Pt(5f, 0f), Pt(5f, 5f))),
            )
        val raster = runBlocking { heat(f, s, Layer.Signal, 3f, 240) }
        ui.setContent {
            HeatTheme(Prefs(theme = "Light", dynamic = false)) {
                Surface {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        PlanCanvas(
                            Modifier.weight(1f).fillMaxWidth(),
                            f,
                            s,
                            null,
                            raster,
                            .8f,
                            null,
                            false,
                            true,
                            Layer.Signal,
                            0,
                        ) {}
                        Legend(Layer.Signal, s.samples)
                    }
                }
            }
        }
        capture("landscape-map")
    }
}
