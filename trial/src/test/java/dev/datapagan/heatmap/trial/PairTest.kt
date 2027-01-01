package dev.datapagan.heatmap.trial

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

private const val GAP = 33_000_000L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairTest {
    private val first = List(100) { it * GAP }

    @Test
    fun `a constant offset is found in every pair`() {
        val second = first.map { it + 2_000_000 }
        assertEquals(List(100) { 2_000_000L }, match(first, second))
        val lines = matchText(first, second)
        assertTrue("Pairs: 100. Without partner: 0 of the first lens, 0 of the second" in lines[0])
        assertTrue("median 2.000 ms, 5 to 95% 2.000 to 2.000 ms" in lines[1])
        assertTrue("largest jump between pairs 0.000 ms" in lines[1])
    }

    @Test
    fun `jitter keeps the pairs and shows as a range`() {
        val second = first.mapIndexed { i, t -> t + (i % 5 - 2) * 1_000_000L }
        assertEquals(100, match(first, second).size)
        val line = matchText(first, second)[1]
        assertTrue("median 0.000 ms, 5 to 95% -2.000 to 2.000 ms" in line)
        assertTrue("largest jump between pairs 4.000 ms" in line)
        assertEquals(
            "Distance from that median: median 1.000 ms, 95th percentile 2.000 ms",
            matchText(first, second)[2],
        )
    }

    @Test
    fun `dropped pictures of one lens stay without partner`() {
        val second = first.filterIndexed { i, _ -> i % 10 != 3 }.map { it - 1_000_000 }
        assertEquals(List(90) { -1_000_000L }, match(first, second))
        assertTrue("10 of the first lens, 0 of the second" in matchText(first, second)[0])
    }

    @Test
    fun `no pictures give no pairs and no made-up numbers`() {
        assertEquals(
            listOf("Pairs: 0. Without partner: 100 of the first lens, 0 of the second"),
            matchText(first, emptyList()),
        )
        val lines = lensText("2", emptyList(), emptyList())
        assertTrue("0 pictures, unknown per second, frame gap unknown" in lines[0])
        assertTrue(
            gyroText(emptyList(), 0.0, DoubleArray(3), false)[1].endsWith(
                "not known to share a clock"
            )
        )
    }

    @Test
    fun `rate, exact result times and missing values of one lens`() {
        val shots = first.map { Shot(it, mapOf("Exposure ms" to 10.0, "Focus dioptre" to null), 1) }
        val lines = lensText("5", first, shots)
        assertTrue("100 pictures, 30.3 per second, frame gap median 33.000 ms" in lines[0])
        assertTrue(lines[1].endsWith("100 of 100"))
        assertTrue(lines[2].endsWith("on 100 times"))
        assertTrue("  Exposure ms: median 10.000, range 10.000 to 10.000" in lines)
        assertTrue("  Focus dioptre: missing" in lines)
    }

    @Test
    fun `the widest two lenses with a common size are chosen`() {
        val vga = Size(640, 480)
        val hd = Size(1280, 720)
        val tele = Lens("6", 29.0, setOf(vga, hd))
        val main = Lens("5", 74.0, setOf(vga, hd))
        val wide = Lens("2", 104.0, setOf(vga, hd))
        assertEquals(Choice("2", "5", vga), choosePair(listOf(tele, main, wide)))
        val other = Lens("2", 104.0, setOf(Size(320, 240)))
        assertEquals(Choice("5", "6", vga), choosePair(listOf(tele, main, other)))
        val large = Lens("5", 74.0, setOf(hd, Size(1920, 1080)))
        assertEquals(Choice("2", "5", hd), choosePair(listOf(large, wide)))
        assertNull(choosePair(listOf(main, other)))
        assertNull(choosePair(listOf(main, Lens("7", null, setOf(vga)))))
    }

    @Test
    fun `lens distance is in millimetres or missing`() {
        val distance = distanceMm(floatArrayOf(0f, 0f, 0f), floatArrayOf(0.003f, 0.004f, 0f))
        assertEquals(5.0, distance!!, 0.001)
        assertNull(distanceMm(null, floatArrayOf(0f, 0f, 0f)))
    }

    private val screen = Robolectric.buildActivity(PairActivity::class.java).setup().get()

    private fun texts(view: View = screen.window.decorView): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else listOfNotNull(view as? TextView)

    private fun buttons() = texts().filter { it is Button && "Measure" in it.text }

    private fun shown() = texts().first { it !is Button }.text.toString()

    @Test
    fun `a refused permission is said and nothing runs`() {
        buttons().first().performClick()
        val asked = shadowOf(screen).lastRequestedPermission
        assertEquals(Manifest.permission.CAMERA, asked.requestedPermissions.single())
        screen.onRequestPermissionsResult(
            asked.requestCode,
            asked.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        ShadowLooper.idleMainLooper()
        assertTrue("Camera permission refused. Nothing was measured." in shown())
        assertTrue(buttons().all { it.isEnabled })
    }

    @Test
    fun `no joined camera is said and the buttons work again`() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        repeat(2) {
            buttons().last().performClick()
            val end = System.nanoTime() + 30_000_000_000
            do {
                Thread.sleep(20)
                ShadowLooper.idleMainLooper()
            } while (!buttons().first().isEnabled && System.nanoTime() < end)
            assertTrue("No rear camera joins two lenses" in shown())
            assertTrue(buttons().all { it.isEnabled })
        }
    }
}
