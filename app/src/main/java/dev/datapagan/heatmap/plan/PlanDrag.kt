package dev.datapagan.heatmap.plan

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChanged

/** One finger on the plan. [begin] returns false to pan instead. */
internal interface PlanDrag {
    fun begin(at: Offset): Boolean

    fun move(to: Offset)

    fun end(keep: Boolean)
}

/**
 * One finger draws or moves if [drag] accepts it, else pans. Two fingers always pan and zoom, and
 * undo what the first finger had begun.
 */
internal suspend fun PointerInputScope.detectPlanGestures(
    drag: PlanDrag,
    transform: (centroid: Offset, pan: Offset, zoom: Float) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    var editing = false
    var moving = false
    try {
        do {
            val event = awaitPointerEvent()
            val fingers = event.changes.count { it.pressed }
            val at = event.changes.first().position
            if (fingers > 1) {
                if (editing) drag.end(false)
                editing = false
                moving = true
            } else if (
                !moving && (at - down.position).getDistance() > viewConfiguration.touchSlop
            ) {
                moving = true
                editing = drag.begin(down.position)
            }
            if (moving) {
                if (editing) drag.move(at) else event.transform(transform)
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (fingers > 0)
        if (editing) drag.end(true)
        editing = false
    } finally {
        if (editing) drag.end(false) // Interrupted, for example by a call.
    }
}

private fun PointerEvent.transform(apply: (Offset, Offset, Float) -> Unit) {
    val centroid = calculateCentroid(useCurrent = false)
    if (centroid != Offset.Unspecified) apply(centroid, calculatePan(), calculateZoom())
}
