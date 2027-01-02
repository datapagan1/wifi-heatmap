package dev.datapagan.heatmap.reconstruction

import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LearnedNetworkTest {
    private fun at(x: Float) =
        ColourPicture(
            1,
            1,
            byteArrayOf(0, 0, 0),
            floatArrayOf(1f, 1f, 0f, 0f),
            floatArrayOf(1f, 0f, 0f, -x, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f),
        )

    @Test
    fun centreUndoesThePose() {
        // A quarter turn about y, standing at 1, 2, 3.
        val pose = floatArrayOf(0f, 0f, 1f, -3f, 0f, 1f, 0f, -2f, -1f, 0f, 0f, 1f)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), pose.centre(), 1e-9)
    }

    @Test
    fun groupsStayInsideAStretchAndGetRealSizes() {
        val seen = mutableListOf<Int>()
        // Stretches of 5, 1 and 3 pictures, 1 m apart.
        val stretches = listOf(0, 0, 0, 0, 0, 1, 2, 2, 2)
        val result =
            learnedDepth(List(9) { at(it.toFloat()) }, stretches, most = 4, overlap = 2) { part ->
                seen += part.size
                val size = seen.size + 1.0 // Every run has another unknown size.
                NetworkDepth(
                    part.map { floatArrayOf((2 * size).toFloat()) },
                    part.map { p -> p.anchorToCamera.centre().map { it * size }.toDoubleArray() },
                )
            }
        assertEquals(listOf(4, 4, 3), seen)
        for ((i, depth) in result.depths.withIndex()) {
            if (i == 5) assertNull(depth) // Alone, so nothing gives it a size.
            else assertEquals(2000, requireNotNull(depth).single().toInt())
        }
    }

    /** The same view in a world twice as large, turned about y and moved. Depth must not change. */
    private fun elsewhere(pose: FloatArray) =
        FloatArray(12) {
            val (x, y, z) = pose.copyOfRange(it / 4 * 4, it / 4 * 4 + 3)
            when (it % 4) {
                0 -> -z
                1 -> y
                2 -> x
                else -> 2 * pose[it] + 3 * x + y - 2 * z
            }
        }

    /** With `-PtrialNetworks=FOLDER` the same pictures as in the trial app, against its depth. */
    @Test
    fun depthIsTheOneTheHostToolFinds() {
        val folder = System.getProperty("trialNetworks")
        assumeTrue("The network files are not in the repository", folder != null)
        val assets = File("../trial/src/main/assets")
        fun numbers(name: String): FloatArray {
            val all =
                ByteBuffer.wrap(File(assets, name).readBytes())
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer()
            return FloatArray(all.remaining()).also(all::get)
        }
        val image = ImageIO.read(File(assets, "pictures.png"))
        val cameras = numbers("cameras.f32")
        val size = 364 * 252
        val pictures =
            List(25) { i ->
                val rgb = ByteArray(3 * size)
                for (p in 0 until size) {
                    val at = i * size + p
                    val colour = image.getRGB(at % image.width, at / image.width)
                    for (k in 0..2) rgb[p * 3 + k] = (colour shr (16 - 8 * k)).toByte()
                }
                val k = 25 * 16 + i * 9
                ColourPicture(
                    364,
                    252,
                    rgb,
                    floatArrayOf(
                        cameras[k],
                        cameras[k + 4],
                        cameras[k + 2] - .5f,
                        cameras[k + 5] - .5f,
                    ),
                    elsewhere(cameras.copyOfRange(i * 16, i * 16 + 12)),
                )
            }
        val files =
            File(folder, "s364_back_block128_q8.onnx") to File(folder, "s364_head_f_q8.onnx")
        val found = OrtSession.RunOptions().use { networkDepth(files, pictures, 4, it) }
        val reference = numbers("reference-depth.f32")
        val cells = 31 * 45
        val start = reference.size - 25 * cells
        val off =
            (0 until 25 * cells)
                .map {
                    val y = it / 45 % 31 * 8 + 4
                    val x = it % 45 * 8 + 4
                    val expected = reference[start + it]
                    abs(found.depths[it / cells][y * 364 + x] / expected - 1)
                }
                .sorted()
        val fit = pathFit(found.cameras, pictures.map { it.anchorToCamera.centre() })
        println("typical ${off[off.size / 2]} largest ${off.last()} path ${fit?.leftOverM}")
        assertTrue("typical ${off[off.size / 2]}", off[off.size / 2] < .01f)
        assertNotNull(fit)
        assertTrue("path ${fit?.leftOverM}", requireNotNull(fit).leftOverM < .05)
    }
}
