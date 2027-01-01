package dev.datapagan.heatmap.walk

import android.animation.ValueAnimator
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

private const val SWEEP_MS = 3500
private const val HALF_VIEW = .35f
private const val HALF_PHONE = .09f
private const val VIEW_ALPHA = .35f
private const val UP = -1.5708f

/**
 * Shows how to move the phone while mapping. The pictures illustrate the movement only: they
 * promise neither an angle nor that a wall was seen.
 *
 * @param started the walk has begun, so closing only returns to it.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ScanGuide(started: Boolean, close: () -> Unit) {
    val moved = sweep()
    AlertDialog(
        onDismissRequest = close,
        title = { Text("How to scan walls") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Step(
                    "From above",
                    "Face a wall and step slowly sideways. Turning on the spot gives little depth.",
                ) {
                    val wall = at(x = 0f, y = .1f)
                    clipRect(top = wall.y) {
                        phone(at(x = .3f, y = .85f), UP, it.copy(VIEW_ALPHA / 2))
                        phone(at(x = .3f + .4f * moved.value, y = .85f), UP, it)
                    }
                    line(wall, at(x = 1f, y = .1f), it)
                }
                Step(
                    "From the side",
                    "Tilt gently between the floor and the wall. Keep each view overlapping.",
                ) {
                    val corner = at(x = .9f, y = .9f)
                    clipRect(right = corner.x, bottom = corner.y) {
                        phone(at(x = .2f, y = .35f), angle = .8f, it.copy(VIEW_ALPHA / 2))
                        phone(at(x = .2f, y = .35f), angle = .8f - .8f * moved.value, it)
                    }
                    line(at(x = 0f, y = .9f), corner, it)
                    line(at(x = .9f, y = 0f), corner, it)
                }
                Text(
                    "Show corners and doorways from two sides. Watch where you walk, not the screen."
                )
            }
        },
        confirmButton = { TextButton(close) { Text(if (started) "Done" else "Start mapping") } },
    )
}

/** Runs back and forth between 0 and 1, or stands still if the user turned animations off. */
@Composable
private fun sweep(): State<Float> =
    if (ValueAnimator.areAnimatorsEnabled())
        rememberInfiniteTransition(label = "scan")
            .animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(SWEEP_MS), RepeatMode.Reverse),
                label = "sweep",
            )
    else remember { mutableFloatStateOf(1f / 2) }

/** The text says all that the picture shows, so the picture needs no description. */
@Suppress("FunctionNaming")
@Composable
private fun Step(view: String, text: String, draw: DrawScope.(Color) -> Unit) {
    val ink = MaterialTheme.colorScheme.primary
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.size(96.dp)) { draw(ink) }
            Text(view, style = MaterialTheme.typography.labelSmall)
        }
        Text(text, Modifier.weight(1f))
    }
}

private fun DrawScope.at(x: Float, y: Float) = Offset(x * size.width, y * size.height)

private fun DrawScope.line(a: Offset, b: Offset, ink: Color) =
    drawLine(ink, a, b, 4.dp.toPx(), StrokeCap.Round)

/** A phone at [eye] and what it sees in the direction [angle], in radians clockwise from right. */
private fun DrawScope.phone(eye: Offset, angle: Float, ink: Color) {
    fun ray(turn: Float, length: Float) =
        eye + Offset(cos(angle + turn), sin(angle + turn)) * (length * size.width)
    val view =
        Path().apply {
            moveTo(eye.x, eye.y)
            for (turn in listOf(-HALF_VIEW, HALF_VIEW)) ray(turn, length = 2f).let {
                lineTo(it.x, it.y)
            }
            close()
        }
    drawPath(view, ink, alpha = VIEW_ALPHA)
    line(ray(UP, HALF_PHONE), ray(-UP, HALF_PHONE), ink)
}
