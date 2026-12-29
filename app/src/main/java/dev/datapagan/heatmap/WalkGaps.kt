package dev.datapagan.heatmap

import kotlin.math.abs

// A small tolerance avoids flagging nearly joined corners in the provisional AR plane preview.
// An unmatched end could be an opening, not necessarily a missing wall.
private const val END_TOLERANCE_METRES = .1f

private const val MAX_GAP_METRES = 4f
private const val OFF_LINE_METRES = .15f // how far an end may lie beside a wall's straight line
private const val PARALLEL_SINE = .2f
private const val TOUCH_METRES = .001f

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

// Continuations of open-ended scanned walls, for the person to decide on. One wall fills a straight
// gap; two meet at a missing corner. Straight gaps are asked about first.
// ponytail: only corners where the two walls' own lines meet; a missing whole wall is drawn by
// hand.
internal fun wallGaps(walls: List<Wall>): List<List<Wall>> {
    val segments = usable(walls)
    val open = candidateWallEnds(walls).toSet()
    val ends =
        segments
            .filter { it.estimated }
            .flatMap { wall ->
                listOf(wall.a to wall.b, wall.b to wall.a)
                    .filter { (end, _) -> end in open }
                    .map { (end, back) -> OpenEnd(end, Wall(back, end).unit(), segments - wall) }
            }
    val straight = ends.mapNotNull(::gapFrom).distinctBy { setOf(it.a, it.b) }
    // Shortest first. Only the first is asked about, so an end never gets two at once.
    val corners =
        ends
            .flatMapIndexed { i, p -> ends.drop(i + 1).mapNotNull { cornerOf(p, it, straight) } }
            .sortedBy { legs -> legs.sumOf { (it.b - it.a).length().toDouble() } }
    return straight.map(::listOf) + corners
}

// An unmatched end, the direction its wall runs on in, and every other wall.
private class OpenEnd(val at: Pt, val u: Pt, val others: List<Wall>)

private fun Wall.unit() = (b - a) * (1f / (b - a).length())

private fun gapFrom(from: OpenEnd): Wall? {
    val end = from.at
    val u = from.u
    // Each wall stops the line at its own end if that lies on it, or else where they cross.
    return from.others
        .mapNotNull { wall ->
            listOf(wall.a, wall.b)
                .filter { u.dot(it - end) > 0 && abs(u.cross(it - end)) <= OFF_LINE_METRES }
                .minByOrNull { u.dot(it - end) } ?: wall.hit(end, u)?.let { end + u * it }
        }
        .minByOrNull { u.dot(it - end) }
        ?.let { Wall(end, it, estimated = true) }
        ?.takeIf {
            (it.b - it.a).length() in END_TOLERANCE_METRES..MAX_GAP_METRES &&
                it.isClearOf(from.others)
        }
}

// Two walls to where both lines meet ahead. A leg too short to be a wall is left to the straight
// gap from the other end, as is a corner that a straight gap already reaches.
private fun cornerOf(p: OpenEnd, q: OpenEnd, straight: List<Wall>): List<Wall>? {
    val sine = p.u.cross(q.u)
    val along = (q.at - p.at).cross(q.u) / sine
    val other = (q.at - p.at).cross(p.u) / sine
    val c = p.at + p.u * along
    val ends = listOf(p.at, q.at)
    val offered = straight.any {
        it.a in ends && (it.b in ends || (it.b - c).length() <= END_TOLERANCE_METRES)
    }
    val leg = END_TOLERANCE_METRES..MAX_GAP_METRES
    val fits = along in leg && other in leg
    if (abs(sine) < PARALLEL_SINE || offered || !fits) return null
    val first = Wall(p.at, c, estimated = true)
    val second = Wall(q.at, c, estimated = true)
    return listOf(first, second).takeIf { first.isClearOf(p.others) && second.isClearOf(q.others) }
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
    // The gap may touch a wall at its far end, give or take rounding.
    val stop = b - unit() * TOUCH_METRES
    val u = unit()
    val length = (b - a).length()
    return others.none {
        // How much of this gap the other wall lies along, wherever on it that is.
        val p = u.dot(it.a - a)
        val q = u.dot(it.b - a)
        val from = minOf(p, q).coerceAtLeast(0f)
        val to = maxOf(p, q).coerceAtMost(length)
        val beside =
            abs(u.cross(it.unit())) < PARALLEL_SINE &&
                to - from > END_TOLERANCE_METRES &&
                it.distance(a + u * ((from + to) / 2)) <= OFF_LINE_METRES
        beside || it.copy(door = false).blocks(a, stop)
    }
}
