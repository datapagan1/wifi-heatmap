package dev.datapagan.heatmap

private const val ROUTE_STRIDE = 3
private const val ROUTE_CLEARANCE = .05f
private const val MAX_ROUTE_STEP = 5f

/**
 * The walls of a finished walk in AR metres, or none without [planes], the walls that ARCore's
 * surfaces gave. Those are rougher than walls from depth, but better than an empty plan.
 */
internal fun Walk.estimatedWalls(planes: List<Wall>?): List<Wall> {
    if (planes == null || evidencePath.saturated) return emptyList()
    val route = evidencePath.snapshot()
    val fromDepth =
        if (depth && depthEvidence.usable)
            tidyWalls(DepthWalls.extract(rawDepthInput.snapshot(), route)).clearOfPath(route)
        else emptyList()
    val fromPlanes = if (fromDepth.isEmpty()) tidyWalls(planes).clearOfPath(route) else emptyList()
    wallSummary = "\nWalls: ${fromDepth.size} from depth · ${fromPlanes.size} from surfaces"
    return fromDepth + fromPlanes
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
