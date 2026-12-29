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
    fun csvEscapesTextFields() {
        val target = "a,\"b\"\nc"
        val s =
            Survey(
                samples =
                    listOf(
                        Sample(Pt(1f, 2f), rssi = -65, target = target),
                        Sample(Pt(1f, 2f), target = "=1+1"),
                    )
            )
        val rows = parse(StringWriter().also { csv(s, true, it) }.toString())
        val (header, first, second) = rows
        fun List<String>.field(name: String) = this[header.indexOf(name)]
        assertEquals(3, rows.size)
        assertEquals(target, first.field("target"))
        assertEquals("-65", first.field("rssi_dbm"))
        assertEquals("", first.field("bssid"))
        assertEquals("'=1+1", second.field("target"))
        assertEquals("", second.field("rssi_dbm"))
    }

    private fun parse(csv: String): List<List<String>> {
        val rows = mutableListOf(mutableListOf<String>())
        Regex("(\"(?:[^\"]|\"\")*\"|[^,\n]*)([,\n])").findAll(csv).forEach {
            val (field, end) = it.destructured
            rows.last() +=
                if (field.startsWith('"')) field.drop(1).dropLast(1).replace("\"\"", "\"")
                else field
            if (end == "\n") rows += mutableListOf<String>()
        }
        return rows.dropLast(1)
    }

    @Test
    fun identifiersStayOutOfExports() = runBlocking {
        val secrets = listOf("aa:bb:cc:dd:ee:ff", "secret.example")
        val sample = Sample(Pt(6f, 4.5f), rssi = -65, bssid = secrets[0], target = secrets[1])
        val s = Survey(samples = listOf(sample))
        val png = ByteArrayOutputStream()
        png(Floor("Home", "Test"), s, null, Layer.Signal, 2f, .8f, png)
        listOf(
                StringWriter().also { csv(s, false, it) }.toString(),
                StringWriter().also { ply(s, null, it) }.toString(),
                png.toString("ISO_8859_1"),
            )
            .forEach { out -> secrets.forEach { assertFalse(it in out) } }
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
