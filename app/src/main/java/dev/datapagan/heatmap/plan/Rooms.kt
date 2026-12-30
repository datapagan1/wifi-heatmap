package dev.datapagan.heatmap.plan

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2

private const val RECTANGLE = 4 // corners
private const val SQUARE_COSINE = .01f
private const val MAX_CORNERS = 64
private const val FULL_TURN = 2 * PI.toFloat()

/** Whether the corners in order make a rectangle, at any angle. */
internal fun List<Pt>.isRectangle(): Boolean {
    val sides = sides()
    return size == RECTANGLE &&
        sides.indices.all {
            abs(sides[it].direction().dot(sides[(it + 1) % size].direction())) < SQUARE_COSINE
        }
}

/** Where the corners of this rectangle go so that [corner] is at [to]. The opposite one stays. */
internal fun List<Pt>.resized(corner: Pt, to: Pt): Map<Pt, Pt> {
    val i = indexOf(corner)
    fun after(steps: Int) = this[(i + steps) % size]
    val still = after(RECTANGLE / 2)
    fun along(next: Pt) = Wall(still, next).direction().let { it * it.dot(to - still) }
    val before = after(1)
    val behind = after(RECTANGLE - 1)
    return mapOf(
        before to still + along(before),
        behind to still + along(behind),
        corner to still + along(before) + along(behind),
    )
}

/** The closed outline through these corners. */
internal fun List<Pt>.sides() = indices.map { Wall(this[it], this[(it + 1) % size]) }

/** Whether [p] is inside the closed outline through these corners. */
internal fun List<Pt>.surrounds(p: Pt) =
    sides().count { (a, b) ->
        (a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x
    } % 2 != 0

/**
 * The wall lines cut where another wall ends on them, each stretch once. A room can then be
 * followed along part of a longer wall.
 */
internal fun List<Wall>.stretches(): List<Wall> {
    val lines = Run.of(this).map { it.line }
    val ends = lines.flatMap { listOf(it.a, it.b) }
    return lines
        .flatMap { line ->
            val way = line.direction()
            (listOf(line.a, line.b) + ends.filter { line.passes(it) })
                .sortedBy { way.dot(it - line.a) }
                .zipWithNext(::Wall)
        }
        .filter { it.length() > JOIN }
        .fold(emptyList()) { found, wall ->
            if (found.any { it.isSameLine(wall) }) found else found + wall
        }
}

// Whether [p] is on this wall, but not at one of its ends.
private fun Wall.passes(p: Pt) = distance(p) <= JOIN && !(a meets p) && !(b meets p)

/**
 * The corners of the room around [p]: the smallest closed loop of joined walls. Null if there is
 * none, or if another wall stands inside it, because then it is unclear which room is meant.
 */
internal fun List<Wall>.roomAt(p: Pt): List<Pt>? {
    val lines = Run.of(this).map { it.line }
    val stretches = stretches()
    val ways = stretches + stretches.map { Wall(it.b, it.a) }
    return ways
        .mapNotNull { ways.trace(it) }
        .filter { it.surrounds(p) }
        .minByOrNull { corners -> // The smallest area, doubled.
            abs(corners.sides().sumOf { it.a.cross(it.b).toDouble() })
        }
        ?.withoutStopsOn(lines)
        ?.takeIf { room ->
            val sides = room.sides()
            stretches.none { wall ->
                sides.any { it.crosses(wall) } ||
                    listOf(wall.a, wall.middle(), wall.b).any { q ->
                        room.surrounds(q) && sides.none { it.distance(q) <= JOIN }
                    }
            }
        }
}

// A point where only the next room's wall ends is not a corner of this one.
private fun List<Pt>.withoutStopsOn(lines: List<Wall>) = filterIndexed { i, c ->
    val before = Wall(this[(i + size - 1) % size], c).direction()
    val after = Wall(c, this[(i + 1) % size]).direction()
    val straight = before.dot(after) > STRAIGHT_COSINE
    !straight || lines.none { it.passes(c) && abs(it.direction().dot(before)) > STRAIGHT_COSINE }
}

/** Whether walls or doors run along every side of the outline through [corners]. */
internal fun List<Wall>.enclose(corners: List<Pt>): Boolean {
    val stretches = stretches()
    return corners.sides().all { side ->
        // Between two walls that end on this side there is one stretch, or a hole.
        val stops =
            (listOf(side.a, side.b) +
                    stretches.flatMap { listOf(it.a, it.b) }.filter { side.passes(it) })
                .sortedBy { side.direction().dot(it - side.a) }
        stops.zipWithNext(::Wall).all { part ->
            part.length() <= JOIN ||
                stretches.any { it.distance(part.a) <= JOIN && it.distance(part.b) <= JOIN }
        }
    }
}

// Follows the walls from a corner, always taking the nearest turn, until back at the start.
private fun List<Wall>.trace(start: Wall): List<Pt>? {
    val corners = mutableListOf(start.a)
    var side: Wall? = start
    while (side != null && !(side.b meets start.a) && corners.size < MAX_CORNERS) {
        val from = side
        corners += from.b
        val back = from.direction() * -1f
        side =
            filter { it.a meets from.b && !(it.b meets from.a) }
                .minByOrNull {
                    val angle = atan2(back.cross(it.direction()), back.dot(it.direction()))
                    if (angle <= 0) angle + FULL_TURN else angle
                }
    }
    return corners.takeIf { side != null && side.b meets start.a && it.size > 2 }
}
