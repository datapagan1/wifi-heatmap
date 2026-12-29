package dev.datapagan.heatmap

import kotlin.math.*

// ARCore is Y-up. The floor uses (X,Z) and an independent vertical coordinate.
class Registration(val from: Pt, val to: Pt, val cosine: Float, val sine: Float) {
    fun map(p: Pt): Pt {
        val d = p - from
        return to + Pt(cosine * d.x - sine * d.y, sine * d.x + cosine * d.y)
    }

    companion object {
        val identity = Registration(Pt(0f, 0f), Pt(0f, 0f), 1f, 0f)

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

// Merge overlapping projections, preserving door-sized gaps and parallel walls.
fun mergeWalls(lines: List<Wall>): List<Wall> {
    val result = mutableListOf<Wall>()
    for (line in lines) {
        if ((line.a - line.b).length() < .35f) continue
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

// Prefer depth segments with visible openings over broad plane extents: a plane that runs along a
// fitted segment, or lies in a doorway between two, is dropped, even where it reaches further.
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

class Voxels {
    private val map = HashMap<Long, Point3>()

    fun add(p: Point3) {
        if (map.size >= 180000) return
        fun cell(v: Float) = floor(v * 16).toLong() and 0x1fffff
        val key = (cell(p.p.x) shl 42) or (cell(p.p.y) shl 21) or cell(p.z)
        map.putIfAbsent(key, p)
    }

    val size
        get() = map.size

    fun project(alignment: Registration, floor: Float) =
        map.values.map { Point3(alignment.map(it.p), it.z - floor) }
}

object DepthWalls {
    init {
        System.loadLibrary("walls")
    }

    private external fun fit(data: FloatArray): FloatArray

    fun extract(points: List<Point3>): List<Wall> {
        val xyz = FloatArray(points.size * 3)
        points.forEachIndexed { i, point ->
            xyz[i * 3] = point.p.x
            xyz[i * 3 + 1] = point.p.y
            xyz[i * 3 + 2] = point.z
        }
        return fit(xyz).asList().chunked(4).map { (x, y, u, v) ->
            Wall(Pt(x, y), Pt(u, v), estimated = true)
        }
    }
}
