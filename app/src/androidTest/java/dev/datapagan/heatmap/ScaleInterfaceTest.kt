package dev.datapagan.heatmap

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ScaleInterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun avoidBrokenApi37TaskSnapshotReadback() {
        // API 37's emulator gralloc aborts system_server on real task-preview readback.
        // This is test-only; the activity still renders normally and every UI assertion runs.
        if (Build.VERSION.SDK_INT >= 37) {
            ui.activityRule.scenario.onActivity {
                it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                it.setRecentsScreenshotEnabled(false)
            }
        }
    }

    private val app = ApplicationProvider.getApplicationContext<Application>()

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
        val vm = Maps(app)
        ui.setContent { App(vm, prefs) }
        ui.waitUntil(15000) { vm.floors.value != null }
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

    private fun calibrate(length: String) {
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
        ui.onNode(hasSetTextAction()).performTextInput(length)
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

    private fun checkCalibrated(prefs: Prefs, length: String) {
        val floor = fixture()
        val vm = open(floor, prefs)
        calibrate(length)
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
    }

    @Test fun calibratesMetresAndKeepsExportsAligned() = checkCalibrated(Prefs(), "2")

    @Test
    fun calibratesFeetButStoresAndExportsMeters() = checkCalibrated(Prefs(feet = true), "6.56168")

    @Test
    fun depthSurveyPreventsRescalingEntireFloor() {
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
