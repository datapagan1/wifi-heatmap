package dev.datapagan.heatmap.rendering

import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Wall
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Reject disjoint bounding boxes before evaluating the original segment-crossing predicate.
// Never extend/merge walls: even a narrow opening changes which samples can contribute.
private class FieldWall(private val wall: Wall) {
    val estimated = wall.estimated
    private val left = min(wall.a.x, wall.b.x)
    private val right = max(wall.a.x, wall.b.x)
    private val top = min(wall.a.y, wall.b.y)
    private val bottom = max(wall.a.y, wall.b.y)

    // A crossing segment must reach the wall's box. Use the same squared-distance
    // arithmetic as Field's sample-radius check, including the boundary.
    fun near(p: Pt, radiusSquared: Float): Boolean {
        val dx = max(0f, max(left - p.x, p.x - right))
        val dy = max(0f, max(top - p.y, p.y - bottom))
        return !(dx * dx + dy * dy > radiusSquared)
    }

    private val ax = wall.a.x
    private val ay = wall.a.y
    private val bx = wall.b.x
    private val by = wall.b.y
    private val dx = bx - ax
    private val dy = by - ay

    // Same strict crossing test as Wall.blocks, with static wall direction precomputed.
    fun blocks(p: Pt, x: Float, y: Float): Boolean {
        val ex = x - p.x
        val ey = y - p.y
        return !(max(p.x, x) < left ||
            min(p.x, x) > right ||
            max(p.y, y) < top ||
            min(p.y, y) > bottom) &&
            (dx * (p.y - ay) - dy * (p.x - ax)) * (dx * (y - ay) - dy * (x - ax)) < 0f &&
            (ex * (ay - p.y) - ey * (ax - p.x)) * (ex * (by - p.y) - ey * (bx - p.x)) < 0f
    }
}

// Keep the familiar radius as full support, with a short, bounded transition beyond it.
private const val FIELD_EDGE_FACTOR = 1.15f
private const val ESTIMATED_WALL_SUPPORT = .25f
private const val OPAQUE_ALPHA = 255
private const val RGB_MASK = 0xffffff
private const val ALPHA_SHIFT = 24
private const val COINCIDENT_DISTANCE_SQUARED = 1e-8f
private const val CELL_NEIGHBOURS = 3
private const val READING_STRIDE = 3
private const val CELL_KEY_SHIFT = 32
private const val CELL_KEY_MASK = 0xffffffffL

private data class FieldReading(val p: Pt, val value: Float)

internal fun fieldReach(radius: Float) = radius * FIELD_EDGE_FACTOR

/** A metric estimate and its relative visual support (not a probability or measured accuracy). */
data class FieldEstimate(val value: Float, val support: Float) {
    internal fun argb(rgb: Int, opacity: Int = OPAQUE_ALPHA): Int {
        val alpha = (support * opacity).roundToInt()
        return if (alpha == 0) 0 else (alpha shl ALPHA_SHIFT) or (rgb and RGB_MASK)
    }
}

private class FieldSum {
    private var weights = 0.0
    private var sum = 0.0
    private var support = 0f
    private var exact = 0f
    private var count = 0

    fun exact(value: Float) {
        exact += value
        count++
    }

    fun full(value: Float, distanceSquared: Float) {
        val weight = 1.0 / distanceSquared
        sum += weight * value
        weights += weight
        support = 1f
    }

    fun add(value: Float, distanceSquared: Float, influence: Float) {
        if (influence <= 0f) return
        val weight = influence.toDouble() / distanceSquared
        sum += weight * value
        weights += weight
        if (influence > support) support = influence
    }

    fun result(): FieldEstimate? =
        when {
            count > 0 -> FieldEstimate(exact / count, 1f)
            weights > 0 -> FieldEstimate((sum / weights).toFloat(), support)
            else -> null
        }
}

/** Interpolates one metric within a bounded radius and fading shoulder, respecting walls. */
class Field(layer: Layer, samples: List<Sample>, walls: List<Wall>, val radius: Float) {
    private val blockers = walls.filterNot(Wall::door).sortedBy(Wall::estimated).map(::FieldWall)
    private val radiusSquared = radius * radius
    private val reach = fieldReach(radius)
    private val reachSquared = reach * reach
    private val inverseShoulder = 1f / (reachSquared - radiusSquared)
    private val cells =
        samples
            .mapNotNull { s -> layer.read(s)?.let { FieldReading(s.p, it) } }
            .groupBy { cellKey(cell(it.p.x), cell(it.p.y)) }
            .mapValues { (_, readings) ->
                FloatArray(readings.size * READING_STRIDE).also { values ->
                    readings.forEachIndexed { index, reading ->
                        values[index * READING_STRIDE] = reading.p.x
                        values[index * READING_STRIDE + 1] = reading.p.y
                        values[index * READING_STRIDE + 2] = reading.value
                    }
                }
            }

    private fun cell(coordinate: Float) = floor(coordinate / reach).toInt()

    private fun cellKey(x: Int, y: Int) =
        (x.toLong() shl CELL_KEY_SHIFT) or (y.toLong() and CELL_KEY_MASK)

    private fun taper(d2: Float): Float {
        if (d2 <= radiusSquared) return 1f
        val t = (reachSquared - d2) * inverseShoulder
        return t * t * (1f + 2f * (1f - t))
    }

    // A confirmed barrier always wins. Duplicate rough walls cannot compound attenuation.
    private fun wallSupport(nearby: List<FieldWall>, p: Pt, x: Float, y: Float): Float {
        // Confirmed walls were sorted first: one rough crossing is sufficient.
        val wall = nearby.firstOrNull { it.blocks(p, x, y) }
        return when {
            wall == null -> 1f
            wall.estimated -> ESTIMATED_WALL_SUPPORT
            else -> 0f
        }
    }

    private fun sumBucket(sum: FieldSum, bucket: FloatArray, nearby: List<FieldWall>, p: Pt) {
        for (index in bucket.indices step READING_STRIDE) {
            val x = bucket[index]
            val y = bucket[index + 1]
            val v = bucket[index + 2]
            val dx = p.x - x
            val dy = p.y - y
            val d2 = dx * dx + dy * dy
            when {
                d2 < COINCIDENT_DISTANCE_SQUARED -> sum.exact(v)
                d2 <= radiusSquared && nearby.isEmpty() -> sum.full(v, d2)
                d2 < reachSquared -> {
                    val wallWeight = if (nearby.isEmpty()) 1f else wallSupport(nearby, p, x, y)
                    sum.add(v, d2, taper(d2) * wallWeight)
                }
            }
        }
    }

    /** Estimate at [p] in the unit of the layer, or null if no sample can contribute. */
    fun at(p: Pt): Float? = estimate(p)?.value

    /**
     * Inverse squared distance with a smooth compact shoulder. The strongest contributing sample
     * sets visual support; normalization alone would keep a lone reading opaque at the edge.
     * Coincident readings (within 0.1 mm) override all interpolated values.
     */
    fun estimate(p: Pt): FieldEstimate? {
        val x = cell(p.x)
        val y = cell(p.y)
        val sum = FieldSum()
        val nearby =
            if (blockers.isEmpty()) emptyList() else blockers.filter { it.near(p, reachSquared) }
        for (offset in 0 until CELL_NEIGHBOURS * CELL_NEIGHBOURS) {
            val bucket =
                cells[cellKey(x + offset / CELL_NEIGHBOURS - 1, y + offset % CELL_NEIGHBOURS - 1)]
                    ?: continue
            sumBucket(sum, bucket, nearby, p)
        }
        return sum.result()
    }
}
