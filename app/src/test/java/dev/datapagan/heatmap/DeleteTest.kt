package dev.datapagan.heatmap

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
class DeleteTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val first = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -40)))
    private val second = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -50)), geometry = true)
    private val floor =
        Floor(
            "Home",
            "Doomed",
            image = true,
            walls = room(Pt(0f, 0f), Pt(3f, 3f)),
            surveys = listOf(first, second),
        )
    private val other = Floor("Home", "Other", image = true)

    private fun await(text: String) =
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }

    private fun ready(): Maps {
        await("New survey")
        return ViewModelProvider(ui.activity)[Maps::class.java]
    }

    private fun files(f: Floor, vm: Maps) =
        listOf(vm.image(f)) + (f.surveys + listOfNotNull(f.walkDraft?.survey)).map { vm.cloud(it) }

    private fun seed(vm: Maps, vararg floors: Floor) {
        floors.forEach { f ->
            files(f, vm).forEach { it.writeText("x") }
            ui.runOnIdle { vm.save(f) }
        }
        ui.waitUntil(5000) { vm.writes.value.isEmpty() }
    }

    private fun delete(vm: Maps, f: Floor, survey: Survey? = null) {
        ui.runOnIdle { vm.delete(f, survey) }
        ui.waitUntil(5000) { !vm.walkSaving.value }
    }

    private fun reload(): List<Floor> {
        val vm = Maps(ui.activity.application)
        ui.waitUntil(5000) { vm.floors.value != null }
        return vm.floors.value!!.sortedBy { it.name }
    }

    private fun tap(text: String) = ui.onNodeWithText(text).performClick()

    private fun openDetails() {
        ui.onNodeWithText(floor.name).performScrollTo().performClick()
        tap("Details")
    }

    private fun ask(button: String) = ui.onNodeWithText(button).performScrollTo().performClick()

    @Test
    fun deletesOnlyWhatWasConfirmed() {
        val vm = ready()
        seed(vm, floor, other)
        openDetails()
        for (button in listOf("Delete survey", "Delete floor")) {
            ask(button)
            ui.onNodeWithText("This cannot be undone.").assertIsDisplayed()
            tap("Cancel")
        }
        assertEquals(listOf(floor, other), vm.floors.value)
        assertTrue((files(floor, vm) + files(other, vm)).all { it.exists() })

        ask("Delete survey")
        ui.onNodeWithText("Survey #2", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Includes its depth scan.").assertIsDisplayed()
        tap("Delete")
        ui.waitUntil(5000) { !vm.walkSaving.value }
        val kept = floor.copy(surveys = listOf(first))
        assertEquals(listOf(kept, other), reload())
        assertTrue(!vm.cloud(second).exists() && files(kept, vm).all { it.exists() })

        tap("Details")
        ask("Delete floor")
        tap("Delete")
        await("Your places")
        ui.onNodeWithText(floor.name).assertDoesNotExist()
        assertEquals(listOf(other), reload())
        assertTrue(files(floor, vm).none { it.exists() })
        assertTrue(files(other, vm).all { it.exists() })
    }

    @Test
    fun deletingTheLastSurveyKeepsTheFloor() {
        val vm = ready()
        val single = floor.copy(surveys = listOf(first))
        seed(vm, single)
        delete(vm, single, first)
        val saved = reload().single()
        assertEquals(single.copy(surveys = saved.surveys), saved)
        assertNotEquals(first.id, saved.surveys.single().id)
        assertTrue(saved.surveys.single().samples.isEmpty())
        assertTrue(vm.image(single).exists() && !vm.cloud(first).exists())
    }

    @Test
    fun deletingAFloorRemovesItsInterruptedWalk() {
        val vm = ready()
        val interrupted = floor.copy(walkDraft = WalkDraft(Survey()))
        seed(vm, interrupted)
        delete(vm, interrupted)
        assertTrue(files(interrupted, vm).none { it.exists() })
        assertEquals(emptyList<Floor>(), reload())
    }

    @Test
    fun failedDeletionRemovesNothingAndOldWritesCannotReturn() {
        val vm = ready()
        seed(vm, floor)
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        fun sql(statement: String) =
            runBlocking(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL(statement) }
        try {
            for (event in listOf("INSERT", "DELETE")) sql(
                "CREATE TRIGGER fail_$event BEFORE $event ON Part " +
                    "BEGIN SELECT RAISE(ABORT, 'fixture'); END"
            )
            val edited = floor.copy(walls = emptyList())
            ui.runOnIdle { vm.save(edited) }
            ui.waitUntil(5000) { vm.writes.value[floor.id]?.failed == true }
            for (survey in listOf(second, null)) {
                delete(vm, edited, survey)
                await("Could not delete. Nothing was removed.")
                assertEquals(listOf(edited), vm.floors.value)
                assertEquals(listOf(floor), reload())
                assertTrue(files(floor, vm).all { it.exists() })
                assertTrue(vm.writes.value[floor.id]!!.failed)
            }
            sql("DROP TRIGGER fail_INSERT")
            sql("DROP TRIGGER fail_DELETE")
            delete(vm, edited)
            assertTrue(vm.writes.value.isEmpty())
            ui.runOnIdle { vm.retryFailedWrites() }
            assertEquals(emptyList<Floor>(), reload())
        } finally {
            db.close()
        }
    }

    @Test
    fun aFileThatCannotBeRemovedIsReportedAndRemovedLater() {
        val vm = ready()
        seed(vm, floor)
        val stuck = vm.image(floor)
        stuck.delete()
        val inside = File(stuck, "inside")
        assertTrue(stuck.mkdir() && inside.createNewFile())
        openDetails()
        ask("Delete floor")
        tap("Delete")
        await("Deleted, but some files could not be removed.")
        ui.onNodeWithText("Your places").assertExists()
        assertEquals(emptyList<Floor>(), reload())
        assertTrue(inside.exists())

        assertTrue(inside.delete() && stuck.delete())
        stuck.writeText("x")
        reload()
        assertTrue(!stuck.exists())
    }

    @Test
    fun cleanUpKeepsWhatCouldStillBeNeeded() {
        val vm = ready()
        val saved = floor.copy(walkDraft = WalkDraft(Survey()))
        seed(vm, saved)
        val dir = ui.activity.filesDir
        fun unused(name: String) = File(dir, name).apply { writeText("x") }
        val orphans = listOf("png", "xyz").map { unused("${UUID.randomUUID()}.$it") }
        val foreign = listOf(unused("notes.png"), unused("${UUID.randomUUID()}.txt"))
        val kept = files(saved, vm) + foreign
        val db = Room.databaseBuilder(ui.activity, MapsDb::class.java, "homes.db").build()
        try {
            runBlocking { db.plans().put(listOf(Part("bad", 0, "{"))) }
            reload()
            assertTrue((kept + orphans).all { it.exists() })
            runBlocking { db.plans().delete("bad") }
        } finally {
            db.close()
        }
        reload()
        assertTrue(kept.all { it.exists() })
        assertTrue(orphans.none { it.exists() })

        // After Start fresh, the older database still refers to its files.
        assertTrue(ui.activity.getDatabasePath("homes-2.db").createNewFile())
        orphans.forEach { it.writeText("x") }
        assertEquals(emptyList<Floor>(), reload())
        assertTrue((kept + orphans).all { it.exists() })
    }
}
