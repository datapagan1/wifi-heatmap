package dev.datapagan.heatmap

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.datapagan.heatmap.rendering.importPlan
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImportPlanTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val base = Floor("Home", "Plan")

    private fun image(w: Int, h: Int): File {
        val file = File.createTempFile("plan", ".png", app.cacheDir)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.TRANSPARENT)
        b.setPixel(0, 0, Color.GREEN)
        file.outputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        b.recycle()
        return file
    }

    private fun output() = File(app.filesDir, "${base.id}.png")

    @Test
    fun transparentPngKeepsAspectAndAlphaInPrivateCopy() = runBlocking {
        val source = image(120, 60)
        val floor = importPlan(app.contentResolver, Uri.fromFile(source), 1, base, output())
        assertTrue(floor.image)
        assertEquals(6f, floor.height, .001f)
        assertEquals(base.id, floor.id)
        assertTrue(source.delete())
        val saved = requireNotNull(BitmapFactory.decodeFile(output().path))
        assertEquals(120, saved.width)
        assertEquals(60, saved.height)
        assertEquals(Color.GREEN, saved.getPixel(0, 0))
        assertEquals(Color.TRANSPARENT, saved.getPixel(119, 59))
    }

    @Test
    fun largeImageIsDownsampledBeforeSaving() = runBlocking {
        val source = image(3000, 1500)
        val floor = importPlan(app.contentResolver, Uri.fromFile(source), 1, base, output())
        val saved = requireNotNull(BitmapFactory.decodeFile(output().path))
        assertEquals(2400, saved.width)
        assertEquals(1200, saved.height)
        assertEquals(6f, floor.height, .001f)
    }

    @Test
    fun invalidInputAndExistingDestinationDoNotLeavePartialFiles() = runBlocking {
        val broken = File(app.cacheDir, "broken.png").apply { writeText("not an image") }
        val invalid = runCatching {
            importPlan(app.contentResolver, Uri.fromFile(broken), 1, base, output())
        }
        assertTrue(invalid.isFailure)
        assertFalse(output().exists())
        output().writeText("existing")
        val duplicate = runCatching {
            importPlan(app.contentResolver, Uri.fromFile(image(120, 60)), 1, base, output())
        }
        assertTrue(duplicate.isFailure)
        assertEquals("existing", output().readText())
    }

    @Test
    fun cancelledImportDoesNotLeaveAPlan() = runBlocking {
        val source = image(3000, 1500)
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                importPlan(app.contentResolver, Uri.fromFile(source), 1, base, output())
                fail("Import unexpectedly returned before cancellation")
            }
        job.cancelAndJoin()
        assertFalse(output().exists())
    }

    @Test
    fun cancellationAfterCreatingTheFileDeletesIt() = runBlocking {
        lateinit var job: Job
        var created = false
        val destination =
            object : File(output().path) {
                override fun createNewFile() =
                    super.createNewFile().also {
                        created = it
                        job.cancel()
                    }
            }
        job =
            launch(start = CoroutineStart.LAZY) {
                importPlan(app.contentResolver, Uri.fromFile(image(120, 60)), 1, base, destination)
            }
        job.join()
        assertTrue(created)
        assertFalse(output().exists())
    }
}
