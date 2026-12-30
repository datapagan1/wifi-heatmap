package dev.datapagan.heatmap.viewer

import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.insertDoor
import dev.datapagan.heatmap.room
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanModelTest {
    @Test
    fun twoRoomsKeepTheirSharedDoorOpenAndDoNotMirrorThePlan() {
        val walls =
            (room(Pt(0f, 0f), Pt(4f, 4f)) + room(Pt(4f, 0f), Pt(8f, 4f))).insertDoor(Pt(4f, 2f))
        val floor = Floor("Fixture", "Ground", width = 8f, height = 4f, walls = walls)
        val survey = floor.surveys.single()
        val model = planModel(floor, survey, 2.5f)
        assertEquals(1, model.openings)
        assertEquals(8, model.confirmedCount)
        assertEquals(0, model.estimatedCount)
        val triangles = model.confirmed.toList().chunked(18)
        for (face in triangles) {
            val x = listOf(face[0], face[3])
            val z = listOf(face[2], face[5])
            if (x.all { it == 0f }) assertTrue(z.min() >= .449f || z.max() <= -.449f)
            assertEquals(2.5f, face[7], 0f)
        }
        assertArrayEquals(
            floatArrayOf(
                -4f,
                0f,
                -2f,
                0f,
                0f,
                4f,
                0f,
                -2f,
                1f,
                0f,
                -4f,
                0f,
                2f,
                0f,
                1f,
                4f,
                0f,
                2f,
                1f,
                1f,
            ),
            model.bounds.floorVertices(),
            0f,
        )
        assertEquals(walls, floor.walls)
    }

    @Test
    fun incompletePlanNeverInventsAWallAndConfirmedDuplicateWins() {
        val estimated = Wall(Pt(-2f, -3f), Pt(1f, -3f), estimated = true)
        val confirmed = estimated.copy(estimated = false)
        val other = Wall(Pt(1f, -3f), Pt(1f, 0f), estimated = true)
        val floor =
            Floor(
                "Fixture",
                "Open",
                origin = Pt(-2f, -3f),
                width = 3f,
                height = 3f,
                walls = listOf(estimated, confirmed, other),
            )
        val model = planModel(floor, floor.surveys.single(), 3f)
        assertEquals(1, model.confirmedCount)
        assertEquals(1, model.estimatedCount)
        assertEquals(0, model.openings)
        assertEquals(Pt(-.5f, -1.5f), model.bounds.center)
        assertArrayEquals(
            floatArrayOf(-1.5f, 0f, -1.5f, 1.5f, 0f, -1.5f, -1.5f, 3f, -1.5f),
            model.confirmed.copyOf(9),
            0f,
        )
        assertEquals(3, floor.walls.size)
    }

    @Test
    fun emptyPlanAndAssumedHeightBounds() {
        val floor = Floor("Fixture", "Imported", image = true)
        val model = planModel(floor, floor.surveys.single(), ASSUMED_ROOM_HEIGHT)
        assertEquals(0, model.confirmedCount + model.estimatedCount)
        assertEquals(20, model.bounds.floorVertices().size)
        assertThrows(IllegalArgumentException::class.java) {
            planModel(floor, floor.surveys.single(), Float.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            planModel(floor, floor.surveys.single(), .5f)
        }
    }

    @Test
    fun savedPointsUseSameMetreTransformAndInvalidFileIsRefused() {
        val file = File.createTempFile("model", ".xyz")
        try {
            DataOutputStream(file.outputStream()).use {
                it.writeFloat(2f)
                it.writeFloat(-3f)
                it.writeFloat(1.7f)
                it.writeFloat(4f)
                it.writeFloat(-1f)
                it.writeFloat(.2f)
            }
            val bounds = ModelBounds(Pt(0f, -4f), Pt(4f, 0f), 2.5f)
            val points = runBlocking { modelPoints(file, bounds) }
            assertEquals(2L, points.total)
            assertEquals(2, points.displayed)
            assertArrayEquals(floatArrayOf(0f, 1.7f, -1f, 2f, .2f, 1f), points.vertices, .0001f)
            file.appendBytes(byteArrayOf(1))
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { modelPoints(file, bounds) }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun cameraControlsStayFiniteAndBounded() {
        val home = ModelOrbit()
        assertEquals(25f, home.rotate(345f, 0f).azimuth, 0f)
        assertEquals(80f, home.rotate(0f, 100f).elevation, 0f)
        assertEquals(10f, home.rotate(0f, -100f).elevation, 0f)
        assertEquals(5f, home.magnify(100f).zoom, 0f)
        assertEquals(.4f, home.magnify(.01f).zoom, 0f)
        assertEquals(2f, home.pan(100f, -100f).panX, 0f)
        assertEquals(-2f, home.pan(100f, -100f).panY, 0f)
        assertEquals(ModelOrbit(), home)
    }
}
