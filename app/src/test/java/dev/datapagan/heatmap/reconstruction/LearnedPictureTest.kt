package dev.datapagan.heatmap.reconstruction

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The expected numbers come from `upright` and `fitted` in the Python tool. */
class LearnedPictureTest {
    private val right = listOf(.95534f, 0f, -.29552f, -.06878f)
    private val down = listOf(0f, 1f, 0f, -2f)
    private val ahead = listOf(.29552f, 0f, .95534f, -3.16153f)
    private val picture =
        ColourPicture(
            640,
            480,
            ByteArray(3 * 640 * 480) {
                val x = it / 3 % 640
                val y = it / 3 / 640
                listOf(x * 255 / 639, y * 255 / 479, (x + y) * 255 / 1118)[it % 3].toByte()
            },
            floatArrayOf(500f, 510f, 310f, 250f),
            (right + down + ahead).toFloatArray(),
        )

    private fun check(degrees: Int, camera: List<Float>, pose: List<Float>, colours: List<Int>) {
        val found = picture.forNetwork(degrees)
        val sideways = degrees % 180 == 0
        assertEquals(if (sideways) 364 to 252 else 252 to 364, found.width to found.height)
        assertArrayEquals(camera.toFloatArray(), found.intrinsics, 1e-3f)
        assertArrayEquals(pose.toFloatArray(), found.anchorToCamera, 1e-6f)
        val seen =
            listOf(30 to 10, 240 to 200).flatMap { (x, y) ->
                List(3) { found.rgb[(y * found.width + x) * 3 + it].toFloat() }
            }
        val expected = colours.map { it.toByte().toFloat() }
        assertArrayEquals(expected.toFloatArray(), seen.toFloatArray(), 1f)
    }

    private fun List<Float>.back() = map { -it }

    @Test
    fun turnsCropsAndShrinksLikeThePythonTool() {
        check(
            0,
            listOf(284.375f, 290.1129f, 176.0969f, 131.7573f),
            right + down + ahead,
            listOf(21, 19, 20, 168, 196, 180),
        )
        check(
            90,
            listOf(290.1129f, 284.375f, 119.8115f, 176.0969f),
            down.back() + right + ahead,
            listOf(7, 217, 97, 140, 20, 89),
        )
        check(
            180,
            listOf(284.375f, 290.1129f, 186.9031f, 119.8115f),
            right.back() + down.back() + ahead,
            listOf(233, 235, 234, 86, 58, 74),
        )
        check(
            270,
            listOf(290.1129f, 284.375f, 131.7573f, 186.9031f),
            down + right.back() + ahead,
            listOf(247, 37, 157, 114, 234, 165),
        )
    }

    @Test
    fun refusesWhatItCannotTurn() {
        assertThrows(IllegalArgumentException::class.java) { picture.forNetwork(45) }
        assertThrows(IllegalArgumentException::class.java) {
            ColourPicture(2, 2, ByteArray(4), FloatArray(4), FloatArray(12))
        }
    }
}
