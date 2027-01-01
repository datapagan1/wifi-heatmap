package dev.datapagan.heatmap.walk

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.evidence.SQUARE
import dev.datapagan.heatmap.evidence.square
import kotlin.math.floor

private const val HINT_AFTER_MS = 3000L
private const val MS_PER_SECOND = 1000L
private const val EXACT_ALPHA = .4f
private const val SMOOTHED_ALPHA = .18f

/** What to do once no depth image was used for the walls for a while, or null. */
internal fun depthHint(ageMs: Long?): String? =
    ageMs
        ?.takeIf { it >= HINT_AFTER_MS }
        ?.let { "No new depth used for ${it / MS_PER_SECOND} s. Step sideways, facing a wall." }

/**
 * Marks the squares with depth evidence, paler where only smoothed depth reached. A mark means that
 * depth reached some of the square, not that a wall was found or the square was covered.
 *
 * @param at the AR X/Z drawn at the centre, [scale] pixels per metre.
 * @param seen the exact and the smoothed squares. Only those on the canvas are looked up.
 */
internal fun DrawScope.drawSeen(
    at: Pt,
    scale: Float,
    seen: Pair<Set<Long>, Set<Long>>,
    ink: Color,
) {
    val side = SQUARE * scale
    fun first(middle: Float, length: Float) = floor((middle - length / 2 / scale) / SQUARE).toInt()
    fun squares(first: Int, length: Float) = first..first + (length / side).toInt() + 1
    for (x in squares(first(at.x, size.width), size.width)) for (z in
        squares(first(at.y, size.height), size.height)) {
        val key = square(x, z)
        val alpha =
            when (key) {
                in seen.first -> EXACT_ALPHA
                in seen.second -> SMOOTHED_ALPHA
                else -> continue
            }
        val corner = Offset((x * SQUARE - at.x) * scale, (z * SQUARE - at.y) * scale)
        drawRect(ink.copy(alpha), center + corner, Size(side, side))
    }
}
