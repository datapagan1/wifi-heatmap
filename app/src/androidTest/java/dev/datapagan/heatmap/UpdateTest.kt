package dev.datapagan.heatmap

import android.app.Application
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** ci/emulator runs one method at a time, before and after installing over a release APK. */
class UpdateTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val geometry =
        ByteBuffer.allocate(12).putFloat(1.25f).putFloat(2.5f).putFloat(.75f).array()
    private val savedSurveys =
        listOf(
            Survey(
                id = "update-survey-1",
                started = 1,
                samples = listOf(Sample(Pt(2f, 2f), time = 1, rssi = -55)),
                geometry = true,
            ),
            Survey(
                id = "update-survey-2",
                started = 2,
                samples = listOf(Sample(Pt(4f, 3f), time = 2, rssi = -65)),
            ),
        )
    private val draftSurvey =
        Survey(
            id = "update-draft-survey",
            started = 3,
            samples = listOf(Sample(Pt(6f, 4f), time = 3, rssi = -75, automatic = true)),
        )
    private val draftWalls = listOf(Wall(Pt(5f, 2f), Pt(5f, 5f), estimated = true))
    private val floor =
        Floor(
            "Rehearsal",
            "Update",
            id = "update-rehearsal",
            image = true,
            walls = listOf(Wall(Pt(1f, 1f), Pt(3f, 1f))),
            surveys = savedSurveys,
            walkDraft = WalkDraft(draftSurvey, walls = draftWalls),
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
        maps.image(floor).writeBytes(planBytes())
        maps.cloud(savedSurveys.single { it.geometry }).writeBytes(geometry)
        maps.save(floor)
        withTimeout(30_000) { maps.writes.first { it.isEmpty() } }
        assertSavedAndRecoverable(maps)
        Unit
    }

    @Test
    fun savedFloorIsStillThere() = runBlocking {
        assertSavedAndRecoverable(loaded())
    }

    private fun assertSavedAndRecoverable(maps: Maps) {
        assertEquals(listOf(floor), maps.floors.value)
        val saved = requireNotNull(maps.floors.value).single()
        assertArrayEquals(planBytes(), maps.image(saved).readBytes())
        val geometrySurvey = saved.surveys.single { it.geometry }
        assertArrayEquals(geometry, maps.cloud(geometrySurvey).readBytes())
        assertEquals(
            floor.copy(surveys = savedSurveys + draftSurvey, walls = draftWalls, walkDraft = null),
            requireNotNull(saved.walkDraft).recover(saved),
        )
    }

    private fun planBytes() =
        ByteArrayOutputStream().use { out ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                bitmap.setPixel(0, 0, 0xff123456.toInt())
                bitmap.setPixel(1, 0, 0xffabcdef.toInt())
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            } finally {
                bitmap.recycle()
            }
            out.toByteArray()
        }

    private suspend fun loaded() =
        Maps(app).also { maps -> withTimeout(30_000) { maps.floors.first { it != null } } }
}
