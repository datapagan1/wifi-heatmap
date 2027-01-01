@file:Suppress(
    "TooGenericExceptionCaught"
) // Trial must classify unexpected API/close errors, without messages.

package dev.datapagan.heatmap.trial

import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException

private fun Image.gapStamp() = GapImageStamp(timestamp, width, height)

private fun DepthGapRun.failedProbe(
    stage: GapProbeStage,
    error: Exception,
    unavailable: GapDepth? = null,
): GapDepth {
    probes.failure(stage, error)
    return when {
        unavailable != null && error is NotYetAvailableException -> unavailable
        unavailable != null && error is ResourceExhaustedException -> GapDepth.RESOURCE_EXHAUSTED
        else -> GapDepth.ERROR
    }
}

private fun rawConfidence(frame: Frame, depth: GapImageStamp, run: DepthGapRun): GapDepth {
    val confidence =
        try {
            frame.acquireRawDepthConfidenceImage()
        } catch (error: Exception) {
            return run.failedProbe(
                GapProbeStage.CONFIDENCE_ACQUIRE,
                error,
                GapDepth.CONFIDENCE_MISSING,
            )
        }
    return try {
        confidence.use { run.probes.pair(depth, it.gapStamp(), frame.timestamp) }
    } catch (error: Exception) {
        run.failedProbe(GapProbeStage.CONFIDENCE_METADATA_OR_CLOSE, error)
    }
}

private fun inspectDepth(
    frame: Frame,
    image: Image,
    run: DepthGapRun,
    raw: Boolean,
): Pair<Long, GapDepth> {
    val timestamp = image.timestamp
    if (raw) run.probes.rawStamp(timestamp) else run.probes.smoothedStamp(timestamp)
    val outcome =
        when {
            !run.timestamps.fresh(raw, timestamp) -> GapDepth.OLD
            raw -> rawConfidence(frame, image.gapStamp(), run)
            else -> GapDepth.FRESH
        }
    return timestamp to outcome
}

// Both acquired images close before any configuration change.
internal fun probeDepth(frame: Frame, run: DepthGapRun, raw: Boolean): GapDepth {
    val depth =
        try {
            if (raw) frame.acquireRawDepthImage16Bits() else frame.acquireDepthImage16Bits()
        } catch (error: Exception) {
            return run.failedProbe(
                if (raw) GapProbeStage.RAW_ACQUIRE else GapProbeStage.SMOOTHED_ACQUIRE,
                error,
                GapDepth.UNAVAILABLE,
            )
        }
    if (raw) run.probes.rawAcquired()
    return try {
        val (timestamp, outcome) = depth.use { inspectDepth(frame, it, run, raw) }
        if (outcome == GapDepth.FRESH) run.timestamps.admit(raw, timestamp)
        outcome
    } catch (error: Exception) {
        run.failedProbe(
            if (raw) GapProbeStage.RAW_METADATA_OR_CLOSE
            else GapProbeStage.SMOOTHED_METADATA_OR_CLOSE,
            error,
        )
    }
}
