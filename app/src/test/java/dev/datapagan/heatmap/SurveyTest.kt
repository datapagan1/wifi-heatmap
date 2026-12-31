package dev.datapagan.heatmap

import dev.datapagan.heatmap.rendering.Field
import dev.datapagan.heatmap.walk.Registration
import dev.datapagan.heatmap.walk.Voxels
import dev.datapagan.heatmap.walk.mergeScan
import dev.datapagan.heatmap.walk.mergeWalls
import java.io.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SurveyTest {
    private val a = Pt(0f, 0f)
    private val b = Pt(4f, 0f)
    private val wall = Wall(Pt(2f, -1f), Pt(2f, 1f))
    private val data =
        listOf(
            Sample(a, rssi = -40, ping = 5f, bssid = "01:23:45:67:89:ab", target = "router"),
            Sample(b, rssi = -80),
        )
    private val survey = Survey(samples = data)

    @Test
    fun inverseDistance() {
        val field = Field(Layer.Signal, data, emptyList(), 5f)
        assertEquals(-60f, field.at(Pt(2f, 0f))!!)
        assertEquals(-44f, field.at(Pt(1f, 0f))!!)
        assertEquals(-80f, field.at(b)!!)
        assertNull(field.at(Pt(-6f, 0f)))
    }

    @Test
    fun opaqueWallsAndDoors() {
        assertNull(Field(Layer.Ping, data, listOf(wall), 5f).at(b))
        val open = listOf(wall).insertDoor(Pt(2f, 0f))
        assertEquals(3, open.size)
        assertEquals(5f, Field(Layer.Ping, data, open, 5f).at(b)!!)
        assertNull(Field(Layer.Download, data, open, 5f).at(a))
    }

    @Test
    fun duplicatePositions() {
        val readings = data + Sample(a, rssi = -70)
        assertEquals(-55f, Field(Layer.Signal, readings, emptyList(), 3f).at(a)!!)
    }

    @Test
    fun savedSurveyIncludesBothTimestamps() {
        val fresh = Survey(samples = listOf(Sample(a)))
        val saved = Json.parseToJsonElement(Json.encodeToString(fresh)).jsonObject
        assertEquals(fresh.started.toString(), saved.getValue("started").toString())
        val sample = saved.getValue("samples").jsonArray.single().jsonObject
        assertEquals(fresh.samples.single().time.toString(), sample.getValue("time").toString())
    }

    @Test
    fun scalePreservesHistory() {
        val f =
            Floor(
                "Home",
                "Ground",
                surveys = listOf(survey, survey.copy(id = "second")),
                walls = listOf(wall),
            )
        val reduced = f.scaled(.5f)
        assertEquals(Pt(2f, 0f), reduced.surveys[1].samples[1].p)
        assertEquals(Pt(1f, -.5f), reduced.walls.first().a)
        assertEquals(f, Json.decodeFromString<Floor>(Json.encodeToString(f)))
        assertThrows(IllegalArgumentException::class.java) { f.scaled(0f) }
    }

    @Test
    fun rotateAndTranslate() {
        val transform = Registration.between(Wall(a, b), Wall(Pt(1f, 2f), Pt(1f, 6f)))
        assertEquals(Pt(1f, 6f), transform.map(b))
        assertThrows(IllegalArgumentException::class.java) {
            Registration.between(Wall(a, a), wall)
        }
    }

    @Test
    fun voxelAndPlaneProjection() {
        val cloud = Voxels()
        cloud.add(Point3(a, 1f))
        cloud.add(Point3(Pt(.02f, .01f), 1f))
        assertEquals(1, cloud.size)
        assertEquals(1.5f, cloud.project(Registration.identity, -.5f).single().z)
        assertEquals(1, mergeWalls(listOf(wall, Wall(wall.b, Pt(2f, 2f)))).size)
        assertEquals(2, mergeWalls(listOf(wall, Wall(Pt(2f, 2f), Pt(2f, 4f)))).size)
    }

    @Test
    fun planesDoNotCloseFittedDoorways() {
        val left = Wall(Pt(2f, -2f), Pt(2f, -.45f))
        val right = Wall(Pt(2f, .45f), Pt(2f, 2f))
        // Spanning both sides, overlapping each only in part, slightly skewed, or one side
        // unfitted.
        val spanning = Wall(Pt(2.05f, -2f), Pt(2.05f, 2f))
        val partial = Wall(Pt(2.05f, -1.5f), Pt(2.05f, 1.5f))
        val skewed = Wall(Pt(1.9f, -2f), Pt(2.1f, 2f))
        for (plane in listOf(spanning, partial, skewed)) {
            for (fitted in listOf(listOf(left, right), listOf(left), listOf(right))) {
                val walls = mergeScan(fitted, listOf(plane))
                assertEquals(fitted.size, walls.size)
                assertEquals(5f, Field(Layer.Ping, data, walls, 5f).at(b)!!)
            }
        }
        val both = mergeScan(listOf(left, right), listOf(partial))
        assertNull(Field(Layer.Ping, data, both, 5f).at(Pt(4f, -3f)))
        // Planes in the doorway that barely overlap the sides, touch neither, or touch one.
        for (y in listOf(-.5f to .5f, -.3f to .3f, -.45f to .1f, .5f to -.5f)) {
            val bridge = Wall(Pt(2.05f, y.first), Pt(2.05f, y.second))
            assertEquals(listOf(left, right), mergeScan(listOf(left, right), listOf(bridge)))
        }
        // Planes for other walls survive: parallel but apart, crossing, or further along.
        val others =
            listOf(
                Wall(Pt(3f, -2f), Pt(3f, 2f)),
                Wall(Pt(1f, 1f), Pt(3f, 1f)),
                Wall(Pt(2f, 3f), Pt(2f, 4f)),
                Wall(Pt(1.6f, 0f), Pt(2.4f, 0f)),
            )
        assertEquals(6, mergeScan(listOf(left, right), others).size)
        // Too wide for a doorway: the plane is the only evidence of the missing wall.
        val far = Wall(Pt(2f, 2.55f), Pt(2f, 4f))
        val between = Wall(Pt(2f, -.5f), Pt(2f, 2.6f))
        assertEquals(1, mergeScan(listOf(left, far), listOf(between)).size)
    }

    @Test
    fun noIdentifiersByDefault() {
        val out = StringWriter()
        csv(survey, false, out)
        val rows = out.toString().trim().lines()
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.split(',').size == 15 })
        assertFalse(out.toString().contains("01:23"))
        assertFalse(out.toString().contains("router"))
        csv(survey, true, out)
        assertTrue(out.toString().contains("01:23"))
    }

    @Test
    fun pointCloudFormat() {
        val tmp = File.createTempFile("vox", ".xyz")
        try {
            writeCloud(tmp, listOf(Point3(b, 1.4f)))
            val out = StringWriter()
            ply(survey, tmp, out)
            assertTrue(out.toString().endsWith("end_header\n4.0 0.0 1.4\n"))
            val wifi = StringWriter()
            ply(survey, null, wifi)
            val rows = wifi.toString().substringAfter("end_header\n").trim().lines()
            assertEquals(2, rows.size)
            assertEquals("-80", rows[1].split(' ')[3])
            assertTrue(rows.all { it.split(' ').size == 7 })
        } finally {
            tmp.delete()
        }
    }

    // Seen from above, plan y points down, so it is negative in the right-handed exports.
    @Test
    fun plyExportsAreNotMirrored() {
        val p = Pt(3f, 2f)
        val tmp = File.createTempFile("vox", ".xyz")
        try {
            writeCloud(tmp, listOf(Point3(p, 1f)))
            val s = Survey(samples = listOf(Sample(p, rssi = -60, height = 1f)))
            for (geometry in listOf(tmp, null)) {
                val out = StringWriter().also { ply(s, geometry, it) }.toString()
                assertTrue(out.substringAfter("end_header\n").startsWith("3.0 -2.0 1.0"))
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun ramps() {
        for (layer in Layer.entries) {
            assertEquals(0x392475, layer.rgb(layer.poor))
            assertEquals(0xffe252, layer.rgb(layer.good))
        }
    }
}
