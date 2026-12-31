package dev.datapagan.heatmap.capture

import android.os.Looper
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Maps
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CandidateStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val app
        get() = RuntimeEnvironment.getApplication()

    private fun await(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("Timed out", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun maps() = Maps(app).also { m -> await { m.floors.value != null } }

    private fun fixture(): Pair<File, CandidatePlanRead.FingerprintChecked> {
        val (original, root) = candidateFixture(folder)
        val local = File(recordingsDirectory(app), "candidate-test")
        assertTrue(original.copyRecursively(local))
        return local to (readCandidatePlan(local, root, 0) as CandidatePlanRead.FingerprintChecked)
    }

    @Test
    fun savesOnlyNewFloorAndItSurvivesReopeningDatabase() {
        val (source, value) = fixture()
        val before = source.listFiles()!!.associate { it.name to it.readBytes().toList() }
        val vm = maps()
        val original = Floor("Home", "Ground")
        vm.save(original)
        await { vm.writes.value.isEmpty() }
        vm.saveCandidateCopy(source, value)
        assertTrue(vm.inUse(source))
        await { vm.candidateSaveJob?.isCompleted == true }
        assertTrue(vm.error.value!!.startsWith("Saved"))
        assertFalse(vm.inUse(source))
        val floors = vm.floors.value!!
        assertEquals(2, floors.size)
        assertEquals(original, floors.first { it.id == original.id })
        val new = floors.single { it.id != original.id }
        assertTrue(new.surveys.single().samples.isEmpty())
        assertTrue(new.walls.all { it.estimated })
        assertEquals(floors.toSet(), maps().floors.value!!.toSet())
        assertEquals(before, source.listFiles()!!.associate { it.name to it.readBytes().toList() })
    }

    @Test
    fun changedSourceAfterPreviewDoesNotCreateAnyFloor() {
        val (source, value) = fixture()
        val vm = maps()
        File(source, "poses.csv").appendText("\n")
        vm.saveCandidateCopy(source, value)
        await { vm.candidateSaveJob?.isCompleted == true }
        assertTrue(vm.error.value!!.startsWith("Could not save"))
        assertTrue(vm.floors.value!!.isEmpty())
        assertFalse(vm.inUse(source))
        assertTrue(maps().floors.value!!.isEmpty())
    }
}
