package dev.datapagan.heatmap

/**
 * A camera tracking update, in ARCore world coordinates and metres.
 *
 * @property position camera pose: horizontal X/Z in [Point3.p], vertical Y in [Point3.z]. Null
 *   without tracking.
 * @property floor Y of the lowest floor plane detected so far, or null.
 * @property walls estimated wall segments in X/Z.
 * @property count number of depth points collected.
 * @property depth the device supports ARCore depth.
 * @property observedAtMs `SystemClock.elapsedRealtime` of the pose.
 * @property signalPosition where to draw a signal mark for this pose, or null.
 */
data class Tracking(
    val message: String,
    val position: Point3? = null,
    val floor: Float? = null,
    val walls: List<Wall> = emptyList(),
    val count: Int = 0,
    val depth: Boolean = false,
    val observedAtMs: Long? = null,
    val signalPosition: SignalPosition? = null,
)

/** Allow several 150 ms camera updates, but never sample an indefinitely frozen pose. */
internal const val MAX_TRACKING_AGE_MS = 750L

/** [Tracking.position] if observed at most [MAX_TRACKING_AGE_MS] before [nowMs], else null. */
internal fun Tracking.freshPosition(nowMs: Long): Point3? {
    val observed = observedAtMs ?: return null
    return position?.takeIf { nowMs - observed in 0..MAX_TRACKING_AGE_MS }
}

/**
 * Whether this pose follows the previous one closely enough to keep a two-landmark alignment. True
 * if there is no previous one.
 */
internal fun Tracking.continuesAlignment(previousObservedAtMs: Long?): Boolean =
    previousObservedAtMs == null ||
        observedAtMs?.let { it - previousObservedAtMs in 0..MAX_TRACKING_AGE_MS } == true

internal fun isNewPoseFrame(timestamp: Long, previous: Long) =
    timestamp > 0L && timestamp > previous

/** False for updates from before the walk was last started or stopped. */
internal fun canDeliverTracking(frameGeneration: Long, generation: Long, running: Boolean) =
    running && frameGeneration == generation

/**
 * Progress of two-landmark alignment.
 *
 * @property first the first landmark in AR X/Z metres, or null.
 * @property needsRemark an interruption discarded the first landmark.
 */
internal data class LandmarkProgress(val first: Pt? = null, val needsRemark: Boolean = false) {
    fun interrupted() = if (first == null) this else LandmarkProgress(needsRemark = true)

    fun markFirst(p: Pt) = LandmarkProgress(first = p)
}
