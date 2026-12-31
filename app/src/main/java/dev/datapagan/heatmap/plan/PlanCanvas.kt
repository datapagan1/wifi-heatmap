package dev.datapagan.heatmap.plan

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import dev.datapagan.heatmap.Choices
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.bandLabel
import dev.datapagan.heatmap.rendering.Raster
import dev.datapagan.heatmap.rendering.STRIPE_EDGE
import dev.datapagan.heatmap.rendering.STRIPE_INK
import kotlin.math.*

private const val MAX_DOOR_METERS = 1.2f // a wider opening has no door to swing

private val REACH = 16.dp // how far a finger catches a wall or corner
private val LABEL_LIFT = 56.dp // clear of the finger

// On an imported plan of any shade: dark lines, each on a white edge.
private val PLAN_INK = Color(0xff162534)
private const val PLAN_ACCENT = 0xff00503f
// At least 3:1 on the light, dark and black canvases and on a white plan.
private const val ESTIMATED_INK = 0xffc25700

@Composable
fun PlanCanvas(
    modifier: Modifier,
    f: Floor,
    s: Survey,
    bitmap: Bitmap?,
    raster: Raster?,
    opacity: Float,
    selected: Pt?,
    grid: Boolean,
    markers: Boolean,
    layer: Layer,
    reset: Int,
    gap: List<Wall> = emptyList(),
    comparison: Boolean = false,
    editor: PlanEditor? = null,
    tap: (Pt) -> Unit,
) {
    // Fixed until Fit, so the plan does not jump under the finger when a wall changes its size.
    val (lo, hi) = remember(f.id, s.id, reset) { f.bounds(s) }
    val mid = (lo + hi) * .5f
    var zoom by remember(reset) { mutableFloatStateOf(1f) }
    var pan by remember(reset) { mutableStateOf(Offset.Zero) }
    var cursor by remember(reset, s.id, mid, comparison) { mutableStateOf(mid.snap()) }
    var showCursor by remember(reset, s.id, mid, comparison) { mutableStateOf(false) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val currentTap by rememberUpdatedState(tap)
    val currentEditor by rememberUpdatedState(editor)
    val measurer = rememberTextMeasurer()
    val theme = MaterialTheme.colorScheme.onSurface
    val color = if (bitmap != null) PLAN_INK else theme
    val accent = if (bitmap != null) Color(PLAN_ACCENT) else MaterialTheme.colorScheme.primary
    val margin = with(LocalDensity.current) { 24.dp.toPx() }
    val readings =
        remember(s, layer, comparison) {
            if (comparison) emptyList()
            else s.samples.filter { layer.read(it) != null }.map { it.p }.distinct()
        }
    fun scale(w: Float, h: Float) =
        max(.01f, .87f * min(w / (hi.x - lo.x), h / (hi.y - lo.y)) * zoom)
    fun scale(size: IntSize) = scale(size.width.toFloat(), size.height.toFloat())
    fun plan(at: Offset, size: IntSize): Pt {
        val pos = at - Offset(size.width / 2f, size.height / 2f) - pan
        return mid + Pt(pos.x, pos.y) * (1f / scale(size))
    }
    fun moveCursorTo(point: Pt) {
        cursor = point
        showCursor = true
        if (canvasSize.width > 0 && canvasSize.height > 0) {
            val k = scale(canvasSize.width.toFloat(), canvasSize.height.toFloat())
            val delta = Offset((point.x - mid.x) * k, (point.y - mid.y) * k)
            val at = pan + delta
            if (
                abs(at.x) + margin > canvasSize.width / 2f ||
                    abs(at.y) + margin > canvasSize.height / 2f
            )
                pan = -delta
        }
    }
    val values =
        remember(s, cursor, layer, comparison) {
            if (comparison) emptyList()
            else s.samples.filter { it.p == cursor }.mapNotNull { layer.read(it) }
        }
    val cursorDescription =
        if (comparison) "Estimated comparison. Individual readings cannot be selected."
        else
            "Cursor at %.2f meters, %.2f meters.".format(cursor.x, cursor.y) +
                when (values.size) {
                    0 -> " No ${layer.title} reading at this point."
                    1 -> " ${layer.title} ${layer.text(values.first())}."
                    else ->
                        " ${layer.title} average ${layer.text(values.average())} across ${values.size} readings."
                }
    Canvas(
        modifier
            .clip(RoundedCornerShape(26.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .onSizeChanged { canvasSize = it }
            .semantics {
                stateDescription = cursorDescription
                if (!comparison) {
                    onClick("Select cursor position") {
                        currentEditor?.reach = 0f
                        currentTap(cursor)
                        true
                    }
                    customActions =
                        listOf(
                                "Left" to Pt(-.25f, 0f),
                                "Right" to Pt(.25f, 0f),
                                "Up" to Pt(0f, -.25f),
                                "Down" to Pt(0f, .25f),
                            )
                            .map { (direction, step) ->
                                CustomAccessibilityAction("$direction 25 centimeters") {
                                    moveCursorTo(cursor + step)
                                    true
                                }
                            } +
                            if (readings.isEmpty()) emptyList()
                            else
                                listOf(
                                    CustomAccessibilityAction("Previous reading") {
                                        val index = readings.indexOf(cursor)
                                        moveCursorTo(
                                            readings[
                                                if (index < 0) readings.lastIndex
                                                else (index - 1 + readings.size) % readings.size]
                                        )
                                        true
                                    },
                                    CustomAccessibilityAction("Next reading") {
                                        val index = readings.indexOf(cursor)
                                        moveCursorTo(
                                            readings[
                                                if (index < 0) 0 else (index + 1) % readings.size]
                                        )
                                        true
                                    },
                                )
                }
                contentDescription =
                    if (comparison) "Floor plan, survey comparison. Pinch to zoom and drag to pan."
                    else
                        "Floor plan, ${s.samples.size} readings. Pinch to zoom and drag to pan" +
                            if (editor == null) "." else " with two fingers."
            }
            .pointerInput(mid, lo, hi, reset, s.id) {
                val drag =
                    object : PlanDrag {
                        override fun begin(at: Offset): Boolean {
                            showCursor = false
                            currentEditor?.reach = REACH.toPx() / scale(size)
                            return currentEditor?.begin(plan(at, size)) == true
                        }

                        override fun move(to: Offset) {
                            currentEditor?.dragTo(plan(to, size))
                        }

                        override fun end(keep: Boolean) {
                            currentEditor?.end(keep)
                        }
                    }
                detectPlanGestures(drag) { centroid, delta, z ->
                    val next = (zoom * z).coerceIn(.35f, 20f)
                    pan +=
                        delta +
                            (centroid - Offset(size.width / 2f, size.height / 2f) - pan) *
                                (1 - next / zoom)
                    zoom = next
                }
            }
            .pointerInput(mid, lo, hi, reset, s.id, comparison) {
                detectTapGestures {
                    showCursor = false
                    currentEditor?.reach = REACH.toPx() / scale(size)
                    currentTap(plan(it, size))
                }
            }
    ) {
        val k = scale(size.width, size.height)
        fun screen(p: Pt) = center + pan + Offset((p.x - mid.x) * k, (p.y - mid.y) * k)
        fun tile(b: Bitmap, origin: Pt, w: Float, h: Float, alpha: Float) {
            val a = screen(origin)
            drawImage(
                b.asImageBitmap(),
                dstOffset = IntOffset(a.x.roundToInt(), a.y.roundToInt()),
                dstSize = IntSize(max(1, (w * k).roundToInt()), max(1, (h * k).roundToInt())),
                alpha = alpha,
            )
        }
        fun lines(ink: Color) {
            val step =
                when {
                    k > 70 -> .25f
                    k > 15 -> 1f
                    else -> ceil(16 / k)
                }
            val gap = step * k
            val zero = screen(Pt(0f, 0f))
            var x = zero.x % gap
            while (x < size.width) {
                drawLine(ink.copy(.14f), Offset(x, 0f), Offset(x, size.height), 1f)
                x += gap
            }
            var y = zero.y % gap
            while (y < size.height) {
                drawLine(ink.copy(.14f), Offset(0f, y), Offset(size.width, y), 1f)
                y += gap
            }
        }
        if (grid) lines(theme)
        if (bitmap != null) {
            tile(bitmap, f.origin, f.width, f.height, 1f)
            val from = screen(f.origin)
            if (grid)
                clipRect(from.x, from.y, from.x + f.width * k, from.y + f.height * k) {
                    lines(PLAN_INK)
                }
        }
        fun mark(ink: Color, a: Offset, b: Offset, width: Dp, pattern: PathEffect? = null) {
            val cap = if (pattern == null) StrokeCap.Round else StrokeCap.Butt
            if (bitmap != null) drawLine(Color.White, a, b, (width + 2.dp).toPx(), cap)
            drawLine(ink, a, b, width.toPx(), cap, pattern)
        }
        if (raster != null)
            tile(
                raster.image,
                raster.lo,
                raster.hi.x - raster.lo.x,
                raster.hi.y - raster.lo.y,
                opacity,
            )
        if (bitmap == null)
            drawRect(
                color.copy(.22f),
                screen(f.origin),
                Size(f.width * k, f.height * k),
                style = Stroke(1.dp.toPx()),
            )
        // Dots, unlike the dashes of a gap question, so an estimate does not rely on colour.
        val dots = PathEffect.dashPathEffect(floatArrayOf(1f, 6.dp.toPx()))
        val draft = editor?.draft
        val picked = draft?.picked ?: editor?.picked.orEmpty()
        val outline = if (picked.size > 2) picked.sides() else picked.zipWithNext(::Wall)
        outline.forEach {
            drawLine(
                accent.copy(.35f),
                screen(it.a),
                screen(it.b),
                14.dp.toPx(),
                StrokeCap.Round,
            )
        }
        (draft?.walls ?: f.walls).forEach { wall ->
            val a = screen(wall.a)
            val b = screen(wall.b)
            if (wall.door) {
                val d = b - a
                if ((wall.b - wall.a).length() <= MAX_DOOR_METERS)
                    mark(accent, a, a + Offset(-d.y, d.x), 2.dp)
                mark(accent, a, b, 1.dp)
            } else {
                // The thin line keeps an estimate visible over any heatmap colour.
                if (wall.estimated) {
                    mark(color, a, b, 1.dp)
                    drawLine(Color(ESTIMATED_INK), a, b, 3.dp.toPx(), StrokeCap.Round, dots)
                } else mark(color, a, b, 3.dp)
            }
        }
        // Dashes and end rings, so the gap in question does not rely on colour.
        val dashes = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))
        gap.forEach { wall ->
            mark(accent, screen(wall.a), screen(wall.b), 4.dp, dashes)
            listOf(wall.a, wall.b).forEach {
                if (bitmap != null)
                    drawCircle(Color.White, 6.dp.toPx(), screen(it), style = Stroke(4.dp.toPx()))
                drawCircle(accent, 6.dp.toPx(), screen(it), style = Stroke(2.dp.toPx()))
            }
        }
        if (markers)
            s.samples.forEach { r ->
                val v = layer.read(r) ?: return@forEach
                // Dark outside white, so one of the two shows against any background.
                drawCircle(PLAN_INK, 6.dp.toPx(), screen(r.p))
                drawCircle(Color.White, 5.dp.toPx(), screen(r.p))
                drawCircle(Color(0xff000000.toInt() or layer.rgb(v)), 3.5.dp.toPx(), screen(r.p))
            }
        if (editor?.tool == "Select")
            picked.forEach {
                drawCircle(Color.White, 9.dp.toPx(), screen(it))
                drawCircle(accent, 9.dp.toPx(), screen(it), style = Stroke(3.dp.toPx()))
            }
        if (draft != null) {
            if (draft.snap?.to?.word != null)
                drawCircle(accent, 14.dp.toPx(), screen(draft.at), style = Stroke(3.dp.toPx()))
            label(measurer, draft.note, screen(draft.at))
        }
        if (selected != null) {
            drawCircle(Color.White, 10.dp.toPx(), screen(selected), style = Stroke(4.dp.toPx()))
            drawCircle(accent, 10.dp.toPx(), screen(selected), style = Stroke(2.dp.toPx()))
            drawCircle(accent, 3.dp.toPx(), screen(selected))
        }
        if (showCursor) {
            val at = screen(cursor)
            drawCircle(Color.Black, 16.dp.toPx(), at, style = Stroke(5.dp.toPx()))
            drawCircle(Color.White, 10.dp.toPx(), at, style = Stroke(3.dp.toPx()))
        }
    }
}

// Above the finger, or below it near the top edge, and always inside the plan.
private fun DrawScope.label(measurer: TextMeasurer, text: String, finger: Offset) {
    val pad = 8.dp.toPx()
    val words =
        measurer.measure(
            text,
            TextStyle(color = Color.White, fontSize = 16.sp),
            constraints = Constraints(maxWidth = max(1, (size.width - 4 * pad).toInt())),
        )
    val box = Size(words.size.width + 2 * pad, words.size.height + 2 * pad)
    val lift = LABEL_LIFT.toPx()
    val above = finger.y - lift - box.height
    val y = if (above >= pad) above else finger.y + lift
    val at =
        Offset(
            (finger.x - box.width / 2).coerceIn(pad, max(pad, size.width - box.width - pad)),
            y.coerceIn(pad, max(pad, size.height - box.height - pad)),
        )
    drawRoundRect(PLAN_INK, at, box, CornerRadius(pad))
    drawText(words, topLeft = at + Offset(pad, pad))
}

@Composable
fun Legend(layer: Layer, samples: List<Sample>) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LegendEnd(layer.poorWord, "${layer.poor.toInt()} ${layer.unit}", Alignment.Start)
        Canvas(Modifier.weight(1f).height(10.dp)) {
            drawRoundRect(
                Brush.horizontalGradient(
                    (0..4).map {
                        Color(
                            0xff000000.toInt() or
                                layer.rgb(layer.poor + (layer.good - layer.poor) * it / 4)
                        )
                    }
                ),
                cornerRadius = CornerRadius(30f),
            )
        }
        LegendEnd(layer.goodWord, "${layer.good.toInt()} ${layer.unit}", Alignment.End)
    }
    bandLabel(layer, samples)?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
}

@Suppress("FunctionNaming")
@Composable
private fun LegendEnd(word: String, value: String, align: Alignment.Horizontal) {
    Column(horizontalAlignment = align) {
        Text(word, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.labelMedium)
    }
}

// Surveys are named by position, as in Details.
private fun List<Survey>.number(s: Survey) = "#${indexOfFirst { it.id == s.id } + 1}"

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
internal fun CompareWith(
    surveys: List<Survey>,
    open: Survey,
    baseline: Survey?,
    pick: (String?) -> Unit,
) {
    val others = surveys.filter { it.id != open.id }
    if (others.isEmpty()) return
    Text("Compare with", style = MaterialTheme.typography.labelMedium)
    Choices(
        listOf("None") + others.map { surveys.number(it) },
        baseline?.let { surveys.number(it) } ?: "None",
    ) { label ->
        pick(others.find { surveys.number(it) == label }?.id)
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun ChangeLegend(layer: Layer, surveys: List<Survey>, after: Survey, before: Survey) {
    val name = "survey ${surveys.number(before)}"
    val full = layer.fullChange
    val unit = if (layer == Layer.Signal) "dB" else layer.unit
    val style = MaterialTheme.typography.labelMedium
    Text("Estimated change from $name to ${surveys.number(after)}", style = style)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Worse %+.0f %s".format(-full, unit), style = style)
        Text("No change", style = style)
        Text("Better %+.0f %s".format(full, unit), style = style)
    }
    Canvas(Modifier.fillMaxWidth().height(10.dp)) {
        drawRoundRect(
            Brush.horizontalGradient(
                listOf(-1f, -.5f, 0f, .5f, 1f).map {
                    Color(0xff000000.toInt() or layer.changeRgb(full * it))
                }
            ),
            cornerRadius = CornerRadius(30f),
        )
        var x = size.height
        while (x + size.height < size.width / 2 * (1 - Layer.STRIPED_CHANGE)) {
            for ((color, shift) in listOf(STRIPE_EDGE to 0f, STRIPE_INK to 1.5.dp.toPx())) {
                val from = Offset(x + shift, size.height)
                drawLine(
                    Color(color),
                    from,
                    from + Offset(size.height, -size.height),
                    1.5.dp.toPx(),
                )
            }
            x += 6.dp.toPx()
        }
    }
    val now = bandLabel(layer, after.samples)
    val then = bandLabel(layer, before.samples)
    if (now != null && then != null && now != then)
        Text("Bands differ. This survey: $now. ${name.replaceFirstChar { it.uppercase() }}: $then.")
    else now?.let { Text(it, style = style) }
    if (after.ssid != null && before.ssid != null && after.ssid != before.ssid)
        Text("These surveys are of different Wi-Fi networks.")
    else if (after.networkNotVerified || before.networkNotVerified)
        Text("Network not verified. These surveys may be of different Wi-Fi networks.")
}
