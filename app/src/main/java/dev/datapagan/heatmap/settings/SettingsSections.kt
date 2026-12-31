package dev.datapagan.heatmap.settings

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import dev.datapagan.heatmap.Choices
import dev.datapagan.heatmap.Page
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Toggle

@Suppress("FunctionNaming")
@Composable
internal fun SettingsAppearance(p: Prefs, save: (Prefs) -> Unit) {
    Text("Appearance", style = MaterialTheme.typography.titleLarge)
    Choices(listOf("System", "Light", "Dark", "OLED Black"), p.theme) {
        save(p.copy(theme = it))
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        Toggle("Wallpaper colors", p.dynamic) { save(p.copy(dynamic = it)) }
}

@Suppress("FunctionNaming")
@Composable
internal fun SettingsPrivacy(
    p: Prefs,
    save: (Prefs) -> Unit,
    open: (Page) -> Unit,
) {
    Text("Privacy", style = MaterialTheme.typography.titleLarge)
    Toggle("Record and export access point IDs and test destinations", p.identifiers) {
        save(p.copy(identifiers = it))
    }
    Text(
        "Location permission is optional. Android may hide the Wi-Fi name without it; readings " +
            "still work and the survey is marked network not verified. If available, the name is " +
            "stored privately to distinguish networks, not exported. The app does not collect " +
            "Android location coordinates. Enabling this option also saves access point IDs " +
            "and test destinations and includes them in CSV. Data recordings save network " +
            "names and IDs whatever this setting is."
    )
    TextButton({ open(Page.Recordings) }) { Text("Recordings") }
    Text("Camera mapping privacy", style = MaterialTheme.typography.titleMedium)
    ArPrivacyNotice()
    TextButton({ open(Page.Notices) }) { Text("Open-source notices") }
    TextButton({ open(Page.Report) }) { Text("Report a bug") }
    val context = LocalContext.current
    val app = context.packageManager.getPackageInfo(context.packageName, 0)
    Text("Version ${app.versionName}", style = MaterialTheme.typography.bodySmall)
}
