package dev.datapagan.heatmap.viewer

import android.graphics.Bitmap
import android.graphics.Color
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelTextureTest {
    @Test
    fun sharedHeatRasterAndImportedPlanStayAligned() = runBlocking {
        val survey = Survey(samples = listOf(Sample(Pt(.5f, .5f), rssi = -60)))
        val floor =
            Floor(
                "Fixture",
                "Grid",
                width = 4f,
                height = 2f,
                image = true,
                surveys = listOf(survey),
            )
        val image = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
        for (x in 0..3) {
            image.setPixel(x, 0, Color.BLUE)
            image.setPixel(x, 1, Color.YELLOW)
        }
        try {
            val result =
                modelTexture(floor, survey, image, ModelStyle(Layer.Signal, .6f, 1f, Color.WHITE))
            assertEquals(512, result.width)
            assertEquals(256, result.height)
            fun pixel(x: Int, y: Int) = result.pixels[y * result.width + x]
            assertEquals(Color.BLACK or Layer.Signal.rgb(-60f), pixel(64, 64))
            assertEquals(Color.BLUE, pixel(448, 32))
            assertEquals(Color.YELLOW, pixel(448, 224))
        } finally {
            image.recycle()
        }
    }
}
