package dev.datapagan.heatmap.rendering

import android.content.ContentResolver
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.bandLabel
import dev.datapagan.heatmap.filteredByBand
import java.io.File
import java.io.OutputStream
import kotlin.math.*
import kotlinx.coroutines.*

/** Longest side of an imported plan, in pixels. */
internal const val MAX_PLAN_EDGE = 2400
internal const val STRIPE_INK = 0xff1a1a1a.toInt()
internal const val STRIPE_EDGE = 0xffffffff.toInt()
private const val STRIPES = 40 // along the longer side
// Shares of a stripe period, between pixel steps at the resolution used, for even stripes.
private const val STRIPE_GAP = .4f
private const val STRIPE_INK_FROM = .6f
private const val BAND_BASELINE = 55 // below the PNG legend
private const val WORD_RISE = 40 // legend words, above the values

/** Renders [page] (from 1) on white with its longest side at [MAX_PLAN_EDGE], and closes [fd]. */
internal fun loadPdf(fd: ParcelFileDescriptor, page: Int): Bitmap = fd.use {
    PdfRenderer(it).use { doc ->
        require(page in 1..doc.pageCount) { "Select a page between 1 and ${doc.pageCount}" }
        doc.openPage(page - 1).use { pdfPage ->
            val scale = MAX_PLAN_EDGE.toFloat() / max(pdfPage.width, pdfPage.height)
            val b =
                Bitmap.createBitmap(
                    max(1, (scale * pdfPage.width).toInt()),
                    max(1, (scale * pdfPage.height).toInt()),
                    Bitmap.Config.ARGB_8888,
                )
            b.eraseColor(Color.WHITE)
            pdfPage.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            b
        }
    }
}

/**
 * Decodes an image or PDF page with no side over [MAX_PLAN_EDGE]. [page] counts from 1 and applies
 * to PDF only. Blocks the calling thread.
 */
fun ContentResolver.load(uri: Uri, page: Int): Bitmap {
    if (getType(uri) == "application/pdf") {
        val fd = checkNotNull(openFileDescriptor(uri, "r")) { "Could not open PDF." }
        return loadPdf(fd, page)
    }
    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(this, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val size = info.size
        val scale = min(1f, MAX_PLAN_EDGE.toFloat() / max(size.width, size.height))
        decoder.setTargetSize(
            max(1, (scale * size.width).toInt()),
            max(1, (scale * size.height).toInt()),
        )
    }
}

/**
 * Writes the plan PNG to [destination], which must not exist, and returns [base] with its height
 * set from the image aspect ratio. The floor is returned only after the private PNG has been
 * written successfully; on failure or cancellation the file is removed.
 */
internal suspend fun importPlan(
    resolver: ContentResolver,
    uri: Uri,
    page: Int,
    base: Floor,
    destination: File,
): Floor {
    var created = false
    var completed = false
    try {
        val plan =
            withContext(Dispatchers.IO) {
                val b = resolver.load(uri, page)
                try {
                    ensureActive()
                    created = destination.createNewFile()
                    check(created) { "Could not create the plan file." }
                    destination.outputStream().use {
                        check(b.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                            "Could not save plan."
                        }
                    }
                    ensureActive()
                    base.copy(image = true, height = base.width * b.height / b.width)
                } finally {
                    b.recycle()
                }
            }
        completed = true
        return plan
    } finally {
        if (created && !completed)
            withContext(NonCancellable + Dispatchers.IO) { destination.delete() }
    }
}

/**
 * A rendered overlay from [lo] (top-left) to [hi] (bottom-right), in plan metres. It covers
 * [Floor.bounds], which can be larger than the plan rectangle.
 *
 * @property blank every pixel is transparent: there was nothing to estimate.
 */
data class Raster(val image: Bitmap, val lo: Pt, val hi: Pt, val blank: Boolean)

/**
 * Draws [layer] of survey [s] on `Dispatchers.Default`.
 *
 * @param radius interpolation radius in metres.
 * @param res pixels on the longer side.
 */
suspend fun heat(f: Floor, s: Survey, layer: Layer, radius: Float, res: Int): Raster =
    withContext(Dispatchers.Default) {
        val field = Field(layer, s.samples, f.walls, radius)
        shade(f, s, res) { p -> field.estimate(p)?.let { it.argb(layer.rgb(it.value)) } }
    }

/**
 * Change from before to after, only where both surveys give an estimate. The bounds are those of
 * [after]. Parameters are as in [heat].
 *
 * Worse areas are striped, because worse and better are equally light. No single stripe colour
 * stands out from every change colour, so the dark line has a white edge.
 */
suspend fun Floor.compare(
    after: Survey,
    before: Survey,
    layer: Layer,
    radius: Float,
    res: Int,
): Raster =
    withContext(Dispatchers.Default) {
        val new = Field(layer, after.samples, walls, radius)
        val old = Field(layer, before.samples, walls, radius)
        val (lo, hi) = bounds(after)
        val stripe = max(hi.x - lo.x, hi.y - lo.y) / STRIPES
        shade(this@compare, after, res) { p ->
            val phase = ((p.x + p.y) / stripe).mod(1f)
            val a = new.estimate(p)
            val b = old.estimate(p)
            when {
                a == null || b == null -> null
                else -> {
                    val delta = a.value - b.value
                    val rgb =
                        if (layer.striped(delta) && phase > STRIPE_GAP) {
                            if (phase > STRIPE_INK_FROM) STRIPE_INK else STRIPE_EDGE
                        } else layer.changeRgb(delta)
                    FieldEstimate(delta, min(a.support, b.support)).argb(rgb)
                }
            }
        }
    }

private fun CoroutineScope.shade(f: Floor, s: Survey, res: Int, color: (Pt) -> Int?): Raster {
    val (lo, hi) = f.bounds(s)
    val d = hi - lo
    val scale = res / max(d.x, d.y)
    val w = max(1, (d.x * scale).roundToInt())
    val h = max(1, (d.y * scale).roundToInt())
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
        ensureActive()
        for (x in 0 until w) {
            val p = lo + Pt((x + .5f) * d.x / w, (y + .5f) * d.y / h)
            pixels[y * w + x] = color(p) ?: Color.TRANSPARENT
        }
    }
    val image = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    return Raster(image, lo, hi, pixels.all { it == Color.TRANSPARENT })
}

/**
 * Writes a PNG image of the heatmap with walls, sample points and legend to [out], without closing
 * it.
 *
 * @param plan imported plan drawn underneath, or null.
 * @param radius interpolation radius in metres.
 * @param alpha heatmap opacity, 0 to 1.
 * @param band a band label such as "5 GHz" to include only its samples, or null for all.
 */
suspend fun png(
    f: Floor,
    s: Survey,
    plan: Bitmap?,
    layer: Layer,
    radius: Float,
    alpha: Float,
    out: OutputStream,
    band: String? = null,
) {
    val visible = s.filteredByBand(band)
    val raster = heat(f, visible, layer, radius, 700)
    val d = raster.hi - raster.lo
    val scale = 2000f / max(d.x, d.y)
    fun x(p: Pt) = 80 + (p.x - raster.lo.x) * scale
    fun y(p: Pt) = 180 + (p.y - raster.lo.y) * scale
    val b =
        Bitmap.createBitmap(
            max(1280, x(raster.hi).toInt() + 80),
            y(raster.hi).toInt() + 210,
            Bitmap.Config.ARGB_8888,
        )
    val canvas = Canvas(b)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    canvas.drawColor(Color.WHITE)
    if (plan != null) {
        val end = f.origin + Pt(f.width, f.height)
        canvas.drawBitmap(plan, null, RectF(x(f.origin), y(f.origin), x(end), y(end)), paint)
    }
    paint.alpha = (alpha * 255).toInt()
    canvas.drawBitmap(raster.image, null, RectF(80f, 180f, x(raster.hi), y(raster.hi)), paint)
    paint.color = Color.BLACK
    paint.strokeWidth = 6f
    f.walls
        .filterNot { it.door }
        .forEach { canvas.drawLine(x(it.a), y(it.a), x(it.b), y(it.b), paint) }
    visible.samples
        .filter { layer.read(it) != null }
        .forEach {
            canvas.drawCircle(x(it.p), y(it.p), 9f, paint)
        }
    paint.textSize = 48f
    canvas.drawText(
        "${layer.title}  /  ${f.property.take(16)} · ${f.name.take(14)}",
        80f,
        105f,
        paint,
    )
    val bottom = b.height.toFloat() - 90
    paint.textSize = 36f
    canvas.drawText(layer.poorWord, 80f, bottom - WORD_RISE, paint)
    canvas.drawText(layer.goodWord, 990f, bottom - WORD_RISE, paint)
    canvas.drawText("${layer.poor.toInt()} ${layer.unit}", 80f, bottom, paint)
    canvas.drawText("${layer.good.toInt()} ${layer.unit}", 990f, bottom, paint)
    for (i in 0..649) {
        paint.color = Color.BLACK or layer.rgb(layer.poor + (layer.good - layer.poor) * i / 649f)
        canvas.drawRect(310f + i, bottom - 30, 311f + i, bottom, paint)
    }
    paint.color = Color.BLACK
    val label = band?.let { "Filter: $it" } ?: bandLabel(layer, s.samples)
    label?.let { canvas.drawText(it, 80f, bottom + BAND_BASELINE, paint) }
    check(b.compress(Bitmap.CompressFormat.PNG, 100, out))
}
