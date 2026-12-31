package dev.datapagan.heatmap

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.datapagan.heatmap.plan.Legend
import dev.datapagan.heatmap.plan.PlanCanvas
import dev.datapagan.heatmap.rendering.Field
import dev.datapagan.heatmap.rendering.compare
import dev.datapagan.heatmap.rendering.heat
import dev.datapagan.heatmap.rendering.png
import java.io.ByteArrayOutputStream
import kotlin.math.min
import kotlin.math.roundToInt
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
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeatmapPresentationTest {
    @get:Rule val ui = createComposeRule()

    private val floor = Floor("Fixture", "Grid", width = 4f, height = 2f)
    private val allMetrics =
        Sample(
            Pt(.5f, .5f),
            rssi = -65,
            ping = 25f,
            loss = 10f,
            down = 60f,
            up = 30f,
            frequency = 2412,
        )
    private val signalOnly = Sample(Pt(3.5f, 1.5f), rssi = -75, frequency = 5180)
    private val survey = Survey(samples = listOf(allMetrics, signalOnly))

    @Test
    fun rasterAndPngUseLayerColorsAndLeaveUnsupportedAreasBlank() = runBlocking {
        for (layer in Layer.entries) {
            val expectedColor = Color.BLACK or layer.rgb(layer.read(allMetrics)!!)
            val raster = heat(floor, survey, layer, .6f, 4)
            assertEquals(expectedColor, raster.image.getPixel(0, 0))
            assertEquals(Color.TRANSPARENT, raster.image.getPixel(3, 0))
            if (layer != Layer.Signal) assertEquals(Color.TRANSPARENT, raster.image.getPixel(3, 1))

            val out = ByteArrayOutputStream()
            png(floor, survey, null, layer, .6f, 1f, out)
            val bytes = out.toByteArray()
            val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(Color.BLACK, image.getPixel(330, 430)) // measured marker
            assertEquals(expectedColor, image.getPixel(350, 430))
            assertEquals(Color.WHITE, image.getPixel(1830, 430)) // unsupported
            if (layer != Layer.Signal) assertEquals(Color.WHITE, image.getPixel(1830, 930))
            val legendRow = image.height - 105
            assertEquals(Color.BLACK or layer.rgb(layer.poor), image.getPixel(310, legendRow))
            assertEquals(Color.BLACK or layer.rgb(layer.good), image.getPixel(959, legendRow))
            assertLegendText(image, layer)
            assertBandRow(image, bands(layer))
            image.recycle()
            raster.image.recycle()
        }
    }

    // Check the rendered text, not just the colors, against the public legend contract.
    private fun assertLegendText(image: Bitmap, layer: Layer) {
        val (leftWord, rightWord) =
            when (layer) {
                Layer.Signal -> "Weak" to "Strong"
                Layer.Ping,
                Layer.Loss -> "Poor" to "Good"
                Layer.Download,
                Layer.Upload -> "Slow" to "Fast"
            }
        val (leftValue, rightValue) =
            when (layer) {
                Layer.Signal -> "-90 dBm" to "-40 dBm"
                Layer.Ping -> "100 ms" to "0 ms"
                Layer.Loss -> "30 %" to "0 %"
                Layer.Download -> "0 Mbps" to "100 Mbps"
                Layer.Upload -> "0 Mbps" to "50 Mbps"
            }
        val expected = Bitmap.createBitmap(image.width, 100, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.textSize = 36f
        val canvas = Canvas(expected)
        canvas.drawColor(Color.WHITE)
        canvas.drawText(leftWord, 80f, 40f, paint)
        canvas.drawText(rightWord, 990f, 40f, paint)
        canvas.drawText(leftValue, 80f, 80f, paint)
        canvas.drawText(rightValue, 990f, 80f, paint)
        // The middle strip contains the color ramp, so compare only the text on each side.
        for ((x, width) in listOf(0 to 310, 960 to (image.width - 960))) {
            val actual = Bitmap.createBitmap(image, x, image.height - 170, width, 100)
            val reference = Bitmap.createBitmap(expected, x, 0, width, 100)
            assertTrue("$layer legend text at x=$x", actual.sameAs(reference))
            actual.recycle()
            reference.recycle()
        }
        expected.recycle()
    }

    // Only the Signal layer includes the second, 5 GHz reading.
    private fun bands(layer: Layer) =
        if (layer == Layer.Signal) "Mixed bands: 2.4 and 5 GHz" else "2.4 GHz"

    // The strip under the PNG legend holds exactly the label, or nothing.
    private fun assertBandRow(image: Bitmap, label: String?) {
        val expected = Bitmap.createBitmap(image.width, 90, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.textSize = 36f
        val canvas = Canvas(expected)
        canvas.drawColor(Color.WHITE)
        label?.let { canvas.drawText(it, 80f, 55f, paint) }
        assertTrue(
            Bitmap.createBitmap(image, 0, image.height - 80, image.width, 80)
                .sameAs(Bitmap.createBitmap(expected, 0, 10, image.width, 80))
        )
    }

    @Test
    fun fadedCoverageMatchesFieldAndComparisonUsesWeakerSupport() = runBlocking {
        val base = Floor("Fixture", "Grid", width = 4f, height = 1f)
        val before = Survey(samples = listOf(Sample(Pt(.5f, .5f), rssi = -60)))
        val after = Survey(samples = listOf(Sample(Pt(1.5f, .5f), rssi = -50)))
        val radius = .94f
        val p = Pt(1.5f, .5f)
        val field = Field(Layer.Signal, before.samples, emptyList(), radius)
        val estimate = field.estimate(p)!!
        val expectedAlpha = (estimate.support * 255).roundToInt()
        assertTrue(expectedAlpha in 1..254)
        val raster = heat(base, before, Layer.Signal, radius, 4)
        val change = base.compare(after, before, Layer.Signal, radius, 4)
        assertEquals(expectedAlpha, Color.alpha(raster.image.getPixel(1, 0)))
        assertEquals(expectedAlpha, Color.alpha(change.image.getPixel(1, 0)))
        assertEquals(Color.TRANSPARENT, raster.image.getPixel(2, 0))
        assertEquals(Color.TRANSPARENT, change.image.getPixel(2, 0))
        val out = ByteArrayOutputStream()
        png(base, before, null, Layer.Signal, radius, 1f, out)
        val bytes = out.toByteArray()
        val exported = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val color = exported.getPixel(830, 430)
        val rgb = Layer.Signal.rgb(estimate.value)
        for (shift in listOf(0, 8, 16)) {
            val channel = (rgb shr shift) and 255
            val blended = (255 + (channel - 255) * estimate.support).roundToInt()
            assertEquals(blended.toDouble(), ((color shr shift) and 255).toDouble(), 5.0)
        }
        exported.recycle()
        raster.image.recycle()
        change.image.recycle()
    }

    @Test
    fun filteredPngLimitsHeatAndMarkersAndKeepsFilterOnEmptyLayer() = runBlocking {
        for (layer in listOf(Layer.Signal, Layer.Upload)) {
            val out = ByteArrayOutputStream()
            png(floor, survey, null, layer, .6f, 1f, out, band = "5 GHz")
            val image = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
            assertEquals(Color.WHITE, image.getPixel(330, 430))
            assertEquals(Color.WHITE, image.getPixel(350, 430))
            val marker = if (layer == Layer.Signal) Color.BLACK else Color.WHITE
            assertEquals(marker, image.getPixel(1830, 930))
            assertBandRow(image, "Filter: 5 GHz")
            image.recycle()
        }
    }

    @Test
    fun emptyLayerPngHasNoBandLabel() = runBlocking {
        val out = ByteArrayOutputStream()
        png(floor, Survey(samples = listOf(signalOnly)), null, Layer.Upload, .6f, 1f, out)
        val bytes = out.toByteArray()
        assertBandRow(BitmapFactory.decodeByteArray(bytes, 0, bytes.size), null)
    }

    @Test
    fun appLegendUnitsAndMarkersFollowSelectedLayer() {
        val selected = mutableStateOf(Layer.Signal)
        val labels =
            mapOf(
                Layer.Signal to ("-90 dBm" to "-40 dBm"),
                Layer.Ping to ("100 ms" to "0 ms"),
                Layer.Loss to ("30 %" to "0 %"),
                Layer.Download to ("0 Mbps" to "100 Mbps"),
                Layer.Upload to ("0 Mbps" to "50 Mbps"),
            )
        ui.setContent {
            HeatTheme(Prefs(theme = "Light", dynamic = false)) {
                Column(Modifier.width(240.dp)) {
                    PlanCanvas(
                        Modifier.size(240.dp, 120.dp),
                        floor,
                        survey,
                        null,
                        null,
                        1f,
                        null,
                        false,
                        true,
                        selected.value,
                        0,
                    ) {}
                    Legend(selected.value, survey.samples)
                }
            }
        }
        for (layer in Layer.entries) {
            ui.runOnIdle { selected.value = layer }
            val (poor, good) = labels.getValue(layer)
            ui.onNodeWithText(poor).assertIsDisplayed()
            ui.onNodeWithText(good).assertIsDisplayed()
            ui.onNodeWithText(bands(layer)).assertIsDisplayed()
            val bitmap =
                ui.onNodeWithContentDescription("Floor plan", substring = true)
                    .captureToImage()
                    .asAndroidBitmap()
            val k = .87f * min(bitmap.width / 4f, bitmap.height / 2f)
            fun x(p: Pt) = (bitmap.width / 2f + (p.x - 2f) * k).roundToInt()
            fun y(p: Pt) = (bitmap.height / 2f + (p.y - 1f) * k).roundToInt()
            assertEquals(
                Color.BLACK or layer.rgb(layer.read(allMetrics)!!),
                bitmap.getPixel(x(allMetrics.p), y(allMetrics.p)),
            )
            val other = bitmap.getPixel(x(signalOnly.p), y(signalOnly.p))
            if (layer == Layer.Signal) {
                assertEquals(Color.BLACK or layer.rgb(signalOnly.rssi!!.toFloat()), other)
            } else {
                // With raster and grid disabled, the missing metric's location is the background.
                assertEquals(bitmap.getPixel(x(signalOnly.p) - 10, y(signalOnly.p)), other)
            }
        }
    }
}
