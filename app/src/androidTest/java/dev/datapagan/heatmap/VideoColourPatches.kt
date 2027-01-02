package dev.datapagan.heatmap

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaFormat
import android.opengl.GLES20
import dev.datapagan.heatmap.reconstruction.ReplayColourMatrix
import dev.datapagan.heatmap.reconstruction.ReplayPlane
import dev.datapagan.heatmap.reconstruction.colourEncoding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue

private data class Patch(val name: String, val red: Float, val green: Float, val blue: Float)

private val patches =
    listOf(
        Patch("black", 0f, 0f, 0f),
        Patch("white", 1f, 1f, 1f),
        Patch("gray", .5f, .5f, .5f),
        Patch("red", 1f, 0f, 0f),
        Patch("green", 0f, 1f, 0f),
        Patch("blue", 0f, 0f, 1f),
    )

/** Generated GL values, not the camera's external texture or colour space. */
internal fun drawVideoColourPatches(width: Int, height: Int) {
    GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
    patches.forEachIndexed { index, patch ->
        val left = width * index / patches.size
        val right = width * (index + 1) / patches.size
        GLES20.glScissor(left, 0, right - left, height)
        GLES20.glClearColor(patch.red, patch.green, patch.blue, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }
    GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
}

private data class Yuv(val y: Int, val u: Int, val v: Int) {
    fun error(other: Yuv) = abs(y - other.y) + abs(u - other.u) + abs(v - other.v)
}

@Suppress("MagicNumber") // 8-bit SDR digital sample ranges and center offset.
private fun Patch.expected(matrix: ReplayColourMatrix, limited: Boolean): Yuv {
    val r = red.toDouble()
    val g = green.toDouble()
    val b = blue.toDouble()
    val y = matrix.red * r + (1 - matrix.red - matrix.blue) * g + matrix.blue * b
    val cb = (b - y) / (2 * (1 - matrix.blue))
    val cr = (r - y) / (2 * (1 - matrix.red))
    val yRange = if (limited) 219.0 else 255.0
    val offset = if (limited) 16.0 else 0.0
    val cRange = if (limited) 224.0 else 255.0
    fun code(value: Double) = value.roundToInt().coerceIn(0, 255)
    return Yuv(code(offset + yRange * y), code(128 + cRange * cb), code(128 + cRange * cr))
}

private const val SAMPLE_RADIUS = 4
private const val SAMPLE_STEP = 2
private const val LUMA_SEPARATION = 100
private const val CHROMA_SEPARATION = 30
private const val CHANNEL_COUNT = 3

private fun ReplayPlane.patchMedian(x: Int, y: Int, subsampling: Int): Int {
    val values = ArrayList<Int>()
    for (dy in -SAMPLE_RADIUS..SAMPLE_RADIUS step SAMPLE_STEP) for (dx in
        -SAMPLE_RADIUS..SAMPLE_RADIUS step SAMPLE_STEP) values.add(
        get((x + dx) / subsampling, (y + dy) / subsampling)
    )
    values.sort()
    return values[values.size / 2]
}

/** Compare numeric medians to all six predictions. Report evidence; never infer or rewrite tags. */
internal fun inspectVideoColourPatches(image: Image, format: MediaFormat): String {
    require(image.format == ImageFormat.YUV_420_888 && image.planes.size == CHANNEL_COUNT)
    val crop = image.cropRect
    require(crop.width() / patches.size > SAMPLE_RADIUS * 2 && crop.height() > SAMPLE_RADIUS * 2)
    val (y, u, v) = image.planes.map { ReplayPlane(it.buffer, it.rowStride, it.pixelStride) }
    val observed =
        patches.indices.map { index ->
            val x = crop.left + crop.width() * (2 * index + 1) / (2 * patches.size)
            val row = crop.top + crop.height() / 2
            Yuv(y.patchMedian(x, row, 1), u.patchMedian(x, row, 2), v.patchMedian(x, row, 2))
        }
    val black = observed[0]
    val white = observed[1]
    val red = observed[3]
    val blue = observed[5]
    // Gross failures only. Compression, colour conversions and unspecified metadata can disagree
    // with ideal predictions; that should be visible in the report, not force a preferred matrix.
    assertTrue(white.y - black.y > LUMA_SEPARATION)
    assertTrue(blue.u - red.u > CHROMA_SEPARATION)
    assertTrue(red.v - blue.v > CHROMA_SEPARATION)
    val residuals =
        ReplayColourMatrix.entries.flatMap { matrix ->
            listOf(true, false).map { limited ->
                val total =
                    patches.indices.sumOf {
                        patches[it].expected(matrix, limited).error(observed[it])
                    }
                val label = "${matrix.name}/${if (limited) "limited" else "full"}"
                "$label=" +
                    String.format(
                        Locale.ROOT,
                        "%.2f",
                        total.toDouble() / (patches.size * CHANNEL_COUNT),
                    )
            }
        }
    val reported = runCatching { format.colourEncoding() }.getOrNull()
    val values =
        patches.zip(observed).joinToString(" ") { (patch, sample) ->
            "${patch.name}=${sample.y},${sample.u},${sample.v}"
        }
    val standard = format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0)
    val range = format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0)
    val transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0)
    return "Generated GL patches (encoder colour keys unset): decoder=$reported; " +
        "raw metadata standard=$standard range=$range transfer=$transfer; YUV median $values; " +
        "code-value mean absolute residuals ${residuals.joinToString(" ")}"
}
