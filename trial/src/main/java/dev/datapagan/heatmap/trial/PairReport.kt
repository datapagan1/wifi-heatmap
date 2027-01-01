package dev.datapagan.heatmap.trial

import android.util.Size
import kotlin.math.abs
import kotlin.math.hypot

// The parts of "Two lenses together" that need no camera. Times are nanoseconds, and only
// differences of them are ever written out.

private const val NANOS_PER_MS = 1e6
private const val NANOS_PER_SECOND = 1e9
private const val MM_PER_METRE = 1000.0
private const val LOW = 0.05
private const val HIGH = 0.95
private const val HALF = 0.5
private const val VGA_WIDTH = 640
private const val VGA_HEIGHT = 480

internal class Lens(val id: String, val view: Double?, val sizes: Set<Size>)

internal data class Choice(val first: String, val second: String, val size: Size)

/** What one capture result says about one lens. */
internal class Shot(
    val time: Long?,
    val values: Map<String, Double?>,
    val ois: Int?,
)

/** The two widest lenses with a picture size in common, the wider one first. */
internal fun choosePair(lenses: List<Lens>): Choice? {
    val wide = lenses.filter { it.view != null }.sortedByDescending { it.view }
    return wide.indices
        .asSequence()
        .flatMap { i -> wide.drop(i + 1).map { wide[i] to it } }
        .mapNotNull { (a, b) ->
            val common = a.sizes intersect b.sizes
            val vga = Size(VGA_WIDTH, VGA_HEIGHT)
            val size = if (vga in common) vga else common.minByOrNull { it.width * it.height }
            size?.let { Choice(a.id, b.id, it) }
        }
        .firstOrNull()
}

private fun gaps(times: List<Long>) = times.sorted().zipWithNext { a, b -> b - a }

/** Nearest rank. The list must not be empty. */
private fun <T : Comparable<T>> at(values: List<T>, part: Double) =
    values.sorted()[Math.round(part * (values.size - 1)).toInt()]

/** Second minus first of each pair: nearest in time, at most half a median frame gap apart. */
internal fun match(first: List<Long>, second: List<Long>): List<Long> {
    val gap = gaps(first) + gaps(second)
    if (gap.isEmpty()) return emptyList()
    val most = at(gap, HALF) / 2
    val a = first.sorted()
    val b = second.sorted()
    val found = mutableListOf<Long>()
    var i = 0
    var j = 0
    while (i < a.size && j < b.size) {
        val d = b[j] - a[i]
        when {
            j + 1 < b.size && abs(b[j + 1] - a[i]) < abs(d) -> j++
            i + 1 < a.size && abs(b[j] - a[i + 1]) < abs(d) -> i++
            abs(d) <= most -> {
                found += d
                i++
                j++
            }
            d < 0 -> j++
            else -> i++
        }
    }
    return found
}

private fun ms(nanos: Long) = "%.3f".format(nanos / NANOS_PER_MS)

internal fun matchText(first: List<Long>, second: List<Long>): List<String> {
    val found = match(first, second)
    val counts =
        "Pairs: ${found.size}. Without partner: ${first.size - found.size} of the first lens, " +
            "${second.size - found.size} of the second"
    if (found.isEmpty()) return listOf(counts)
    val jump = found.zipWithNext { a, b -> abs(b - a) }.maxOrNull() ?: 0L
    val middle = at(found, HALF)
    val off = found.map { abs(it - middle) }
    return listOf(
        counts,
        "Time, second minus first: median ${ms(middle)} ms, " +
            "5 to 95% ${ms(at(found, LOW))} to ${ms(at(found, HIGH))} ms, " +
            "largest either way ${ms(found.maxOf(::abs))} ms, " +
            "largest jump between pairs ${ms(jump)} ms",
        "Distance from that median: median ${ms(at(off, HALF))} ms, " +
            "95th percentile ${ms(at(off, HIGH))} ms",
    )
}

private fun spread(name: String, values: List<Double>) =
    if (values.isEmpty()) "  $name: missing"
    else
        "  $name: median %.3f, range %.3f to %.3f"
            .format(at(values, HALF), values.min(), values.max())

internal fun lensText(id: String, images: List<Long>, shots: List<Shot>): List<String> {
    val gap = gaps(images)
    val rate =
        if (gap.isEmpty() || gap.sum() == 0L) "unknown"
        else "%.1f".format(gap.size * NANOS_PER_SECOND / gap.sum())
    val gapText =
        if (gap.isEmpty()) "unknown"
        else "median ${ms(at(gap, HALF))} ms, largest ${ms(gap.max())} ms"
    val times = shots.mapNotNull { it.time }.toSet()
    val names = shots.flatMap { it.values.keys }.distinct()
    val modes = shots.groupingBy { it.ois?.let { mode -> if (mode == 0) "off" else "on" } }
    return listOf(
        "Lens $id: ${images.size} pictures, $rate per second, frame gap $gapText",
        "  Capture results: ${shots.size}. Picture times with a result of exactly that time: " +
            "${images.count { it in times }} of ${images.size}",
        "  Stabiliser mode reported: " +
            modes.eachCount().entries.joinToString { "${it.key ?: "missing"} ${it.value} times" },
    ) + names.map { name -> spread(name, shots.mapNotNull { it.values[name] }) }
}

/**
 * [fastest] is the highest turning rate overall, [axes] that of x, y and z, in radians a second.
 */
internal fun gyroText(
    times: List<Long>,
    fastest: Double,
    axes: DoubleArray,
    shared: Boolean,
): List<String> {
    val gap = gaps(times)
    val measured =
        if (gap.isEmpty() || gap.sum() == 0L) "Gyroscope: ${times.size} samples"
        else
            "Gyroscope: ${times.size} samples, %.1f per second, largest gap %s ms, "
                .format(gap.size * NANOS_PER_SECOND / gap.sum(), ms(gap.max())) +
                "fastest turn %.1f degrees per second".format(Math.toDegrees(fastest)) +
                axes
                    .map { "%.1f".format(Math.toDegrees(it)) }
                    .joinToString(prefix = " (x, y, z: ", postfix = ")")
    val clock =
        if (shared) "Gyroscope and camera share a clock (camera time source is realtime)"
        else "Gyroscope and camera are not known to share a clock"
    return listOf(measured, clock)
}

/** Distance between two lens positions, which Android gives in metres. */
internal fun distanceMm(a: FloatArray?, b: FloatArray?): Double? {
    if (a == null || b == null || a.size != b.size) return null
    return a.indices.fold(0.0) { sum, i -> hypot(sum, (b[i] - a[i]).toDouble()) } * MM_PER_METRE
}
