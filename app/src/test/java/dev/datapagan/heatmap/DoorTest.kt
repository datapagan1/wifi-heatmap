package dev.datapagan.heatmap

import dev.datapagan.heatmap.rendering.Field
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorTest {
    private val left = room(Pt(0f, 0f), Pt(4f, 4f))
    private val right = room(Pt(4f, 0f), Pt(8f, 4f))
    private val center = Pt(4f, 2f)

    @Test
    fun sharedDoorPassesMeasurementsOnlyInsideTheOpening() {
        for (rooms in listOf(left + right, right + left)) {
            val walls = rooms.insertDoor(center)
            assertEquals(1, walls.count { it.door })
            for (y in listOf(1.54f, 1.56f, 2f, 2.44f, 2.46f)) {
                val sample = Sample(Pt(3f, y), rssi = -67, down = 25f)
                val inOpening = y in 1.55f..2.45f
                val signal = Field(Layer.Signal, listOf(sample), walls, 3f)
                val speed = Field(Layer.Download, listOf(sample), walls, 3f)
                assertEquals(if (inOpening) -67f else null, signal.at(Pt(5f, y)))
                assertEquals(if (inOpening) 25f else null, speed.at(Pt(5f, y)))
            }
        }
    }

    @Test
    fun drawingAnotherRoomKeepsAnExistingDoorOpen() {
        val walls = (left.insertDoor(center) + right).resolveOpenings()
        assertEquals(9, walls.size)
        assertFalse(walls.any { it.blocks(Pt(3f, 2f), Pt(5f, 2f)) })
        assertEquals(walls, walls.insertDoor(center))
        assertEquals(walls, walls.resolveOpenings())
    }

    @Test
    fun openingClipsPartialOverlapsWithoutMovingOtherWalls() {
        val divider = Wall(Pt(4f, 0f), Pt(4f, 4f))
        val partial = Wall(Pt(4f, 3f), center, estimated = true)
        val parallel = Wall(Pt(4.05f, 1f), Pt(4.05f, 3f))
        val crossing = Wall(Pt(3f, 2f), Pt(5f, 2f))
        val walls = listOf(divider, partial, parallel, crossing).insertDoor(center)
        assertTrue(parallel in walls && crossing in walls)
        val end = walls.single { it.door }.b
        assertEquals(2.45f, end.y, .0001f)
        assertEquals(partial.copy(b = end), walls.single { it.estimated })
        assertFalse(walls.any { it.blocks(Pt(3f, 2.2f), Pt(4.02f, 2.2f)) })
    }

    @Test
    fun diagonalDoorPreservesEstimatesAndHandlesSeveralOpenings() {
        val wall = Wall(Pt(0f, 0f), Pt(4f, 4f), estimated = true)
        val walls =
            listOf(wall, wall.copy(a = wall.b, b = wall.a))
                .insertDoor(Pt(1f, 1f))
                .insertDoor(Pt(3f, 3f))
        assertEquals(2, walls.count { it.door })
        assertEquals(3, walls.count { it.estimated })
        assertFalse(walls.any { it.blocks(Pt(0f, 2f), Pt(2f, 0f)) })
        assertTrue(walls.any { it.blocks(Pt(1f, 3f), Pt(3f, 1f)) })
        assertFalse(walls.any { it.blocks(Pt(2f, 4f), Pt(4f, 2f)) })
    }

    @Test
    fun oldPlanReopensWithItsDoorAndAllReadingsIntact() {
        val sample = Sample(Pt(3f, 2f), rssi = -67)
        val legacy =
            Floor(
                "Home",
                "Ground",
                walls = left.insertDoor(center) + right,
                surveys = listOf(Survey(samples = listOf(sample))),
            )
        val parts =
            Json.encodeToString(legacy).chunked(80).mapIndexed { i, part ->
                Part(legacy.id, i, part)
            }
        val restored = decodeFloor(parts)
        assertEquals(legacy.copy(walls = restored.walls), restored)
        val field = Field(Layer.Signal, restored.surveys.single().samples, restored.walls, 3f)
        assertEquals(-67f, field.at(Pt(5f, 2f))!!)
        assertEquals(restored.walls, restored.walls.resolveOpenings())
    }

    @Test
    fun shortWallsAndMissedTapsDoNotCreateDoors() {
        val short = listOf(Wall(Pt(0f, 0f), Pt(.75f, 0f)))
        assertEquals(short, short.insertDoor(Pt(.5f, 0f)))
        assertEquals(left, left.insertDoor(Pt(2f, 2f)))
    }
}
