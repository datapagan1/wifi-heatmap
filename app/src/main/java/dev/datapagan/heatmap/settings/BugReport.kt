package dev.datapagan.heatmap.settings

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
import androidx.compose.material3.TextButton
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
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.PageColumn
import dev.datapagan.heatmap.walk.WalkSupport
import dev.datapagan.heatmap.walk.knownDepthSupport
import dev.datapagan.heatmap.walk.knownWalkSupport

// Keeps the saved draft well inside Android's saved-state size limit.
internal const val MAX_REPORT_CHARS = 20_000

private const val TOO_LONG =
    "That change was not made: the report would be over 20,000 characters. Add less text."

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
    return "What happened:\n\n\nWhat I expected:\n\n\nSteps to reproduce:\n\n\n" +
        "App version: ${app.versionName}\n" +
        "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
        "Phone: ${Build.MANUFACTURER} ${Build.MODEL}\n" +
        "AR support: $ar\n" +
        "Depth support: $depth"
}

internal fun issueUrl(body: String) =
    "https://github.com/datapagan1/wifi-heatmap/issues/new?title=Bug%20report&body=" +
        Uri.encode(body)

@Suppress("FunctionNaming")
@Composable
internal fun BugReportPage(draft: String?, change: (String?) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val text = draft ?: bugReportTemplate(context)
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    fun launch(intent: Intent, failure: String) {
        problem =
            try {
                context.startActivity(intent)
                null
            } catch (_: ActivityNotFoundException) {
                failure
            }
    }
    PageColumn {
        Header("Report a bug", back)
        Text(
            "GitHub issues are public. Open on GitHub sends the text below to GitHub and needs " +
                "a GitHub account to post. Share or copy does not. Remove anything private first."
        )
        OutlinedTextField(
            text,
            {
                // Refused whole: cutting it would lose the end of a paste without a word.
                val fits = it.length <= MAX_REPORT_CHARS
                if (fits) change(it)
                problem = if (fits) null else TOO_LONG
            },
            Modifier.fillMaxWidth(),
            label = { Text("Report text") },
        )
        problem?.let {
            Text(
                it,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
        }
        ReportButtons(text, ::launch)
        TextButton(
            {
                change(null)
                problem = null
            },
            enabled = draft != null,
        ) {
            Text("Discard my text")
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ReportButtons(text: String, launch: (Intent, String) -> Unit) {
    val url = issueUrl(text)
    val tooLong = url.length > MAX_ISSUE_URL_CHARS
    if (tooLong)
        Text(
            "Too long for a GitHub link. Shorten it, or use Share or copy and paste it " +
                "into a new issue.",
            color = MaterialTheme.colorScheme.error,
        )
    Button(
        {
            launch(
                Intent(Intent.ACTION_VIEW, url.toUri()),
                "No browser found. Your text is still here; use Share or copy.",
            )
        },
        Modifier.fillMaxWidth(),
        enabled = !tooLong,
    ) {
        Text("Open on GitHub")
    }
    OutlinedButton(
        {
            val send =
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            launch(
                Intent.createChooser(send, null),
                "No app to share with was found. Your text is still here.",
            )
        },
        Modifier.fillMaxWidth(),
    ) {
        Text("Share or copy")
    }
}
