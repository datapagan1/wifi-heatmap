package dev.datapagan.heatmap.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler

// Google ARCore privacy requirements: https://developers.google.com/ar/develop/privacy-requirements
@Suppress("FunctionNaming")
@Composable
internal fun ArPrivacyNotice() {
    val browser = LocalUriHandler.current
    Text(
        "Camera mapping uses Google Play Services for AR (ARCore), provided by Google and " +
            "governed by the Google Privacy Policy."
    )
    Text(
        "Google collects account or device identifiers, performance diagnostics and ARCore " +
            "usage data. WiFi Heatmap saves camera video only when you record data. Draw and " +
            "Import do not require the AR runtime."
    )
    TextButton({
        browser.openUri("https://play.google.com/store/apps/details?id=com.google.ar.core")
    }) {
        Text("Google Play Services for AR")
    }
    TextButton({ browser.openUri("https://policies.google.com/privacy") }) {
        Text("Google Privacy Policy")
    }
    TextButton({ browser.openUri("https://developers.google.com/ar/develop/terms") }) {
        Text("ARCore terms")
    }
}
