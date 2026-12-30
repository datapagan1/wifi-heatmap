package dev.datapagan.heatmap

import kotlin.math.*

/**
 * Rotation and translation, without scaling, from AR coordinates to plan coordinates. ARCore is
 * Y-up. The floor uses (X,Z) and an independent vertical coordinate.
 *
 * @property from point in AR metres that maps to [to].
 * @property to the matching plan point.
 */
class Registration(val from: Pt, val to: Pt, val cosine: Float, val sine: Float) {
    fun map(p: Pt): Pt {
        val d = p - from
        return to + Pt(cosine * d.x - sine * d.y, sine * d.x + cosine * d.y)
    }

    companion object {
        val identity = Registration(Pt(0f, 0f), Pt(0f, 0f), 1f, 0f)

        /**
         * Aligns two landmarks: [ar] and [plan] run from the first to the second landmark in each
         * frame.
         *
         * @throws IllegalArgumentException if either distance is under 0.75 m, or the [ar] length
         *   divided by the [plan] length is outside 0.75 to 1.25.
         */
        fun between(ar: Wall, plan: Wall): Registration {
            val a = ar.b - ar.a
            val b = plan.b - plan.a
            require(a.length() >= .75f && b.length() >= .75f) {
                "Choose landmarks at least 75 cm apart."
            }
            require(a.length() / b.length() in .75f..1.25f) {
                "Distance mismatch. Check plan scale and try again."
            }
            val scale = a.length() * b.length()
            return Registration(ar.a, plan.a, a.dot(b) / scale, a.cross(b) / scale)
        }
    }
}

/**
 * Merge overlapping projections, preserving door-sized gaps and parallel walls. Merged walls are
 * marked estimated. Lines under 0.35 m are dropped.
 */
fun mergeWalls(lines: List<Wall>): List<Wall> {
    val result = mutableListOf<Wall>()
    for (line in lines) {
        if ((line.a - line.b).length() < MIN_WALL_METERS) continue
        var next = line
        val iter = result.iterator()
        while (iter.hasNext()) {
            val old = iter.next()
            val length = (old.b - old.a).length()
            val u = (old.b - old.a) * (1f / length)
            val a = next.a - old.a
            val b = next.b - old.a
            if (max(abs(u.cross(a)), abs(u.cross(b))) > .12f) continue
            val lo = min(a.dot(u), b.dot(u))
            val hi = max(a.dot(u), b.dot(u))
            if (lo > length + .2f || hi < -.2f) continue
            next = Wall(old.a + u * min(0f, lo), old.a + u * max(length, hi), estimated = true)
            iter.remove()
        }
        result += next
    }
    return result
}

/**
 * Prefer depth segments with visible openings over broad plane extents: a plane that runs along a
 * fitted segment, or lies in a doorway between two, is dropped, even where it reaches further.
 */
internal fun mergeScan(fitted: List<Wall>, planes: List<Wall>): List<Wall> {
    val solid = fitted + fitted.flatMap { s -> fitted.mapNotNull { s.doorwayTo(it) } }
    return mergeWalls(fitted + planes.filterNot { plane -> solid.any { plane.runsAlong(it) } })
}

private const val DOORWAY_METERS = 2f // a wider gap may be a wall that the depth scan missed

// The gap between two segments of one wall, if it is no wider than a doorway.
private fun Wall.doorwayTo(next: Wall): Wall? {
    val (from, start) = listOf(a to b, b to a).minBy { (_, end) -> next.distance(end) }
    val (to, end) = listOf(next.a to next.b, next.b to next.a).minBy { (near, _) -> distance(near) }
    val gap = to - start
    val length = gap.length()
    fun continues(side: Pt) =
        gap.dot(side) > 0 && abs(gap.cross(side)) < SAME_WALL_SINE * length * side.length()
    return Wall(start, to).takeIf {
        length in .2f..DOORWAY_METERS && continues(start - from) && continues(end - to)
    }
}

// Simulated wall ends are out by 3-9 cm and 1.5 degrees, and sparse scans by more. These limits
// cover that, stay well under a doorway and leave angled walls alone.
private const val SQUARE_RADIANS = .07f
private const val JOIN_METERS = .25f
private const val OPENING_JOIN_METERS = .1f // for an end that faces an opening

private const val OPENING_METERS = .5f // a collinear wall this far ahead is across an opening
private const val PARALLEL_SINE = .2f
private const val CROSSING_SINE = .3f // nearer to parallel, the crossing point is unstable
private const val MIN_WALL_METERS = .35f

/** For scanned walls only: straighten to the main direction, then join ends that nearly meet. */
internal fun tidyWalls(walls: List<Wall>) = joinCorners(straighten(walls))

private fun Wall.unit() = (b - a) * (1f / (b - a).length())

private fun straighten(walls: List<Wall>): List<Wall> {
    val lengths = walls.map { (it.b - it.a).length() }
    val angles = walls.map { atan2(it.b.y - it.a.y, it.b.x - it.a.x) }
    fun off(i: Int, main: Float) = (angles[i] - main).IEEErem((PI / 2).toFloat())
    fun support(main: Float) = walls.indices.filter { abs(off(it, main)) < SQUARE_RADIANS }
    // The direction with the most wall length behind it, so angled walls do not pull it.
    val best =
        angles.maxByOrNull { main -> support(main).sumOf { lengths[it].toDouble() } }
            ?: return walls
    val near = support(best)
    val main =
        best +
            (near.sumOf { (off(it, best) * lengths[it]).toDouble() } /
                    near.sumOf { lengths[it].toDouble() })
                .toFloat()
    return walls.mapIndexed { i, wall ->
        val turn = -off(i, main)
        if (abs(turn) >= SQUARE_RADIANS) wall
        else {
            val middle = wall.a + (wall.b - wall.a) * (1f / 2)
            val rotation = Registration(middle, middle, cos(turn), sin(turn))
            wall.copy(a = rotation.map(wall.a), b = rotation.map(wall.b))
        }
    }
}

private class End(val wall: Int, val first: Boolean, val move: Float)

// The end of walls[i] that may move to the point p on its line, if any.
private fun endNear(walls: List<Wall>, i: Int, p: Pt): End? {
    val wall = walls[i]
    val first = (wall.a - p).length() < (wall.b - p).length()
    val end = if (first) wall.a else wall.b
    val out = if (first) wall.unit() * -1f else wall.unit()
    val move = (p - end).length()
    val facesOpening =
        (p - end).dot(out) > 0 &&
            walls.any { other ->
                abs(out.cross(other.unit())) < PARALLEL_SINE &&
                    listOf(other.a, other.b).any {
                        (it - end).dot(out) > OPENING_METERS &&
                            abs(out.cross(it - end)) < JOIN_METERS
                    }
            }
    val reach = if (facesOpening) OPENING_JOIN_METERS else JOIN_METERS
    return if (move <= reach) End(i, first, move) else null
}

// Ends to move onto the crossing of two walls: both at an L, only the ending one at a T.
private fun junction(walls: List<Wall>, i: Int, j: Int): Pair<Pt, List<End>>? {
    val u = walls[i].unit()
    val v = walls[j].unit()
    val sine = u.cross(v)
    // Nearly parallel lines cross far away.
    val p =
        walls[i]
            .takeIf { abs(sine) >= CROSSING_SINE }
            ?.let { it.a + u * ((walls[j].a - it.a).cross(v) / sine) } ?: return null
    fun inside(wall: Wall) = (p - wall.a).dot(p - wall.b) < 0
    val first = endNear(walls, i, p)
    val second = endNear(walls, j, p)
    val ends =
        when {
            first != null && second != null -> listOf(first, second)
            first != null && inside(walls[j]) -> listOf(first)
            second != null && inside(walls[i]) -> listOf(second)
            else -> emptyList()
        }
    return ends.takeIf { it.isNotEmpty() }?.let { p to it }
}

private fun joinCorners(walls: List<Wall>): List<Wall> {
    val result = walls.toMutableList()
    val moved = HashSet<Pair<Int, Boolean>>()
    walls.indices
        .flatMap { i -> (i + 1 until walls.size).mapNotNull { j -> junction(walls, i, j) } }
        .sortedBy { (_, ends) -> ends.maxOf { it.move } }
        .forEach { (p, ends) ->
            if (ends.any { it.wall to it.first in moved }) return@forEach
            val joined = ends.map {
                it to if (it.first) result[it.wall].copy(a = p) else result[it.wall].copy(b = p)
            }
            // Never shrink a wall below what mergeWalls keeps.
            if (joined.any { (_, wall) -> (wall.b - wall.a).length() < MIN_WALL_METERS })
                return@forEach
            joined.forEach { (end, wall) ->
                result[end.wall] = wall
                moved += end.wall to end.first
            }
        }
    return result
}

private const val SAME_WALL_METERS = .18f
private const val SAME_WALL_SINE = .17f // about 10 degrees

private fun Wall.runsAlong(wall: Wall): Boolean {
    val length = (wall.b - wall.a).length()
    val u = (wall.b - wall.a) * (1f / length)
    val start = a - wall.a
    val span = b - a
    val from = u.dot(start)
    val to = from + u.dot(span)
    val low = max(0f, min(from, to))
    val high = min(length, max(from, to))
    if (high - low < .2f) return false
    // Compared at the shared stretch, so a skewed plane still counts.
    val middle = start + span * (((low + high) / 2 - from) / (to - from))
    return abs(u.cross(middle)) < SAME_WALL_METERS &&
        abs(u.cross(span)) < SAME_WALL_SINE * abs(to - from)
}

private const val SURVEY_DEPTH_BUDGET = 180_000

/** Depth points thinned to the first one in each 1/16 m cube, at most 180,000. Not thread-safe. */
class Voxels(private val limit: Int = SURVEY_DEPTH_BUDGET) {
    private val map = HashMap<Long, Point3>()
    @Volatile
    var saturated = false
        private set

    fun add(p: Point3) {
        fun cell(v: Float) = floor(v * 16).toLong() and 0x1fffff
        val key = (cell(p.p.x) shl 42) or (cell(p.p.y) shl 21) or cell(p.z)
        if (key in map) return
        if (map.size >= limit) saturated = true else map[key] = p
    }

    val size
        get() = map.size

    /** Points in plan metres, with heights in metres above [floor], the AR Y of the ground. */
    fun project(alignment: Registration, floor: Float) =
        map.values.map { Point3(alignment.map(it.p), it.z - floor) }
}

object DepthWalls {
    init {
        System.loadLibrary("walls")
    }

    private external fun fit(data: FloatArray): FloatArray

    /** Fits estimated walls to [points], whose z is the height in metres above the floor. */
    fun extract(points: List<Point3>): List<Wall> {
        val xyz = FloatArray(points.size * 3)
        points.forEachIndexed { i, point ->
            xyz[i * 3] = point.p.x
            xyz[i * 3 + 1] = point.p.y
            xyz[i * 3 + 2] = point.z
        }
        return walls(fit(xyz))
    }

    private external fun fitEvidence(cells: FloatArray, path: FloatArray): FloatArray

    /**
     * Fits estimated walls to depth evidence seen from above, in metres in the AR world's x and z.
     *
     * [cells] has 11 numbers for each 5 cm cell: its x and z index, the hit weight in each 25 cm
     * band from 0 to 2 m above the floor, and the weight of the rays that passed through it. [path]
     * has 3 for each walked position: a number that changes after a tracking gap, x and z.
     */
    fun extract(cells: FloatArray, path: FloatArray): List<Wall> = walls(fitEvidence(cells, path))

    private fun walls(ends: FloatArray) =
        ends.asList().chunked(4).map { (x, y, u, v) ->
            Wall(Pt(x, y), Pt(u, v), estimated = true)
        }
}
