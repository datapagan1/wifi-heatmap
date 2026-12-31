package dev.datapagan.heatmap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import dev.datapagan.heatmap.rendering.load
import dev.datapagan.heatmap.rendering.loadPdf
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun pdfPageSelectionIsBoundedAndRejectsOutOfRange() {
        val file = File.createTempFile("pages", ".pdf", app.cacheDir)
        val doc = PdfDocument()
        try {
            val first = doc.startPage(PdfDocument.PageInfo.Builder(300, 100, 1).create())
            first.canvas.drawColor(Color.RED)
            doc.finishPage(first)
            val second = doc.startPage(PdfDocument.PageInfo.Builder(100, 300, 2).create())
            second.canvas.drawColor(Color.BLUE)
            doc.finishPage(second)
            file.outputStream().use(doc::writeTo)
        } finally {
            doc.close()
        }
        fun page(number: Int) =
            loadPdf(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), number)
        val first = page(1)
        val second = page(2)
        assertEquals(2400, first.width)
        assertEquals(800, first.height)
        assertEquals(800, second.width)
        assertEquals(2400, second.height)
        assertEquals(Color.RED, first.getPixel(100, 100))
        assertEquals(Color.BLUE, second.getPixel(100, 100))
        assertTrue(runCatching { page(0) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { page(3) }.exceptionOrNull() is IllegalArgumentException)
        first.recycle()
        second.recycle()
    }

    @Test
    fun rotatedJpegUsesDisplayedOrientation() {
        val b = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.GREEN)
        val bytes =
            ByteArrayOutputStream()
                .also {
                    assertTrue(b.compress(Bitmap.CompressFormat.JPEG, 95, it))
                }
                .toByteArray()
        b.recycle()
        // JPEG APP1 Exif, little-endian TIFF, orientation 6 (rotate 90 degrees clockwise).
        val exif =
            "ffe1002245786966000049492a0008000000010012010300010000000600000000000000"
                .hexToByteArray()
        val file = File.createTempFile("rotated", ".jpg", app.cacheDir)
        file.outputStream().use {
            it.write(bytes, 0, 2)
            it.write(exif)
            it.write(bytes, 2, bytes.size - 2)
        }
        val rotated = app.contentResolver.load(Uri.fromFile(file), 1)
        assertEquals(60, rotated.width)
        assertEquals(120, rotated.height)
        rotated.recycle()
    }
}
