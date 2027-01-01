package dev.datapagan.heatmap.evidence

import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val BIN_SECONDS = 30
private const val BIN_METRES = 5
private const val MS_PER_SECOND = 1000L
private const val CM_PER_METRE = 100
private const val BIN_MS = BIN_SECONDS * MS_PER_SECOND
private const val BINS = 20 // Only diagnostic detail is bounded, never the walk or recording.
private const val GAP_HALF_SECOND = 500L
private const val GAP_ONE_SECOND = 1000L
private const val GAP_THREE_SECONDS = 3000L
private const val GAP_TEN_SECONDS = 10_000L
private const val TRAVEL_STEP_M = .05
private const val MOVING_M = .2
private const val TURNING_DEGREES = 20f
private const val HALF_TURN = 180f
private const val FULL_TURN = 360f
private val GAP_LIMITS_MS =
    longArrayOf(GAP_HALF_SECOND, GAP_ONE_SECOND, GAP_THREE_SECONDS, GAP_TEN_SECONDS)

/**
 * Fresh camera callbacks eligible for depth, not a sensor frame clock. No coordinates leave this
 * class. Initial/tail intervals are separate from accepted-to-accepted gaps. Tracking and
 * collection interruptions close a segment at its last eligible callback.
 */
internal class DepthAcquisitionStats {
    private val elapsed = Array(BINS + 1) { DepthBin() }
    private val distance = Array(BINS + 1) { DepthBin() }
    private val unknown = DepthBin()
    private var timeBin = elapsed.first()
    private var pathBin = unknown
    private var pathX = Float.NaN
    private var pathZ = Float.NaN
    private var metres = 0.0
    private val gaps = LongArray(GAP_LIMITS_MS.size + 1)
    private var start: Long? = null
    private var previous: Long? = null
    private var segmentStart = 0L
    private var lastAccepted: Long? = null
    private var previousX = 0f
    private var previousZ = 0f
    private var countedX = 0f
    private var countedZ = 0f
    private val motion = DepthMotionTime()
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
    fun observe(now: Long, x: Float, z: Float, yaw: Float = Float.NaN) {
        val prior = previous
        if (prior != null && now - prior !in 0..MAX_TRACKING_AGE_MS) gap()
        val priorEligible = previous
        if (priorEligible == null) {
            motion.begin(now, x, z, yaw)
            countedX = x
            countedZ = z
            segmentStart = now
            travel = 0.0
            travelKnown = x.isFinite() && z.isFinite()
        } else if (travelKnown && x.isFinite() && z.isFinite()) {
            val step = hypot((x - countedX).toDouble(), (z - countedZ).toDouble())
            if (step >= TRAVEL_STEP_M) {
                travel += step
                countedX = x
                countedZ = z
            }
        } else travelKnown = false
        if (priorEligible != null) {
            val since = lastAccepted ?: segmentStart
            val without = (now - since - GAP_ONE_SECOND).coerceIn(0, now - priorEligible)
            motion.observe(now, x, z, yaw, without)
        }
        if (start == null) start = now
        previous = now
        previousX = x
        previousZ = z
        acceptedThisCallback = false
        eligible++
        timeBin = elapsed[elapsedBin(now - (start ?: now))]
        pathBin = path(x, z)
        timeBin.eligible++
        pathBin.eligible++
    }

    // Independent of admissions so both wall sources use the same path. Never join across gaps.
    private fun path(x: Float, z: Float): DepthBin {
        val step = hypot(x.toDouble() - pathX, z.toDouble() - pathZ)
        if (!step.isFinite() || step >= TRAVEL_STEP_M) {
            if (step.isFinite()) metres += step
            pathX = x
            pathZ = z
        }
        if (!x.isFinite() || !z.isFinite()) return unknown
        return distance[(metres / BIN_METRES).toInt().coerceAtMost(BINS)]
    }

    @Synchronized
    fun attempt() {
        timeBin.attempts++
        pathBin.attempts++
    }

    /** Capture both bins on the camera thread before handing a frame to the worker. */
    val bins: Pair<DepthBin, DepthBin>
        @Synchronized get() = timeBin to pathBin

    @Synchronized
    fun integrated(bins: Pair<DepthBin, DepthBin>, newCells: Int, contributed: Boolean) {
        if (contributed) {
            bins.first.contributing++
            bins.second.contributing++
        }
        bins.first.added += newCells
        bins.second.added += newCells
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
        countedX = previousX
        countedZ = previousZ
        travelKnown = previousX.isFinite() && previousZ.isFinite()
        accepted++
        timeBin.admitted++
        pathBin.admitted++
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
        motion.end()
        pathX = Float.NaN
        pathZ = Float.NaN
        previous = null
        lastAccepted = null
        travel = 0.0
        travelKnown = true
        previousX = 0f
        previousZ = 0f
    }

    /** Age at the latest eligible callback, null outside a contiguous eligible segment. */
    @Synchronized fun ageMs(): Long? = previous?.let { it - (lastAccepted ?: segmentStart) }

    private fun rememberInterval(duration: Long) {
        if (duration > longestAny) {
            longestAny = duration
            longestAnyTravel = travel.takeIf { travelKnown }
        }
    }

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
        return "Eligible callbacks: $eligible · admitted: $accepted\n" +
            "Between admissions (≤0.5/1/3/10/>10 s): ${gaps.joinToString("/")}" +
            " · longest $longest ms (${movement(longestTravel)})\n" +
            "Initial/no-image max $initial ms · tail max $tail ms · no-image segments $noImages\n" +
            "Longest interval incl initial/tail $allDuration ms (${movement(allTravel)})\n" +
            motion.report()
    }

    @Synchronized
    fun binsReport(wall: Boolean = true): String =
        "Admitted/eligible/attempts" +
            (if (wall) "/contributing images/new cells (hit or free, includes discarded floors)"
            else "") +
            "\n" +
            "Elapsed (30 s): ${formatBins(elapsed, BIN_SECONDS, "s", wall)}\n" +
            "Estimated path (5 m): ${formatBins(distance, BIN_METRES, "m", wall)}" +
            (if (unknown.eligible > 0) " unknown:${unknown.text(wall)}" else "")
}

/**
 * Approximate motion over observed ~1 s windows; partial windows are unknown rather than
 * extrapolated. Time is split at exactly one second after the last admission (or segment start).
 */
private class DepthMotionTime {
    private enum class Motion {
        STILL,
        TURNING,
        MOVING,
        UNKNOWN,
    }

    private val withDepth = LongArray(Motion.entries.size)
    private val withoutDepth = LongArray(Motion.entries.size)
    private var start = 0L
    private var startX = 0f
    private var startZ = 0f
    private var startYaw = Float.NaN
    private var validPosition = false
    private var validYaw = false
    private var available = 0L
    private var unavailable = 0L
    private var previous = 0L

    fun begin(now: Long, x: Float, z: Float, yaw: Float) {
        start = now
        previous = now
        startX = x
        startZ = z
        startYaw = yaw
        validPosition = x.isFinite() && z.isFinite()
        validYaw = yaw.isFinite()
    }

    fun observe(now: Long, x: Float, z: Float, yaw: Float, without: Long) {
        validPosition = validPosition && x.isFinite() && z.isFinite()
        validYaw = validYaw && yaw.isFinite()
        unavailable += without
        available += now - previous - without
        previous = now
        if (now - start >= GAP_ONE_SECOND) {
            val distance = hypot((x - startX).toDouble(), (z - startZ).toDouble())
            val turn = abs((yaw - startYaw + HALF_TURN + FULL_TURN) % FULL_TURN - HALF_TURN)
            val index =
                when {
                    !validPosition || !distance.isFinite() -> Motion.UNKNOWN
                    distance >= MOVING_M -> Motion.MOVING
                    !validYaw || !turn.isFinite() -> Motion.UNKNOWN
                    turn >= TURNING_DEGREES -> Motion.TURNING
                    else -> Motion.STILL
                }
            finish(index.ordinal)
            begin(now, x, z, yaw)
        }
    }

    private fun finish(index: Int) {
        withDepth[index] += available
        withoutDepth[index] += unavailable
        available = 0
        unavailable = 0
    }

    fun end() = finish(withDepth.lastIndex)

    private fun totals(values: LongArray, partial: Long) = values.mapIndexed { i, value ->
        if (i == values.lastIndex) value + partial else value
    }

    fun report(): String {
        val with = totals(withDepth, available)
        val without = totals(withoutDepth, unavailable)
        return "Observed time beyond 1 s without admission: ${without.sum()} ms\n" +
            "Motion estimates (still/turning/moving/unknown, ms): " +
            "within 1 s ${with.joinToString("/")}; beyond 1 s ${without.joinToString("/")}"
    }
}

internal class DepthBin {
    var eligible = 0L
    var attempts = 0L
    var admitted = 0L
    var contributing = 0L
    var added = 0L

    fun text(wall: Boolean) =
        "$admitted/$eligible/$attempts" + if (wall) "/$contributing/$added" else ""
}

private fun formatBins(bins: Array<DepthBin>, width: Int, unit: String, wall: Boolean) =
    bins.indices
        .filter { bins[it].eligible > 0 }
        .joinToString(" ") {
            val suffix = if (it == bins.lastIndex) "+" else ""
            "${it * width}$suffix$unit:${bins[it].text(wall)}"
        }
        .ifEmpty { "none" }

private fun movement(value: Double?) =
    value
        ?.takeIf { it.isFinite() }
        ?.let { "${(it * CM_PER_METRE).roundToInt()} cm estimated horizontal travel" }
        ?: "travel n/a"

private fun elapsedBin(ms: Long) = (ms / BIN_MS).coerceIn(0, BINS.toLong()).toInt()
