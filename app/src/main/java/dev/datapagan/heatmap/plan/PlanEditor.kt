package dev.datapagan.heatmap.plan

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.resolveOpenings
import dev.datapagan.heatmap.room
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private const val MIN_HIT = .2f // metres, for a tap from the TalkBack cursor
private const val FULL_CIRCLE = 360 // degrees
private const val MIN_SIZE = .1f // metres; a shorter drag draws nothing

/** The unsaved result of a drag. [at] is the point under the finger after snapping. */
data class Draft(
    val walls: List<Wall>,
    val picked: List<Pt>,
    val at: Pt,
    val snap: Snap?,
    val note: String,
)

/**
 * Draws, selects and changes walls. A selection is its corners: two for a wall, more for a room.
 * Every change goes to [commit] once, when the drag or action ends.
 */
@Suppress("TooManyFunctions") // One owner for the selection and the unsaved change.
class PlanEditor(
    private val distance: (Float) -> String,
    private val chosen: () -> String,
) {
    var walls = emptyList<Wall>()
    var commit: (List<Wall>) -> Unit = {}
    val tool
        get() = chosen()

    /** How far a finger reaches on the plan, in metres. Zero for an exact point. */
    var reach = 0f
    var picked by mutableStateOf(emptyList<Pt>())
    var draft by mutableStateOf<Draft?>(null)
        private set

    private var drag: ((Pt) -> Unit)? = null

    val isRoom
        get() = picked.size > 2

    /** Starts a one-finger drag at [p]. False if there is nothing to change, so the plan pans. */
    fun begin(p: Pt): Boolean {
        drag =
            when (tool) {
                "Wall",
                "Room" -> {
                    val from = walls.snap(p, reach).p;
                    { q -> draw(from, q) }
                }
                "Select" -> grab(p)
                else -> null
            }
        return drag != null
    }

    fun dragTo(p: Pt) {
        drag?.invoke(p)
    }

    /** Ends the drag. The draft stays on screen until the saved walls arrive in [settle]. */
    fun end(keep: Boolean) {
        drag = null
        val done = draft?.takeIf { keep && it.walls != walls }
        val new = done?.walls?.resolveOpenings()
        if (new == null || new == walls) draft = null
        else {
            picked = done.picked
            commit(new)
        }
    }

    fun settle() {
        draft = null
    }

    /** Draws a wall or room between two tapped points. False if they are too close. */
    fun drawBetween(from: Pt, to: Pt): Boolean {
        draw(from, to)
        val drawn = draft != null
        end(true)
        return drawn
    }

    private fun draw(from: Pt, q: Pt) {
        val isWall = tool == "Wall"
        val snap = walls.snap(q, reach, from, isWall, draft?.snap)
        val new = if (isWall) listOf(Wall(from, snap.p)) else room(from, snap.p)
        draft =
            if (new.isEmpty() || new.any { it.length() < MIN_SIZE }) null
            else {
                val corners = if (isWall) listOf(from, snap.p) else new.map { it.a }
                Draft(walls + new, corners, snap.p, snap, describe(corners, snap))
            }
    }

    /** Selects the wall at [p], or else the room around it. */
    fun pick(p: Pt) {
        val wall =
            Run.of(walls)
                .minByOrNull { it.line.distance(p) }
                ?.takeIf { it.line.distance(p) <= max(reach, MIN_HIT) }
        picked = wall?.let { listOf(it.a, it.b) } ?: walls.roomAt(p).orEmpty()
    }

    fun cornerAt(p: Pt) =
        picked
            .minByOrNull { (it - p).length() }
            ?.takeIf { (it - p).length() <= max(reach, MIN_HIT) }

    private fun grab(p: Pt): ((Pt) -> Unit)? {
        val corner = cornerAt(p)
        val outline = if (isRoom) picked.sides() else picked.zipWithNext(::Wall)
        val held =
            outline.any { it.distance(p) <= max(reach, MIN_HIT) } || (isRoom && picked.surrounds(p))
        return when {
            corner != null -> { q ->
                moveCorner(corner, q)
            }
            held -> { q ->
                shift(q - p)
            }
            else -> null
        }
    }

    /** Moves one corner of the selection to the tapped point [p]. */
    fun placeCorner(corner: Pt, p: Pt): Boolean {
        val fits = moveCorner(corner, p)
        end(fits)
        return fits
    }

    private fun moveCorner(corner: Pt, q: Pt): Boolean {
        val other = if (isRoom) null else picked.find { it != corner }
        val rest = walls.filterNot { it.a meets corner || it.b meets corner }
        val snap = rest.snap(q, reach, other, other != null, draft?.snap)
        val to =
            if (picked.isRectangle()) picked.resized(corner, snap.p) else mapOf(corner to snap.p)
        return apply(to, snap.p, snap)
    }

    // A joined wall moves this way only, so its neighbours get longer or shorter, not slanted.
    private fun sideways(): Pt? {
        val joined =
            !isRoom &&
                Run.of(walls).count { run -> picked.any { it meets run.a || it meets run.b } } > 1
        val way = if (joined) Wall(picked[0], picked[1]).direction() else return null
        return Pt(-way.y, way.x)
    }

    private fun shift(by: Pt) {
        val step = gridStep(reach)
        val rest = walls.filterNot { wall ->
            picked.any { it meets wall.a || it meets wall.b }
        }
        val side = sideways()
        val pull =
            picked
                .takeIf { side == null }
                .orEmpty()
                .map { it to rest.snap(it + by, reach) }
                .filter { (_, snap) -> snap.to <= SnapTo.Side }
                .minWithOrNull(
                    compareBy({ it.second.to }, { (it.first + by - it.second.p).length() })
                )
        val move =
            when {
                side != null -> side * by.dot(side).toStep(step)
                pull != null -> pull.second.p - pull.first
                else -> Pt(by.x.toStep(step), by.y.toStep(step))
            }
        apply(picked.associateWith { it + move }, picked.first() + by, pull?.second)
    }

    /** Moves the selection by [by]. False if it cannot move that way. */
    fun nudge(by: Pt): Boolean {
        val move = sideways()?.let { it * by.dot(it) } ?: by
        return !(move meets Pt(0f, 0f)) && applyNow(picked.associateWith { it + move })
    }

    /** Sets length and angle in degrees of a wall, or width and depth of a rectangular room. */
    fun resize(first: Float, second: Float): Boolean {
        if (isRoom) {
            val room = picked
            // From whichever corner can stay: one side may be part of a longer wall.
            return room.indices.any { i ->
                val (still, next, moving) = List(room.size) { room[(i + it) % room.size] }
                val (along, across) = if (i % 2 == 0) first to second else second to first
                val to =
                    still +
                        Wall(still, next).direction() * along +
                        Wall(next, moving).direction() * across
                applyNow(room.resized(moving, to))
            }
        }
        fun free(end: Pt) = Run.of(walls).count { it.a meets end || it.b meets end } < 2
        val (a, b) = picked
        val turn = Math.toRadians(second.toDouble())
        val line = Pt(cos(turn).toFloat(), -sin(turn).toFloat()) * first
        // The loose end moves, if only one is loose.
        return applyNow(if (free(a) && !free(b)) mapOf(a to b - line) else mapOf(b to a + line))
    }

    private fun applyNow(to: Map<Pt, Pt>): Boolean {
        val fits = apply(to, to.values.first(), null)
        end(fits)
        return fits
    }

    private fun apply(to: Map<Pt, Pt>, at: Pt, snap: Snap?): Boolean {
        val corners = picked.map { to[it] ?: it }
        // A room can use part of a longer wall, which it must not leave behind.
        val new = walls.moved(to)?.takeIf { !isRoom || it.enclose(corners) }
        draft =
            if (new != null) Draft(new, corners, at, snap, describe(corners, snap))
            else Draft(walls, picked, at, null, "Does not fit here")
        return new != null
    }

    /** The walls of the selection, each with its doors. */
    private fun parts(): List<Run> {
        val sides = if (isRoom) picked.sides() else picked.zipWithNext(::Wall)
        return Run.of(walls).filter { run ->
            sides.any { it.isSameLine(run.line) }
        }
    }

    // On any stretch: the next room may use only part of this wall.
    private fun Run.dividesRooms(): Boolean {
        val way = line.direction()
        val side = Pt(-way.y, way.x) * MIN_SIZE
        return walls
            .stretches()
            .map { it.middle() }
            .filter { line.distance(it) <= JOIN }
            .any { walls.roomAt(it + side) != null && walls.roomAt(it - side) != null }
    }

    fun remove() {
        // A wall shared with the next room stays.
        val gone = parts().filterNot { isRoom && it.dividesRooms() }.flatMap { it.indices }.toSet()
        picked = emptyList()
        commit(walls.filterIndexed { i, _ -> i !in gone })
    }

    val estimated
        get() = parts().any { run -> run.indices.any { walls[it].estimated } }

    /** Accepts estimated walls as they are. */
    fun confirm() {
        val sure = parts().flatMap { it.indices }.toSet()
        commit(
            walls.mapIndexed { i, wall -> if (i in sure) wall.copy(estimated = false) else wall }
        )
    }

    fun describe(corners: List<Pt> = picked, snap: Snap? = null): String {
        val lengths = corners.zipWithNext { a, b -> distance((b - a).length()) }
        val size =
            when {
                corners.size == 2 -> "${lengths[0]} · ${angle(corners[0], corners[1])}°"
                corners.isRectangle() -> "${lengths[0]} × ${lengths[1]}"
                else -> "${corners.size} walls"
            }
        return listOfNotNull(size, snap?.to?.word).joinToString(" · ")
    }

    companion object {
        /** Whole degrees from 0 to 359, counter-clockwise from pointing right. */
        fun angle(a: Pt, b: Pt) =
            Math.toDegrees(atan2(a.y - b.y, b.x - a.x).toDouble()).roundToInt().mod(FULL_CIRCLE)
    }
}
