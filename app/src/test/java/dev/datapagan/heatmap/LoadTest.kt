package dev.datapagan.heatmap

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LoadTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun show(vm: Maps) = ui.setContent { App(vm, Prefs()) }

    private fun await(text: String) =
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun <T> withDb(block: suspend (Plans) -> T): T {
        val db = Room.databaseBuilder(app, MapsDb::class.java, "homes.db").build()
        return try {
            runBlocking { block(db.plans()) }
        } finally {
            db.close()
        }
    }

    @Test
    fun badRecordsAreSkippedAndKept() {
        val healthy = Floor(property = "Home", name = "Healthy", surveys = listOf(Survey()))
        val bad =
            listOf(
                Part(
                    "empty",
                    0,
                    Json.encodeToString(healthy.copy(id = "empty", surveys = emptyList())),
                ),
                // Parses, but its first part is missing.
                Part("gap", 1, Json.encodeToString(healthy.copy(id = "gap"))),
                Part("malformed", 0, "{"),
                // Claims to be the healthy floor, so saving it would overwrite that record.
                Part("mismatched", 0, Json.encodeToString(healthy)),
            )
        withDb { it.put(bad + Part(healthy.id, 0, Json.encodeToString(healthy))) }
        val vm = Maps(app)
        show(vm)
        await("Unreadable saved floors: 4. Their data is kept on this device.")
        assertEquals(listOf(healthy), vm.floors.value)
        assertEquals(4, vm.unreadable.value)

        val edited = healthy.copy(name = "Edited")
        assertTrue(runBlocking { vm.saveWalk(edited) })
        val reloaded = Maps(app)
        ui.waitUntil(15000) { reloaded.floors.value != null }
        assertEquals(listOf(edited), reloaded.floors.value)
        assertEquals(bad, withDb { it.all() }.filter { it.floorId != healthy.id })
    }

    @Test
    fun roomFailureCanBeRetried() {
        app.getDatabasePath("homes.db").parentFile!!.mkdirs()
        // Room refuses to downgrade from version 2.
        SQLiteDatabase.openOrCreateDatabase(app.getDatabasePath("homes.db"), null).use {
            it.version = 2
        }
        val vm = Maps(app)
        show(vm)
        await("Retry")
        assertNull(vm.floors.value)
        app.deleteDatabase("homes.db")
        ui.onNodeWithText("Retry").performClick()
        await("New survey")
    }

    @Test
    fun damagedDatabaseIsKeptAndCanBeReplaced() {
        val floor = Floor(property = "Home", name = "Saved", surveys = listOf(Survey()))
        withDb { it.put(listOf(Part(floor.id, 0, Json.encodeToString(floor)))) }
        val file = app.getDatabasePath("homes.db")
        val valid = file.readBytes()
        app.deleteDatabase("homes.db")
        val damaged = ByteArray(8192) { 'x'.code.toByte() }
        file.writeBytes(damaged)

        val vm = Maps(app)
        show(vm)
        await("Retry")
        assertNull(vm.floors.value)
        assertArrayEquals(damaged, file.readBytes())
        ui.onNodeWithText("Retry").performClick()
        ui.waitUntil(15000) { !vm.loadFailed.value }
        ui.waitUntil(15000) { vm.loadFailed.value }
        await("Retry")
        assertNull(vm.floors.value)
        assertArrayEquals(damaged, file.readBytes())

        app.deleteDatabase("homes.db")
        file.writeBytes(valid)
        ui.onNodeWithText("Retry").performClick()
        ui.waitUntil(15000) { vm.floors.value != null }
        assertEquals(listOf(floor), vm.floors.value)
    }

    @Test
    fun damagedPagesAreKept() {
        // Large enough to span many pages, so the header and schema stay readable.
        val floor = Floor(property = "Home", name = "x".repeat(100000), surveys = listOf(Survey()))
        withDb { it.put(listOf(Part(floor.id, 0, Json.encodeToString(floor)))) }
        val file = app.getDatabasePath("homes.db")
        val damaged = file.readBytes()
        damaged.fill('x'.code.toByte(), damaged.size / 2)
        file.writeBytes(damaged)

        val vm = Maps(app)
        show(vm)
        await("Retry")
        assertNull(vm.floors.value)
        assertArrayEquals(damaged, file.readBytes())
    }
}
