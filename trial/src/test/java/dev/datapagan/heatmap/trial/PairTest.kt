package dev.datapagan.heatmap.trial

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
    private val times = List(100) { it * GAP }

    private fun shot(time: Long, exposure: Double? = 10.0) =
        Shot(time, mapOf(EXPOSURE to exposure, "Focus dioptre" to null), 1)

    /** With exactly one picture for every result, unless said otherwise. */
    private fun text(
        all: List<Map<String, Shot>>,
        images: Map<String, List<Long>> =
            listOf("2", "5").associateWith { id -> all.mapNotNull { it[id]?.time } },
    ) = captureText("2", "5", all, images)

    private fun captures(offset: (Int) -> Long) = times.mapIndexed { i, t ->
        mapOf("2" to shot(t), "5" to shot(t + offset(i)))
    }

    @Test
    fun `an offset near a whole frame is not folded to the next frame`() {
        val lines = text(captures { 31_000_000 })
        assertTrue("With both results: 100. Missing one lens: 0. Missing both: 0" in lines[0])
        assertTrue("(100 captures): median 31.000 ms, 5 to 95% 31.000 to 31.000 ms" in lines[1])
        assertTrue("largest jump between captures 0.000 ms" in lines[1])
    }

    @Test
    fun `jitter shows as a range and a distance from the median`() {
        val lines = text(captures { (it % 5 - 2) * 1_000_000L })
        assertTrue("median 0.000 ms, 5 to 95% -2.000 to 2.000 ms" in lines[1])
        assertTrue("largest jump between captures 4.000 ms" in lines[1])
        assertEquals(
            "  Distance from that median: median 1.000 ms, 95th percentile 2.000 ms",
            lines[2],
        )
    }

    @Test
    fun `a capture without one lens's result is counted and not compared`() {
        val all = captures { 2_000_000 }.mapIndexed { i, c -> if (i % 10 == 3) c - "5" else c }
        val lines = text(all + emptyMap())
        assertTrue("101. With both results: 90. Missing one lens: 10. Missing both: 1" in lines[0])
        assertTrue("(90 captures): median 2.000 ms" in lines[1])
    }

    @Test
    fun `unequal exposures move the midpoint and not the start`() {
        val all = times.map { mapOf("2" to shot(it), "5" to shot(it, 30.0)) }
        val lines = text(all)
        assertTrue(
            lines[1].startsWith("Results only, exposure starts") && "median 0.000 ms" in lines[1]
        )
        assertTrue(
            lines[3].startsWith("Results only, exposure midpoints") &&
                "median 10.000 ms" in lines[3]
        )
        val unknown = text(listOf(mapOf("2" to shot(0), "5" to shot(0, null))))
        assertEquals(
            "Both pictures, exposure midpoints, second minus first: missing",
            unknown.last(),
        )
    }

    @Test
    fun `missing and duplicate picture times are counted`() {
        val images = times.drop(2) + times.last()
        val lines = lensText("5", images, times.map { shot(it) })
        assertTrue("exactly its time: 97. Pictures without a result: 0" in lines[1])
        assertTrue("Results without a picture: 2. Duplicate picture times: 1" in lines[1])
        val stray = lensText("5", listOf(1L), listOf(shot(0)))
        assertTrue(
            "time: 0. Pictures without a result: 1. Results without a picture: 1" in stray[1]
        )
    }

    @Test
    fun `a pair counts as proven only with one picture and one result from each lens`() {
        val all = captures { 2_000_000 }
        val one = times
        val two = times.map { it + 2_000_000 }
        fun proven(a: List<Long>, b: List<Long>, of: List<Map<String, Shot>> = all) =
            text(of, mapOf("2" to a, "5" to b)).takeLast(3)
        assertTrue(proven(one, two)[0].endsWith("lens: 100 of 100"))
        assertTrue("(100 captures): median 2.000 ms" in proven(one, two)[1])
        val lost = text(all, mapOf("2" to one, "5" to two.drop(1)))
        assertTrue("With both results: 100" in lost[0])
        assertTrue(lost.any { it.endsWith("lens: 99 of 100") })
        assertTrue(proven(one + one[7], two)[0].endsWith("lens: 99 of 100"))
        // Two captures with the same result time: neither picture is clearly theirs.
        assertTrue(proven(one, two, all + all[7])[0].endsWith("lens: 99 of 101"))
        val twice = lensText("2", one, (all + all[7]).map { it.getValue("2") })
        assertTrue("its time: 99." in twice[1] && twice[1].endsWith("Duplicate result times: 1"))
        assertTrue(text(all, emptyMap()).last().endsWith("missing"))
    }

    @Test
    fun `no captures give no made-up numbers`() {
        assertEquals(
            listOf(
                "Results only, exposure starts, second minus first: missing",
                "Results only, exposure midpoints, second minus first: missing",
                "Captures with exactly one picture from each lens: 0 of 0",
                "Both pictures, exposure midpoints, second minus first: missing",
            ),
            text(emptyList()).drop(1),
        )
        val lines = lensText("2", emptyList(), emptyList())
        assertTrue("0 pictures, unknown per second, frame gap unknown" in lines[0])
        assertEquals(
            listOf(
                "Gyroscope (none): 0 samples",
                "Gyroscope and camera are not known to share a clock",
            ),
            gyroText(Turns(), false),
        )
    }

    @Test
    fun `rate and missing values of one lens`() {
        val lines = lensText("5", times, times.map { shot(it) })
        assertTrue("100 pictures, 30.3 per second, frame gap median 33.000 ms" in lines[0])
        assertTrue(lines[2].endsWith("on 100 times"))
        assertTrue("  Exposure ms: median 10.000, range 10.000 to 10.000 (100 of 100)" in lines)
        assertTrue("  Focus dioptre: missing (0 of 100)" in lines)
    }

    @Test
    fun `only the uncalibrated gyroscope reports drift`() {
        val values = floatArrayOf(0f, 0f, 1f, 0.5f, 0f, 0f)
        val turns = Turns().apply { kind = "uncalibrated" }
        turns.add(0, values)
        val lines = gyroText(turns, true)
        assertTrue(lines[0].startsWith("Gyroscope (uncalibrated): 1 samples"))
        assertTrue("(x, y, z: 28.648, 0.000, 0.000)" in lines[1])
        val calibrated = Turns().apply { kind = "calibrated" }
        calibrated.add(0, values)
        assertNull(calibrated.drift)
    }

    private class Thing : AutoCloseable {
        var closed = 0

        override fun close() {
            closed++
        }
    }

    @Test
    fun `what arrives after a timeout is closed`() {
        val awaited = Awaited<Thing>()
        assertThrows(ExecutionException::class.java) { awaited.await("testing", 1) }
        val late = Thing()
        awaited.arrive(late)
        assertEquals(1, late.closed)
    }

    @Test
    fun `stop before the camera opens ends the wait and closes the late camera`() {
        val awaited = Awaited<Thing>()
        awaited.fail(CancellationException())
        assertThrows(CancellationException::class.java) { awaited.await("testing") }
        val late = Thing()
        awaited.arrive(late)
        awaited.close()
        assertEquals(1, late.closed)
    }

    @Test
    fun `stop after the camera opened leaves it to be closed once`() {
        val awaited = Awaited<Thing>()
        val thing = Thing()
        awaited.arrive(thing)
        awaited.fail(CancellationException())
        assertEquals(thing, awaited.await("testing"))
        awaited.close()
        assertEquals(1, thing.closed)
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
    fun `lens distance needs one reference and finite positions`() {
        val a = floatArrayOf(0f, 0f, 0f)
        val b = floatArrayOf(0.003f, 0.004f, 0f)
        fun said(x: FloatArray?, y: FloatArray?, from: Int?, other: Int?) =
            distanceText(x, y, from, other).substringAfter(": ")
        assertEquals("5.00 mm", said(a, b, 0, 0))
        assertEquals("a position is missing", said(null, b, 0, 0))
        assertEquals("a position is not three finite numbers", said(a, floatArrayOf(1f), 0, 0))
        val broken = floatArrayOf(Float.NaN, 0f, 0f)
        assertEquals("a position is not three finite numbers", said(broken, b, 0, 0))
        assertEquals("a position reference is missing", said(a, b, null, null))
        assertEquals("the position references differ", said(a, b, 0, 1))
        val undefined = CameraMetadata.LENS_POSE_REFERENCE_UNDEFINED
        assertEquals("the position reference is undefined", said(a, b, undefined, undefined))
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
