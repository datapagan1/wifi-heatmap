package dev.datapagan.heatmap.evidence

import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val BIN_SECONDS = 30
private const val MS_PER_SECOND = 1000L
private const val CM_PER_METRE = 100
private const val BIN_MS = BIN_SECONDS * MS_PER_SECOND
private const val BINS = 20 // Only diagnostic detail is bounded, never the walk or recording.
private const val GAP_HALF_SECOND = 500L
private const val GAP_ONE_SECOND = 1000L
private const val GAP_THREE_SECONDS = 3000L
private const val GAP_TEN_SECONDS = 10_000L
private val GAP_LIMITS_MS =
    longArrayOf(GAP_HALF_SECOND, GAP_ONE_SECOND, GAP_THREE_SECONDS, GAP_TEN_SECONDS)

/**
 * Fresh camera callbacks eligible for depth, not a sensor frame clock. No coordinates leave this
 * class. Initial/tail intervals are separate from accepted-to-accepted gaps. Tracking and
 * collection interruptions close a segment at its last eligible callback.
 */
internal class DepthAcquisitionStats {
    private val eligibleBins = LongArray(BINS + 1)
    private val acceptedBins = LongArray(BINS + 1)
    private val gaps = LongArray(GAP_LIMITS_MS.size + 1)
    private var start: Long? = null
    private var previous: Long? = null
    private var segmentStart = 0L
    private var lastAccepted: Long? = null
    private var previousX = 0f
    private var previousZ = 0f
    private var travel = 0.0
    private var travelKnown = true
    private var longest = 0L
    private var longestTravel: Double? = null
    private var initialMax = 0L
    private var tailMax = 0L
    private var emptySegments = 0L
    private var eligible = 0L
    private var accepted = 0L
    private var acceptedThisCallback = false
    private var longestAny = 0L
    private var longestAnyTravel: Double? = null

    @Synchronized
    fun observe(now: Long, x: Float, z: Float) {
        val prior = previous
        if (prior != null && now - prior !in 0..MAX_TRACKING_AGE_MS) gap()
        if (previous == null) {
            segmentStart = now
            travel = 0.0
            travelKnown = x.isFinite() && z.isFinite()
        } else if (travelKnown && x.isFinite() && z.isFinite()) {
            travel += hypot((x - previousX).toDouble(), (z - previousZ).toDouble())
        } else travelKnown = false
        if (start == null) start = now
        previous = now
        previousX = x
        previousZ = z
        acceptedThisCallback = false
        eligible++
        eligibleBins[bin(now)]++
    }

    @Synchronized
    fun accepted(now: Long) {
        // Only a frame observed on this eligible callback can be accepted.
        if (previous != now || acceptedThisCallback) return
        acceptedThisCallback = true
        val last = lastAccepted
        rememberInterval(now - (last ?: segmentStart))
        if (last == null) initialMax = maxOf(initialMax, now - segmentStart)
        else {
            val duration = now - last
            gaps[
                GAP_LIMITS_MS.indexOfFirst { duration <= it }
                    .let { if (it < 0) gaps.lastIndex else it }]++
            if (duration > longest) {
                longest = duration
                longestTravel = travel.takeIf { travelKnown }
            }
        }
        lastAccepted = now
        travel = 0.0
        travelKnown = previousX.isFinite() && previousZ.isFinite()
        accepted++
        acceptedBins[bin(now)]++
    }

    @Synchronized
    fun gap() {
        val end = previous ?: return
        val last = lastAccepted
        rememberInterval(end - (last ?: segmentStart))
        if (last == null) {
            emptySegments++
            initialMax = maxOf(initialMax, end - segmentStart)
        } else tailMax = maxOf(tailMax, end - last)
        previous = null
        lastAccepted = null
        travel = 0.0
        travelKnown = true
        previousX = 0f
        previousZ = 0f
    }

    private fun rememberInterval(duration: Long) {
        if (duration > longestAny) {
            longestAny = duration
            longestAnyTravel = travel.takeIf { travelKnown }
        }
    }

    private fun movement(value: Double?) =
        value
            ?.takeIf { it.isFinite() }
            ?.let { "${(it * CM_PER_METRE).roundToInt()} cm estimated horizontal travel" }
            ?: "travel n/a"

    private fun bin(now: Long) =
        ((now - (start ?: now)).coerceAtLeast(0) / BIN_MS).coerceAtMost(BINS.toLong()).toInt()

    @Synchronized
    fun report(): String {
        val end = previous
        val last = lastAccepted
        val initial = maxOf(initialMax, if (end != null && last == null) end - segmentStart else 0)
        val tail = maxOf(tailMax, if (end != null && last != null) end - last else 0)
        val noImages = emptySegments + if (end != null && last == null) 1 else 0
        val openDuration = end?.let { it - (last ?: segmentStart) } ?: 0L
        val allDuration = maxOf(longestAny, openDuration)
        val allTravel =
            if (openDuration > longestAny) travel.takeIf { travelKnown } else longestAnyTravel
        val bins =
            eligibleBins.indices
                .filter { eligibleBins[it] > 0 }
                .joinToString(" ") {
                    val label =
                        if (it == BINS) "${BINS * BIN_SECONDS}+s" else "${it * BIN_SECONDS}s"
                    "$label:${acceptedBins[it]}/${eligibleBins[it]}"
                }
        return "Eligible callbacks: $eligible · admitted: $accepted\n" +
            "Between admissions (≤0.5/1/3/10/>10 s): ${gaps.joinToString("/")}" +
            " · longest $longest ms (${movement(longestTravel)})\n" +
            "Initial/no-image max $initial ms · tail max $tail ms · no-image segments $noImages\n" +
            "Longest interval incl initial/tail $allDuration ms (${movement(allTravel)})\n" +
            "Admitted/eligible by elapsed 30 s bins: ${bins.ifEmpty { "none" }}"
    }
}
