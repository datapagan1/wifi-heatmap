package dev.datapagan.heatmap

import kotlin.math.abs

internal const val JOIN = .01f // metres; wall ends this close are one corner
private const val MIN_PIECE = .05f // metres; shorter is not a wall
private const val HALF = .5f
private const val ERASE_REACH = .4f // metres
private const val STRAIGHT_COSINE = .9999f

internal infix fun Pt.meets(p: Pt) = (this - p).length() <= JOIN

internal fun Wall.length() = (b - a).length()

internal fun Wall.middle() = (a + b) * HALF

internal fun Wall.direction() = (b - a) * (1f / length())

private class Piece(val index: Int, val wall: Wall, val flipped: Boolean) {
    val a = if (flipped) wall.b else wall.a
    val b = if (flipped) wall.a else wall.b

    fun turned() = Piece(index, wall, !flipped)

    // Keeps the stored direction, which decides the side a door swings to.
    fun between(a: Pt, b: Pt) = if (flipped) wall.copy(a = b, b = a) else wall.copy(a = a, b = b)

    fun continuedBy(next: Piece) =
        next.a meets b &&
            (wall.door || next.wall.door) &&
            Wall(a, b).direction().dot(Wall(next.a, next.b).direction()) > STRAIGHT_COSINE
}

/** One straight wall as the person sees it: its pieces and the doors between them. */
internal class Run private constructor(private val pieces: List<Piece>) {
    val a = pieces.first().a
    val b = pieces.last().b
    val line = Wall(a, b)
    val indices = pieces.map { it.index }

    /**
     * The pieces by index with the ends at [to] and [end], or null if they no longer fit. Doors
     * keep their width and their distance from the end that stays.
     */
    fun movedTo(to: Pt, end: Pt): Map<Int, Wall>? {
        val lengths = pieces.map { it.wall.length() }.toMutableList()
        val change = (end - to).length() - lengths.sum()
        val solid = pieces.filterNot { it.wall.door }
        val stretched = pieces.indexOf(if (end == b) solid.firstOrNull() else solid.lastOrNull())
        if (abs(change) > JOIN) {
            if (stretched < 0 || lengths[stretched] + change < MIN_PIECE) return null
            lengths[stretched] += change
        }
        val total = lengths.sum()
        val stops = lengths.runningFold(0f, Float::plus).map { to + (end - to) * (it / total) }
        val exact = listOf(to) + stops.subList(1, stops.lastIndex) + end
        return pieces.mapIndexed { i, p -> p.index to p.between(exact[i], exact[i + 1]) }.toMap()
    }

    /** Where a point [p] on this wall goes when its pieces become [moved]. */
    fun carry(p: Pt, moved: Map<Int, Wall>): Pt {
        val piece = pieces.minBy { it.wall.distance(p) }
        val old = piece.wall
        val along = (p - old.a).dot(old.direction()) / old.length()
        val new = moved.getValue(piece.index)
        return new.a + (new.b - new.a) * along.coerceIn(0f, 1f)
    }

    companion object {
        fun of(walls: List<Wall>): List<Run> {
            val left = walls.mapIndexed { i, wall -> Piece(i, wall, false) }.toMutableList()
            fun next(from: Piece): Piece? =
                left
                    .firstNotNullOfOrNull { p ->
                        listOf(p, p.turned()).find { from.continuedBy(it) }
                    }
                    ?.also { found -> left.removeAll { it.index == found.index } }
            return buildList {
                while (left.isNotEmpty()) {
                    val line = ArrayDeque(listOf(left.removeAt(0)))
                    generateSequence { next(line.last()) }.forEach(line::addLast)
                    generateSequence { next(line.first().turned())?.turned() }
                        .forEach(line::addFirst)
                    add(Run(line))
                }
            }
        }
    }
}

/**
 * Moves corners from the keys to the values of [to], with every wall joined there. Walls that end
 * along a moved wall stay on it. Null if a wall would vanish, a door would not fit, or joined walls
 * would newly cross another wall.
 */
internal fun List<Wall>.moved(to: Map<Pt, Pt>): List<Wall>? {
    val runs = Run.of(this)
    val corners = runs.flatMap { listOf(it.a, it.b) }.distinct()
    val at = to.toMutableMap()
    fun place(p: Pt) = at.entries.find { it.key meets p }?.value ?: p
    fun changed() =
        runs
            .filter { place(it.a) != it.a || place(it.b) != it.b }
            .associateWith { it.movedTo(place(it.a), place(it.b)) }
    // A round at a time, so a wall has both its new ends before anything on it follows.
    var moves = changed()
    var settled = false
    while (!settled && null !in moves.values) {
        val carried = moves.flatMap { (run, new) ->
            corners
                .filter { c -> at.keys.none { it meets c } && run.line.distance(c) <= JOIN }
                .map { it to run.carry(it, new!!) }
        }
        settled = carried.isEmpty()
        at.putAll(carried)
        moves = changed()
    }
    val new = moves.values.flatMap { it.orEmpty().entries }.associate { it.key to it.value }
    val fits =
        null !in moves.values &&
            (moves.size < 2 || runs.none { it.newlyCrosses(runs, moves.keys, ::place) })
    return if (fits) mapIndexed { i, wall -> new[i] ?: wall } else null
}

private fun Run.newlyCrosses(runs: List<Run>, moving: Set<Run>, place: (Pt) -> Pt) =
    this in moving &&
        runs.any {
            it !== this &&
                !line.crosses(it.line) &&
                Wall(place(a), place(b)).crosses(Wall(place(it.a), place(it.b)))
        }

// Ends that only touch the other wall, give or take rounding, do not cross it.
private fun Wall.crosses(other: Wall): Boolean {
    fun Wall.inner() = direction().let { Wall(a + it * (2 * JOIN), b - it * (2 * JOIN)) }
    val mine = inner()
    return mine.blocks(other.inner().a, other.inner().b)
}

/** Without the wall or door nearest to [p]. A door cut into a wall leaves the wall closed. */
internal fun List<Wall>.erased(p: Pt): List<Wall> {
    val hit =
        indices.minByOrNull { this[it].distance(p) }?.takeIf { this[it].distance(p) < ERASE_REACH }
            ?: return this
    val line = if (this[hit].door) Run.of(this).first { hit in it.indices }.indices else emptyList()
    val at = line.indexOf(hit)
    val beside =
        listOf(at - 1, at + 1).mapNotNull(line::getOrNull).filter { at >= 0 && !this[it].door }
    val ends = (beside + hit).flatMap { listOf(this[it].a, this[it].b) }
    val whole = ends.flatMap { a -> ends.map { Wall(a, it) } }.maxBy { it.length() }
    return filterIndexed { i, _ -> i != hit && i !in beside } +
        beside.take(1).map { this[it].copy(a = whole.a, b = whole.b) }
}
