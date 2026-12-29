package dev.datapagan.heatmap

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
class InterfaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun oledBackgroundIsBlack() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("OLED Black").performScrollTo().performClick()
        ui.waitUntil(5000) {
            ui.onAllNodes(hasText("OLED Black") and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Back").performClick()
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        org.junit.Assert.assertEquals(
            android.graphics.Color.BLACK,
            image.getPixel(image.width / 2, image.height - 4),
        )
    }

    private fun seedDraft(vm: Maps, db: MapsDb, floor: Floor) {
        vm.checkpoint(floor)
        ui.waitUntil(5000) {
            runBlocking { db.plans().all().any { it.floorId == floor.id } }
        }
        val saved = runBlocking { decodeFloor(db.plans().all().filter { it.floorId == floor.id }) }
        ui.runOnIdle { vm.floors.value = listOf(saved) }
    }

    @Test
    fun keepsInterruptedWalkAndPersistsRecoveredSurvey() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val draft = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))
        val floor =
            Floor(
                "Test home",
                "Ground",
                surveys = listOf(previous, Survey()),
                walkDraft = WalkDraft(draft),
            )
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            seedDraft(vm, db, floor)
            ui.onNodeWithText("Keep survey").performClick()
            ui.waitUntil(5000) { vm.floors.value?.singleOrNull()?.walkDraft == null }
            val saved = runBlocking {
                decodeFloor(db.plans().all().filter { it.floorId == floor.id })
            }
            assertEquals(listOf(previous, draft), saved.surveys)
            assertNull(saved.walkDraft)
        } finally {
            db.close()
        }
    }

    @Test
    fun discardsInterruptedWalkAndPersistsExistingSurveysOnly() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        val vm = ViewModelProvider(ui.activity)[Maps::class.java]
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val floor =
            Floor(
                "Test home",
                "Ground",
                surveys = listOf(previous),
                walkDraft = WalkDraft(Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))),
            )
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            seedDraft(vm, db, floor)
            ui.onNodeWithText("Discard").performClick()
            ui.waitUntil(5000) { vm.floors.value?.singleOrNull()?.walkDraft == null }
            val saved = runBlocking {
                decodeFloor(db.plans().all().filter { it.floorId == floor.id })
            }
            assertEquals(listOf(previous), saved.surveys)
            assertNull(saved.walkDraft)
        } finally {
            db.close()
        }
    }

    @Test
    fun drawAndReopen() {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("New survey").performClick()
        ui.onNodeWithText("Draw").performScrollTo().performClick()
        ui.onNodeWithText("Continue").performScrollTo().performClick()
        ui.onNodeWithText("Room").assertIsSelected()
        val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
        canvas.performTouchInput { click(percentOffset(.25f, .35f)) }
        canvas.performTouchInput { click(percentOffset(.75f, .65f)) }
        ui.onNodeWithText("Undo").assertIsEnabled().performClick()
        ui.onNodeWithText("Redo").assertIsEnabled().performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Floor 1").performScrollTo().performClick()
        ui.onNodeWithText("Survey").assertIsSelected()
    }
}
