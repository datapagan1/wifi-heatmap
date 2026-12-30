package dev.datapagan.heatmap

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
internal fun LightWalkSetting(p: Prefs, save: (Prefs) -> Unit) {
    Toggle("Light camera walk", p.lightWalk) { save(p.copy(lightWalk = it)) }
    Text(
        "For testing lost tracking. Measures signal only: no walls, depth, dots, ping or recording.",
        style = MaterialTheme.typography.bodySmall,
    )
    Toggle("IMU listener experiment", p.imuExperiment) { save(p.copy(imuExperiment = it)) }
    Text(
        "For testing tracking on the next walk. Requests 125 Hz motion listeners; " +
            "counts events only, stores no sensor values.",
        style = MaterialTheme.typography.bodySmall,
    )
}
