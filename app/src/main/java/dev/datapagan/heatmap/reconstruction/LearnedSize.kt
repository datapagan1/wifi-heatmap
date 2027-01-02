package dev.datapagan.heatmap.reconstruction

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

// With less movement the recorded path does not give the depth its size. One of several groups can
// take it from its neighbours instead, so more is asked there.
private const val MIN_SPREAD_M = .1
private const val GROUP_SPREAD_M = .5
private const val MAX_SIZE = 1e6 // Beyond this the network's size is broken, not a scale.
private const val AXES = 3
private const val NEWTON_STEPS = 100
private const val MILLIMETRES = 1000
private const val MAX_MILLIMETRES = 65_535

/**
 * What the network found for the consecutive [pictures]: depth of each in one unknown size,
 * unusable unless positive and finite, and where it thinks the cameras were.
 */
internal class DepthGroup(
    val pictures: IntRange,
    val depths: List<FloatArray>,
    val cameras: List<DoubleArray>,
) {
    init {
        val count = pictures.last - pictures.first + 1
        require(count > 0 && depths.size == count && cameras.size == count) { "Pictures in group" }
        require(depths.all { it.size == depths[0].size }) { "Depth size" }
    }
}

/** How many network metres one real metre is, and how badly the two paths fit, in real metres. */
internal class PathFit(val ratio: Double, val leftOverM: Double)

/**
 * @property depths in millimetres for each picture as in [DepthFrame], null without a size. Worked
 *   out from the groups each time one is read, so that long walks need not keep them all.
 * @property sized the pictures that have a depth.
 * @property groups the pictures of each group.
 */
internal class SizedDepth(
    val depths: List<ShortArray?>,
    val fits: List<PathFit?>,
    val logSizes: List<Double?>,
    val groups: List<IntRange>,
    val sized: List<Int>,
)

private class Link(val a: Int, val b: Int, val logRatio: Double)

/** Groups over [count] pictures from [start] on. The last one overlaps more if it has to. */
internal fun depthGroups(count: Int, most: Int, overlap: Int, start: Int = 0): List<IntRange> {
    require(count > 0 && overlap in 1 until most) { "Groups of pictures" }
    if (count <= most) return listOf(start until start + count)
    return ((0 until count - most step most - overlap) + (count - most)).map {
        start + it until start + it + most
    }
}

private fun List<DoubleArray>.centred(): List<DoubleArray> {
    val middle = DoubleArray(AXES) { axis -> sumOf { it[axis] } / size }
    return map { DoubleArray(AXES) { axis -> it[axis] - middle[axis] } }
}

private fun DoubleArray.squared() = sumOf { it * it }

/** Best fit of the path [found] to [metric] by turning, moving and one size. */
@Suppress("MagicNumber") // The polynomial and its slope.
internal fun pathFit(found: List<DoubleArray>, metric: List<DoubleArray>): PathFit? {
    val a = found.centred()
    val b = metric.centred()
    val h = List(AXES) { i -> DoubleArray(AXES) { j -> a.indices.sumOf { a[it][i] * b[it][j] } } }
    // The best turn makes the paths overlap by the largest root of this polynomial (Theobald 2005).
    val squares = h.sumOf { it.squared() }
    val fourths =
        (0 until AXES).sumOf { i ->
            (0 until AXES).sumOf { j ->
                val dot = (0 until AXES).sumOf { h[i][it] * h[j][it] }
                dot * dot
            }
        }
    val (x, y, z) = h
    val determinant =
        x[0] * (y[1] * z[2] - y[2] * z[1]) - x[1] * (y[0] * z[2] - y[2] * z[0]) +
            x[2] * (y[0] * z[1] - y[1] * z[0])
    val c2 = -2 * squares
    val c1 = -8 * determinant
    val c0 = 2 * fourths - squares * squares
    var overlap = sqrt(AXES * squares) // Never below the root, so Newton walks down to it.
    for (i in 0 until NEWTON_STEPS) {
        val slope = (4 * overlap * overlap + 2 * c2) * overlap + c1
        val value = ((overlap * overlap + c2) * overlap + c1) * overlap + c0
        if (slope <= 0 || value <= 0) break
        overlap -= value / slope
    }
    val ratio = overlap / b.sumOf { it.squared() }
    val left = a.sumOf { it.squared() } - ratio * overlap
    return PathFit(ratio, sqrt(maxOf(left, 0.0) / a.size) / ratio).takeIf {
        ratio > 0 && ratio.isFinite() && it.leftOverM.isFinite()
    }
}

/** Median of log([one] / [other]) where both are usable, null if nowhere. */
private fun logRatio(one: FloatArray, other: FloatArray): Double? {
    fun Float.usable() = this > 0 && this < Float.POSITIVE_INFINITY
    val logs = DoubleArray(one.size)
    var n = 0
    for (i in one.indices) if (one[i].usable() && other[i].usable())
        logs[n++] = ln(one[i].toDouble()) - ln(other[i].toDouble())
    if (n == 0) return null
    logs.sort(0, n)
    return (logs[(n - 1) / 2] + logs[n / 2]) / 2
}

/** Each group against each later one that shares pictures. A picture counts once. */
private fun links(groups: List<DepthGroup>, checkpoint: () -> Unit): List<Link> = buildList {
    for ((a, one) in groups.withIndex()) {
        checkpoint()
        for (b in a + 1 until groups.size) {
            val other = groups[b]
            if (other.pictures.first > one.pictures.last) break // The groups are in order.
            (other.pictures.first..one.pictures.last)
                .mapNotNull {
                    logRatio(
                        one.depths[it - one.pictures.first],
                        other.depths[it - other.pictures.first],
                    )
                }
                .sorted()
                .let {
                    if (it.isNotEmpty())
                        add(Link(a, b, (it[(it.size - 1) / 2] + it[it.size / 2]) / 2))
                }
        }
    }
}

/** Solves a small symmetric system whose matrix is positive definite. Changes its input. */
private fun solved(m: List<DoubleArray>, checkpoint: () -> Unit): DoubleArray {
    val n = m.size
    for (i in 0 until n) {
        checkpoint()
        for (row in i + 1 until n) {
            val factor = m[row][i] / m[i][i]
            for (column in i..n) m[row][column] -= factor * m[i][column]
        }
    }
    val x = DoubleArray(n)
    for (i in n - 1 downTo 0) x[i] =
        (m[i][n] - (i + 1 until n).sumOf { m[i][it] * x[it] }) / m[i][i]
    return x
}

/** Log sizes of the groups in [order] by least squares with equal weights. */
private fun balanced(
    order: List<Int>,
    paths: List<Double?>,
    links: List<Link>,
    checkpoint: () -> Unit,
): DoubleArray {
    val n = order.size
    val m = List(n) { DoubleArray(n + 1) }
    for ((i, group) in order.withIndex()) {
        paths[group]?.let {
            m[i][i] += 1.0
            m[i][n] += it
        }
    }
    for (link in links) {
        val i = order.indexOf(link.a)
        val j = order.indexOf(link.b)
        if (i < 0) continue // Both or neither are reached.
        m[i][i] += 1.0
        m[j][j] += 1.0
        m[i][j] -= 1.0
        m[j][i] -= 1.0
        m[i][n] += link.logRatio
        m[j][n] -= link.logRatio
    }
    return solved(m, checkpoint)
}

/**
 * Log size of each group, null if no path reaches it. A chain with one path fits exactly even if a
 * link in it is wrong. A group with a broken size gets null and passes no size on.
 */
private fun logSizes(
    paths: List<Double?>,
    links: List<Link>,
    checkpoint: () -> Unit,
): List<Double?> {
    fun usable(size: Double) = abs(size) <= ln(MAX_SIZE)
    val known = paths.map { path -> path?.takeIf(::usable) }
    val reached = known.indices.filter { known[it] != null }.toMutableSet()
    repeat(paths.size) {
        for (link in links) if (link.a in reached || link.b in reached)
            reached += listOf(link.a, link.b)
    }
    val order = reached.sorted()
    val sizes = order.zip(balanced(order, known, links, checkpoint).toList()).toMap()
    val broken = sizes.filterValues { !usable(it) }.keys
    return if (broken.isEmpty()) paths.indices.map(sizes::get)
    else
        logSizes(
            known.mapIndexed { i, path -> path.takeIf { i !in broken } },
            links.filter { it.a !in broken && it.b !in broken },
            checkpoint,
        )
}

/**
 * Gives the network's depth its real size from the recorded [cameras], one for each picture. Same
 * rules as `learned_depth` and `depth_windows.py` in `tools/reconstruction`. A picture's depth
 * comes from the one group that has it farthest from its ends.
 */
internal fun sizedDepth(
    groups: List<DepthGroup>,
    cameras: List<DoubleArray>,
    checkpoint: () -> Unit = {},
): SizedDepth {
    require(
        groups.isNotEmpty() &&
            groups.first().pictures.first >= 0 &&
            groups.last().pictures.last < cameras.size &&
            groups.all { it.depths[0].size == groups[0].depths[0].size } &&
            groups.zipWithNext().all { (a, b) ->
                a.pictures.first <= b.pictures.first && a.pictures.last <= b.pictures.last
            }
    ) {
        "Groups of pictures"
    }
    val least = if (groups.size == 1) MIN_SPREAD_M else GROUP_SPREAD_M
    val fits = groups.map { group ->
        val metric = cameras.slice(group.pictures)
        val spread = sqrt(metric.centred().maxOf { it.squared() })
        if (metric.size > 1 && spread >= least) pathFit(group.cameras, metric) else null
    }
    val sizes =
        logSizes(
            fits.map { fit -> fit?.let { ln(it.ratio) } },
            links(groups, checkpoint),
            checkpoint,
        )
    val owners =
        cameras.indices.map { picture ->
            groups.indices
                .filter { sizes[it] != null && picture in groups[it].pictures }
                .maxByOrNull {
                    val range = groups[it].pictures
                    minOf(picture - range.first, range.last - picture)
                }
        }
    val depths =
        Lazily(cameras.size) { picture ->
            owners[picture]?.let { owner ->
                val scale = MILLIMETRES / exp(requireNotNull(sizes[owner]))
                val depth = groups[owner].depths[picture - groups[owner].pictures.first]
                ShortArray(depth.size) {
                    val mm = depth[it] * scale
                    if (mm >= 1 && mm <= MAX_MILLIMETRES) mm.roundToInt().toShort() else 0
                }
            }
        }
    val sized = owners.indices.filter { owners[it] != null }
    return SizedDepth(depths, fits, sizes, groups.map { it.pictures }, sized)
}
