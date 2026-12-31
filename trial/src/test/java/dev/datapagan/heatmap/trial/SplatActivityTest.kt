package dev.datapagan.heatmap.trial

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
class SplatActivityTest {
    private fun open() = Robolectric.buildActivity(SplatActivity::class.java).setup().get()

    private fun Activity.texts(view: View = window.decorView): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else listOfNotNull(view as? TextView)

    private fun Activity.button(label: String) = texts().first { it is Button && label in it.text }

    private fun Activity.shown() = texts().first { it !is Button }.text.toString()

    @Test
    fun wrongLibraryIsRefusedAndNothingIsKept() {
        val screen = open()
        assertFalse(screen.button("Train 100").isEnabled)
        val uri = Uri.parse("content://trial/other.so")
        shadowOf(screen.contentResolver).registerInputStream(uri, "other".byteInputStream())
        screen.button("Choose").performClick()
        val request = shadowOf(screen).nextStartedActivityForResult.intent
        shadowOf(screen).receiveResult(request, Activity.RESULT_OK, Intent().setData(uri))
        val end = System.nanoTime() + 20_000_000_000
        do {
            Thread.sleep(20)
            ShadowLooper.idleMainLooper()
        } while (!screen.button("Choose").isEnabled && System.nanoTime() < end)
        assertTrue(screen.shown(), "Not the expected library" in screen.shown())
        assertFalse(screen.button("Train 100").isEnabled)
        assertEquals(0, screen.cacheDir.listFiles().orEmpty().size)
        assertFalse(File(screen.filesDir, "brush.so").exists())
    }

    @Test
    fun changedLibraryIsNotLoaded() {
        val screen = open()
        val file = File(screen.filesDir, "brush.so").apply { writeText("changed") }
        val e = assertThrows(IllegalStateException::class.java) { Splat.load(file, file) }
        assertEquals("The library changed. Choose it again", e.message)
    }

    @Test
    fun endedRunIsReportedOnTheNextStart() {
        val files = open().filesDir
        val run = TrialRun(Int.MAX_VALUE, 1)
        TrialProgress(File(files, "splat-progress.txt")).record(run, "Splat, 500 steps: Step 40")
        File(files, "splat").mkdir()
        File(files, "splat/log.txt").writeText("Graphics: test")
        val shown = open().shown()
        assertTrue(shown, "Splat, 500 steps: Step 40" in shown && "Graphics: test" in shown)
        assertFalse(File(files, "splat").exists())
        assertTrue("reported once", open().shown().split("Step 40").size == 2)
    }

    @Test
    fun datasetHasEveryPictureItsCameraAndStartPoints() {
        val folder = File(open().filesDir, "dataset")
        open().assets.writeDataset(folder)
        val lines = { name: String ->
            File(folder, "sparse/0/$name").readLines().filter(String::isNotBlank)
        }
        val names = lines("images.txt").map { it.substringAfterLast(' ') }
        assertEquals(names, File(folder, "images").list().orEmpty().sorted())
        val first = BitmapFactory.decodeFile("$folder/images/01.png")
        assertEquals(WIDTH to HEIGHT, first.width to first.height)
        assertEquals(
            "1 PINHOLE $WIDTH $HEIGHT",
            lines("cameras.txt").single().substringBefore(" 182"),
        )
        assertEquals(29_295, lines("points3D.txt").size)
    }
}
