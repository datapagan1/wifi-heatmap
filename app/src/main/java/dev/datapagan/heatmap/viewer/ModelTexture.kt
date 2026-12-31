package dev.datapagan.heatmap.viewer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.rendering.heat
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MODEL_TEXTURE_EDGE = 512
private const val MODEL_HEAT_RESOLUTION = 240
private const val OPAQUE = 255

internal data class ModelTexture(val width: Int, val height: Int, val pixels: IntArray)

internal data class ModelStyle(
    val layer: Layer,
    val radius: Float,
    val opacity: Float,
    val background: Int,
)

/**
 * Shared heat raster maps directly onto the rendered plan rectangle, with optional import beneath.
 */
internal suspend fun modelTexture(
    floor: Floor,
    survey: Survey,
    plan: Bitmap?,
    style: ModelStyle,
): ModelTexture =
    withContext(Dispatchers.Default) {
        val raster = heat(floor, survey, style.layer, style.radius, MODEL_HEAT_RESOLUTION)
        try {
            val extent = raster.hi - raster.lo
            val scale = MODEL_TEXTURE_EDGE / max(extent.x, extent.y)
            val width = max(1, (extent.x * scale).roundToInt())
            val height = max(1, (extent.y * scale).roundToInt())
            val texture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(texture)
                canvas.drawColor(style.background)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                if (plan != null) {
                    val lo = floor.origin - raster.lo
                    val hi = lo + Pt(floor.width, floor.height)
                    canvas.drawBitmap(
                        plan,
                        null,
                        RectF(lo.x * scale, lo.y * scale, hi.x * scale, hi.y * scale),
                        paint,
                    )
                }
                paint.alpha = (style.opacity.coerceIn(0f, 1f) * OPAQUE).roundToInt()
                canvas.drawBitmap(
                    raster.image,
                    null,
                    RectF(0f, 0f, width.toFloat(), height.toFloat()),
                    paint,
                )
                val pixels = IntArray(width * height)
                texture.getPixels(pixels, 0, width, 0, 0, width, height)
                ModelTexture(width, height, pixels)
            } finally {
                texture.recycle()
            }
        } finally {
            raster.image.recycle()
        }
    }
