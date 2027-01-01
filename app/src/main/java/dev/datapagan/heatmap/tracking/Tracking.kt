package dev.datapagan.heatmap.tracking

import dev.datapagan.heatmap.Point3
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.overlay.SignalPosition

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
    val health: TrackingEvidence = TrackingEvidence(),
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

/**
 * Counts observed transitions, not frames. No pose, camera image or network identity is stored.
 *
 * @property lossesMs how long each loss lasted that tracking came back from, in order.
 */
data class TrackingEvidence(
    val losses: Int = 0,
    val reasons: Map<String, Int> = emptyMap(),
    val lossesMs: List<Long> = emptyList(),
) {
    fun summary(): String =
        "Tracking losses: $losses" +
            if (reasons.isEmpty()) ""
            else
                reasons.entries.joinToString(", ", " · ") {
                    val label =
                        it.key.lowercase().replace('_', ' ').replaceFirstChar { c ->
                            c.uppercase()
                        }
                    "$label: ${it.value}"
                }
}

/** GL-thread observation of ARCore state. Intentional lifecycle pauses are not tracking losses. */
internal class TrackingHealth {
    val durations = TrackingDurations()
    private var previous: Pair<String, String>? = null
    private var seenTracking = false
    private var lostAt: Long? = null
    var evidence = TrackingEvidence()
        private set

    fun resume(nowMs: Long = 0L) {
        durations.resume(nowMs)
        previous = null
        seenTracking = false
        lostAt = null
    }

    /**
     * True when a state or reason changes. Publish unavailable states immediately, but only observe
     * TRACKING after successful fresh pose processing, not on camera state alone.
     */
    fun observe(state: String, reason: String, nowMs: Long = 0L): Boolean {
        val next = state to reason
        if (next == previous) return false
        durations.observe(state == "TRACKING", reason, nowMs)
        if (state == "TRACKING") {
            seenTracking = true
            lostAt?.let { evidence = evidence.copy(lossesMs = evidence.lossesMs + (nowMs - it)) }
            lostAt = null
        } else {
            val loss = if (previous?.first == "TRACKING") 1 else 0
            if (loss > 0) lostAt = nowMs
            val key = if (reason != "NONE") reason else if (seenTracking) "NO_REASON" else null
            val reasons = evidence.reasons
            evidence =
                evidence.copy(
                    losses = evidence.losses + loss,
                    reasons =
                        if (key == null) reasons
                        else reasons + (key to (reasons.getOrDefault(key, 0) + 1)),
                )
        }
        previous = next
        return true
    }

    fun message(state: String, reason: String): String =
        when {
            state == "STOPPED" -> "Tracking stopped · reopen Walk & Scan"
            reason == "INSUFFICIENT_LIGHT" ->
                "Too dark · move to a brighter area; check camera access"
            reason == "INSUFFICIENT_FEATURES" -> "Too few visual features · face a textured area"
            reason == "EXCESSIVE_MOTION" -> "Moving too fast · slow down and hold steady"
            reason == "CAMERA_UNAVAILABLE" -> "Camera unavailable · close other camera apps"
            reason == "BAD_STATE" -> "AR tracking error · reopen Walk & Scan if it persists"
            state == "INTERRUPTED" -> "Camera interrupted · reopen Walk & Scan if it persists"
            !seenTracking && reason == "NONE" -> "Initializing tracking · move slowly"
            else -> "Reacquiring tracking · face a textured area and move slowly"
        }
}

/** Every new camera frame's ARCore state, which the 150 ms survey samples cannot show. */
internal class CameraStates {
    private var tracked = 0
    private var paused = 0
    private var drops = 0
    private var last = false

    /** Initializing again after a deliberate pause is not a drop. */
    @Synchronized
    fun resume() {
        last = false
    }

    @Synchronized
    fun add(tracking: Boolean) {
        if (tracking) tracked++ else paused++
        if (last && !tracking) drops++
        last = tracking
    }

    @Synchronized fun summary() = "Frames tracked: $tracked · not tracked: $paused · drops: $drops"
}
