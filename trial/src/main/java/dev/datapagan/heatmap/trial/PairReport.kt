package dev.datapagan.heatmap.trial

import android.hardware.camera2.CameraMetadata
import android.util.Size
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
private const val AXES = 3
private const val WAIT_MILLIS = 5000L
internal const val EXPOSURE = "Exposure ms"

/**
 * A camera or session that is waited for. One that arrives after a failure, a stop or a timeout is
 * closed at once.
 */
internal class Awaited<T : AutoCloseable> {
    private val future = CompletableFuture<T>()

    fun arrive(value: T) {
        if (!future.complete(value)) value.close()
    }

    fun fail(why: Throwable) {
        future.completeExceptionally(why)
    }

    fun await(doing: String, millis: Long = WAIT_MILLIS): T =
        try {
            future.get(millis, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            fail(IllegalStateException("Timed out while $doing", e))
            // Fails now, unless the value arrived in this very moment.
            future.get()
        }

    fun close() {
        fail(IllegalStateException("Closed"))
        if (!future.isCompletedExceptionally) future.join().close()
    }
}

/** What the gyroscope said. Rates are radians a second. */
internal class Turns {
    var kind = "none"
    val times = mutableListOf<Long>()
    var fastest = 0.0
    val axes = DoubleArray(AXES)
    var drift: List<Float>? = null

    fun add(time: Long, values: FloatArray) {
        times += time
        val (x, y, z) = values
        for (i in axes.indices) axes[i] = maxOf(axes[i], abs(values[i]).toDouble())
        fastest = maxOf(fastest, hypot(hypot(x, y), z).toDouble())
        // Only the uncalibrated sensor also reports the drift it has estimated.
        if (kind == "uncalibrated") drift = values.drop(AXES).take(AXES)
    }
}

internal class Lens(val id: String, val view: Double?, val sizes: Set<Size>)

internal data class Choice(val first: String, val second: String, val size: Size)

/** What one capture result says about one lens. */
internal class Shot(
    val time: Long?,
    val values: Map<String, Double?>,
    val ois: Int?,
) {
    /** The middle of the exposure. */
    val middle: Long?
        get() {
            val exposure = values[EXPOSURE]
            return if (time == null || exposure == null) null
            else time + (exposure * NANOS_PER_MS * HALF).toLong()
        }
}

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

private fun ms(nanos: Long) = "%.3f".format(nanos / NANOS_PER_MS)

private fun differenceText(name: String, found: List<Long>): List<String> {
    if (found.isEmpty()) return listOf("$name, second minus first: missing")
    val jump = found.zipWithNext { a, b -> abs(b - a) }.maxOrNull() ?: 0L
    val middle = at(found, HALF)
    val off = found.map { abs(it - middle) }
    return listOf(
        "$name, second minus first (${found.size} captures): median ${ms(middle)} ms, " +
            "5 to 95% ${ms(at(found, LOW))} to ${ms(at(found, HIGH))} ms, " +
            "largest either way ${ms(found.maxOf(::abs))} ms, " +
            "largest jump between captures ${ms(jump)} ms",
        "  Distance from that median: median ${ms(at(off, HALF))} ms, " +
            "95th percentile ${ms(at(off, HIGH))} ms",
    )
}

/** Times that belong to exactly one picture and exactly one result of a lens. */
private fun matched(images: List<Long>, shots: List<Shot>) =
    listOf(images, shots.mapNotNull { it.time })
        .map { times -> times.groupingBy { it }.eachCount().filterValues { it == 1 }.keys }
        .let { (pictures, results) -> pictures intersect results }

/**
 * The two lenses are compared only within one capture, which holds the results by lens. Results
 * alone do not prove that pictures came, so captures with both pictures are also listed apart.
 */
internal fun captureText(
    first: String,
    second: String,
    captures: List<Map<String, Shot>>,
    images: Map<String, List<Long>>,
): List<String> {
    val found = captures.map { listOfNotNull(it[first], it[second]).size }
    val (a, b) =
        listOf(first, second).map { id ->
            matched(images[id].orEmpty(), captures.mapNotNull { it[id] })
        }
    val proven = captures.filter { it[first]?.time in a && it[second]?.time in b }
    fun difference(name: String, of: List<Map<String, Shot>>, time: (Shot) -> Long?) =
        differenceText(
            name,
            of.mapNotNull {
                val from = it[first]?.let(time)
                val to = it[second]?.let(time)
                if (from == null || to == null) null else to - from
            },
        )
    return listOf(
        "Captures: ${captures.size}. With both results: ${found.count { it == 2 }}. " +
            "Missing one lens: ${found.count { it == 1 }}. Missing both: ${found.count { it == 0 }}"
    ) +
        difference("Results only, exposure starts", captures) { it.time } +
        difference("Results only, exposure midpoints", captures) { it.middle } +
        "Captures with exactly one picture from each lens: ${proven.size} of ${captures.size}" +
        difference("Both pictures, exposure midpoints", proven) { it.middle }
}

private fun spread(name: String, values: List<Double>, results: Int): String {
    val count = "(${values.size} of $results)"
    return if (values.isEmpty()) "  $name: missing $count"
    else
        "  $name: median %.3f, range %.3f to %.3f $count"
            .format(at(values, HALF), values.min(), values.max())
}

internal fun lensText(id: String, images: List<Long>, shots: List<Shot>): List<String> {
    val gap = gaps(images)
    val rate =
        if (gap.isEmpty() || gap.sum() == 0L) "unknown"
        else "%.1f".format(gap.size * NANOS_PER_SECOND / gap.sum())
    val gapText =
        if (gap.isEmpty()) "unknown"
        else "median ${ms(at(gap, HALF))} ms, largest ${ms(gap.max())} ms"
    val results = shots.mapNotNull { it.time }
    val times = results.toSet()
    val pictures = images.toSet()
    val names = shots.flatMap { it.values.keys }.distinct()
    val modes = shots.groupingBy { it.ois?.let { mode -> if (mode == 0) "off" else "on" } }
    return listOf(
        "Lens $id: ${images.size} pictures, $rate per second, frame gap $gapText",
        "  Capture results: ${shots.size}. One picture with one result of exactly its time: " +
            "${matched(images, shots).size}. Pictures without a result: " +
            "${images.count { it !in times }}. Results without a picture: " +
            "${shots.count { it.time !in pictures }}. Duplicate picture times: " +
            "${images.size - pictures.size}. Duplicate result times: ${results.size - times.size}",
        "  Stabiliser mode reported: " +
            modes.eachCount().entries.joinToString { "${it.key ?: "missing"} ${it.value} times" },
    ) + names.map { name -> spread(name, shots.mapNotNull { it.values[name] }, shots.size) }
}

internal fun gyroText(turns: Turns, shared: Boolean): List<String> {
    val gap = gaps(turns.times)
    val name = "Gyroscope (${turns.kind}): ${turns.times.size} samples"
    fun degrees(rates: List<Number>) =
        rates
            .map { "%.3f".format(Math.toDegrees(it.toDouble())) }
            .joinToString(prefix = "(x, y, z: ", postfix = ")")
    val measured =
        if (gap.isEmpty() || gap.sum() == 0L) name
        else
            "$name, %.1f per second, largest gap %s ms, "
                .format(gap.size * NANOS_PER_SECOND / gap.sum(), ms(gap.max())) +
                "fastest turn %.1f degrees per second ".format(Math.toDegrees(turns.fastest)) +
                degrees(turns.axes.toList())
    val drift =
        turns.drift?.let { listOf("Last reported drift, degrees per second ${degrees(it)}") }
    val clock =
        if (shared) "Gyroscope and camera share a clock (camera time source is realtime)"
        else "Gyroscope and camera are not known to share a clock"
    return listOf(measured) + drift.orEmpty() + clock
}

/** The distance between two lens positions, which Android gives in metres from a reference. */
internal fun distanceText(a: FloatArray?, b: FloatArray?, from: Int?, other: Int?): String {
    val unknown =
        when {
            a == null || b == null -> "a position is missing"
            a.size != AXES || b.size != AXES || !(a + b).all { it.isFinite() } ->
                "a position is not three finite numbers"
            from == null || other == null -> "a position reference is missing"
            from != other -> "the position references differ"
            from == CameraMetadata.LENS_POSE_REFERENCE_UNDEFINED ->
                "the position reference is undefined"
            else -> null
        }
    val mm =
        if (unknown != null) unknown
        else {
            val sum = a!!.indices.fold(0.0) { sum, i -> hypot(sum, (b!![i] - a[i]).toDouble()) }
            "%.2f mm".format(sum * MM_PER_METRE)
        }
    return "Distance between the lenses: $mm"
}
