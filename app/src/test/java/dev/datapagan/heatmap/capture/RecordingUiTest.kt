package dev.datapagan.heatmap.capture

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.MainActivity
import dev.datapagan.heatmap.Manifest
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.disableTestArCoreService
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp-mdpi", fontScale = 2f)
class RecordingUiTest {
    @get:Rule(order = 0)
    val camera =
        object : ExternalResource() {
            override fun before() {
                val app = RuntimeEnvironment.getApplication()
                disableTestArCoreService(app)
                shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
            }
        }

    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun await(text: String) =
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun startRecording() {
        await("Record data")
        ui.onNodeWithText("Record data").performClick()
        await("Start recording")
        ui.onNodeWithText("The camera is not tracking", substring = true).assertExists()
        // Listed like every source; here it has neither a camera nor an encoder.
        ui.onNodeWithText("Camera video").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Records video of your home", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Start recording").performScrollTo().performClick()
        await("Stop recording")
        ui.onNodeWithText("Stop recording").assertIsDisplayed()
    }

    // The notice must not be on screen while the test clock idles.
    private fun finished(count: Int): List<File> {
        // A recording makes its folder on its own thread, maybe only after the walk has ended.
        fun complete() =
            recordingsDirectory(ui.activity).listFiles().orEmpty().filter {
                File(it, "complete.json").exists()
            }
        val end = System.currentTimeMillis() + 15_000
        while (complete().size < count) {
            assertTrue("Recording did not finish", System.currentTimeMillis() < end)
            ui.mainClock.advanceTimeByFrame()
            Thread.sleep(50)
        }
        return complete()
    }

    @Test
    fun leavingTheAppOrTheWalkFinishesTheRecording() {
        await("New survey")
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.save(Floor("Home", "Attic")) }
        await("Attic")
        ui.onNodeWithText("Attic").performScrollTo().performClick()
        await("Walk & Scan")
        ui.onNodeWithText("Walk & Scan").performScrollTo().performClick()
        await("Continue to camera")
        ui.onNodeWithText("Continue to camera").performClick()
        await("Start mapping")
        ui.onNodeWithText("Start mapping").performClick()

        startRecording()
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        finished(1)
        while (vm.recordingNotice.value == null) Thread.sleep(50)
        vm.recordingNotice.value = null
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

        startRecording()
        ui.mainClock.autoAdvance = false
        ui.onNodeWithText("Manual").performScrollTo().performClick()
        val runs = finished(2)
        assertTrue(runs.size == 2)
        // ARCore is disabled here, so nothing may claim to come from it.
        for (run in runs) {
            val streams =
                Json.parseToJsonElement(File(run, "manifest.json").readText())
                    .jsonObject["streams"]!!
                    .jsonObject
                    .mapValues { it.value.jsonPrimitive.content }
            val missing = setOf("poses", "tracking", "light", "camera_intrinsics", "planes")
            assertTrue("$streams", missing.all { streams[it] == "UNAVAILABLE" })
            assertTrue("$streams", streams["wifi"] == "ENABLED")
        }
    }
}
