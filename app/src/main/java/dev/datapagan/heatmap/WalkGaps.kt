package dev.datapagan.heatmap

// A small tolerance avoids flagging nearly joined corners in the provisional AR plane preview.
// An unmatched end could be an opening, not necessarily a missing wall.
private const val END_TOLERANCE_METRES = .1f

internal fun candidateWallEnds(walls: List<Wall>): List<Pt> {
    val segments =
        walls
            .filter {
                it.a.x.isFinite() &&
                    it.a.y.isFinite() &&
                    it.b.x.isFinite() &&
                    it.b.y.isFinite() &&
                    (it.b - it.a).length() > END_TOLERANCE_METRES
            }
            .distinctBy { setOf(it.a, it.b) }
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
