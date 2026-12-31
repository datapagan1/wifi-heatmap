package dev.datapagan.heatmap.tracking

import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.datapagan.heatmap.walk.Walk

@Suppress("FunctionNaming") // Compose UI entry point.
@Composable
internal fun LoopCheckControls(
    loop: LoopCheck,
    walk: Walk,
    enabled: Boolean,
    change: (LoopCheck) -> Unit,
) {
    TextButton(
        {
            val now = SystemClock.elapsedRealtime()
            val tracking = walk.latestTracking
            val epoch = walk.trackingGeneration
            change(
                if (loop.mark == null) loop.start(tracking, epoch, now)
                else loop.returned(tracking, epoch, now)
            )
        },
        enabled = enabled,
    ) {
        Text(if (loop.mark == null) "Mark loop start" else "Mark loop return")
    }
    if (loop.mark != null) {
        Text(
            "Walk a loop, return to the same physical mark and phone height, then mark the return.",
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton({ change(loop.cancel("user canceled")) }, enabled = enabled) {
            Text("Cancel loop check")
        }
    } else loop.report?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
