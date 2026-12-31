package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import dev.datapagan.heatmap.network.Diagnostics
import dev.datapagan.heatmap.rendering.png
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    // A single real Activity launch aims to avoid the API 37 emulator's task-preview graphics crash
    // when it switches between MainActivity and Compose's test EmptyActivity.
    @Test(timeout = 180_000)
    fun manualSurveyAndCalibrationUseOneActivityWithoutCameraPermission() {
        Log.i("DeviceTest", "Manual survey start")
        ui.waitUntil(30000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            ui.activity.checkSelfPermission(Manifest.permission.CAMERA),
        )
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Draw").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.waitUntil(30000) {
            ui.onAllNodesWithText("Room").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Room").assertIsSelected()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        canvas.performTouchInput { click(center * .5f) }
        ui.onNodeWithText("First point set.", substring = true).assertExists()
        canvas.performTouchInput { click(center * 1.5f) }
        ui.onNodeWithText("Undo").performScrollTo().assertIsEnabled()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Floor 1").performScrollTo().performClick()
        ui.onNodeWithText("Survey").assertIsSelected()
        ui.onNodeWithContentDescription("Floor plan", substring = true).performTouchInput {
            click(center)
        }
        ui.onNodeWithText("Measure").performScrollTo().assertIsDisplayed()
        measureOnVirtualWifi()
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            ui.activity.checkSelfPermission(Manifest.permission.CAMERA),
        )
        ui.onNodeWithContentDescription("Back").performClick()
        Log.i("DeviceTest", "Metres calibration including activity recreation")
        checkCalibrated(Prefs(), "2", recreate = true)
        Log.i("DeviceTest", "Feet calibration")
        checkCalibrated(Prefs(feet = true), "6.56168")
        Log.i("DeviceTest", "Depth scale lock")
        depthSurveyPreventsRescalingEntireFloor()
        Log.i("DeviceTest", "All calibration assertions complete")
    }

    private fun measureOnVirtualWifi() {
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val floor = vm.floors.value!!.single { it.name == "Floor 1" }
        // The emulator radio is synthetic. Do not start a speed test or a network probe.
        val prefs = vm.prefs.value.copy(probe = false, identifiers = false)
        ui.runOnIdle { vm.settings(prefs) }
        ui.waitUntil(15000) { vm.prefs.value == prefs }
        val unavailable = runCatching { Diagnostics(app).read(Pt(0f, 0f)) }.exceptionOrNull()
        if (unavailable != null)
            assertTrue(
                "Unexpected emulator preflight error",
                unavailable.message in
                    listOf(
                        "Connect to Wi-Fi before measuring.",
                        "Waiting for a valid Wi-Fi reading",
                    ),
            )
        ui.onNodeWithText("Measure").performScrollTo().performClick()
        ui.waitUntil(15000) {
            val stored = vm.floors.value!!.single { it.id == floor.id }
            (stored.surveys.single().samples.size == 1 && vm.writes.value.isEmpty()) ||
                (unavailable != null &&
                    ui.onAllNodesWithText(requireNotNull(unavailable.message))
                        .fetchSemanticsNodes()
                        .isNotEmpty())
        }
        val saved = vm.floors.value!!.single { it.id == floor.id }
        if (saved.surveys.single().samples.isEmpty()) {
            ui.onNodeWithText(requireNotNull(unavailable?.message))
                .performScrollTo()
                .assertIsDisplayed()
            assertEquals(floor, saved)
            Log.i("DeviceTest", "Virtual Wi-Fi unavailable; verified manual retry remains possible")
            return
        }
        val measured = saved.surveys.single().samples.single()
        assertTrue(requireNotNull(measured.rssi) in -126..-1)
        assertEquals(null, measured.bssid)
        assertEquals(null, measured.pingOutcome)
        assertEquals(floor.walls, saved.walls)
        val reopened = Maps(app)
        ui.waitUntil(10000) { reopened.floors.value != null }
        assertEquals(saved, reopened.floors.value!!.single { it.id == floor.id })
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Floor 1").performScrollTo().performClick()
        ui.onNodeWithText("Layers").performClick()
        ui.onNodeWithText("1 reading").performScrollTo().assertIsDisplayed()
        Log.i("DeviceTest", "Virtual Wi-Fi reading saved and independently reloaded")
    }

    private val app
        get() = ui.activity.application

    private fun fixture(depth: Boolean = false) =
        Floor(
            "Home",
            "Calibrate ${UUID.randomUUID().toString().take(8)}",
            origin = Pt(-2f, -2f),
            width = 4f,
            height = 4f,
            image = true,
            walls = listOf(Wall(Pt(-1f, -1f), Pt(1f, -1f))),
            surveys =
                listOf(
                    Survey(samples = listOf(Sample(Pt(-1f, 1f), rssi = -70)), geometry = depth),
                    Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -60))),
                ),
        )

    private fun open(floor: Floor, prefs: Prefs): Maps {
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        ui.runOnIdle { vm.settings(prefs) }
        ui.waitUntil(15000) { vm.floors.value != null && vm.prefs.value == prefs }
        val image = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        vm.image(floor).outputStream().use {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
        ui.runOnIdle { vm.save(floor) }
        ui.waitUntil(5000) { vm.writes.value.isEmpty() }
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        ui.onNodeWithText("Edit").performClick()
        ui.onNodeWithText("Scale").performClick()
        return vm
    }

    private fun calibrate(length: String, recreate: Boolean = false) {
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        // The accessibility cursor starts at the plan centre. Choose two exactly 1 m apart.
        fun selectCursor() {
            val select =
                requireNotNull(canvas.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle { assertTrue(select()) }
        }
        selectCursor()
        repeat(4) {
            val step =
                canvas.fetchSemanticsNode().config[SemanticsActions.CustomActions].single {
                    it.label == "Right 25 centimeters"
                }
            ui.runOnIdle { assertTrue(step.action()) }
        }
        selectCursor()
        Log.i("DeviceTest", "Entering calibration length")
        ui.onNode(hasSetTextAction()).performTextReplacement(length)
        if (recreate) {
            Log.i("DeviceTest", "Recreating activity with pending calibration")
            ui.activityRule.scenario.recreate()
            ui.waitUntil(15000) {
                ui.onAllNodesWithText("Actual length", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            val entered =
                ui.onNode(hasSetTextAction())
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.EditableText]
            assertEquals(length, entered.text)
        }
        Log.i("DeviceTest", "Applying calibration")
        ui.onNodeWithText("Apply").performClick()
    }

    private fun assertExports(floor: Floor, vm: Maps) = runBlocking {
        val survey = floor.surveys.last()
        val csv = StringWriter()
        csv(survey, false, csv)
        val row = csv.toString().lineSequence().drop(1).first().split(',')
        assertEquals(2f, row[1].toFloat(), .001f)
        assertEquals(2f, row[2].toFloat(), .001f)

        val plan = BitmapFactory.decodeFile(vm.image(floor).path)
        assertEquals(120, plan.width)
        val out = ByteArrayOutputStream()
        png(floor, survey, plan, Layer.Signal, 2f, .8f, out)
        val bytes = out.toByteArray()
        val rendered = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        // The wall and sample retain their normalized positions relative to the plan image.
        assertEquals(Color.BLACK, rendered.getPixel(1080, 680))
        assertEquals(Color.BLACK, rendered.getPixel(1580, 1680))
        rendered.recycle()
        plan.recycle()
    }

    private fun checkCalibrated(prefs: Prefs, length: String, recreate: Boolean = false) {
        val floor = fixture()
        val vm = open(floor, prefs)
        calibrate(length, recreate)
        ui.waitUntil(5000) {
            vm.writes.value.isEmpty() && vm.floors.value!!.single { it.id == floor.id }.width > 7.9f
        }
        val scaled = vm.floors.value!!.single { it.id == floor.id }
        assertEquals(8f, scaled.width, .001f)
        assertEquals(8f, scaled.height, .001f)
        assertEquals(Pt(-4f, -4f), scaled.origin)
        assertEquals(Wall(Pt(-2f, -2f), Pt(2f, -2f)), scaled.walls.single())
        assertEquals(listOf(Pt(-2f, 2f), Pt(2f, 2f)), scaled.surveys.map { it.samples.single().p })
        assertEquals(floor.surveys.map { it.id }, scaled.surveys.map { it.id })
        assertEquals(listOf(-70, -60), scaled.surveys.map { it.samples.single().rssi })

        val reopened = Maps(app)
        ui.waitUntil(5000) { reopened.floors.value != null }
        val saved = reopened.floors.value!!.single { it.id == floor.id }
        assertEquals(scaled, saved)
        assertExports(saved, reopened)
        ui.onNodeWithContentDescription("Back").performClick()
    }

    private fun depthSurveyPreventsRescalingEntireFloor() {
        val floor = fixture(depth = true)
        val vm = open(floor, Prefs())
        calibrate("2")
        ui.waitUntil(5000) {
            ui.onAllNodesWithText(
                    "Check the length. Floors with depth scans use fixed metric scale."
                )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(floor, vm.floors.value!!.single { it.id == floor.id })
        assertTrue(vm.writes.value.isEmpty())
    }
}
