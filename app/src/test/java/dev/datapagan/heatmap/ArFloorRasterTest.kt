package dev.datapagan.heatmap

import dev.datapagan.heatmap.overlay.AR_TILE_EDGE
import dev.datapagan.heatmap.overlay.AR_TILE_HALF_METRES
import dev.datapagan.heatmap.overlay.FloorSignalReading
import dev.datapagan.heatmap.overlay.FloorSignalTile
import dev.datapagan.heatmap.overlay.floorSignalTile
import dev.datapagan.heatmap.overlay.floorTileCenter
import dev.datapagan.heatmap.rendering.Field
import kotlin.math.floor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArFloorRasterTest {
    private val square = listOf(Pt(-2f, -2f), Pt(2f, -2f), Pt(2f, 2f), Pt(-2f, 2f))

    private fun pixel(tile: FloorSignalTile, p: Pt): Int {
        val step = (2 * AR_TILE_HALF_METRES) / AR_TILE_EDGE
        val x = floor((p.x + AR_TILE_HALF_METRES) / step).toInt()
        val y = floor((p.y + AR_TILE_HALF_METRES) / step).toInt()
        return tile.pixels[y * AR_TILE_EDGE + x]
    }

    @Test
    fun tileHasStableCoordinateOrientationAndBoundedSize() = runBlocking {
        assertEquals(-5.95f, floorTileCenter(0, 0).x, .0001f)
        assertEquals(-5.95f, floorTileCenter(0, 0).y, .0001f)
        assertEquals(5.95f, floorTileCenter(119, 119).x, .0001f)
        assertEquals(5.95f, floorTileCenter(119, 119).y, .0001f)
        val tile =
            requireNotNull(
                floorSignalTile(
                    listOf(square),
                    emptyList(),
                    listOf(FloorSignalReading(Pt(-1f, 0f), -60)),
                    .5f,
                )
            )
        assertEquals(AR_TILE_EDGE * AR_TILE_EDGE, tile.pixels.size)
        assertEquals(Layer.Signal.rgb(-60f), pixel(tile, Pt(-1f, 0f)) and 0xffffff)
        assertEquals(0x78, pixel(tile, Pt(-1f, 0f)) ushr 24)
        assertEquals(0, pixel(tile, Pt(1f, 0f))) // unsupported, not a weak reading
        assertEquals(0, pixel(tile, Pt(-3f, 0f))) // outside observed floor
    }

    @Test
    fun concaveAndOverlappingFloorPolygonsMaskOnlyTheObservedUnion() = runBlocking {
        val l = listOf(Pt(-2f, -2f), Pt(2f, -2f), Pt(2f, 0f), Pt(0f, 0f), Pt(0f, 2f), Pt(-2f, 2f))
        val additional = listOf(Pt(0f, 0f), Pt(0f, 2f), Pt(2f, 2f), Pt(2f, 0f))
        val readings = listOf(FloorSignalReading(Pt(-.5f, -.5f), -65))
        val incomplete = requireNotNull(floorSignalTile(listOf(l), emptyList(), readings, 4f))
        assertEquals(0, pixel(incomplete, Pt(1f, 1f)))
        assertNotEquals(0, pixel(incomplete, Pt(-1f, 1f)))
        val observed =
            requireNotNull(floorSignalTile(listOf(l, additional), emptyList(), readings, 4f))
        assertNotEquals(0, pixel(observed, Pt(1f, 1f)))
        assertEquals(0, pixel(observed, Pt(3f, 1f)))
    }

    @Test
    fun solidWallsBlockEstimatesButAnOpeningDoesNot() = runBlocking {
        val wall = Wall(Pt(0f, -2f), Pt(0f, 2f))
        val reading = listOf(FloorSignalReading(Pt(-1f, 0f), -60))
        val blocked = requireNotNull(floorSignalTile(listOf(square), listOf(wall), reading, 3f))
        assertEquals(0, pixel(blocked, Pt(1f, 0f)))
        assertNotEquals(0, pixel(blocked, Pt(-1f, 0f)))
        val opening =
            requireNotNull(
                floorSignalTile(listOf(square), listOf(wall.copy(door = true)), reading, 3f)
            )
        assertNotEquals(0, pixel(opening, Pt(1f, 0f)))
    }

    @Test
    fun arTileUsesSameFadingSupportAndEstimatedWallAttenuation() = runBlocking {
        val reading = FloorSignalReading(Pt(-.95f, .05f), -60)
        val wall = Wall(Pt(0f, -2f), Pt(0f, 2f), estimated = true)
        val tile =
            requireNotNull(floorSignalTile(listOf(square), listOf(wall), listOf(reading), 1f))
        val field =
            Field(Layer.Signal, listOf(Sample(reading.p, rssi = reading.rssi)), listOf(wall), 1f)
        for (column in 50..71) {
            val p = floorTileCenter(column, 60)
            val expected = field.estimate(p)?.let { it.argb(Layer.Signal.rgb(it.value), 0x78) } ?: 0
            assertEquals(expected, tile.pixels[60 * AR_TILE_EDGE + column])
        }
        assertEquals(0x78, tile.pixels[60 * AR_TILE_EDGE + 50] ushr 24)
        assertTrue(tile.pixels[60 * AR_TILE_EDGE + 60] ushr 24 in 1..30)
        assertEquals(0, tile.pixels[60 * AR_TILE_EDGE + 63])
    }

    @Test
    fun invalidOrAbsentEvidenceCannotProduceAlphaCoverage() = runBlocking {
        val reading = listOf(FloorSignalReading(Pt(0f, 0f), -60))
        assertNull(floorSignalTile(emptyList(), emptyList(), reading, 3f))
        assertNull(floorSignalTile(listOf(square), emptyList(), emptyList(), 3f))
        assertNull(floorSignalTile(listOf(square), emptyList(), reading, Float.NaN))
        assertNull(
            floorSignalTile(
                listOf(square),
                emptyList(),
                listOf(FloorSignalReading(Pt(5f, 5f), -60)),
                3f,
            )
        )
        assertNull(
            floorSignalTile(
                listOf(square),
                emptyList(),
                listOf(FloorSignalReading(Pt(0f, 0f), 0)),
                3f,
            )
        )
        assertNull(
            floorSignalTile(
                listOf(square),
                listOf(Wall(Pt(Float.NaN, 0f), Pt(1f, 0f))),
                reading,
                3f,
            )
        )
    }

    @Test
    fun boundedTileNeverSilentlyDropsWallsOrPaintsEvictedMeasurements() = runBlocking {
        val readings =
            listOf(FloorSignalReading(Pt(-1f, -1f), -40)) +
                List(512) { FloorSignalReading(Pt(1f, 1f), -90) }
        val tile = requireNotNull(floorSignalTile(listOf(square), emptyList(), readings, .3f))
        assertEquals(0, pixel(tile, Pt(-1f, -1f)))
        assertNotEquals(0, pixel(tile, Pt(1f, 1f)))
        val walls = List(257) { Wall(Pt(0f, -2f), Pt(0f, 2f)) }
        assertNull(floorSignalTile(listOf(square), walls, readings, 3f))
        assertNull(floorSignalTile(List(513) { square }, emptyList(), readings, 3f))
    }
}
