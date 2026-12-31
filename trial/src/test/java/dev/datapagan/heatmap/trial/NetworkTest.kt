package dev.datapagan.heatmap.trial

import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.FloatBuffer
import java.util.concurrent.CancellationException
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NetworkTest {
    private val firstParts = listOf("s364_back_f_q8.onnx", "s364_back_block128_q8.onnx")

    private val assets = File("src/main/assets")

    private fun scene(count: Int = 25): Scene {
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
            count,
        )
    }

    private fun networks(first: String = firstParts[0]): Pair<File, File> {
        val folder = System.getProperty("trialNetworks")
        assumeTrue("The network files are not in the repository", folder != null)
        return File(folder, first) to File(folder, "s364_head_f_q8.onnx")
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
        for (count in COUNTS) {
            val part = scene(count)
            assertEquals(count * 3 * WIDTH * HEIGHT, part.image().remaining())
            assertEquals(scene.poses().get(3 * 16 + 3), part.poses().get(3 * 16 + 3))
            assertEquals(scene.intrinsics().get(3 * 9), part.intrinsics().get(3 * 9))
        }
        assertThrows(IllegalArgumentException::class.java) { scene(5) }
    }

    @Test
    fun impossibleDepthIsNeverAMatch() {
        val scene = scene()
        val wrong = listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -1f)
        for (value in wrong) {
            val all = List(25) { FloatBuffer.wrap(FloatArray(WIDTH * HEIGHT) { value }) }
            assertEquals(25 * 31 * 45, scene.compare(all).invalid)
            assertTrue(scene.compare(all).toString().startsWith("Wrong"))
            val mixed = all.drop(1) + FloatBuffer.wrap(FloatArray(WIDTH * HEIGHT) { 1f })
            assertEquals(24 * 31 * 45, scene.compare(mixed).invalid)
            assertTrue(scene.compare(mixed).toString().startsWith("Wrong"))
        }
    }

    @Test
    fun copyStopsAtTheLimitAndWhenCancelled() {
        val file = File.createTempFile("trial", null)
        val endless =
            object : InputStream() {
                override fun read() = 0

                override fun read(b: ByteArray, off: Int, len: Int) = len
            }
        assertThrows(IOException::class.java) { copyWithSha(endless, file, 5_000_000) {} }
        assertTrue(file.length() <= 5_000_000)
        assertThrows(CancellationException::class.java) {
            copyWithSha(endless, file, 5_000_000) { throw CancellationException() }
        }
        val stuck =
            object : InputStream() {
                override fun read() = 0

                override fun read(b: ByteArray, off: Int, len: Int) = 0
            }
        assertThrows(IOException::class.java) { copyWithSha(stuck, file, 5_000_000) {} }
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(abc, copyWithSha("abc".byteInputStream(), file, 3) {})
        file.delete()
    }

    @Test
    fun networksGiveUsableDepth() {
        for (first in firstParts) for (count in COUNTS) {
            val files = networks(first)
            val scene = scene(count)
            val depth = OrtSession.RunOptions().use { depth(files, scene, 4, it) {} }
            val result = scene.compare(depth)
            println("$first, $count pictures. $result")
            // Processors round differently, so the size of the difference is printed, not judged.
            assertEquals(0, result.invalid)
            assertEquals(count * 31 * 45, result.differences.size)
        }
    }

    @Test
    fun runCanBeCancelled() {
        for (first in firstParts) {
            val files = networks(first)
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
}
