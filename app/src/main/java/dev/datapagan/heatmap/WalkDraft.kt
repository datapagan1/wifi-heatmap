package dev.datapagan.heatmap

import dev.datapagan.heatmap.walk.Registration
import kotlinx.serialization.Serializable

private const val WALK_BOUNDS_PADDING = .6f
internal const val WALK_CHECKPOINT_INTERVAL_MS = 5_000L

/** The first floor with a walk draft, ignoring the walk that is running now. */
internal fun List<Floor>.recoverableDraft(activeWalkId: String? = null): Floor? = firstOrNull {
    it.walkDraft != null && it.id != activeWalkId
}

/**
 * Converts samples from AR to plan coordinates. Heights become metres above [ground] (AR Y), or
 * null if the ground is unknown.
 */
internal fun List<Sample>.projectForWalk(alignment: Registration, ground: Float?) = map {
    it.copy(
        p = alignment.map(it.p),
        height = if (ground == null) null else it.height?.minus(ground),
    )
}

/**
 * A checkpoint of a walk in plan coordinates and metres. A null wall list, origin or size keeps the
 * floor's own.
 */
@Serializable
data class WalkDraft(
    val survey: Survey,
    val walls: List<Wall>? = null,
    val origin: Pt? = null,
    val width: Float? = null,
    val height: Float? = null,
) {
    /**
     * The floor with this draft merged and cleared. The survey replaces a last survey that has no
     * samples or depth geometry, else it is appended.
     */
    fun recover(floor: Floor): Floor {
        val last = floor.surveys.lastOrNull()
        val history =
            if (last != null && last.samples.isEmpty() && !last.geometry)
                floor.surveys.dropLast(1) + survey
            else floor.surveys + survey
        return floor.copy(
            walls = walls ?: floor.walls,
            origin = origin ?: floor.origin,
            width = width ?: floor.width,
            height = height ?: floor.height,
            surveys = history,
            walkDraft = null,
        )
    }
}

/**
 * Builds a draft. With [preservePlan] it holds only the survey; otherwise it also sets walls, and
 * bounds with 0.6 m padding around the walls, [path] and samples.
 */
internal fun walkDraft(
    survey: Survey,
    walls: List<Wall>,
    path: List<Pt>,
    preservePlan: Boolean,
): WalkDraft =
    if (preservePlan) WalkDraft(survey)
    else {
        val points = walls.flatMap { listOf(it.a, it.b) } + path + survey.samples.map { it.p }
        val origin =
            points
                .takeIf { it.isNotEmpty() }
                ?.let {
                    Pt(
                        it.minOf { point -> point.x } - WALK_BOUNDS_PADDING,
                        it.minOf { point -> point.y } - WALK_BOUNDS_PADDING,
                    )
                }
        WalkDraft(
            survey,
            walls,
            origin,
            origin?.let { points.maxOf { point -> point.x } - it.x + WALK_BOUNDS_PADDING },
            origin?.let { points.maxOf { point -> point.y } - it.y + WALK_BOUNDS_PADDING },
        )
    }
