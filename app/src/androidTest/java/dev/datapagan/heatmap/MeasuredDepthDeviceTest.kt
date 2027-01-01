package dev.datapagan.heatmap

import dev.datapagan.heatmap.reconstruction.DepthFrame
import dev.datapagan.heatmap.reconstruction.EngineInput
import dev.datapagan.heatmap.reconstruction.measuredDepth
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val WIDTH = 40
private const val HEIGHT = 30
private const val PICTURES = 9

class MeasuredDepthDeviceTest {
    private fun x(i: Int) = -1f + .25f * i

    private fun frames(count: Int = PICTURES) =
        (0 until count).asSequence().map {
            DepthFrame(
                WIDTH,
                HEIGHT,
                ShortArray(WIDTH * HEIGHT) { 2000 },
                null,
                floatArrayOf(30f, 30f, 19.5f, 14.5f),
                floatArrayOf(1f, 0f, 0f, -x(it), 0f, -1f, 0f, 1.2f, 0f, 0f, -1f, 0f),
            )
        }

    private val route = (0 until PICTURES).flatMap { listOf(0f, x(it), 0f) }.toFloatArray()

    @Test
    fun aWallTwoMetresAhead() {
        var steps = 0
        val result = measuredDepth(EngineInput({ frames() }, 0f, route), least = .7f) { steps = it }
        val wall = result.walls.single()
        assertEquals(-2f, wall.a.y, .15f)
        assertEquals(-2f, wall.b.y, .15f)
        assertTrue((wall.b - wall.a).length() > 3)
        assertTrue(wall.estimated)
        assertTrue(result.surface.size > 3000)
        assertEquals(2 * PICTURES, steps)
        assertEquals("fixed", result.settings["min_weight_rule"])
    }

    /** The known price of the median: the ends of the wall were seen less, so they are missing. */
    @Test
    fun theMedianKeepsOnlyTheMiddleOfTheWall() {
        val result = measuredDepth(EngineInput({ frames() }, 0f, route)) {}
        val wall = result.walls.single()
        assertEquals(2.6f, (wall.b - wall.a).length(), .3f)
        assertEquals(0f, (wall.a.x + wall.b.x) / 2, .15f)
        assertEquals("median", result.settings["min_weight_rule"])
        assertEquals(5f, result.settings.getValue("min_weight").toFloat(), .2f)
    }

    @Test
    fun theCallerCanRefuseBeforeAnyMemoryIsTaken() {
        var readings = 0
        var bounds = floatArrayOf()
        val input =
            EngineInput(
                {
                    readings++
                    frames()
                },
                0f,
                route,
            )
        assertThrows(IllegalStateException::class.java) {
            measuredDepth(
                input,
                admit = {
                    bounds = it
                    error("No room")
                },
            ) {}
        }
        assertEquals(6, bounds.size)
        assertEquals(1, readings)
    }

    @Test
    fun stopsWhenCancelledOrWhenTheSecondReadingDiffers() {
        assertThrows(CancellationException::class.java) {
            measuredDepth(EngineInput({ frames() }, 0f, route)) {
                if (it == PICTURES + 2) throw CancellationException()
            }
        }
        for (second in listOf(PICTURES - 1, PICTURES + 1)) {
            var readings = 0
            assertThrows(IllegalStateException::class.java) {
                measuredDepth(
                    EngineInput({ frames(if (readings++ == 0) PICTURES else second) }, 0f, route)
                ) {}
            }
        }
    }

    @Test
    fun refusesAnAreaThatIsTooLargeAndStillWorksAfterwards() {
        val far =
            frames(2).mapIndexed { i, frame ->
                if (i == 0) frame
                else
                    DepthFrame(
                        frame.width,
                        frame.height,
                        frame.millimetres,
                        null,
                        frame.intrinsics,
                        frame.anchorToCamera.copyOf().also { pose ->
                            pose[3] = -900f
                            pose[11] = 900f
                        },
                    )
            }
        assertThrows(IllegalStateException::class.java) {
            measuredDepth(EngineInput({ far }, 0f, route)) {}
        }
        assertEquals(1, measuredDepth(EngineInput({ frames() }, 0f, route)) {}.walls.size)
    }

    @Test
    fun canStopBetweenTheFinalStages() {
        var atTheEnd = 0
        assertThrows(CancellationException::class.java) {
            measuredDepth(EngineInput({ frames() }, 0f, route)) {
                if (it == 2 * PICTURES && ++atTheEnd == 2) throw CancellationException()
            }
        }
    }
}
