package dev.datapagan.heatmap

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImportInterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun pick(label: String, uri: Uri?) {
        ui.onNodeWithText(label).performScrollTo().performClick()
        ui.runOnIdle {
            val request = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult)
            assertTrue(
                ui.activity.activityResultRegistry.dispatchResult(
                    request.requestCode,
                    if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                    uri?.let { Intent().setData(it) },
                )
            )
        }
    }

    private fun await(text: String, substring: Boolean = false) =
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }

    @Test
    fun cancelledAndMalformedPicksDoNotPublishFloorAndValidRetryPersists() {
        await("New survey")
        val app = ui.activity.application
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val before = app.filesDir.listFiles().orEmpty().filter { it.extension == "png" }
        disableTestArCoreService(ui.activity.application)
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Import").performScrollTo().performClick()
        pick("Choose plan", null)
        ui.onNodeWithText("Continue").performScrollTo().assertIsNotEnabled()
        val invalid = File(app.cacheDir, "invalid.png").apply { writeText("broken") }
        pick("Choose plan", Uri.fromFile(invalid))
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        await("Could not read plan.", substring = true)
        assertEquals(emptyList<Floor>(), vm.floors.value)
        assertEquals(before, app.filesDir.listFiles().orEmpty().filter { it.extension == "png" })

        val valid = File(app.cacheDir, "valid.png")
        val bitmap = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.GREEN)
        valid.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        pick("Plan selected · Change", Uri.fromFile(valid))
        pick("Plan selected · Change", null)
        ui.onNodeWithText("Continue").performScrollTo().assertIsEnabled().performClick()
        ui.waitUntil(15000) {
            vm.writes.value.isEmpty() && vm.floors.value?.singleOrNull()?.image == true
        }
        val floor = vm.floors.value!!.single()
        assertTrue(floor.image)
        assertEquals(6f, floor.height, .001f)
        assertEquals(Color.GREEN, BitmapFactory.decodeFile(vm.image(floor).path).getPixel(0, 0))

        val reloaded = Maps(app)
        ui.waitUntil(15000) { reloaded.floors.value != null }
        assertEquals(listOf(floor), reloaded.floors.value)
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithContentDescription("Floor plan", substring = true).assertExists()
    }
}
