package dev.datapagan.heatmap.overlay

import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.rendering.Field
import dev.datapagan.heatmap.rendering.fieldReach
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// The first live AR field is one bounded, anchor-local tile. No stored survey data is truncated.
internal const val AR_TILE_HALF_METRES = 6f
internal const val AR_TILE_EDGE = 120
private const val AR_TILE_ALPHA = 0x78
private const val MAX_TILE_SAMPLES = 512
private const val MAX_TILE_WALLS = 256
private const val MAX_FLOOR_VERTICES = 2048
private const val PIXEL_CENTER = .5f
private const val MIN_POLYGON_VERTICES = 3
private const val MIN_WIFI_RSSI = -126
private const val MIN_TILE_RADIUS = .1f
private const val MAX_TILE_RADIUS = 10f

/**
 * Anchor-local horizontal coordinates in metres (X/Z). Only accepted RSSI values reach the tile.
 */
internal data class FloorSignalReading(val p: Pt, val rssi: Int)

/** Row-major ARGB pixels: first row is negative Z, first column is negative X. Zero is unknown. */
internal data class FloorSignalTile(val pixels: IntArray)

internal fun floorTileCenter(column: Int, row: Int): Pt {
    val step = (2 * AR_TILE_HALF_METRES) / AR_TILE_EDGE
    return Pt(
        -AR_TILE_HALF_METRES + (column + PIXEL_CENTER) * step,
        -AR_TILE_HALF_METRES + (row + PIXEL_CENTER) * step,
    )
}

private fun Pt.valid() = x.isFinite() && y.isFinite()

// Even-odd rule supports concave surfaces and either winding. A union of tracked floor polygons
// is used; nothing is painted merely because it lies inside the tile's bounding square.
internal fun floorContains(polygon: List<Pt>, p: Pt): Boolean {
    var inside = false
    var a = polygon.lastOrNull() ?: return false
    for (b in polygon) {
        if ((a.y > p.y) != (b.y > p.y) && p.x < a.x + (b.x - a.x) * (p.y - a.y) / (b.y - a.y))
            inside = !inside
        a = b
    }
    return inside
}

private fun withinReach(p: Pt, radius: Float): Boolean {
    val limit = AR_TILE_HALF_METRES + fieldReach(radius)
    return abs(p.x) <= limit && abs(p.y) <= limit
}

private fun observed(surfaces: List<List<Pt>>, p: Pt) = surfaces.any { floorContains(it, p) }

private fun tileSamples(
    readings: List<FloorSignalReading>,
    surfaces: List<List<Pt>>,
    radius: Float,
): List<Sample> =
    readings
        .takeLast(MAX_TILE_SAMPLES)
        .filter { reading ->
            reading.p.valid() && reading.rssi in MIN_WIFI_RSSI..-1
        }
        .filter { reading ->
            withinReach(reading.p, radius) && observed(surfaces, reading.p)
        }
        .map { Sample(p = it.p, rssi = it.rssi) }

private suspend fun tilePixels(field: Field, surfaces: List<List<Pt>>): IntArray {
    val pixels = IntArray(AR_TILE_EDGE * AR_TILE_EDGE)
    for (row in 0 until AR_TILE_EDGE) {
        currentCoroutineContext().ensureActive()
        for (column in 0 until AR_TILE_EDGE) {
            val p = floorTileCenter(column, row)
            val value = if (observed(surfaces, p)) field.estimate(p) else null
            pixels[row * AR_TILE_EDGE + column] =
                value?.argb(Layer.Signal.rgb(value.value), AR_TILE_ALPHA) ?: 0
        }
    }
    return pixels
}

/**
 * Rasterize only spatially supported estimates on observed floor polygons. A missing or excessively
 * complex geometry snapshot produces no field rather than dropping wall evidence. Call with
 * immutable, same-anchor snapshots; the GL renderer must not run this work itself.
 */
internal suspend fun floorSignalTile(
    floors: List<List<Pt>>,
    walls: List<Wall>,
    readings: List<FloorSignalReading>,
    radius: Float,
): FloorSignalTile? =
    withContext(Dispatchers.Default) {
        if (radius !in MIN_TILE_RADIUS..MAX_TILE_RADIUS) return@withContext null
        if (walls.size > MAX_TILE_WALLS || floors.sumOf { it.size.toLong() } > MAX_FLOOR_VERTICES)
            return@withContext null
        if (walls.any { !it.a.valid() || !it.b.valid() }) return@withContext null
        val surfaces = floors.filter { it.size >= MIN_POLYGON_VERTICES && it.all(Pt::valid) }
        if (surfaces.isEmpty()) return@withContext null
        val samples = tileSamples(readings, surfaces, radius)
        if (samples.isEmpty()) return@withContext null
        val pixels = tilePixels(Field(Layer.Signal, samples, walls, radius), surfaces)
        FloorSignalTile(pixels).takeIf { pixels.any { it != 0 } }
    }
