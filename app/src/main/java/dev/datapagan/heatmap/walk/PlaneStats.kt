package dev.datapagan.heatmap.walk

import dev.datapagan.heatmap.Wall
import java.util.Locale

private const val WINDOW_MS = 30_000L
private const val WINDOWS = 20

/** Last snapshot per window plus an empty count. No planes, positions or identities retained. */
internal class PlaneStats {
    private class Window {
        var samples = 0L
        var empty = 0L
        var current = 0
        var retained = 0
        var metres = 0.0

        override fun toString(): String {
            val preview = "$retained/" + String.format(Locale.ROOT, "%.1f", metres)
            val live = if (current == 0) "0/0" else preview
            return "$live→$preview ($empty/$samples)"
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
    }

    val report: String
        @Synchronized
        get() {
            if (start == null) return ""
            val rows =
                bins.indices
                    .filter { bins[it].samples > 0 }
                    .joinToString(" ") {
                        val label = if (it == WINDOWS) "$WINDOWS+" else it.toString()
                        "$label:${bins[it]}"
                    }
            return "\nVertical observations: $tracked tracked independently ($short below height), $subsumed subsumed" +
                "\n30 s bins from 0: current count/m → preview count/m (empty/samples)\n$rows"
        }
}
