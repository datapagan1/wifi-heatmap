package dev.datapagan.heatmap.trial

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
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
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplatActivityTest {
    private fun open() = Robolectric.buildActivity(SplatActivity::class.java).setup().get()

    @After
    fun newProcess() {
        Splat.used = false
        Splat.working.set(false)
    }

    private fun Activity.done(): String {
        val end = System.nanoTime() + 20_000_000_000
        do {
            Thread.sleep(20)
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        } while (!button("Choose").isEnabled && System.nanoTime() < end)
        return shown()
    }

    private fun Activity.choose(data: InputStream) {
        val uri = Uri.parse("content://trial/other.so")
        shadowOf(contentResolver).registerInputStream(uri, data)
        button("Choose").performClick()
        val request = shadowOf(this).nextStartedActivityForResult.intent
        shadowOf(this).receiveResult(request, Activity.RESULT_OK, Intent().setData(uri))
    }

    /** What the file picker answers. The screen need not have asked for it. */
    private fun SplatActivity.saved(uri: Uri) {
        @Suppress("DEPRECATION")
        val method =
            Activity::class
                .java
                .getDeclaredMethod(
                    "onActivityResult",
                    Int::class.java,
                    Int::class.java,
                    Intent::class.java,
                )
        method.isAccessible = true
        method.invoke(this, SAVE, Activity.RESULT_OK, Intent().setData(uri))
    }

    private fun killed() = ShadowProcess.wasKilled(Process.myPid())

    /** A file that is not the library, so that a run fails, and a splat of an earlier run. */
    private fun earlierRun(): File {
        val files = open().filesDir
        File(files, "brush.so").writeText("changed")
        return File(files, "splat.ply").apply { writeText("the last finished splat") }
    }

    private fun Activity.texts(view: View = window.decorView): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else listOfNotNull(view as? TextView)

    private fun Activity.button(label: String) = texts().first { it is Button && label in it.text }

    private fun Activity.shown() = texts().first { it !is Button }.text.toString()

    @Test
    fun wrongLibraryIsRefusedAndNothingIsKept() {
        val screen = open()
        val other = File(screen.cacheDir, "other").apply { writeText("not of this screen") }
        File(screen.filesDir, "brush.copy").writeText("of a process that ended")
        assertFalse(screen.button("Train 100").isEnabled)
        screen.choose("other".byteInputStream())
        assertTrue("Not the expected library" in screen.done())
        assertFalse(screen.button("Train 100").isEnabled)
        assertFalse(File(screen.filesDir, "brush.copy").exists())
        assertTrue(other.exists())
        assertFalse(File(screen.filesDir, "brush.so").exists())
    }

    @Test
    fun scoreOfThePhoneIsNoQualityNumber() {
        fun score(name: String, value: String) =
            "Panic: NaN, -inf\n$name PSNR $value dB, SSIM 0.138"
        for (value in listOf("NaN", "-NaN", "inf", "-inf", "+inf")) assertEquals(
            score("Score made on this phone, not reliable:", "invalid"),
            score("Unseen pictures:", value).withoutTrust(),
        )
        assertEquals(
            score("Score made on this phone, not reliable:", "25.6"),
            score("Unseen pictures:", "25.6").withoutTrust(),
        )
    }

    @Test
    fun longRunNeedsTheShortOneWithThisLibrary() {
        val short = File(earlierRun().parentFile, "splat-short.txt")
        assertTrue(open().button("Train 100").isEnabled)
        assertFalse(open().button("Train 500").isEnabled)
        short.writeText("another library")
        assertFalse(open().button("Train 500").isEnabled)
        short.writeText(SPLAT_SHA)
        assertTrue(open().button("Train 500").isEnabled)
        Splat.used = true
        assertFalse("one run per process", open().button("Train 100").isEnabled)
    }

    @Test
    fun failedRunKeepsTheLastSplat() {
        val splat = earlierRun()
        val screen = open()
        screen.button("Train 100").performClick()
        val shown = screen.done()
        assertTrue(shown, "The library changed" in shown && "Training" !in shown)
        assertEquals("the last finished splat", splat.readText())
        assertTrue(screen.button("Save").isEnabled)
        assertFalse(File(splat.parentFile, "splat-short.txt").exists())
    }

    @Test
    fun leavingEndsARunButNotACopy() {
        val splat = earlierRun()
        val copying = Robolectric.buildActivity(SplatActivity::class.java).setup()
        val go = CountDownLatch(1)
        val slow =
            object : ByteArrayInputStream("other".toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    go.await()
                    return super.read(b, off, len)
                }
            }
        copying.get().choose(slow)
        copying.pause().stop()
        val second = open()
        val actions = listOf("Choose", "Train 100", "Train 500", "Save").map { second.button(it) }
        assertTrue(actions.none { it.isEnabled })
        // Neither an old button nor a look in between may start or unlock anything.
        actions[1].isEnabled = true
        actions[1].performClick()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        assertTrue(actions.none { it.isEnabled })
        // A file made by the picker before the copy began.
        second.saved(Uri.parse("content://trial/late.ply"))
        assertTrue("An incomplete file is left" in second.shown())
        go.countDown()
        assertTrue("Not the expected library" in copying.get().done())
        second.done()
        assertTrue(actions.filter { "500" !in it.text }.all { it.isEnabled })
        assertFalse(killed())
        val training = Robolectric.buildActivity(SplatActivity::class.java).setup()
        training.get().button("Train 100").performClick()
        training.pause().stop()
        assertTrue(killed())
        assertEquals("the last finished splat", splat.readText())
        assertTrue("Ended by leaving" in File(splat.parentFile, "splat-results.txt").readText())
        training.get().done()
    }

    @Test
    fun failedSaveIsReported() {
        val screen = earlierRun().let { open() }
        val uri = Uri.parse("content://trial/splat.ply")
        val broken =
            object : OutputStream() {
                override fun write(b: Int) = throw IOException("Full")
            }
        shadowOf(screen.contentResolver).registerOutputStream(uri, broken)
        screen.saved(uri)
        val shown = screen.done()
        assertTrue(shown, "Full" in shown && "An incomplete file is left" in shown)
        assertFalse("Saved" in shown)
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
