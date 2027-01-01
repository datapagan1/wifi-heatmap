package dev.datapagan.heatmap.trial

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

internal const val LEGS = 6
internal const val MARKS = LEGS + 1
internal const val REST_FRAMES = 15
/** Length of the normalized ray, so the same cone for every lens and image size. */
internal const val CENTRAL_RADIUS = .15
private const val MIN_POINTS = 30
private const val MIDDLE_CONFIDENCE = 128
private const val HIGH_CONFIDENCE = 192
private const val MIN_SPREAD_M = .02
private const val MM = 1000.0
private const val PIXEL_CENTRE = .5
private const val DIMS = 3
private const val METRE_DECIMALS = 3
private const val SWEEPS = 12
private const val QUARTER = .25
private const val HALF = .5
private const val THREE_QUARTERS = .75
private const val DEGREES = 180 / PI
private const val NS_PER_MS = 1e6

/** Six pictures at 30 a second. Nobody watched the tracking for longer than this. */
private const val MAX_GAP_MS = 200.0

internal data class Vec(val x: Double, val y: Double, val z: Double) {
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y, z - o.z)

    operator fun times(f: Double) = Vec(x * f, y * f, z * f)

    fun dot(o: Vec) = x * o.x + y * o.y + z * o.z

    val length
        get() = sqrt(dot(this))

    /** Zero stays zero. */
    val unit
        get() = if (length > 0) this * (1 / length) else this
}

/** Where the camera is and the unit vector it looks along. */
internal data class CameraAt(val position: Vec, val axis: Vec)

internal data class Pinhole(val fx: Double, val fy: Double, val cx: Double, val cy: Double)

/** One depth image as (column, row) readers: millimetres, and confidence from 0 to 255. */
internal class DepthGrid(
    val width: Int,
    val height: Int,
    val mm: (Int, Int) -> Int,
    val confidence: (Int, Int) -> Int,
)

/** A point in the camera's frame, z along the optical axis, in metres. */
internal data class Pixel(val point: Vec, val confidence: Int)

/** The valid pixels whose ray is within [CENTRAL_RADIUS]. */
internal fun centralPixels(grid: DepthGrid, lens: Pinhole): List<Pixel> {
    val out = ArrayList<Pixel>()
    for (row in 0 until grid.height) for (col in 0 until grid.width) {
        val x = (col + PIXEL_CENTRE - lens.cx) / lens.fx
        val y = (row + PIXEL_CENTRE - lens.cy) / lens.fy
        // Zero is ARCore's "no depth here".
        val mm = if (x * x + y * y <= CENTRAL_RADIUS * CENTRAL_RADIUS) grid.mm(col, row) else 0
        if (mm == 0) continue
        val z = mm / MM
        out += Pixel(Vec(x * z, y * z, z), grid.confidence(col, row))
    }
    return out
}

/** Linear interpolation between the sorted values. Null without values. */
internal fun quantile(values: List<Double>, q: Double): Double? {
    if (values.isEmpty()) return null
    val sorted = values.sorted()
    val at = q * (sorted.size - 1)
    val low = at.toInt()
    val high = minOf(low + 1, sorted.lastIndex)
    return sorted[low] + (sorted[high] - sorted[low]) * (at - low)
}

private fun median(values: List<Double>) = quantile(values, HALF)

/**
 * Jacobi rotations on a symmetric 3 x 3 matrix, which is left diagonal with the eigenvalues. The
 * columns of the result are the eigenvectors.
 */
private fun diagonalise(a: Array<DoubleArray>): Array<DoubleArray> {
    val v = Array(DIMS) { i -> DoubleArray(DIMS) { if (it == i) 1.0 else 0.0 } }
    repeat(SWEEPS) {
        for ((p, q) in listOf(0 to 1, 0 to 2, 1 to 2)) {
            if (a[p][q] == 0.0) continue
            val angle = atan(2 * a[p][q] / (a[q][q] - a[p][p])) / 2
            val c = cos(angle)
            val s = sin(angle)
            for (m in listOf(a, v)) for (row in m) {
                val old = row[p]
                row[p] = c * old - s * row[q]
                row[q] = s * old + c * row[q]
            }
            for (k in 0 until DIMS) {
                val old = a[p][k]
                a[p][k] = c * old - s * a[q][k]
                a[q][k] = s * old + c * a[q][k]
            }
        }
    }
    return v
}

/** Lengths in metres. [distance] is from the camera centre at right angles to the plane. */
internal data class Fit(
    val distance: Double,
    val residual: Double,
    val angle: Double,
    val spreadSmall: Double,
    val spreadLarge: Double,
) {
    /**
     * A strip or a spot does not say which way a plane faces. Wide enough does not mean accurate:
     * see [residual].
     */
    val wide
        get() = spreadSmall >= MIN_SPREAD_M
}

/** Least squares plane: its normal is the direction in which the points spread least. */
internal fun fitPlane(points: List<Vec>): Fit {
    val mean =
        Vec(points.sumOf { it.x }, points.sumOf { it.y }, points.sumOf { it.z }) *
            (1.0 / points.size)
    val covariance = Array(DIMS) { DoubleArray(DIMS) }
    for (point in points) {
        val d = point - mean
        val c = doubleArrayOf(d.x, d.y, d.z)
        for (i in 0 until DIMS) for (j in 0 until DIMS) covariance[i][j] +=
            c[i] * c[j] / points.size
    }
    val vectors = diagonalise(covariance)
    val order = (0 until DIMS).sortedBy { covariance[it][it] }
    val (least, middle, most) = order.map { sqrt(max(0.0, covariance[it][it])) }
    val n = Vec(vectors[0][order[0]], vectors[1][order[0]], vectors[2][order[0]])
    return Fit(abs(n.dot(mean)), least, acos(minOf(1.0, abs(n.z))) * DEGREES, middle, most)
}

internal enum class Kind {
    RAW,
    SMOOTH,
}

internal enum class Band(val label: String, val kind: Kind, val confidence: Int) {
    RAW_ALL("raw_all", Kind.RAW, 1),
    RAW_128("raw_128", Kind.RAW, MIDDLE_CONFIDENCE),
    RAW_192("raw_192", Kind.RAW, HIGH_CONFIDENCE),
    SMOOTH("smooth", Kind.SMOOTH, 0),
}

private class ImageStats(val points: Int, val axial: Double, val fit: Fit)

/**
 * [lost] counts the frames without tracking while resting here, [gap] is the longest wait for one.
 */
private class Mark(val at: CameraAt, val restMm: Double, val lost: Int, val gap: Double)

private class Leg(val from: Mark) {
    var to = from
    var lost = from.lost
    var gap = from.gap
    val path = ArrayList<Vec>()
    val void
        get() = lost > 0 || gap > MAX_GAP_MS

    val images = Band.entries.associateWith { ArrayList<ImageStats>() }
    val few = IntArray(Band.entries.size)

    fun add(kind: Kind, pixels: List<Pixel>) {
        for (band in Band.entries.filter { it.kind == kind }) {
            val points = pixels.filter { it.confidence >= band.confidence }.map { it.point }
            if (points.size < MIN_POINTS) few[band.ordinal]++
            else {
                val axial = checkNotNull(median(points.map { it.z }))
                images.getValue(band).add(ImageStats(points.size, axial, fitPlane(points)))
            }
        }
    }
}

private class Images {
    var last = 0L
    var used = 0
    var edge = 0
    var old = 0
    var missing = 0
    var invalid = 0
    var unpaired = 0
    var same = 0
    val lags = ArrayList<Double>()

    fun line(kind: Kind) =
        "images kind=${kind.name.lowercase(Locale.ROOT)} new=${used + edge} used=$used " +
            "edge=$edge old=$old missing=$missing invalid=$invalid unpaired=$unpaired same=$same " +
            "lag_ms=${number(lags.minOrNull(), 0)}/${number(median(lags), 0)}/" +
            number(lags.maxOrNull(), 0)
}

/** The mark from the samples of one rest: the median of each axis. */
private fun mark(samples: List<CameraAt>, lost: Int, gap: Double): Mark {
    val position =
        Vec(
            checkNotNull(median(samples.map { it.position.x })),
            checkNotNull(median(samples.map { it.position.y })),
            checkNotNull(median(samples.map { it.position.z })),
        )
    val axis =
        Vec(
            samples.sumOf { it.axis.x },
            samples.sumOf { it.axis.y },
            samples.sumOf { it.axis.z },
        )
    val spread = samples.maxOf { (it.position - position).length }
    return Mark(CameraAt(position, axis.unit), spread * MM, lost, gap)
}

private fun number(value: Double?, decimals: Int) =
    value?.let { "%.${decimals}f".format(Locale.ROOT, it) } ?: "-"

private fun legLine(n: Int, leg: Leg): String {
    val a = leg.from.at
    val b = leg.to.at
    val along = (b.position - a.position).unit
    val sideways =
        leg.path.maxOfOrNull {
            val d = it - a.position
            (d - along * d.dot(along)).length * MM
        }
    return "leg n=$n way=${if (n % 2 == 1) "out" else "back"} " +
        "void=${if (leg.void) "yes" else "no"} lost=${leg.lost} gap_ms=${number(leg.gap, 0)} " +
        "travel_mm=${number((b.position - a.position).length * MM, 1)} " +
        "sideways_mm=${number(sideways, 1)} " +
        "heading_deg=${number(acos(a.axis.dot(b.axis).coerceIn(-1.0, 1.0)) * DEGREES, 1)} " +
        "rest_mm=${number(leg.from.restMm, 1)}/${number(leg.to.restMm, 1)}"
}

/** Distance, residual and angle are from wide fits only; the spread is from every image. */
private fun depthLine(n: Int, leg: Leg, band: Band): String {
    val images = leg.images.getValue(band)
    val wide = images.map { it.fit }.filter { it.wide }
    val axial = images.map { it.axial }
    val iqr = quantile(axial, THREE_QUARTERS)?.minus(checkNotNull(quantile(axial, QUARTER)))
    return "depth n=$n band=${band.label} images=${images.size} few=${leg.few[band.ordinal]} " +
        "axial_m=${number(median(axial), METRE_DECIMALS)} iqr_mm=${number(iqr?.times(MM), 1)} " +
        "plane_m=${number(median(wide.map { it.distance }), METRE_DECIMALS)} wide=${wide.size} " +
        "residual_mm=${number(median(wide.map { it.residual * MM }), 1)} " +
        "angle_deg=${number(median(wide.map { it.angle }), 1)} " +
        "spread_mm=${number(median(images.map { it.fit.spreadSmall * MM }), 1)} " +
        "points=${number(median(images.map { it.points.toDouble() }), 0)}"
}

/**
 * One run: seven rests and the six legs between them. Not thread safe: the camera's thread feeds
 * it, and another thread may read it only once that has stopped.
 */
internal class TapeRun(private val distanceM: Int, private val slideCm: Int) {
    private val marks = ArrayList<Mark>()
    private val legs = ArrayList<Leg>()
    private var leg: Leg? = null
    private var resting: ArrayList<CameraAt>? = null
    private var restLost = 0
    private var restGap = 0.0
    private var lastFrame = 0L
    // Depth images, each kind apart, over the whole run.
    private val seen = Kind.entries.associateWith { Images() }
    private var legStart = 0L

    val rests
        get() = marks.size

    val done
        get() = marks.size == MARKS

    fun tap() {
        if (done || resting != null) return
        resting = ArrayList()
        restLost = 0
        restGap = 0.0
    }

    /**
     * Every new camera frame, with [at] null if it is not tracking. One from the past has failed.
     */
    fun frame(timestamp: Long, at: CameraAt?) {
        val gap = if (lastFrame == 0L) 0.0 else (timestamp - lastFrame) / NS_PER_MS
        if (timestamp < lastFrame) failed()
        lastFrame = timestamp
        if (resting == null) leg?.let { it.gap = max(it.gap, gap) } else restGap = max(restGap, gap)
        val samples = resting
        if (samples == null) {
            if (at == null) leg?.let { it.lost++ } else leg?.path?.add(at.position)
        } else if (at == null) {
            restLost++
        } else {
            samples.add(at)
            if (samples.size == REST_FRAMES) rested(timestamp, mark(samples, restLost, restGap))
        }
    }

    private fun rested(timestamp: Long, mark: Mark) {
        resting = null
        marks.add(mark)
        leg?.let {
            it.to = mark
            it.lost += mark.lost
            it.gap = max(it.gap, mark.gap)
            legs.add(it)
        }
        leg = if (done) null else Leg(mark)
        legStart = timestamp
    }

    /** A camera frame that could not be read. */
    fun failed() {
        if (resting == null) leg?.let { it.lost++ } else restLost++
    }

    fun missing(kind: Kind) {
        seen.getValue(kind).missing++
    }

    fun invalid(kind: Kind) {
        seen.getValue(kind).invalid++
    }

    /**
     * Depth and confidence of one frame with different times. ARCore does not promise equal ones.
     */
    fun unpaired() {
        seen.getValue(Kind.RAW).unpaired++
    }

    /**
     * The depth image a camera frame came with, both times ARCore's. It is used only if it was
     * taken while the current leg was moving: after the last resting frame, and handled before the
     * first frame of the next rest, whose time it therefore precedes. [pixels] is read only then,
     * and null if it cannot be. An invalid image is not remembered as seen.
     */
    fun image(kind: Kind, timestamp: Long, frameTimestamp: Long, pixels: () -> List<Pixel>?) {
        val images = seen.getValue(kind)
        if (timestamp == images.last && timestamp in 1..frameTimestamp) {
            images.old++
            return
        }
        val moving = leg?.takeIf { resting == null && timestamp > legStart }
        val inOrder = timestamp in images.last + 1..frameTimestamp
        val points = if (!inOrder) null else if (moving == null) emptyList() else pixels()
        if (points == null) {
            images.invalid++
            return
        }
        if (moving == null) images.edge++
        else {
            moving.add(kind, points)
            images.used++
        }
        images.last = timestamp
        if (timestamp == frameTimestamp) images.same++
        images.lags.add((frameTimestamp - timestamp) / NS_PER_MS)
    }

    /** [title] says what measured. Legs without their second rest are left out. */
    fun report(title: String): String {
        val lines = mutableListOf(title, "Distance $distanceM m, slide $slideCm cm")
        if (!done) lines += "Stopped early"
        val closure =
            if (done) (marks.last().at.position - marks.first().at.position).length * MM else null
        lines +=
            "run distance_m=$distanceM slide_cm=$slideCm closure_mm=${number(closure, 1)} " +
                "legs=${legs.size} stopped=${if (done) "no" else "yes"}"
        legs.forEachIndexed { i, leg ->
            lines += legLine(i + 1, leg)
            if (!leg.void) lines += Band.entries.map { depthLine(i + 1, leg, it) }
        }
        lines += seen.map { (kind, images) -> images.line(kind) }
        return lines.joinToString("\n")
    }
}
