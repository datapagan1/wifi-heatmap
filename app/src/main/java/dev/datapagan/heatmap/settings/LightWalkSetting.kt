package dev.datapagan.heatmap.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Toggle

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
internal fun LightWalkSetting(p: Prefs, save: (Prefs) -> Unit) {
    Toggle("Light camera walk", p.lightWalk) { save(p.copy(lightWalk = it)) }
    Text(
        "For testing lost tracking. Measures signal only: no walls, depth, dots, ping or recording.",
        style = MaterialTheme.typography.bodySmall,
    )
}
