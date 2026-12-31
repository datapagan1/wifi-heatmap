package dev.datapagan.heatmap

import dev.datapagan.heatmap.walk.Registration
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkDraftTest {
    @Test
    fun onlyAnActiveWalkHidesItsOwnRecoveryDraft() {
        val active = Floor("Home", "Ground", walkDraft = WalkDraft(Survey()))
        val other = Floor("Home", "Upper", walkDraft = WalkDraft(Survey()))
        val healthy = Floor("Home", "Garage")

        assertNull(listOf(healthy, active).recoverableDraft(active.id))
        assertEquals(active, listOf(healthy, active).recoverableDraft())
        assertEquals(other, listOf(active, other).recoverableDraft(active.id))
        assertNull(listOf(healthy).recoverableDraft())
    }

    @Test
    fun interruptedWalkRoundTripsAndRecoversIntoExistingFloor() {
        val calibrated =
            Survey(geometry = true, samples = listOf(Sample(Pt(1f, 2f), height = 1.4f)))
        val draftSurvey = Survey(samples = listOf(Sample(Pt(3f, 4f), rssi = -61)))
        val floor =
            Floor(
                "Home",
                "Upper",
                width = 8f,
                height = 6f,
                walls = room(Pt(0f, 0f), Pt(8f, 6f)),
                surveys = listOf(calibrated, Survey()),
                walkDraft = WalkDraft(draftSurvey),
            )
        val parts =
            Json.encodeToString(floor).chunked(80).mapIndexed { i, part -> Part(floor.id, i, part) }
        val restored = decodeFloor(parts)

        assertEquals(floor, restored)
        val recovered = restored.walkDraft!!.recover(restored)
        assertEquals(listOf(calibrated, draftSurvey), recovered.surveys)
        assertEquals(floor.walls, recovered.walls)
        assertEquals(8f, recovered.width, 0f)
        assertEquals(6f, recovered.height, 0f)
        assertNull(recovered.walkDraft)
        assertFalse(recovered.surveys.last().geometry)
        assertNull(recovered.surveys.last().samples.single().height)
    }

    @Test
    fun recoveryReplacesOnlyTheEmptyPlaceholderAndNeverAddsDuplicates() {
        val old = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -70)))
        val draft = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -60)))
        val floor =
            Floor("Home", "Ground", surveys = listOf(old, Survey()), walkDraft = WalkDraft(draft))

        val recovered = floor.walkDraft!!.recover(floor)

        assertEquals(listOf(old, draft), recovered.surveys)
        assertTrue(recovered.walkDraft == null)
    }

    @Test
    fun recoveryKeepsEveryCompletedSurveyWhenThereIsNoEmptyPlaceholder() {
        val first = Survey(samples = listOf(Sample(Pt(1f, 1f), rssi = -72)))
        val latest = Survey(samples = listOf(Sample(Pt(2f, 2f), rssi = -64)))
        val draft = Survey(samples = listOf(Sample(Pt(3f, 3f), rssi = -59)))
        val floor =
            Floor("Home", "Ground", surveys = listOf(first, latest), walkDraft = WalkDraft(draft))

        val recovered = floor.walkDraft!!.recover(floor)

        assertEquals(listOf(first, latest, draft), recovered.surveys)
        assertNull(recovered.walkDraft)
    }

    @Test
    fun draftCreationPreservesOrProjectsBoundsAsRequested() {
        val survey = Survey(samples = listOf(Sample(Pt(20f, 30f), rssi = -58)))
        val walls = room(Pt(20f, 30f), Pt(24f, 33f))
        val aligned = walkDraft(survey, walls, listOf(Pt(22f, 31f)), preservePlan = true)
        val independent = walkDraft(survey, walls, listOf(Pt(22f, 31f)), preservePlan = false)

        assertEquals(WalkDraft(survey), aligned)
        assertEquals(Pt(19.4f, 29.4f), independent.origin)
        assertEquals(5.2f, independent.width!!, 0.001f)
        assertEquals(4.2f, independent.height!!, 0.001f)
        assertEquals(walls, independent.walls)
    }

    @Test
    fun walkProjectionRegistersSamplesSubtractsGroundAndKeepsReadingMetadata() {
        val samples =
            listOf(
                Sample(Pt(2f, 2f), time = 1234L, height = 2.5f, rssi = -58, frequency = 5200),
                Sample(Pt(3f, 2f), time = 5678L, height = null, rssi = -62),
            )
        val alignment = Registration(Pt(1f, 2f), Pt(10f, 20f), cosine = 0f, sine = 1f)

        val projected = samples.projectForWalk(alignment, ground = .5f)

        assertEquals(Pt(10f, 21f), projected[0].p)
        assertEquals(2f, projected[0].height!!, 0f)
        assertEquals(-58, projected[0].rssi)
        assertEquals(5200, projected[0].frequency)
        assertEquals(1234L, projected[0].time)
        assertNull(projected[0].bssid)
        assertEquals(Pt(10f, 22f), projected[1].p)
        assertNull(projected[1].height)
        assertEquals(-62, projected[1].rssi)
        assertEquals(5678L, projected[1].time)

        assertTrue(samples.projectForWalk(alignment, ground = null).all { it.height == null })
    }
}
