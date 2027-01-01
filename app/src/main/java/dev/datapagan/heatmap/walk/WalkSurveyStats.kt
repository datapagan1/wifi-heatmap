package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.evidence.DepthAcquisitionStats
import dev.datapagan.heatmap.evidence.DepthResult

internal enum class CameraCallbackKind {
    ZERO,
    PAUSED,
    NONTRACKING,
    FROZEN,
    REPEATED,
}

/** Survey-cloud diagnostics; callback labels do not contain sensor values or identifiers. */
internal class WalkSurveyStats {
    private val callbacks = LongArray(CameraCallbackKind.entries.size)
    private val depth = DepthAcquisitionStats()
    private var attempts = 0L
    private var unavailable = 0L
    private var errors = 0L
    private var fresh = 0L
    private var stale = 0L
    private var coincident = 0L
    private var coincidentUnavailable = 0L
    private var lastDepthTimestamp = 0L

    @Synchronized
    fun callback(kind: CameraCallbackKind) {
        callbacks[kind.ordinal]++
    }

    fun observe(now: Long, x: Float, z: Float) = depth.observe(now, x, z)

    fun gap() = depth.gap()

    @Synchronized
    fun attempt(evidenceAttempted: Boolean) {
        attempts++
        depth.attempt()
        if (evidenceAttempted) coincident++
    }

    @Synchronized
    fun unavailable(evidenceAttempted: Boolean) {
        unavailable++
        if (evidenceAttempted) coincidentUnavailable++
    }

    @Synchronized
    fun error() {
        errors++
    }

    @Synchronized
    fun consumed(timestamp: Long, now: Long): DepthResult {
        if (timestamp > lastDepthTimestamp) {
            lastDepthTimestamp = timestamp
            fresh++
            depth.accepted(now)
            return DepthResult.ADMITTED
        }
        stale++
        return DepthResult.STALE
    }

    val report: String
        @Synchronized
        get() =
            "Survey cloud: $attempts attempts · $fresh fresh / $stale stale consumed · " +
                "$unavailable unavailable · $errors errors · $coincident coincident " +
                "($coincidentUnavailable unavailable)\n" +
                "Camera callbacks: zero ${callbacks[CameraCallbackKind.ZERO.ordinal]} · " +
                "paused ${callbacks[CameraCallbackKind.PAUSED.ordinal]} · " +
                "nontracking ${callbacks[CameraCallbackKind.NONTRACKING.ordinal]} · " +
                "frozen ${callbacks[CameraCallbackKind.FROZEN.ordinal]} · " +
                "repeated ${callbacks[CameraCallbackKind.REPEATED.ordinal]}"

    val details
        get() = "Survey cloud · ${depth.report()}\n${depth.binsReport(false)}"
}
