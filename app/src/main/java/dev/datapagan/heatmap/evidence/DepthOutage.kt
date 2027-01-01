package dev.datapagan.heatmap.evidence

import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS
import java.util.EnumSet

internal enum class DepthBreak {
    START,
    RESUME,
    TRACKING,
    COLLECTION,
    CAMERA,
    ERROR,
    SILENCE,
}

internal enum class DepthResult {
    ADMITTED,
    UNAVAILABLE,
    CONFIDENCE,
    STALE,
    EXHAUSTED,
    ERROR,
    DECLINED,
    BUSY,
    INTERVAL,
}

/** Only consecutive eligible callbacks without either wall admission. No image or pose retained. */
internal class DepthOutage {
    private class Span(val start: Long, val after: String) {
        var duration = 0L
        var paired = 0L
        var end = "ongoing"
        val raw = LongArray(DepthResult.entries.size)
        val smooth = LongArray(raw.size)
        val cloud = LongArray(raw.size)

        private fun counts(values: LongArray) =
            DepthResult.entries
                .filter { values[it.ordinal] > 0 }
                .joinToString { "$it ${values[it.ordinal]}" }
                .ifEmpty { "none" }

        override fun toString() =
            "Longest simultaneous wall miss: $duration ms after $after · $end · both unavailable $paired" +
                "\nRaw: ${counts(raw)}\nSmoothed: ${counts(smooth)}\nCloud on same callbacks: ${counts(cloud)}"
    }

    private val breaks = EnumSet.of(DepthBreak.START)
    private var last: Long? = null
    private var active: Span? = null
    private var longest: Span? = null

    @Synchronized
    fun gap(reason: DepthBreak) {
        active?.end = "interrupted by $reason"
        active = null
        last = null
        breaks.add(reason)
    }

    @Synchronized
    fun observe(now: Long, raw: DepthResult, smooth: DepthResult) {
        last?.let { if (now - it !in 0..MAX_TRACKING_AGE_MS) gap(DepthBreak.SILENCE) }
        last = now
        if (raw == DepthResult.ADMITTED || smooth == DepthResult.ADMITTED) {
            active?.let { it.end = "recovered in ${now - it.start} ms ($raw/$smooth)" }
            active = null
            breaks.clear()
            return
        }
        val span =
            active
                ?: Span(now, if (breaks.isEmpty()) "admission" else breaks.joinToString()).also {
                    active = it
                    breaks.clear()
                }
        span.duration = now - span.start
        span.raw[raw.ordinal]++
        span.smooth[smooth.ordinal]++
        if (raw == DepthResult.UNAVAILABLE && smooth == DepthResult.UNAVAILABLE) span.paired++
        if (span.duration > (longest?.duration ?: -1L)) longest = span
    }

    @Synchronized
    fun cloud(now: Long, result: DepthResult) {
        if (last == now) active?.cloud?.let { it[result.ordinal]++ }
    }

    val report: String
        @Synchronized get() = longest?.toString().orEmpty()
}
