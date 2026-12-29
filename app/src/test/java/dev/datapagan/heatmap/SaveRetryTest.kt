package dev.datapagan.heatmap

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SaveRetryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun stored(db: MapsDb, id: String): Floor? = runBlocking {
        db.plans().all().filter { it.floorId == id }.takeIf { it.isNotEmpty() }?.let(::decodeFloor)
    }

    private fun failWrites(db: MapsDb, id: String) =
        runBlocking(Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_plan_save BEFORE INSERT ON Part WHEN NEW.floorId = '$id' " +
                    "BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END"
            )
        }

    private fun allowWrites(db: MapsDb) =
        runBlocking(Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_plan_save")
        }

    private fun ready(): Maps {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText("New survey").fetchSemanticsNodes().isNotEmpty()
        }
        return ViewModelProvider(ui.activity)[Maps::class.java]
    }

    private fun saveAndWait(vm: Maps, db: MapsDb, floor: Floor) {
        ui.runOnIdle { vm.save(floor) }
        ui.waitUntil(5000) { vm.writes.value.isEmpty() && stored(db, floor.id) == floor }
    }

    @Test
    fun failedEditAndMeasurementStayVisibleUntilRetryAndPersistOnce() {
        val vm = ready()
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val floor = Floor("Home", "Save retry floor", surveys = listOf(previous, Survey()))
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            saveAndWait(vm, db, floor)
            failWrites(db, floor.id)
            ui.runOnIdle { installUnidentifiedTestWifi(ui.activity.application) }
            ui.onNodeWithText("Save retry floor").performScrollTo().performClick()
            ui.onNodeWithText("Edit").performClick()
            val canvas = ui.onNodeWithContentDescription("Floor plan", substring = true)
            canvas.performTouchInput { click(center * .5f) }
            canvas.performTouchInput { click(center * 1.5f) }
            ui.waitUntil(5000) {
                val write = vm.writes.value[floor.id]
                write?.failed == true && write.floor.walls.size == 4
            }
            ui.onNodeWithText("Unsaved changes:", substring = true).assertIsDisplayed()
            assertEquals(floor, stored(db, floor.id))

            ui.onNodeWithText("Survey").performClick()
            canvas.performTouchInput { click(center) }
            ui.onNodeWithText("Measure").performScrollTo().performClick()
            ui.waitUntil(5000) {
                val write = vm.writes.value[floor.id]
                write?.failed == true && write.floor.surveys.last().samples.size == 1
            }
            assertEquals(floor, stored(db, floor.id))
            val expected = vm.floors.value!!.single { it.id == floor.id }
            ui.activityRule.scenario.recreate()
            assertSame(vm, ViewModelProvider(ui.activity)[Maps::class.java])
            ui.onNodeWithText("Unsaved changes:", substring = true).assertIsDisplayed()
            allowWrites(db)
            ui.onNodeWithText("Retry save").performClick()
            ui.waitUntil(5000) { vm.writes.value.isEmpty() }
            val saved = requireNotNull(stored(db, floor.id))
            assertEquals(expected, saved)
            assertEquals(4, saved.walls.size)
            assertEquals(previous, saved.surveys.first())
            assertEquals(1, saved.surveys.last().samples.size)
            assertEquals(-60, saved.surveys.last().samples.single().rssi)
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText("Unsaved changes:", substring = true).assertDoesNotExist()
        } finally {
            allowWrites(db)
            db.close()
        }
    }

    @Test
    fun durableRecoveryCannotBeOverwrittenByFailedCheckpointRetry() {
        val vm = ready()
        val previous = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val floor = Floor("Home", "Recovery floor", surveys = listOf(previous))
        val draft = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))
        val checkpoint = floor.copy(walkDraft = WalkDraft(draft))
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            saveAndWait(vm, db, floor)
            failWrites(db, floor.id)
            ui.runOnIdle { vm.checkpoint(checkpoint) }
            ui.waitUntil(5000) { vm.writes.value[floor.id]?.failed == true }
            assertEquals(floor, stored(db, floor.id))
            allowWrites(db)
            ui.onNodeWithText("Keep survey").performClick()
            ui.waitUntil(5000) {
                vm.writes.value.isEmpty() && vm.floors.value?.single()?.walkDraft == null
            }
            ui.runOnIdle { vm.retryFailedWrites() }
            assertTrue(vm.writes.value.isEmpty())
            val saved = requireNotNull(stored(db, floor.id))
            assertEquals(listOf(previous, draft), saved.surveys)
            assertNull(saved.walkDraft)
        } finally {
            allowWrites(db)
            db.close()
        }
    }

    @Test
    fun failedWalkResolutionReportsWithoutOverwritingUnseenOutcome() {
        ready()
        // Independent Maps instance with no UI collector, like a retained VM between activities.
        val vm = Maps(ui.activity.application)
        ui.waitUntil(5000) { vm.floors.value != null }
        val floor = Floor("Home", "Walk failure", walkDraft = WalkDraft(Survey()))
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            saveAndWait(vm, db, floor)
            failWrites(db, floor.id)
            val resolved = floor.walkDraft!!.recover(floor)
            assertFalse(runBlocking { vm.saveWalk(resolved) })
            assertEquals(
                "Could not save the walk. Recovery may contain only the last checkpoint.",
                vm.error.value,
            )
            vm.error.value = "CSV export saved."
            assertFalse(runBlocking { vm.saveWalk(resolved) })
            assertEquals("CSV export saved.", vm.error.value)
            assertEquals(floor, stored(db, floor.id))
        } finally {
            allowWrites(db)
            db.close()
        }
    }
}
