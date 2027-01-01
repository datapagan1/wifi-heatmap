package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.Wall
import java.util.Locale

private const val WINDOW_SECONDS = 30L
private const val WINDOW_MS = WINDOW_SECONDS * 1000
private const val WINDOWS = 20

private fun Double.display() = String.format(Locale.ROOT, "%.1f", this)

/**
 * Last snapshot and current length range per window. No planes, positions or identities retained.
 */
internal class PlaneStats {
    private class Window {
        var samples = 0L
        var empty = 0L
        var current = 0
        var retained = 0
        var metres = 0.0

        var minimum = Double.POSITIVE_INFINITY
        var peak = 0.0
        val currentMetres
            get() = if (current == 0) 0.0 else metres

        override fun toString(): String {
            return "current low ${minimum.display()} m, peak ${peak.display()} m, empty $empty of $samples" +
                "\nLast wall count $current (${currentMetres.display()} m), preview $retained (${metres.display()} m)"
        }
    }

    private val bins = Array(WINDOWS + 1) { Window() }
    private var start: Long? = null
    private var tracked = 0L
    private var subsumed = 0L
    private var short = 0L

    @Synchronized
    fun observe(now: Long, vertical: Int, merged: Int, belowHeight: Int, preview: List<Wall>) {
        if (start == null) start = now
        tracked += vertical
        subsumed += merged
        short += belowHeight
        val index = ((now - (start ?: now)) / WINDOW_MS).coerceIn(0, WINDOWS.toLong()).toInt()
        val bin = bins[index]
        bin.samples++
        // Walk updates the preview only if at least one plane passed the height gate.
        bin.current = if (vertical > belowHeight) preview.size else 0
        if (bin.current == 0) bin.empty++
        bin.retained = preview.size
        bin.metres = preview.sumOf { (it.b - it.a).length().toDouble() }
        bin.minimum = minOf(bin.minimum, bin.currentMetres)
        bin.peak = maxOf(bin.peak, bin.currentMetres)
    }

    val report: String
        @Synchronized
        get() {
            if (start == null) return ""
            val samples = bins.sumOf { it.samples }.toDouble()
            val rows =
                bins.indices
                    .filter { bins[it].samples > 0 }
                    .joinToString("\n") {
                        val seconds = it * WINDOW_SECONDS
                        val label = if (it == WINDOWS) "$seconds+ s" else "$seconds s"
                        "$label: ${bins[it]}"
                    }
            return "\nVertical planes per sample: ${(tracked / samples).display()} tracked independently " +
                "(${(short / samples).display()} below height), ${(subsumed / samples).display()} subsumed" +
                "\n$WINDOW_SECONDS s windows\n$rows"
        }
}
