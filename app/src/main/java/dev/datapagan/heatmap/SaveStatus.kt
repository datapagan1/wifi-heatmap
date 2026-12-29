package dev.datapagan.heatmap

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
internal fun SaveStatus(vm: Maps) {
    val writes by vm.writes.collectAsStateWithLifecycle()
    val walkSaving by vm.walkSaving.collectAsStateWithLifecycle()
    FailedSaveBar(writes.values, !walkSaving, vm::retryFailedWrites)
}

@Suppress("FunctionNaming")
@Composable
internal fun FailedSaveBar(writes: Collection<FloorWrite>, canRetry: Boolean, retry: () -> Unit) {
    // Pending-only writes must not resize the canvas during drawing or periodic walk checkpoints.
    val unresolved = writes.filter { it.failed || it.retrying }
    if (unresolved.isNotEmpty()) {
        val failed = unresolved.any { it.failed }
        Surface(color = MaterialTheme.colorScheme.errorContainer) {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (failed)
                        "Unsaved changes: ${unresolved.joinToString { it.floor.name }}. Retry before closing."
                    else "Retrying save: ${unresolved.joinToString { it.floor.name }}…",
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = retry, enabled = canRetry && failed) { Text("Retry save") }
            }
        }
    }
}
