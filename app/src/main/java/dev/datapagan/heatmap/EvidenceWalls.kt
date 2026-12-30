package dev.datapagan.heatmap

private const val ROUTE_STRIDE = 3
private const val ROUTE_CLEARANCE = .05f
private const val MAX_ROUTE_STEP = 5f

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
