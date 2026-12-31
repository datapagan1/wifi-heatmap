package dev.datapagan.heatmap

import android.app.Application
import android.graphics.*
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.datapagan.heatmap.rendering.load
import dev.datapagan.heatmap.rendering.png
import java.io.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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

    @Test
    fun csvNeutralizesFormulaPrefixes() {
        val targets =
            listOf(
                "=1",
                "+1",
                "-1",
                "@A1",
                "\t=1",
                "\r=1",
                "\n=1+1",
                "\uFF1D1+1",
                "\uFF0B1",
                "\uFF0D1",
                "\uFF20A1",
            )
        val s = Survey(samples = targets.map { Sample(Pt(1f, 2f), target = it) })
        val rows = parse(StringWriter().also { csv(s, true, it) }.toString())
        val column = rows[0].indexOf("target")
        assertEquals(targets.map { "'$it" }, rows.drop(1).map { it[column] })
    }

    @Test
    fun overlappingExportsKeepTheirOwnFormat() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = Maps(app)
        val s =
            Survey(
                samples =
                    listOf(
                        Sample(Pt(1f, 2f), rssi = -65, frequency = 2412),
                        Sample(Pt(2f, 1f), rssi = -80, frequency = 5180),
                    )
            )
        val request =
            ExportRequest(
                "CSV",
                Floor("Home", "Test"),
                s,
                null,
                Layer.Signal,
                Prefs(),
                1f,
                band = "5 GHz",
            )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(2)
        fun sink(uri: Uri, gate: CountDownLatch?) =
            object : ByteArrayOutputStream() {
                    var open = true

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (gate != null) {
                            entered.countDown()
                            check(gate.await(10, TimeUnit.SECONDS))
                        }
                        super.write(b, off, len)
                    }

                    override fun close() {
                        if (open) closed.countDown()
                        open = false
                    }
                }
                .also { shadowOf(app.contentResolver).registerOutputStream(uri, it) }
        val firstUri = Uri.parse("content://test/first")
        val secondUri = Uri.parse("content://test/second")
        val first = sink(firstUri, release)
        val second = sink(secondUri, null)
        vm.export(firstUri, request)
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        vm.export(secondUri, request.copy(kind = "Wi-Fi"))
        release.countDown()
        assertTrue(closed.await(10, TimeUnit.SECONDS))
        assertTrue(first.toString().startsWith("time_ms,"))
        assertTrue(second.toString().startsWith("ply\n"))
        // Raw exports preserve both bands even when the map is filtered.
        assertEquals(3, parse(first.toString()).size)
        assertTrue(second.toString().contains("element vertex 2\n"))
    }

    @Test
    fun laterExportDoesNotOverwriteUnseenFailure() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = Maps(app)
        val s = Survey(samples = listOf(Sample(Pt(1f, 2f), rssi = -65)))
        val request =
            ExportRequest("CSV", Floor("Home", "Test"), s, null, Layer.Signal, Prefs(), 1f)
        val failingUri = Uri.parse("content://test/failing")
        val workingUri = Uri.parse("content://test/working")
        val closed = CountDownLatch(1)
        shadowOf(app.contentResolver)
            .registerOutputStream(
                failingUri,
                object : OutputStream() {
                    override fun write(b: Int) = throw IOException("disk full")
                },
            )
        shadowOf(app.contentResolver)
            .registerOutputStream(
                workingUri,
                object : ByteArrayOutputStream() {
                    override fun close() = closed.countDown()
                },
            )
        fun idleUntil(done: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done()) {
                check(System.nanoTime() < end)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        val failure = "Could not save the CSV export. The file may be incomplete."
        vm.export(failingUri, request)
        idleUntil { vm.error.value == failure }
        val second = vm.export(workingUri, request.copy(kind = "Wi-Fi"))
        assertTrue(closed.await(10, TimeUnit.SECONDS))
        // The second export is now either waiting on vm.error or finished.
        idleUntil { second.isCompleted || vm.error.subscriptionCount.value > 0 }
        assertEquals(failure, vm.error.value)
        vm.error.value = null
        idleUntil { second.isCompleted }
        assertEquals("Wi-Fi PLY export saved.", vm.error.value)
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
    fun identifiersOnlyAppearInOptedInCsvNeverTheNetworkName() {
        val bssid = "aa:bb:cc:dd:ee:ff"
        val target = "private.example"
        val ssid = "Private network"
        val survey =
            Survey(
                ssid = ssid,
                samples = listOf(Sample(Pt(1f, 2f), rssi = -65, bssid = bssid, target = target)),
            )
        val off = StringWriter().also { csv(survey, false, it) }.toString()
        val on = StringWriter().also { csv(survey, true, it) }.toString()
        assertFalse("bssid" in off)
        assertFalse("target" in off)
        assertFalse(bssid in off)
        assertFalse(target in off)
        val rows = parse(on)
        val header = rows.first()
        assertEquals(bssid, rows[1][header.indexOf("bssid")])
        assertEquals(target, rows[1][header.indexOf("target")])
        assertFalse(ssid in off)
        assertFalse(ssid in on)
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
