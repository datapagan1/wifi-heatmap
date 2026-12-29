package dev.datapagan.heatmap

import android.graphics.*
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExportTest {
    private val context
        get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun layerPng() = runBlocking {
        val s = Survey(samples = listOf(Sample(Pt(6f, 4.5f), rssi = -65)))
        val out = ByteArrayOutputStream()
        png(Floor("Home", "Test"), s, null, Layer.Signal, 2f, .8f, out)
        val image = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
        assertEquals(2160, image.width)
        assertEquals(Color.WHITE, image.getPixel(110, 220))
        assertNotEquals(Color.WHITE, image.getPixel(1050, 930))
    }

    @Test
    fun importImage() {
        val tmp = File(context.cacheDir, "test.png")
        val b = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.GREEN)
        tmp.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val bitmap = context.contentResolver.load(Uri.fromFile(tmp), 1)
        assertEquals(120, bitmap.width)
        assertEquals(Color.GREEN, bitmap.getPixel(5, 5))
    }
}
