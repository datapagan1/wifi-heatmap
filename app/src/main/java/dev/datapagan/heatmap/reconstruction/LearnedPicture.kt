package dev.datapagan.heatmap.reconstruction

import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

private const val LONG_SIDE = 364
private const val SHORT_SIDE = 252
private const val QUARTER = 90
private const val TURN = 360
private const val COLORS = 3
private const val BYTE = 255
private const val HALF = .5f
private const val COLUMNS = 4

/** A picture, 3 bytes a pixel, with the camera it belongs to. Both as in [DepthFrame]. */
internal class ColourPicture(
    val width: Int,
    val height: Int,
    val rgb: ByteArray,
    val intrinsics: FloatArray,
    val anchorToCamera: FloatArray,
) {
    init {
        require(width > 0 && height > 0 && rgb.size.toLong() == COLORS.toLong() * width * height) {
            "Picture size"
        }
    }
}

/**
 * The picture as the network needs it: turned clockwise by [degrees] until it is upright, the
 * middle cropped to the network's shape and shrunk by averaging. The camera follows. Same steps as
 * `upright` and `fitted` in `tools/reconstruction/learned_recording.py`.
 */
internal fun ColourPicture.forNetwork(degrees: Int): ColourPicture {
    require(degrees in 0 until TURN && degrees % QUARTER == 0) { "Picture rotation" }
    var (fx, fy, cx) = intrinsics
    var cy = intrinsics.last()
    var w = width
    var h = height
    // Pixel (x, y) of the turned picture is pixel first + x * right + y * down of this one.
    var first = 0
    var right = 1
    var down = width
    var pose = anchorToCamera
    repeat(degrees / QUARTER) {
        first += (h - 1) * down
        down = right.also { right = -down }
        fx = fy.also { fy = fx }
        cx = (h - 1 - cy).also { cy = cx }
        w = h.also { h = w }
        val x = pose.copyOfRange(0, COLUMNS)
        val y = pose.copyOfRange(COLUMNS, 2 * COLUMNS)
        pose = FloatArray(COLUMNS) { -y[it] } + x + pose.copyOfRange(2 * COLUMNS, pose.size)
    }
    val columns = if (h > w) SHORT_SIDE else LONG_SIDE
    val rows = if (h > w) LONG_SIDE else SHORT_SIDE
    val high = min(h, (w.toFloat() * rows / columns).roundToInt())
    val wide = min(w, (h.toFloat() * columns / rows).roundToInt())
    val left = (w - wide) / 2
    val top = (h - high) / 2
    val across = shares(wide, columns)
    val along = shares(high, rows)
    val small = ByteArray(COLORS * columns * rows)
    for (i in small.indices) {
        val x = across[i / COLORS % columns]
        val y = along[i / COLORS / columns]
        var sum = 0f
        for ((row, much) in y.withIndex()) {
            val start = first + (left + x.start) * right + (top + y.start + row) * down
            for ((column, part) in x.withIndex()) {
                val value = rgb[(start + column * right) * COLORS + i % COLORS].toInt() and BYTE
                sum += value * much * part
            }
        }
        small[i] = sum.roundToInt().toByte()
    }
    val sx = columns / wide.toFloat()
    val sy = rows / high.toFloat()
    return ColourPicture(
        columns,
        rows,
        small,
        floatArrayOf(
            fx * sx,
            fy * sy,
            (cx + HALF - left) * sx - HALF,
            (cy + HALF - top) * sy - HALF,
        ),
        pose,
    )
}

/** The pixels from [start] on that one smaller pixel covers, with their shares of it. */
private class Share(val start: Int, private val parts: FloatArray) {
    fun withIndex() = parts.withIndex()
}

private fun shares(from: Int, to: Int) =
    List(to) { i ->
        val size = from / to.toDouble()
        val start = (i * size).toInt()
        val end = min(from, ceil((i + 1) * size).toInt())
        val parts =
            FloatArray(end - start) {
                val a = maxOf(i * size, (start + it).toDouble())
                val b = minOf((i + 1) * size, start + it + 1.0)
                (maxOf(b - a, 0.0) / size).toFloat()
            }
        Share(start, parts)
    }
