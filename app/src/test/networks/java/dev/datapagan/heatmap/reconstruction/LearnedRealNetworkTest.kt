package dev.datapagan.heatmap.reconstruction

import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs only with `-PtrialNetworks=FOLDER`, which has the four network files. */
class LearnedRealNetworkTest {
    @get:Rule val folder = TemporaryFolder()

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

    /** With `-PtrialNetworks=FOLDER`, which has the four files under any name. */
    @Test
    fun realFilesAreRecognisedByTheirContent() {
        val files = System.getProperty("trialNetworks")?.let { File(it).listFiles() }
        val sizes = NetworkPart.entries.map { it.bytes }
        for (file in requireNotNull(files).filter { it.length() in sizes }) {
            file.inputStream().use { importNetwork(it, folder.root) {} }
        }
        assertEquals(NetworkPart.entries.toSet(), importedNetworks(folder.root))
        assertEquals(NetworkPart.entries.size, folder.root.listFiles()!!.size)
        for (upright in listOf(true, false)) {
            val found = networkFiles(folder.root, upright) {}
            assertEquals(2, found.models.map { it.name }.distinct().size)
            assertTrue(found.files.first.length() > found.files.second.length())
        }
    }
}
