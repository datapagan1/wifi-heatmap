package dev.datapagan.heatmap

import kotlin.math.abs

// A small tolerance avoids flagging nearly joined corners in the provisional AR plane preview.
// An unmatched end could be an opening, not necessarily a missing wall.
private const val END_TOLERANCE_METRES = .1f

private const val MAX_GAP_METRES = 4f
private const val OFF_LINE_METRES = .15f // how far an end may lie beside a wall's straight line
private const val PARALLEL_SINE = .2f

private fun usable(walls: List<Wall>) =
    walls
        .filter {
            it.a.x.isFinite() &&
                it.a.y.isFinite() &&
                it.b.x.isFinite() &&
                it.b.y.isFinite() &&
                (it.b - it.a).length() > END_TOLERANCE_METRES
        }
        .distinctBy { setOf(it.a, it.b) }

internal fun candidateWallEnds(walls: List<Wall>): List<Pt> {
    val segments = usable(walls)
    return segments
        .flatMapIndexed { index, wall ->
            if (wall.door) emptyList()
            else
                listOf(wall.a, wall.b).filter { end ->
                    segments.indices.none { other ->
                        other != index && segments[other].distance(end) <= END_TOLERANCE_METRES
                    }
                }
        }
        .distinct()
}

// Straight continuations of open-ended scanned walls, for the person to decide on.
// ponytail: a missing corner is not offered, since a diagonal would be a false wall. Offering it
// would need two new walls; until then it is drawn by hand.
internal fun wallGaps(walls: List<Wall>): List<Wall> {
    val segments = usable(walls)
    val open = candidateWallEnds(walls).toSet()
    return segments
        .filter { it.estimated }
        .flatMap { wall ->
            listOf(wall.a to wall.b, wall.b to wall.a)
                .filter { (end, _) -> end in open }
                .mapNotNull { (end, back) -> gapFrom(end, back, segments - wall) }
        }
        .distinctBy { setOf(it.a, it.b) }
}

private fun Wall.unit() = (b - a) * (1f / (b - a).length())

private fun gapFrom(end: Pt, back: Pt, others: List<Wall>): Wall? {
    val u = Wall(back, end).unit()
    // Each stop with its rank. An existing end beats a hit just short of it, so both ends close.
    val ends =
        others
            .flatMap { listOf(it.a, it.b) }
            .filter { u.dot(it - end) > 0 && abs(u.cross(it - end)) <= OFF_LINE_METRES }
            .map { it to u.dot(it - end) - OFF_LINE_METRES }
    val hits = others.mapNotNull { wall -> wall.hit(end, u)?.let { end + u * it to it } }
    return (ends + hits)
        .minByOrNull { it.second }
        ?.let { Wall(end, it.first, estimated = true) }
        ?.takeIf {
            (it.b - it.a).length() in END_TOLERANCE_METRES..MAX_GAP_METRES && it.isClearOf(others)
        }
}

// How far along the unit direction u the line from p meets this wall.
private fun Wall.hit(p: Pt, u: Pt): Float? {
    val d = b - a
    val sine = u.cross(d)
    if (sine == 0f) return null
    val along = (a - p).cross(u) / sine
    val slack = END_TOLERANCE_METRES / 2 / d.length()
    return ((a - p).cross(d) / sine).takeIf { it > 0 && along >= -slack && along <= 1 + slack }
}

// Neither crosses a wall or door nor runs along one.
private fun Wall.isClearOf(others: List<Wall>): Boolean {
    // Touching a wall at either end of the gap is not crossing it.
    val inset = unit() * END_TOLERANCE_METRES
    val middle = (a + b) * (1f / 2)
    return others.none {
        val beside =
            abs(unit().cross(it.unit())) < PARALLEL_SINE &&
                (middle - it.a).dot(middle - it.b) < 0 &&
                it.distance(middle) <= OFF_LINE_METRES
        beside || it.copy(door = false).blocks(a + inset, b - inset)
    }
}
