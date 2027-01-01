package dev.datapagan.heatmap.evidence

import kotlin.math.max
import kotlin.math.roundToInt

private const val FLOOR_POLL_WINDOW_SECONDS = 30L
private const val FLOOR_POLL_WINDOW_MS = FLOOR_POLL_WINDOW_SECONDS * 1000
private const val FLOOR_POLL_WINDOWS = 20
private const val CACHED_AGE_MS = 1000L
private const val CENTIMETRES_PER_METRE = 100

/**
 * Diagnostic only. ARCore plane polls are snapshots, not independent floor observations. Count
 * admission against the exact cached poll in use without changing its lifetime or the worker's
 * height vote. No world position, plane identity or absolute floor height is reported.
 */
internal class FloorObservationStats {
    private class Window {
        var polls = 0L
        var plausible = 0L
        var admitted = 0L
        var aged = 0L
    }

    private val bins = Array(FLOOR_POLL_WINDOWS + 1) { Window() }
    private var start: Long? = null
    private var polls = 0L
    private var plausible = 0L
    private var lastPlausibleAt: Long? = null
    private var lastPlausibleValue: Float? = null
    private var lastPollPlausible = false
    private var generation = 0L
    private var lastAdmittedGeneration = -1L
    private var batches = 0L
    private var noReference = 0L
    private var reusedPoll = 0L
    private var cachedAfterEmptyPoll = 0L
    private var aged = 0L
    private var maxAgeMs = 0L
    private var maxRise = 0f
    private var maxDrop = 0f

    private fun window(now: Long): Window {
        val first = start ?: now.also { start = it }
        val index = ((now - first) / FLOOR_POLL_WINDOW_MS).coerceIn(0, FLOOR_POLL_WINDOWS.toLong())
        return bins[index.toInt()]
    }

    @Synchronized
    fun poll(now: Long, candidate: Float?) {
        val bin = window(now)
        polls++
        bin.polls++
        lastPollPlausible = candidate?.isFinite() == true
        if (!lastPollPlausible) return
        val y = requireNotNull(candidate)
        plausible++
        bin.plausible++
        generation++
        lastPlausibleValue?.let {
            maxRise = max(maxRise, y - it)
            maxDrop = max(maxDrop, it - y)
        }
        lastPlausibleValue = y
        lastPlausibleAt = now
    }

    @Synchronized
    fun admitted(now: Long) {
        val bin = window(now)
        batches++
        bin.admitted++
        val at = lastPlausibleAt
        if (at == null) {
            noReference++
            return
        }
        val age = (now - at).coerceAtLeast(0)
        if (generation == lastAdmittedGeneration) reusedPoll++
        lastAdmittedGeneration = generation
        if (!lastPollPlausible) cachedAfterEmptyPoll++
        if (age >= CACHED_AGE_MS) {
            aged++
            bin.aged++
        }
        maxAgeMs = max(maxAgeMs, age)
    }

    val report: String
        @Synchronized
        get() {
            if (start == null) return ""
            val windows =
                bins.indices
                    .filter { bins[it].polls > 0 || bins[it].admitted > 0 }
                    .joinToString(" ") { i ->
                        val b = bins[i]
                        val seconds = i * FLOOR_POLL_WINDOW_SECONDS
                        val label = if (i == FLOOR_POLL_WINDOWS) "$seconds+" else "$seconds"
                        "$label:${b.plausible}/${b.polls},${b.aged}/${b.admitted}"
                    }
            return "Floor candidate polls: $plausible/$polls plausible (tracked plane snapshots)\n" +
                "Accepted depth batches: $batches · no cached reference: $noReference · " +
                "reused same poll: $reusedPoll · latest poll had no plausible floor: $cachedAfterEmptyPoll\n" +
                "Cached candidate aged ≥1 s: $aged · oldest at admission: $maxAgeMs ms · " +
                "largest poll rise/drop: ${(maxRise * CENTIMETRES_PER_METRE).roundToInt()}/" +
                "${(maxDrop * CENTIMETRES_PER_METRE).roundToInt()} cm\n" +
                "Floor windows (seconds since first poll/admission, plausible/polls, aged/admitted): $windows"
        }
}
