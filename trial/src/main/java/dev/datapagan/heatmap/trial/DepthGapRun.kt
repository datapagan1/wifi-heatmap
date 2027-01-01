package dev.datapagan.heatmap.trial

import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.sqrt

private const val RESTART_AFTER_MS = 5_000L
private const val RESTART_DISPLACEMENT_M = 1.0
private const val MAX_OBSERVED_INTERVAL_MS = 500L
private const val QUATERNION_SIZE = 4
private const val ADMISSION_INTERVAL_MS = 350L
private const val MS_PER_SECOND = 1_000.0
private const val TO_DEGREES = 180.0 / Math.PI
private const val NS_PER_MS = 1_000_000.0
private const val MAX_ERROR_CLASSES_PER_STAGE = 8
private const val RECENT_RAW_STAMPS = 8
private const val MAX_ERROR_CLASS_LENGTH = 80

internal enum class GapDepth {
    FRESH,
    OLD,
    UNAVAILABLE,
    CONFIDENCE_MISSING,
    CONFIDENCE_TIMESTAMP_MISMATCH,
    CONFIDENCE_DIMENSIONS_MISMATCH,
    CONFIDENCE_BOTH_MISMATCH,
    RESOURCE_EXHAUSTED,
    ERROR,
}

internal enum class GapProbeStage {
    RAW_ACQUIRE,
    RAW_METADATA_OR_CLOSE,
    CONFIDENCE_ACQUIRE,
    CONFIDENCE_METADATA_OR_CLOSE,
    SMOOTHED_ACQUIRE,
    SMOOTHED_METADATA_OR_CLOSE,
}

internal enum class StampAdvance {
    NEITHER,
    RAW_ONLY,
    SMOOTHED_ONLY,
    BOTH,
}

internal data class GapImageStamp(val timestamp: Long, val width: Int, val height: Int)

/** Only numerical metadata; no pixels, exception messages or poses are retained here. */
internal class GapProbeDiagnostics {
    private var rawAcquired = 0L
    private var rawMetadata = 0L
    private var rawNew = 0L
    private var rawNonpositive = 0L
    private var rawNewest = 0L
    private var pairChecks = 0L
    private var mismatchConfidenceAtFrame = 0L
    private var mismatchRawAtFrame = 0L
    private var confidenceEarlier = 0L
    private var confidenceLater = 0L
    private var confidenceMatchesPriorRaw = 0L
    private var mismatchWithSmoothStamp = 0L
    private var confidenceMatchesSmooth = 0L
    private var smoothNewest = 0L
    private var rawImageNew = false
    private var smoothImageNew = false
    private val recentRaw = ArrayDeque<Long>()
    private var pendingMismatch: Long? = null
    private var deltaMin = Double.POSITIVE_INFINITY
    private var deltaMax = Double.NEGATIVE_INFINITY
    private var firstDimensionMismatch: String? = null
    private val failures = GapProbeStage.entries.associateWith { linkedMapOf<String, Long>() }

    fun beginSample() {
        pendingMismatch = null
        rawImageNew = false
        smoothImageNew = false
    }

    fun rawAcquired() {
        rawAcquired++
    }

    fun rawStamp(timestamp: Long) {
        rawMetadata++
        rawImageNew = timestamp > rawNewest
        if (timestamp > 0 && timestamp !in recentRaw) {
            if (recentRaw.size == RECENT_RAW_STAMPS) recentRaw.removeFirst()
            recentRaw.addLast(timestamp)
        }
        if (timestamp <= 0) rawNonpositive++
        else if (timestamp > rawNewest) {
            rawNewest = timestamp
            rawNew++
        }
    }

    fun pair(depth: GapImageStamp, confidence: GapImageStamp, frameTimestamp: Long): GapDepth {
        pairChecks++
        val timestampMismatch = depth.timestamp != confidence.timestamp
        val dimensionsMismatch =
            depth.width != confidence.width || depth.height != confidence.height
        if (timestampMismatch)
            recordTimestampMismatch(depth.timestamp, confidence.timestamp, frameTimestamp)
        if (dimensionsMismatch && firstDimensionMismatch == null) {
            firstDimensionMismatch =
                "${depth.width}x${depth.height} vs ${confidence.width}x${confidence.height}"
        }
        return when {
            timestampMismatch && dimensionsMismatch -> GapDepth.CONFIDENCE_BOTH_MISMATCH
            timestampMismatch -> GapDepth.CONFIDENCE_TIMESTAMP_MISMATCH
            dimensionsMismatch -> GapDepth.CONFIDENCE_DIMENSIONS_MISMATCH
            else -> GapDepth.FRESH
        }
    }

    private fun recordTimestampMismatch(raw: Long, confidence: Long, frame: Long) {
        pendingMismatch = confidence
        if (confidence < raw) confidenceEarlier++ else confidenceLater++
        if (confidence < raw && confidence in recentRaw) confidenceMatchesPriorRaw++
        if (confidence == frame) mismatchConfidenceAtFrame++
        if (raw == frame) mismatchRawAtFrame++
        val delta = (confidence.toDouble() - raw.toDouble()) / NS_PER_MS
        deltaMin = minOf(deltaMin, delta)
        deltaMax = maxOf(deltaMax, delta)
    }

    fun smoothedStamp(timestamp: Long) {
        smoothImageNew = timestamp > smoothNewest
        if (smoothImageNew) smoothNewest = timestamp
        pendingMismatch?.let { confidence ->
            mismatchWithSmoothStamp++
            if (confidence == timestamp) confidenceMatchesSmooth++
        }
        // Exactly one comparison per sampled callback, never a previous callback.
        pendingMismatch = null
    }

    fun finishSample(): StampAdvance {
        val advance =
            when {
                rawImageNew && smoothImageNew -> StampAdvance.BOTH
                rawImageNew -> StampAdvance.RAW_ONLY
                smoothImageNew -> StampAdvance.SMOOTHED_ONLY
                else -> StampAdvance.NEITHER
            }
        rawImageNew = false
        smoothImageNew = false
        return advance
    }

    fun failure(stage: GapProbeStage, error: Exception) {
        // Never log an exception message (may contain device/environment information).
        val counts = failures.getValue(stage)
        val name = error.javaClass.simpleName.take(MAX_ERROR_CLASS_LENGTH)
        val key = if (name in counts || counts.size < MAX_ERROR_CLASSES_PER_STAGE) name else "Other"
        counts[key] = (counts[key] ?: 0) + 1
    }

    fun report(out: StringBuilder) {
        out.appendLine(
            "Raw image acquisitions: $rawAcquired · metadata read: $rawMetadata · " +
                "new positive stamp: $rawNew · repeated/older: ${rawMetadata - rawNew - rawNonpositive} · " +
                "nonpositive: $rawNonpositive"
        )
        out.appendLine("Raw confidence metadata pairs checked: $pairChecks")
        if (deltaMin.isFinite())
            out.appendLine(
                "Confidence minus raw timestamp mismatch: %.3f to %.3f ms"
                    .format(Locale.ROOT, deltaMin, deltaMax)
            )
        if (deltaMin.isFinite())
            out.appendLine(
                "On timestamp mismatch: confidence equals camera frame $mismatchConfidenceAtFrame · " +
                    "raw equals camera frame $mismatchRawAtFrame"
            )
        if (deltaMin.isFinite()) {
            out.appendLine(
                "Confidence earlier: $confidenceEarlier · later: $confidenceLater · " +
                    "matches earlier observed raw stamp (last $RECENT_RAW_STAMPS distinct): $confidenceMatchesPriorRaw"
            )
            out.appendLine(
                "Confidence stamp matches same-callback smoothed: $confidenceMatchesSmooth " +
                    "of $mismatchWithSmoothStamp mismatches with smoothed metadata"
            )
        }
        firstDimensionMismatch?.let { out.appendLine("First raw vs confidence size mismatch: $it") }
        for ((stage, counts) in failures) if (counts.isNotEmpty())
            out.appendLine(
                "Probe ${stage.name}: " +
                    counts.entries.joinToString(" · ") { "${it.key}: ${it.value}" }
            )
    }
}

internal enum class DepthToggle {
    RESTORED,
    DISABLE_FAILED,
    RESTORE_FAILED,
    BOTH_FAILED,
}

/** Restore the original mode even if configuring the disabled mode throws. */
internal fun toggleDepth(disable: () -> Unit, restore: () -> Unit): DepthToggle {
    var disabled = false
    var restored = false
    try {
        try {
            disable()
            disabled = true
        } catch (_: Exception) {
            // The mode may have changed before the exception.
        }
    } finally {
        try {
            restore()
            restored = true
        } catch (_: Exception) {
            // Caller must end the experiment.
        }
    }
    return when {
        !restored && !disabled -> DepthToggle.BOTH_FAILED
        !restored -> DepthToggle.RESTORE_FAILED
        !disabled -> DepthToggle.DISABLE_FAILED
        else -> DepthToggle.RESTORED
    }
}

/** Camera pose used only for aggregate displacement/rotation; never written or exported. */
internal data class GapPose(val x: Double, val y: Double, val z: Double, val q: List<Double>) {
    fun horizontal(other: GapPose) = hypot(x - other.x, z - other.z)

    fun distance(other: GapPose): Double {
        val horizontal = horizontal(other)
        return hypot(horizontal, y - other.y)
    }

    fun rotation(other: GapPose): Double {
        val norm = sqrt(q.sumOf { it * it } * other.q.sumOf { it * it })
        val dot = q.zip(other.q).sumOf { (a, b) -> a * b }
        return if (norm > 0) 2 * acos(abs(dot / norm).coerceIn(0.0, 1.0)) * TO_DEGREES
        else Double.NaN
    }

    fun valid() =
        listOf(x, y, z).all { it.isFinite() } &&
            q.size == QUATERNION_SIZE &&
            q.all { it.isFinite() } &&
            q.sumOf { it * it } > 0
}

private data class GapSample(
    val time: Long,
    val pose: GapPose,
    val raw: GapDepth,
    val smooth: GapDepth,
    val advance: StampAdvance,
) {
    val jointMissing
        get() = raw == GapDepth.UNAVAILABLE && smooth == GapDepth.UNAVAILABLE

    val jointNoFresh
        get() = raw != GapDepth.FRESH && smooth != GapDepth.FRESH
}

/** Local source stamps and shared acquisition throttle, reset for each trial. */
internal class GapTimestamps {
    private var lastRaw = 0L
    private var lastSmooth = 0L
    var admittedAt: Long? = null

    /** Same shared 350 ms admission interval as the survey; misses retry on the next frame. */
    fun due(time: Long) = admittedAt?.let { time - it >= ADMISSION_INTERVAL_MS } ?: true

    fun fresh(raw: Boolean, timestamp: Long) = timestamp > if (raw) lastRaw else lastSmooth

    fun admit(raw: Boolean, timestamp: Long) {
        if (raw) lastRaw = timestamp else lastSmooth = timestamp
    }
}

/** One isolated diagnostic, driven only by fresh tracked GL callbacks. No images or survey data. */
internal class DepthGapRun(val restartEnabled: Boolean) {
    private val rawCounts = LongArray(GapDepth.entries.size)
    private val smoothCounts = LongArray(GapDepth.entries.size)
    private var previous: GapSample? = null
    private var firstMissing: GapSample? = null
    private var firstNoFresh: Long? = null
    private var noAdvanceStart: Long? = null
    private var longestNoFresh = 0L
    private var longestNoAdvance = 0L
    private val advances = LongArray(StampAdvance.entries.size)
    private var longestJointMissing = 0L
    private var rawWithoutFresh = 0L
    private var smoothWithoutFresh = 0L
    private var observed = 0L
    private var losses = 0
    private var trackingLost = false
    private var seenTracking = false
    private var initialUntracked = false
    private var lossesAfterMark = 0
    private var mark: GapSample? = null
    private var markedGapMs = 0L
    private var markedDisplacement = 0.0
    private var outcome = "Qualifying gap not observed"
    private var after: GapSample? = null
    private var restoredDepthAt: Long? = null
    private var bothAdvancedAt: Long? = null
    private var errors = 0
    val timestamps = GapTimestamps()
    val probes = GapProbeDiagnostics()
    private var lightSamples = 0L
    private var lightSum = 0.0

    fun light(intensity: Float) {
        if (intensity.isFinite() && intensity >= 0) {
            lightSamples++
            lightSum += intensity.toDouble()
        }
    }

    /** Do not extend continuous tracked spans through a pause or failed camera update. */
    fun interruption() {
        if (!seenTracking) initialUntracked = true
        else if (!trackingLost) {
            losses++
            if (mark != null) lossesAfterMark++
        }
        trackingLost = true
        previous = null
        firstMissing = null
        firstNoFresh = null
        noAdvanceStart = null
    }

    fun failure() {
        errors++
        interruption()
    }

    /** Returns true at most once, exclusively for an uninterrupted joint NotYetAvailable gap. */
    fun observe(time: Long, pose: GapPose, raw: GapDepth, smooth: GapDepth): Boolean {
        if (!pose.valid()) {
            interruption()
            return false
        }
        trackingLost = false
        seenTracking = true
        if (raw == GapDepth.FRESH || smooth == GapDepth.FRESH) timestamps.admittedAt = time
        val sample = GapSample(time, pose, raw, smooth, probes.finishSample())
        advances[sample.advance.ordinal]++
        record(sample)
        recordAfterMark(sample)
        return shouldRestart(sample)
    }

    private fun record(sample: GapSample) {
        rawCounts[sample.raw.ordinal]++
        smoothCounts[sample.smooth.ordinal]++
        previous?.let { last ->
            val interval = sample.time - last.time
            if (interval in 1..MAX_OBSERVED_INTERVAL_MS) {
                observed += interval
                if (last.raw != GapDepth.FRESH) rawWithoutFresh += interval
                if (last.smooth != GapDepth.FRESH) smoothWithoutFresh += interval
            } else {
                firstMissing = null
                firstNoFresh = null
                noAdvanceStart = null
            }
        }
        previous = sample
        if (sample.jointNoFresh) {
            val first = firstNoFresh ?: sample.time.also { firstNoFresh = it }
            longestNoFresh = maxOf(longestNoFresh, sample.time - first)
        } else firstNoFresh = null
        if (sample.advance == StampAdvance.NEITHER) {
            val first = noAdvanceStart ?: sample.time.also { noAdvanceStart = it }
            longestNoAdvance = maxOf(longestNoAdvance, sample.time - first)
        } else noAdvanceStart = null
    }

    private fun recordAfterMark(sample: GapSample) {
        val started = mark ?: return
        if (sample.time <= started.time) return
        if (sample.advance == StampAdvance.BOTH && bothAdvancedAt == null)
            bothAdvancedAt = sample.time
        if (after == null) after = sample
        if (
            restoredDepthAt == null &&
                sample.raw == GapDepth.FRESH &&
                sample.smooth == GapDepth.FRESH
        )
            restoredDepthAt = sample.time
    }

    private fun shouldRestart(sample: GapSample): Boolean {
        if (!sample.jointMissing) {
            firstMissing = null
            return false
        }
        val first = firstMissing ?: sample.also { firstMissing = it }
        longestJointMissing = maxOf(longestJointMissing, sample.time - first.time)
        val qualifies =
            sample.time - first.time >= RESTART_AFTER_MS &&
                first.pose.horizontal(sample.pose) >= RESTART_DISPLACEMENT_M
        val newlyMarked = mark == null && qualifies
        if (newlyMarked) {
            mark = sample
            markedGapMs = sample.time - first.time
            markedDisplacement = first.pose.horizontal(sample.pose)
            outcome = if (restartEnabled) "Requested" else "Not restarted (control)"
        }
        return newlyMarked && restartEnabled
    }

    fun restartResult(result: String) {
        check(restartEnabled && mark != null)
        outcome = result
    }

    fun report(header: String): String = buildString {
        appendLine(header)
        appendLine(if (restartEnabled) "Experimental restart" else "Control (never restarts)")
        appendLine(
            "Tracked sampled time: ${seconds(observed)}; " +
                "tracking interruptions: $losses; camera errors: $errors"
        )
        appendLine(
            "Initial untracked callbacks: " + if (initialUntracked) "Observed" else "Not observed"
        )
        if (!seenTracking) appendLine("No usable tracked callback observed")
        for ((label, counts) in listOf("Raw" to rawCounts, "Smoothed" to smoothCounts)) {
            appendLine(
                "$label: " +
                    GapDepth.entries.joinToString(" · ") { "${it.name}: ${counts[it.ordinal]}" }
            )
        }
        probes.report(this)
        appendLine(
            "Observed time without fresh raw: ${seconds(rawWithoutFresh)}; " +
                "smoothed: ${seconds(smoothWithoutFresh)}"
        )
        appendLine(
            "Longest joint no-fresh span: ${seconds(longestNoFresh)}; " +
                "joint unavailable: ${seconds(longestJointMissing)}"
        )
        appendLine(
            "Advancing image timestamps before confidence checks: " +
                StampAdvance.entries.joinToString(" · ") { "${it.name}: ${advances[it.ordinal]}" }
        )
        appendLine("Longest span with neither timestamp advancing: ${seconds(longestNoAdvance)}")
        appendLine(
            "ARCore relative light intensity mean: " +
                if (lightSamples == 0L) "Unavailable"
                else "%.3f".format(Locale.ROOT, lightSum / lightSamples)
        )
        appendLine("Restart: $outcome")
        reportMark(this)
        append(
            "Timing covers sampled tracked callbacks only. Pose change includes real movement; " +
                "anchor continuity not verified. No images or coordinates saved."
        )
    }

    private fun reportMark(out: StringBuilder): Unit =
        with(out) {
            val before = mark
            if (before != null) {
                val next = after
                appendLine(
                    "Qualifying joint gap marked: ${seconds(markedGapMs)}, " +
                        "%.3f m estimated displacement".format(Locale.ROOT, markedDisplacement)
                )
                appendLine("Tracking interruptions after mark: $lossesAfterMark")
                appendLine(
                    "Both sources fresh after mark: " +
                        (restoredDepthAt?.let { seconds(it - before.time) } ?: "Not observed")
                )
                appendLine(
                    "Both image stamps advanced after mark: " +
                        (bothAdvancedAt?.let { seconds(it - before.time) } ?: "Not observed")
                )
                if (next != null) {
                    appendLine(
                        "First subsequent tracked pose: ${seconds(next.time - before.time)}, " +
                            "%.3f m, %.2f degrees"
                                .format(
                                    Locale.ROOT,
                                    before.pose.distance(next.pose),
                                    before.pose.rotation(next.pose),
                                )
                    )
                } else appendLine("No subsequent tracked pose")
            }
        }
}

private fun seconds(ms: Long) = "%.3f s".format(Locale.ROOT, ms / MS_PER_SECOND)
