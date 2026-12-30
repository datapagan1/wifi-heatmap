package dev.datapagan.heatmap

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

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

private fun List<Pt>.area() = abs(sides().sumOf { it.a.cross(it.b).toDouble() }) / 2

/**
 * The corners of the room around [p]: the smallest closed loop of joined walls. Null if there is
 * none, or if another wall stands inside it, because then it is unclear which room is meant.
 */
internal fun List<Wall>.roomAt(p: Pt): List<Pt>? {
    val lines = Run.of(this).map { it.line }
    val ways = lines + lines.map { Wall(it.b, it.a) }
    return ways
        // Where walls overlap from the same corner, either may belong to the room.
        .flatMap { listOfNotNull(ways.trace(it, 1), ways.trace(it, -1)) }
        .filter { it.surrounds(p) }
        .minByOrNull { it.area() }
        ?.takeIf { room ->
            val sides = room.sides()
            lines.none { wall ->
                listOf(wall.a, wall.middle(), wall.b).any { q ->
                    room.surrounds(q) && sides.none { it.distance(q) <= JOIN }
                }
            }
        }
}

// Follows the walls from a corner, always taking the nearest turn, until back at the start.
private fun List<Wall>.trace(start: Wall, tie: Int): List<Pt>? {
    val corners = mutableListOf(start.a)
    var side: Wall? = start
    while (side != null && !(side.b meets start.a) && corners.size < MAX_CORNERS) {
        val from = side
        corners += from.b
        val back = from.direction() * -1f
        fun turn(next: Wall): Float {
            val d = next.direction()
            val angle = atan2(back.cross(d), back.dot(d))
            return if (angle <= JOIN) angle + FULL_TURN else angle
        }
        side =
            filter { it.a meets from.b && !(it.b meets from.a) }
                .minWithOrNull(
                    compareBy<Wall> { (turn(it) / JOIN).roundToInt() }.thenBy { it.length() * tie }
                )
    }
    return corners.takeIf { side != null && side.b meets start.a && it.size > 2 }
}
