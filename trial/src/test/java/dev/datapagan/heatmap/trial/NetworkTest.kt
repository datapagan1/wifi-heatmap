package dev.datapagan.heatmap.trial

import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NetworkTest {
    private val assets = File("src/main/assets")

    private fun scene(): Scene {
        val picture = ImageIO.read(File(assets, "pictures.png"))
        val rgb = ByteArray(picture.width * picture.height * 3)
        picture
            .getRGB(0, 0, picture.width, picture.height, null, 0, picture.width)
            .forEachIndexed { i, c ->
                for (k in 0..2) rgb[i * 3 + k] = (c shr (16 - 8 * k)).toByte()
            }
        return Scene(
            rgb,
            File(assets, "cameras.f32").readBytes(),
            File(assets, "reference-depth.f32").readBytes(),
        )
    }

    private fun networks(): Pair<File, File> {
        val folder = System.getProperty("trialNetworks")
        assumeTrue("The network files are not in the repository", folder != null)
        return File(folder, "s364_back_f_q8.onnx") to File(folder, "s364_head_f_q8.onnx")
    }

    @Test
    fun bundledInputIsComplete() {
        val scene = scene()
        assertEquals(25, scene.pictures)
        val image = scene.image()
        assertEquals(25 * 3 * WIDTH * HEIGHT, image.remaining())
        // Black to white after the network's own colour scaling.
        for (i in 0 until image.remaining()) assertTrue(image.get(i) in -2.2f..2.7f)
        assertEquals(1f, scene.poses().get(15))
        assertEquals(1f, scene.intrinsics().get(8))
    }

    @Test
    fun differencesNoticeWrongAndMissingDepth() {
        val scene = scene()
        val zero = List(25) { FloatBuffer.allocate(WIDTH * HEIGHT) }
        assertEquals(1f, scene.differences(zero).first())
        val broken = List(25) { FloatBuffer.wrap(FloatArray(WIDTH * HEIGHT) { Float.NaN }) }
        assertEquals(1f, scene.differences(broken).first())
    }

    @Test
    fun depthMatchesThePublishedRun() {
        val files = networks()
        val scene = scene()
        val found = OrtSession.RunOptions().use { depth(files, scene, 4, it) {} }
        val off = scene.differences(found)
        println("difference median ${off[off.size / 2]} largest ${off.last()}")
        assertTrue(off.last() < 0.001f)
    }

    @Test
    fun runCanBeCancelled() {
        val files = networks()
        OrtSession.RunOptions().use { stop ->
            assertThrows(OrtException::class.java) {
                depth(files, scene(), 4, stop) {
                    if (it.startsWith("Comparing"))
                        thread {
                            Thread.sleep(1000)
                            stop.setTerminate(true)
                        }
                }
            }
        }
    }
}
