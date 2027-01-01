package dev.datapagan.heatmap.trial

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MS = 1_000_000L

class TapeTest {
    private val lens = Pinhole(100.0, 100.0, 50.0, 50.0)
    private val ahead = Vec(0.0, 0.0, -1.0)
    private var time = 0L

    private fun grid(confidence: (Int, Int) -> Int = { _, _ -> 255 }, mm: (Int, Int) -> Int) =
        DepthGrid(100, 100, mm, confidence)

    private fun TapeRun.see(x: Double, y: Double = 0.0) =
        frame(++time * MS, CameraAt(Vec(x, y, 0.0), ahead))

    /** Tap, then rest at [x] until the mark is there. */
    private fun TapeRun.rest(x: Double) {
        tap()
        repeat(REST_FRAMES) { see(x) }
    }

    @Test
    fun `a tilted plane has its perpendicular distance and angle`() {
        // Turned about both image axes, so that the normal has no zero part.
        val tilt = 30 * PI / 180
        val normal = Vec(sin(tilt) * .6, sin(tilt) * .8, cos(tilt))
        val pixels =
            centralPixels(
                grid { col, row ->
                    val x = (col + .5 - lens.cx) / lens.fx
                    val y = (row + .5 - lens.cy) / lens.fy
                    Math.round(2000 / normal.dot(Vec(x, y, 1.0))).toInt()
                },
                lens,
            )
        // A disk with a radius of 15 pixels.
        assertEquals(pixels.size.toDouble(), PI * 15 * 15, 20.0)
        val fit = fitPlane(pixels.map { it.point })
        assertEquals(2.0, fit.distance, .001)
        assertEquals(30.0, fit.angle, .1)
        assertTrue(fit.residual < .001)
        assertTrue(fit.wide)
        assertEquals(2 / cos(tilt), quantile(pixels.map { it.point.z }, .5)!!, .01)
    }

    @Test
    fun `an upright strip one centimetre across says no direction`() {
        val strip = List(200) { Vec((it % 2) * .01, it * .002, 2.0 + (it % 3) * .001) }
        val fit = fitPlane(strip)
        assertFalse(fit.wide)
        assertEquals(.005, fit.spreadSmall, .0005)
        assertTrue(fit.spreadLarge > .1)
    }

    @Test
    fun `a lost frame voids its leg, and at a rest both legs there`() {
        val run = TapeRun(1, 60)
        run.rest(0.0)
        run.frame(++time * MS, null)
        run.see(.3)
        run.rest(.6)
        run.see(.3)
        run.tap()
        run.frame(++time * MS, null)
        run.frame(++time * MS, null)
        repeat(REST_FRAMES) { run.see(0.0) }
        run.rest(.6)
        val lines = run.report("").lines()
        assertTrue(lines.none { it.startsWith("depth ") })
        val legs = lines.filter { it.startsWith("leg ") }
        assertTrue("void=yes lost=1 " in legs[0])
        assertTrue("void=yes lost=2 " in legs[1])
        assertTrue("void=yes lost=2 " in legs[2])
    }

    @Test
    fun `travel is straight and sideways is the farthest the path left that line`() {
        val run = TapeRun(1, 60)
        run.rest(0.0)
        for (i in 1..59) run.see(i * .01, if (i % 2 == 0) .004 else -.01)
        run.rest(.6)
        val leg = run.report("").lines().single { it.startsWith("leg ") }
        assertTrue(leg, "travel_mm=600.0 sideways_mm=10.0 heading_deg=0.0 rest_mm=0.0/0.0" in leg)
    }

    @Test
    fun `each band keeps its confidence and needs thirty points`() {
        val run = TapeRun(2, 60)
        run.rest(0.0)
        // Rows 45 and 46 give 60 points at 128, row 50 gives 29 at 192, the rest is at 1.
        val sure = { col: Int, row: Int ->
            when {
                row == 45 || row == 46 -> 128
                row == 50 && col < 64 -> 192
                else -> 1
            }
        }
        val pixels = centralPixels(grid(sure) { _, _ -> 2000 }, lens)
        assertEquals(29, pixels.count { it.confidence == 192 })
        val start = time * MS
        run.image(Kind.RAW, start + 20 * MS, start + 50 * MS) { pixels }
        run.image(Kind.RAW, start + 20 * MS, start + 60 * MS) { pixels }
        run.missing(Kind.SMOOTH)
        run.rest(.6)
        val lines = run.report("").lines()
        fun band(name: String) = lines.single { "band=$name " in it }
        assertTrue("images=1 few=0" in band("raw_all"))
        assertTrue("points=${pixels.size}" in band("raw_all"))
        assertTrue("images=1 few=0" in band("raw_128"))
        assertTrue("points=${pixels.count { it.confidence >= 128 }}" in band("raw_128"))
        assertTrue("images=0 few=1 axial_m=- iqr_mm=- plane_m=- wide=0" in band("raw_192"))
        assertTrue("images=0 few=0" in band("smooth"))
        assertEquals(
            listOf(
                "images kind=raw new=1 used=1 edge=0 old=1 missing=0 invalid=0 unpaired=0 same=0 lag_ms=30/30/30",
                "images kind=smooth new=0 used=0 edge=0 old=0 missing=1 invalid=0 unpaired=0 same=0 lag_ms=-/-/-",
            ),
            lines.takeLast(2),
        )
    }

    @Test
    fun `a depth image belongs to a leg only by its own time`() {
        val run = TapeRun(2, 100)
        val wall = centralPixels(grid { _, _ -> 2000 }, lens)
        fun frame(t: Long, x: Double = 0.0) = run.frame(t * MS, CameraAt(Vec(x, 0.0, 0.0), ahead))
        fun raw(stamp: Long, frame: Long) = run.image(Kind.RAW, stamp * MS, frame * MS) { wall }
        run.tap()
        for (t in 131L..145L) frame(t) // The rest sees raw 133.
        raw(133, 145)
        frame(166)
        raw(133, 166)
        frame(199)
        raw(180, 199)
        run.tap()
        for (t in 210L..224L) frame(t, 1.0)
        frame(232, 1.0)
        raw(205, 232)
        run.tap()
        for (t in 240L..254L) frame(t)
        val lines = run.report("").lines()
        assertTrue("images=1" in lines.single { "depth n=1 band=raw_all" in it })
        assertTrue("images=0" in lines.single { "depth n=2 band=raw_all" in it })
        assertEquals(
            "images kind=raw new=3 used=1 edge=2 old=1 missing=0 invalid=0 unpaired=0 same=0 lag_ms=12/19/27",
            lines[lines.lastIndex - 1],
        )
    }

    @Test
    fun `an image from the future, out of order or unreadable is invalid and not remembered`() {
        val run = TapeRun(2, 100)
        val wall = centralPixels(grid { _, _ -> 2000 }, lens)
        run.rest(0.0)
        fun raw(stamp: Long, frame: Long, pixels: List<Pixel>? = wall) =
            run.image(Kind.RAW, stamp * MS, frame * MS) { pixels }
        raw(0, 50)
        raw(300, 50)
        raw(40, 50, null)
        raw(40, 51)
        raw(30, 52)
        raw(40, 39)
        raw(41, 53)
        run.invalid(Kind.RAW)
        run.unpaired()
        run.rest(1.0)
        val lines = run.report("").lines()
        assertTrue("images=2" in lines.single { "band=raw_all" in it })
        assertEquals(
            "images kind=raw new=2 used=2 edge=0 old=0 missing=0 invalid=6 unpaired=1 same=0 " +
                "lag_ms=11/12/12",
            lines[lines.lastIndex - 1],
        )
    }

    @Test
    fun `a stall or a failed frame voids its leg, and at a rest both legs there`() {
        val run = TapeRun(2, 100)
        run.rest(0.0)
        time += 200 // One more than allowed with the next frame.
        run.see(.5)
        run.rest(1.0)
        run.see(.5)
        run.rest(0.0)
        run.see(.5)
        run.tap()
        time += 300
        run.rest(1.0)
        run.see(.5)
        run.rest(0.0)
        run.failed()
        run.rest(1.0)
        run.see(.5)
        run.rest(0.0)
        val legs = run.report("").lines().filter { it.startsWith("leg ") }
        assertEquals(
            listOf(
                "yes lost=0 gap_ms=201",
                "no lost=0 gap_ms=1",
                "yes lost=0 gap_ms=301",
                "yes lost=0 gap_ms=301",
                "yes lost=1 gap_ms=1",
                "no lost=0 gap_ms=1",
            ),
            legs.map { it.substringAfter("void=").substringBefore(" travel") },
        )
    }

    @Test
    fun `a camera clock that goes back voids its leg, and at a rest both legs there`() {
        val run = TapeRun(2, 100)
        run.rest(0.0)
        run.see(.5)
        time -= 2
        run.see(.5)
        run.rest(1.0)
        run.see(.5)
        run.rest(0.0)
        run.tap()
        run.see(1.0)
        time -= 2
        run.rest(1.0)
        run.see(.5)
        run.rest(0.0)
        assertEquals(
            listOf("yes lost=1", "no lost=0", "yes lost=1", "yes lost=1"),
            run.report("")
                .lines()
                .filter { it.startsWith("leg ") }
                .map {
                    it.substringAfter("void=").substringBefore(" gap_ms")
                },
        )
    }

    @Test
    fun `the report of a complete run`() {
        val run = TapeRun(2, 60)
        val wall = centralPixels(grid { _, _ -> 2000 }, lens)
        run.rest(0.0)
        repeat(LEGS) {
            val (from, to) = if (it % 2 == 0) 0.0 to .6 else .6 to 0.0
            run.see((from + to) / 2, .005)
            val now = time * MS
            for (kind in Kind.entries) run.image(kind, now, now + 40 * MS) { wall }
            run.rest(to)
        }
        val depth =
            "images=1 few=0 axial_m=2.000 iqr_mm=0.0 plane_m=2.000 wide=1 " +
                "residual_mm=0.0 angle_deg=0.0 spread_mm=151.0 points=716"
        val legs =
            (1..LEGS).flatMap { n ->
                listOf(
                    "leg n=$n way=${if (n % 2 == 1) "out" else "back"} void=no lost=0 gap_ms=1 " +
                        "travel_mm=600.0 sideways_mm=5.0 heading_deg=0.0 rest_mm=0.0/0.0"
                ) +
                    listOf("raw_all", "raw_128", "raw_192", "smooth").map {
                        "depth n=$n band=$it $depth"
                    }
            }
        assertEquals(
            listOf(
                "Taped depth, test",
                "Distance 2 m, slide 60 cm",
                "run distance_m=2 slide_cm=60 closure_mm=0.0 legs=6 stopped=no",
            ) +
                legs +
                listOf("raw", "smooth").map {
                    "images kind=$it new=6 used=6 edge=0 old=0 missing=0 invalid=0 unpaired=0 same=0 lag_ms=40/40/40"
                },
            run.report("Taped depth, test").lines(),
        )
    }

    @Test
    fun `a stopped run shows only finished legs`() {
        val run = TapeRun(3, 20)
        run.rest(0.0)
        run.see(.1)
        assertEquals(
            listOf(
                "t",
                "Distance 3 m, slide 20 cm",
                "Stopped early",
                "run distance_m=3 slide_cm=20 closure_mm=- legs=0 stopped=yes",
                "images kind=raw new=0 used=0 edge=0 old=0 missing=0 invalid=0 unpaired=0 same=0 lag_ms=-/-/-",
                "images kind=smooth new=0 used=0 edge=0 old=0 missing=0 invalid=0 unpaired=0 same=0 lag_ms=-/-/-",
            ),
            run.report("t").lines(),
        )
    }
}
