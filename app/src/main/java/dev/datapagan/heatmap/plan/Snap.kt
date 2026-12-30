package dev.datapagan.heatmap.plan

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

private const val GRID = .25f // metres
private const val FINE_GRID = .05f // metres, when zoomed in
private const val HOLD = 1.5f // a snapped corner lets go later than it catches
private const val EIGHTH_TURN = PI.toFloat() / 4
private const val MIN_SINE = 1e-4f // closer to parallel never meets
private const val ON_WALL = 1e-3f // metres

/** What a point was pulled to, strongest first. [word] is shown next to the finger. */
enum class SnapTo(val word: String?) {
    Corner("Corner"),
    Side("On wall"),
    Straight("Straight"),
    Grid(null),
}

data class Snap(val p: Pt, val to: SnapTo)

/** Grid step in metres for a pull of [reach] metres on the screen. */
internal fun gridStep(reach: Float) = if (reach < GRID) FINE_GRID else GRID

internal fun Float.toStep(step: Float) = round(this / step) * step

/**
 * Pulls [p] to a wall end, else onto a wall, else to a straight line from [from], else to the grid.
 *
 * @param reach how far a wall or line pulls, in metres. Zero leaves an exact point alone.
 * @param from the other end of the wall being drawn. Nothing snaps back onto it.
 * @param straight whether the line from [from] may be pulled to multiples of 45 degrees, counted
 *   from the plan and from any wall at [from].
 * @param held the previous result in the same drag, which keeps its hold a little longer.
 */
internal fun List<Wall>.snap(
    p: Pt,
    reach: Float,
    from: Pt? = null,
    straight: Boolean = false,
    held: Snap? = null,
): Snap {
    val corner = cornerNear(p, reach, from, held)
    if (corner != null) return Snap(corner, SnapTo.Corner)

    val step = gridStep(reach)
    val ray =
        from
            ?.takeIf { straight }
            ?.let { directions(it) }
            ?.minBy { abs(it.cross(p - from)) }
            ?.takeIf { abs(it.cross(p - from)) < reach }
            ?.let { Ray(from, it) }
    val side = filter {
        it.distance(p) < reach && (from == null || it.distance(from) > reach / 2)
    }
        .minByOrNull { it.distance(p) }
    return when {
        side != null -> {
            val crossing = ray?.on(side)?.takeIf { (it - p).length() < reach }
            Snap(crossing ?: side.near(p, step), SnapTo.Side)
        }
        ray != null -> Snap(ray.near(p, step), SnapTo.Straight)
        else -> Snap(Pt(p.x.toStep(step), p.y.toStep(step)), SnapTo.Grid)
    }
}

private fun List<Wall>.cornerNear(p: Pt, reach: Float, from: Pt?, held: Snap?): Pt? {
    fun pull(end: Pt) =
        (end - p).length() / if (held?.to == SnapTo.Corner && held.p == end) HOLD else 1f
    return flatMap { listOf(it.a, it.b) }
        .filter { pull(it) <= reach && (from == null || !(it meets from)) }
        .minByOrNull(::pull)
}

private fun List<Wall>.directions(from: Pt): List<Pt> {
    val joined = filter { it.a meets from || it.b meets from }.map { it.direction() }
    return (listOf(Pt(1f, 0f)) + joined).flatMap { base ->
        val turn = atan2(base.y, base.x) + EIGHTH_TURN
        val slant = Pt(cos(turn), sin(turn))
        // The square of a line is exact, so horizontal walls stay horizontal.
        listOf(base, slant).flatMap { listOf(it, Pt(-it.y, it.x)) }
    }
}

private fun Wall.near(p: Pt, step: Float): Pt {
    val along = (p - a).dot(direction()).toStep(step).coerceIn(0f, length())
    return a + direction() * along
}

private class Ray(val from: Pt, val way: Pt) {
    fun near(p: Pt, step: Float) = from + way * (p - from).dot(way).toStep(step)

    // Where this line meets the wall, if it does.
    fun on(wall: Wall): Pt? {
        val d = wall.b - wall.a
        val sine = way.cross(d)
        return if (abs(sine) < MIN_SINE) null
        else (from + way * ((wall.a - from).cross(d) / sine)).takeIf { wall.distance(it) < ON_WALL }
    }
}
