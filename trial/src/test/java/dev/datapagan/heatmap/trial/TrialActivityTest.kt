package dev.datapagan.heatmap.trial

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.io.File
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrialActivityTest {
    private val screen = Robolectric.buildActivity(TrialActivity::class.java).setup().get()

    private fun texts(view: View = screen.window.decorView): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else listOfNotNull(view as? TextView)

    private fun button(label: String) = texts().first { it is Button && label in it.text }

    private fun shown() = texts().first { it !is Button }.text.toString()

    private fun finish(): String {
        val end = System.nanoTime() + 120_000_000_000
        do {
            Thread.sleep(50)
            ShadowLooper.idleMainLooper()
        } while (!button("Choose").isEnabled && System.nanoTime() < end)
        return shown()
    }

    private fun choose(files: Map<String, InputStream>) {
        val uris = files.map { (name, data) ->
            Uri.parse("content://trial/$name").also {
                shadowOf(screen.contentResolver).registerInputStream(it, data)
            }
        }
        button("Choose").performClick()
        val clip = ClipData.newRawUri("", uris.first())
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        val request = shadowOf(screen).nextStartedActivityForResult.intent
        shadowOf(screen)
            .receiveResult(request, Activity.RESULT_OK, Intent().apply { clipData = clip })
    }

    @Test
    fun wrongFilesAreRefused() {
        assertFalse(button("Run 4").isEnabled)
        assertTrue(button("Gaussian").isEnabled)
        choose(mapOf("photo.jpg" to "not a network".byteInputStream()))
        assertFalse("not while this one works", button("Gaussian").isEnabled)
        assertFalse(button("Check the cameras").isEnabled)
        assertTrue("Not one of the network files: photo.jpg" in finish())
        assertTrue(button("Gaussian").isEnabled)
        choose(List(3) { "$it" to "x".byteInputStream() }.toMap())
        assertTrue("only the two" in shown())
        assertFalse(button("Run 4").isEnabled)
        assertTrue(screen.filesDir.list().orEmpty().none { it == "copy" })
    }

    @Test
    fun theCameraReportBlocksOtherWorkAndIsNoDepthResult() {
        button("Check the cameras").performClick()
        listOf("Check the cameras", "Choose", "Gaussian", "Two lenses").forEach {
            assertFalse(button(it).isEnabled)
        }
        assertTrue("Android names none" in finish())
        assertTrue(button("Check the cameras").isEnabled)
        assertFalse(File(screen.filesDir, "results.txt").exists())
    }

    private val marker = TrialProgress(File(screen.filesDir, "progress.txt"))

    private fun endedByAndroid() =
        marker.record(TrialRun(4242, 1), "25 pictures: Comparing all 25 pictures")

    private fun count(part: String, text: String) = text.split(part).size - 1

    @Test
    fun anEndedRunAndAFailedOneStayInTheResults() {
        endedByAndroid()
        choose(mapOf("photo.jpg" to "not a network".byteInputStream()))
        assertEquals(1, count("Last stage:\n25 pictures", finish()))
        assertNull(marker.previous())
        listOf("${FIRST.keys.first()}.onnx", "second.onnx").forEach {
            File(screen.filesDir, it).writeText("x")
        }
        choose(mapOf("photo.jpg" to "not a network".byteInputStream()))
        finish()
        button("Run 4").performClick()
        assertTrue("A network file changed" in finish())
        val next = Robolectric.buildActivity(TrialActivity::class.java).setup().get()
        val restored = texts(next.window.decorView).first { it !is Button }.text.toString()
        assertEquals(1, count("Last stage:\n25 pictures", restored))
        assertEquals(1, count("Previous process 4242", restored))
        assertEquals(1, count("Failed: ", restored))
    }

    @Test
    fun twoFirstPartsAreNeverGuessedBetween() {
        (FIRST.keys.map { "$it.onnx" } + "second.onnx").forEach {
            File(screen.filesDir, it).writeText("x")
        }
        choose(mapOf("photo.jpg" to "not a network".byteInputStream()))
        finish()
        assertFalse(button("Run 4").isEnabled)
        val folder = System.getProperty("trialNetworks")
        assumeTrue("The network files are not in the repository", folder != null)
        choose(mapOf("block" to File(folder, "s364_back_block128_q8.onnx").inputStream()))
        assertTrue("The first part is right: block128" in finish())
        assertTrue(button("Run 4").isEnabled)
    }

    @Test
    fun rightFilesRunAndCancel() {
        val folder = System.getProperty("trialNetworks")
        assumeTrue("The network files are not in the repository", folder != null)
        val names = listOf("s364_back_f_q8.onnx", "s364_head_f_q8.onnx")
        choose(names.associateWith { File(folder, it).inputStream() })
        assertTrue("second part is right" in finish())
        // A later wrong file leaves the right pair in place.
        choose(mapOf("photo.jpg" to "not a network".byteInputStream()))
        finish()
        endedByAndroid()
        button("Run 4").performClick()
        val four = finish()
        assertTrue("Difference from the computer" in four)
        assertEquals(1, count("Last stage:\n25 pictures", four))
        assertTrue("First part: original, 5e350ec5. Second: 7b8224c1" in four)
        choose(mapOf("block" to File(folder, "s364_back_block128_q8.onnx").inputStream()))
        assertTrue("The first part is right: block128" in finish())
        assertEquals(2, screen.filesDir.list().orEmpty().count { it.endsWith(".onnx") })
        button("Run 8").performClick()
        // If Android ended the app now, the next start would show the first result and this step.
        val end = System.nanoTime() + 60_000_000_000
        while (marker.previous() == null && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(marker.previous()?.stage.orEmpty().startsWith("8 pictures, block128: "))
        val next = Robolectric.buildActivity(TrialActivity::class.java).setup().get()
        val restored = texts(next.window.decorView).first { it !is Button }.text
        assertTrue("4 pictures on" in restored && "Difference from the computer" in restored)
        assertTrue("Last stage:\n8 pictures, block128: " in restored)
        val result = finish()
        assertEquals(1, count("First part: block128, f19aa846. Second: 7b8224c1", result))
        println(result)
        assertEquals(2, count("Difference from the computer", result))
        assertNull(marker.previous())
        button("Run 25").performClick()
        Thread.sleep(1500)
        button("Cancel").performClick()
        assertTrue(finish().endsWith("Cancelled"))
        assertTrue(File(screen.filesDir, "results.txt").readText().endsWith("Cancelled\n\n"))
    }
}
