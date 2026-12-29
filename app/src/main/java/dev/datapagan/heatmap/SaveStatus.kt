package dev.datapagan.heatmap

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
    if (writes.isNotEmpty()) {
        val failed = writes.values.filter { it.failed }
        Surface(
            color =
                if (failed.isEmpty()) MaterialTheme.colorScheme.surfaceContainer
                else MaterialTheme.colorScheme.errorContainer
        ) {
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (failed.isEmpty()) "Saving changes…"
                    else
                        "Unsaved changes: ${failed.joinToString { it.floor.name }}. Retry before closing.",
                    Modifier.weight(1f),
                    color =
                        if (failed.isEmpty()) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (failed.isNotEmpty())
                    TextButton(onClick = vm::retryFailedWrites, enabled = !walkSaving) {
                        Text("Retry save")
                    }
            }
        }
    }
}
