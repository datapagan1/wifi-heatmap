package dev.datapagan.heatmap

import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** ci/emulator runs one method at a time, before and after installing over a release APK. */
class UpdateTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val floor =
        Floor(
            "Rehearsal",
            "Update",
            id = "update-rehearsal",
            walls = listOf(Wall(Pt(1f, 1f), Pt(3f, 1f))),
            surveys =
                listOf(
                    Survey(
                        id = "update-survey",
                        started = 1,
                        samples = listOf(Sample(Pt(2f, 2f), time = 1, rssi = -55)),
                    )
                ),
        )

    // Only ci/emulator's rehearsal has an earlier install to check. A debuggable app must fail
    // there, because a skipped test also ends in "OK (1 test)".
    @Before
    fun rehearsalOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("releaseRehearsal") == "true")
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
    }

    @Test
    fun saveFloor() = runBlocking {
        val maps = loaded()
        assertEquals(emptyList<Floor>(), maps.floors.value)
        maps.save(floor)
        withTimeout(30_000) { maps.writes.first { it.isEmpty() } }
        Unit
    }

    @Test
    fun savedFloorIsStillThere() = runBlocking {
        assertEquals(listOf(floor), loaded().floors.value)
    }

    private suspend fun loaded() =
        Maps(app).also { maps -> withTimeout(30_000) { maps.floors.first { it != null } } }
}
