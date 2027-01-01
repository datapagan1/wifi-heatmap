package dev.datapagan.heatmap.evidence

import dev.datapagan.heatmap.DepthWalls
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.plan.length
import dev.datapagan.heatmap.walk.SAME_WALL_METERS
import dev.datapagan.heatmap.walk.Walk
import dev.datapagan.heatmap.walk.doorways
import dev.datapagan.heatmap.walk.runsAlong
import dev.datapagan.heatmap.walk.tidyWalls
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private const val EVIDENCE_CELL = .05f
private const val EVIDENCE_STRIDE = 11
private const val FIRST_WALL_BAND = 3
private const val MAX_OPEN_STEPS = 6 // 30 cm, the most that a wall from depth may bridge
private const val MIN_PART = .5f
private const val MIN_EXTENSION = .35f
// A guess, not evidence: what runs this close beside a better wall, compared at the middle of their
// shared stretch, is more often its other face, furniture or drift than a second wall.
private const val RIVAL_METERS = .4f
private const val ROUTE_STRIDE = 3
private const val ROUTE_CLEARANCE = .05f
private const val MAX_ROUTE_STEP = 5f

/** One plan, by the source of its walls: exact depth, ARCore's surfaces, smoothed depth only. */
internal class WallCandidate(
    val raw: List<Wall> = emptyList(),
    val surfaces: List<Wall> = emptyList(),
    val smoothed: List<Wall> = emptyList(),
) {
    val walls = raw + surfaces + smoothed

    override fun toString() =
        "${raw.summary()} exact depth · ${surfaces.summary()} surfaces · " +
            "${smoothed.summary()} smoothed depth only"
}

/** The estimated plans that the same evidence gives. None is known to be right. */
internal class WallCandidates(
    val surfaces: WallCandidate,
    val depth: WallCandidate,
    val combined: WallCandidate,
)

/** The walls to save, in AR metres. Surfaces are rougher than depth, but better than nothing. */
internal fun Walk.estimatedWalls(planes: List<Wall>?): List<Wall> {
    val plans = wallCandidates(planes) ?: return emptyList()
    val useDepth = plans.depth.walls.isNotEmpty()
    wallSummary =
        "\nWalls on the small map: ${planes.orEmpty().summary()}" +
            "\nWalls from depth: ${plans.depth}\nWalls from surfaces: ${plans.surfaces}" +
            "\nWalls combined: ${plans.combined}\nSaved: ${if (useDepth) "depth" else "surfaces"}"
    return (if (useDepth) plans.depth else plans.surfaces).walls
}

/**
 * The plans of a finished walk in AR metres, from one snapshot. Null without [planes], the walls
 * that ARCore's surfaces gave, and for a path too long to check walls against.
 */
internal fun Walk.wallCandidates(planes: List<Wall>?): WallCandidates? {
    if (planes == null || evidencePath.saturated) return null
    val route = evidencePath.snapshot()
    val (raw, smoothed) = if (depth) rawDepthInput.snapshots() else FloatArray(0) to FloatArray(0)
    fun fit(cells: FloatArray) =
        if (cells.isEmpty()) emptyList() else DepthWalls.extract(cells, route)
    return wallCandidates(fit(raw), fit(raw + smoothed), planes, raw, route)
}

private fun List<Wall>.summary() = "$size (${sumOf { it.length().toDouble() }.roundToInt()} m)"

/**
 * The walls that raw depth gives alone come first, and no other source can remove or move them: the
 * empty space that smoothed depth sees only counts against walls that need it. Combined, surfaces
 * come before smoothed depth, which can invent walls. Space that raw depth saw through and the
 * walked path count against all walls, also after joining corners.
 */
internal fun wallCandidates(
    fromRaw: List<Wall>,
    fromBoth: List<Wall>,
    planes: List<Wall>,
    raw: FloatArray,
    route: FloatArray,
): WallCandidates {
    // Space first, as it opens the doorways that the path went through.
    fun List<Wall>.clear() = clearOfSpace(raw).clearOfPath(route)
    // Tidying keeps the number and the order. It may move walls to meet a corner, so only the new
    // ones are taken from it.
    fun List<Wall>.adding(extra: List<Wall>, open: List<Wall> = emptyList(), reach: Float) =
        tidyWalls(this + extra.flatMap { it.beyond(this + open, reach) }.clear()).drop(size).clear()
    val sure = tidyWalls(fromRaw).clear()
    // A surface's extent can span a doorway, and smoothed depth can close one.
    val found = sure.adding(planes, doorways(sure), RIVAL_METERS)
    val better = sure + found
    return WallCandidates(
        surfaces = WallCandidate(surfaces = tidyWalls(planes).clear()),
        depth = WallCandidate(sure, smoothed = sure.adding(fromBoth, reach = SAME_WALL_METERS)),
        combined =
            WallCandidate(sure, found, better.adding(fromBoth, doorways(better), RIVAL_METERS)),
    )
}

/** The parts of a wall that run along none of [walls], nor beside them within [reach]. */
private fun Wall.beyond(walls: List<Wall>, reach: Float): List<Wall> {
    val same = walls.filter { it.runsAlong(this, reach) }
    if (same.isEmpty()) return listOf(this)
    val steps = ceil(length() / EVIDENCE_CELL).toInt().coerceAtLeast(1)
    val points = (0..steps).map { a + (b - a) * (it / steps.toFloat()) }
    val parts = mutableListOf<Wall>()
    var start: Pt? = null
    for ((i, p) in points.withIndex()) {
        val covered = same.any {
            (p - it.a).dot(it.b - it.a) >= 0 && (p - it.b).dot(it.a - it.b) >= 0
        }
        if (!covered && start == null) start = p
        if (start != null && (covered || i == steps)) {
            parts += copy(a = start, b = p)
            start = null
        }
    }
    return parts.filter { it.length() >= MIN_EXTENSION }
}

/**
 * Splits walls at openings, and drops those that lie mostly in the open. A cell is open if rays
 * passed through it more than they hit something. Cells without evidence are not.
 */
internal fun List<Wall>.clearOfSpace(cells: FloatArray): List<Wall> {
    val free = HashSet<Pair<Int, Int>>()
    for (i in cells.indices step EVIDENCE_STRIDE) {
        val pass = cells[i + EVIDENCE_STRIDE - 1]
        // The lowest band is mostly floor.
        val hit = (i + FIRST_WALL_BAND until i + EVIDENCE_STRIDE - 1).sumOf { cells[it].toDouble() }
        if (pass > hit) free += cells[i].toInt() to cells[i + 1].toInt()
    }
    return flatMap { wall ->
        val steps = ceil(wall.length() / EVIDENCE_CELL).toInt().coerceAtLeast(1)
        val points = (0..steps).map { wall.a + (wall.b - wall.a) * (it / steps.toFloat()) }
        val open = points.map {
            floor(it.x / EVIDENCE_CELL).toInt() to floor(it.y / EVIDENCE_CELL).toInt() in free
        }
        if (true !in open) listOf(wall)
        else
            solidParts(open)
                .map { wall.copy(a = points[it.first], b = points[it.last]) }
                .filter { it.length() >= MIN_PART }
    }
}

/** The stretches between openings, without those that are mostly open themselves. */
private fun solidParts(open: List<Boolean>): List<IntRange> {
    val parts = mutableListOf<IntRange>()
    var start = 0
    var run = 0
    for (i in 0..open.size) {
        if (open.getOrElse(i) { false }) run++
        else {
            if (run > MAX_OPEN_STEPS) {
                parts += start until i - run
                start = i
            }
            run = 0
        }
    }
    parts += start until open.size
    return parts.filter { part -> !part.isEmpty() && part.count { open[it] } * 2 < part.count() }
}

/**
 * Recheck after wall joining/straightening. Unlike signal interpolation, endpoints and collinear
 * overlaps matter here: an observed walking position cannot be inside a proposed solid wall.
 */
internal fun List<Wall>.clearOfPath(route: FloatArray): List<Wall> {
    val steps = mutableListOf<Wall>()
    for (i in route.indices step ROUTE_STRIDE) {
        if (i + 2 >= route.size) break
        val q = Pt(route[i + 1], route[i + 2])
        val p =
            if (i >= ROUTE_STRIDE && route[i] == route[i - ROUTE_STRIDE])
                Pt(route[i - 2], route[i - 1])
            else q
        val start = if ((q - p).length() < MAX_ROUTE_STEP) p else q
        steps += Wall(start, q)
    }
    return filter { wall -> steps.none { step -> wall.meetsPath(step) } }
}

private fun Wall.meetsPath(step: Wall): Boolean =
    blocks(step.a, step.b) ||
        distance(step.a) <= ROUTE_CLEARANCE ||
        distance(step.b) <= ROUTE_CLEARANCE ||
        step.distance(a) <= ROUTE_CLEARANCE ||
        step.distance(b) <= ROUTE_CLEARANCE
