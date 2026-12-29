package dev.datapagan.heatmap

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

// Allow several 150 ms camera updates, but never sample an indefinitely frozen pose.
internal const val MAX_TRACKING_AGE_MS = 750L

internal fun Tracking.freshPosition(nowMs: Long): Point3? {
    val observed = observedAtMs ?: return null
    return position?.takeIf { nowMs - observed in 0..MAX_TRACKING_AGE_MS }
}

internal fun Tracking.continuesAlignment(previousObservedAtMs: Long?): Boolean =
    previousObservedAtMs == null ||
        observedAtMs?.let { it - previousObservedAtMs in 0..MAX_TRACKING_AGE_MS } == true

internal fun isNewPoseFrame(timestamp: Long, previous: Long) =
    timestamp > 0L && timestamp > previous

internal fun canDeliverTracking(frameGeneration: Long, generation: Long, running: Boolean) =
    running && frameGeneration == generation

internal data class LandmarkProgress(val first: Pt? = null, val needsRemark: Boolean = false) {
    fun interrupted() = if (first == null) this else LandmarkProgress(needsRemark = true)

    fun markFirst(p: Pt) = LandmarkProgress(first = p)
}
