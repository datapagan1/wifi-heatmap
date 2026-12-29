package dev.datapagan.heatmap

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.core.net.toUri

// Keeps the saved draft well inside Android's saved-state size limit.
private const val MAX_REPORT_CHARS = 20_000

// GitHub rejects very long addresses, and signing in wraps and re-encodes this one.
internal const val MAX_ISSUE_URL_CHARS = 6000

// Only app, system and hardware facts go in here. Never add survey or floor data.
internal fun bugReportTemplate(context: Context): String {
    val app = context.packageManager.getPackageInfo(context.packageName, 0)
    val ar =
        when (knownWalkSupport) {
            WalkSupport.Supported -> "supported"
            WalkSupport.Unsupported -> "not supported"
            else -> "unknown"
        }
    val depth = knownDepthSupport?.let { if (it) "supported" else "not supported" } ?: "unknown"
    return "What happened:\n\n\nWhat I expected:\n\n\n" +
        "App version: ${app.versionName}\n" +
        "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
        "Phone: ${Build.MANUFACTURER} ${Build.MODEL}\n" +
        "AR support: $ar\n" +
        "Depth support: $depth"
}

internal fun issueUrl(body: String) =
    "https://github.com/datapagan1/wifi-heatmap/issues/new?body=" + Uri.encode(body)

@Suppress("FunctionNaming")
@Composable
internal fun BugReportPage(draft: String?, change: (String) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val text = draft ?: bugReportTemplate(context)
    var noBrowser by rememberSaveable { mutableStateOf(false) }
    val url = issueUrl(text)
    val tooLong = url.length > MAX_ISSUE_URL_CHARS
    PageColumn {
        Header("Report a bug", back)
        Text(
            "GitHub issues are public. Open on GitHub sends the text below to GitHub and needs " +
                "a GitHub account to post. Share or copy does not. Remove anything private first."
        )
        OutlinedTextField(
            text,
            { change(it.take(MAX_REPORT_CHARS)) },
            Modifier.fillMaxWidth(),
            label = { Text("Report text") },
        )
        if (tooLong)
            Text(
                "Too long for a GitHub link. Shorten it, or use Share or copy and paste it " +
                    "into a new issue.",
                color = MaterialTheme.colorScheme.error,
            )
        Button(
            {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                    noBrowser = false
                } catch (_: ActivityNotFoundException) {
                    noBrowser = true
                }
            },
            Modifier.fillMaxWidth(),
            enabled = !tooLong,
        ) {
            Text("Open on GitHub")
        }
        OutlinedButton(
            {
                val send =
                    Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, text)
                context.startActivity(Intent.createChooser(send, null))
            },
            Modifier.fillMaxWidth(),
        ) {
            Text("Share or copy")
        }
        if (noBrowser)
            Text(
                "No browser found. Your text is still here; use Share or copy.",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
    }
}
