package dev.datapagan.heatmap.reconstruction

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaFormat
import dev.datapagan.heatmap.capture.resolveCandidateFile
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val CHANNELS = 3
private const val BYTE_MAX = 255
private const val CHROMA_CENTER = 128
private const val VIDEO_BLACK = 16
private const val VIDEO_LUMA_RANGE = 219.0
private const val VIDEO_CHROMA_RANGE = 224.0

/** Actual codec output metadata, explicitly carried into later reconstruction provenance. */
@Suppress("MagicNumber") // Standard luma coefficients for each YCbCr matrix.
internal enum class ReplayColourMatrix(val red: Double, val blue: Double) {
    BT601(.299, .114),
    BT709(.2126, .0722),
    BT2020(.2627, .0593),
}

internal data class ReplayColourEncoding(
    val matrix: ReplayColourMatrix,
    val limited: Boolean,
    val assumedMatrix: Boolean = false,
    val assumedRange: Boolean = false,
)

internal fun replayColourEncoding(standard: Int, range: Int): ReplayColourEncoding {
    val matrix =
        when (standard) {
            0,
            MediaFormat.COLOR_STANDARD_BT601_PAL,
            MediaFormat.COLOR_STANDARD_BT601_NTSC -> ReplayColourMatrix.BT601
            MediaFormat.COLOR_STANDARD_BT709 -> ReplayColourMatrix.BT709
            MediaFormat.COLOR_STANDARD_BT2020 -> ReplayColourMatrix.BT2020
            else -> error("Decoder did not identify a supported colour matrix")
        }
    val limited =
        when (range) {
            0,
            MediaFormat.COLOR_RANGE_LIMITED -> true
            MediaFormat.COLOR_RANGE_FULL -> false
            else -> error("Decoder did not identify a supported colour range")
        }
    return ReplayColourEncoding(
        matrix,
        limited,
        assumedMatrix = standard == 0,
        assumedRange = range == 0,
    )
}

internal fun MediaFormat.colourEncoding(): ReplayColourEncoding {
    // The supported capture is SDR. Do not silently interpret an HDR output as SDR RGB.
    val transfer = getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0)
    require(
        transfer != MediaFormat.COLOR_TRANSFER_ST2084 && transfer != MediaFormat.COLOR_TRANSFER_HLG
    ) {
        "HDR video is not supported by this reconstruction"
    }
    return replayColourEncoding(
        getInteger(MediaFormat.KEY_COLOR_STANDARD, 0),
        getInteger(MediaFormat.KEY_COLOR_RANGE, 0),
    )
}

/** Plane buffer position, stride and limit are independent (including interleaved U/V). */
internal class ReplayPlane(
    private val buffer: ByteBuffer,
    private val rowStride: Int,
    private val pixelStride: Int,
) {
    private val start = buffer.position()

    init {
        require(rowStride > 0 && pixelStride > 0)
    }

    fun get(x: Int, y: Int): Int {
        val index = start + y.toLong() * rowStride + x.toLong() * pixelStride
        require(x >= 0 && y >= 0 && index < buffer.limit()) {
            "Invalid decoded image stride or crop"
        }
        return buffer.get(index.toInt()).toInt() and BYTE_MAX
    }
}

private fun Image.Plane.replayPlane() = ReplayPlane(buffer, rowStride, pixelStride)

/** Straightforward SDR YUV-to-RGB using the reported coefficients and code range. */
internal class ReplayRgbConverter(private val encoding: ReplayColourEncoding) {
    private val luma = if (encoding.limited) VIDEO_LUMA_RANGE else BYTE_MAX.toDouble()
    private val chroma = if (encoding.limited) VIDEO_CHROMA_RANGE else BYTE_MAX.toDouble()
    private val black = if (encoding.limited) VIDEO_BLACK else 0
    private val kr = encoding.matrix.red
    private val kb = encoding.matrix.blue
    private val kg = 1 - kr - kb

    private fun sample(value: Double) =
        (value * BYTE_MAX).roundToInt().coerceIn(0, BYTE_MAX).toByte()

    fun write(y: Int, u: Int, v: Int, rgb: ByteArray, offset: Int) {
        val light = (y - black) / luma
        val cb = (u - CHROMA_CENTER) / chroma
        val cr = (v - CHROMA_CENTER) / chroma
        val red = light + 2 * (1 - kr) * cr
        val blue = light + 2 * (1 - kb) * cb
        rgb[offset] = sample(red)
        rgb[offset + 1] = sample((light - kr * red - kb * blue) / kg)
        rgb[offset + 2] = sample(blue)
    }
}

internal fun Image.replayRgb(
    encoding: ReplayColourEncoding,
    maxBytes: Long,
    checkpoint: () -> Unit,
): ByteArray {
    require(format == ImageFormat.YUV_420_888 && planes.size == CHANNELS)
    val crop = cropRect
    val bytes = crop.width().toLong() * crop.height() * CHANNELS
    require(bytes in 1..minOf(maxBytes, Int.MAX_VALUE.toLong())) {
        "Decoded RGB exceeds working memory budget"
    }
    val (y, u, v) = planes.map { it.replayPlane() }
    val converter = ReplayRgbConverter(encoding)
    val rgb = ByteArray(bytes.toInt())
    var offset = 0
    for (row in crop.top until crop.bottom) {
        checkpoint()
        for (col in crop.left until crop.right) {
            converter.write(
                y.get(col, row),
                u.get(col / 2, row / 2),
                v.get(col / 2, row / 2),
                rgb,
                offset,
            )
            offset += CHANNELS
        }
    }
    return rgb
}

/**
 * One chosen picture in its recorded orientation. Consumer shrinks immediately, not a clip cache.
 */
@Suppress("LongParameterList")
internal class ColourFrame(
    val poseId: Long,
    val frameNs: Long,
    val clipId: Long,
    val stretch: Int,
    val width: Int,
    val height: Int,
    val rgb: ByteArray,
    val intrinsics: FloatArray,
    val anchorToCamera: FloatArray,
    val rotationDegrees: Int,
    val encoding: ReplayColourEncoding,
)

/** One synchronous pass. A consumer must not retain the full coded RGB between callbacks. */
internal class PictureInput(
    val frames: ((ColourFrame) -> Unit) -> Unit,
    val floorY: Float,
    val route: FloatArray,
)

/**
 * Verify exact source before/after, decode packets in order but transfer only the selected views.
 */
@Suppress("LongParameterList")
internal fun ReplayColourIndex.pictureInput(
    floorY: Float,
    maxPixels: Long,
    maxUnitBytes: Int,
    maxRgbBytes: Long,
    checkpoint: () -> Unit,
): PictureInput {
    require(floorY.isFinite())
    val frames: ((ColourFrame) -> Unit) -> Unit = { accept ->
        verify(checkpoint)
        var emitted = 0
        for (index in clips) {
            checkpoint()
            if (index.units.none { selected.containsKey(it.id) }) continue
            decodeReplayVideo(
                index,
                resolveCandidateFile(root, "video_config.bin"),
                resolveCandidateFile(root, "video.bin"),
                maxPixels,
                maxUnitBytes,
                checkpoint = checkpoint,
            ) { unit, image, format ->
                selected[unit.id]?.let { view ->
                    val encoding = format.colourEncoding()
                    val clip = index.clip
                    accept(
                        ColourFrame(
                            requireNotNull(unit.poseId),
                            unit.frameNs,
                            clip.id,
                            view.stretch,
                            clip.width,
                            clip.height,
                            image.replayRgb(encoding, maxRgbBytes, checkpoint),
                            requireNotNull(unit.intrinsics).copyOf(),
                            view.anchorToCamera.copyOf(),
                            clip.rotationDegrees,
                            encoding,
                        )
                    )
                    emitted++
                }
            }
        }
        require(emitted == selected.size) { "Missing selected RGB pictures" }
        verify(checkpoint)
    }
    return PictureInput(frames, floorY, route.copyOf())
}
