package dev.datapagan.heatmap

import java.util.Locale

private const val NANOS_PER_MS = 1_000_000.0
private const val SLOW_NS = 50_000_000L
private val MODE_NAMES =
    listOf("Configured depth", "Dots enabled", "Field enabled", "Recording", "Survey collecting")

internal const val TIMING_DEPTH = 1
internal const val TIMING_DOTS = 2
internal const val TIMING_FIELD = 4
internal const val TIMING_RECORDING = 8
internal const val TIMING_COLLECTING = 16

private class FrameDurations {
    private var count = 0L
    private var total = 0L
    private var max = 0L
    private var slow = 0L

    fun add(ns: Long) {
        if (ns < 0L) return
        count++
        total += ns
        max = maxOf(max, ns)
        if (ns > SLOW_NS) slow++
    }

    fun summary(): String =
        if (count == 0L) "unavailable"
        else
            String.format(
                Locale.ROOT,
                "%d samples · mean %.1f ms · max %.1f ms · >50 ms: %d",
                count,
                total / NANOS_PER_MS / count,
                max / NANOS_PER_MS,
                slow,
            )
}

/**
 * In-memory diagnostics for this walk only. No raw frame times, poses, images or identity. GL
 * records once per callback; the UI snapshots only when requested. Wall-clock elapsed durations
 * include scheduling and driver waits, and do not measure VIO or GPU execution time.
 */
internal class WalkTiming {
    private val total = FrameDurations()
    private val update = FrameDurations()
    private val app = FrameDurations()
    private val cadence = FrameDurations()
    private val modeCounts = LongArray(MODE_NAMES.size)
    private var callbacks = 0L
    private var fresh = 0L
    private var repeated = 0L
    private var zero = 0L
    private var failed = 0L
    private var priorTimestamp = 0L
    private var priorArrival = 0L

    /** Do not count intentional background/lifecycle gaps as frame cadence. */
    @Synchronized
    fun resume() {
        priorTimestamp = 0L
        priorArrival = 0L
    }

    /** -1 means no successful ARCore update, not a zero-timestamp camera frame. */
    @Synchronized
    @Suppress("LongParameterList") // Independent measured clock boundaries and per-frame flags.
    fun record(
        totalNs: Long,
        updateNs: Long,
        appNs: Long,
        timestamp: Long,
        arrivalNs: Long,
        flags: Int,
        error: Boolean,
    ) {
        callbacks++
        total.add(totalNs)
        update.add(updateNs)
        app.add(appNs)
        if (error) failed++
        when {
            timestamp == 0L -> zero++
            timestamp > 0L && timestamp > priorTimestamp -> {
                fresh++
                if (priorTimestamp > 0L) cadence.add(arrivalNs - priorArrival)
                priorTimestamp = timestamp
                priorArrival = arrivalNs
            }
            timestamp > 0L -> repeated++
        }
        for (i in modeCounts.indices) if (flags and (1 shl i) != 0) modeCounts[i]++
    }

    @Synchronized
    fun summary() = buildString {
        appendLine("GL callbacks: $callbacks · camera frames: $fresh new, $repeated repeated/older")
        appendLine("Zero timestamp: $zero · callback errors: $failed")
        appendLine("Total callback: ${total.summary()}")
        appendLine("Session.update: ${update.summary()}")
        appendLine("App after update: ${app.summary()}")
        appendLine("New camera frame interval: ${cadence.summary()}")
        appendLine("Planes: horizontal + vertical when active")
        append(
            MODE_NAMES.mapIndexed { i, name -> "$name: ${modeCounts[i]}/$callbacks" }
                .joinToString(" · ")
        )
    }
}
