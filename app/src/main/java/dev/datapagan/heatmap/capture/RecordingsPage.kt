package dev.datapagan.heatmap.capture

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.datapagan.heatmap.CandidateKind
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.PageColumn
import dev.datapagan.heatmap.report
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SHORT_ID = 8
private const val PERCENT = 100

/** The one export in progress: which run, and how many of its bytes are written. */
internal data class RecordingExport(val run: String, val done: Long, val total: Long) {
    val fraction
        get() = if (total > 0) (done.toFloat() / total).coerceAtMost(1f) else 0f
}

// Main thread, as is every change to what it reads, so that no action can start in between.
internal fun Maps.inUse(run: File, includeCandidateSave: Boolean = true) =
    run.name in activeRecordings.value ||
        run.name in recordingDeletions.value ||
        recordingExport.value?.run == run.name ||
        comparisonRun.value == run.name ||
        (includeCandidateSave && candidateSavingRun.value == run.name) ||
        // Neither a link nor anything but a direct child.
        run.canonicalFile != File(recordingsDirectory(app).canonicalFile, run.name)

/**
 * Writes [run] as a ZIP to the picked document. A failed or cancelled export removes the document.
 * Runs in viewModelScope and reports through vm.error, so the outcome outlives the activity.
 */
internal fun Maps.exportRecording(uri: Uri, run: File) {
    val refused = inUse(run) || recordingExport.value != null || comparisonRun.value != null
    if (!refused) recordingExport.value = RecordingExport(run.name, 0, 0)
    val job = viewModelScope.launch {
        val result = runCatching {
            check(!refused)
            withContext(Dispatchers.IO) {
                val total = run.listFiles().orEmpty().sumOf { it.length() }
                app.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                    zipRecording(run, out) {
                        ensureActive()
                        recordingExport.value = RecordingExport(run.name, it, total)
                    }
                }
            }
        }
        withContext(NonCancellable) {
            var outcome = "Recording exported."
            result.onFailure {
                val removed =
                    withContext(Dispatchers.IO) {
                        runCatching {
                                DocumentsContract.deleteDocument(app.contentResolver, uri)
                            }
                            .getOrDefault(false)
                    }
                outcome =
                    (if (it is CancellationException) "Export cancelled. "
                    else "Could not export the recording. ") +
                        if (removed) "The partial file was removed."
                        else "Delete the partial file where you saved it."
            }
            if (!refused) recordingExport.value = null
            report(outcome)
        }
    }
    if (!refused) recordingExportJob = job
}

/** Removes one run that is not being recorded, exported or deleted. Main thread. */
internal suspend fun Maps.deleteRecording(run: File) {
    val free = !inUse(run)
    if (free) recordingDeletions.update { it + run.name }
    val deleted =
        try {
            free &&
                withContext(Dispatchers.IO) {
                    runCatching {
                            val derived = comparisonDirectory(app.noBackupFilesDir, run)
                            (!derived.exists() || derived.deleteRecursively()) &&
                                run.deleteRecursively()
                        }
                        .getOrDefault(false)
                }
        } finally {
            if (free) recordingDeletions.update { it - run.name }
        }
    if (!deleted) report("Could not delete the recording.") // Waits for the user.
}

private fun SavedRecording.title() =
    startedMs?.let { DateFormat.getDateTimeInstance().format(Date(it)) }
        ?: "Unknown date (${directory.name.take(SHORT_ID)})"

private fun SavedRecording.fileName() =
    "recording " +
        (startedMs?.let { SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date(it)) }
            ?: directory.name.take(SHORT_ID)) +
        ".zip"

private fun SavedRecording.details() =
    listOfNotNull(
            when (state) {
                RunState.COMPLETE -> "Complete"
                RunState.STORAGE_FULL -> "Stopped: storage ran out"
                RunState.INCOMPLETE -> "Incomplete"
                RunState.DAMAGED -> "Damaged details"
            },
            durationMs?.let(::timeText),
            sizeText(bytes),
        )
        .joinToString(" · ")

@Suppress("FunctionNaming", "LongMethod") // One list, reservations and its dialogs.
@Composable
internal fun RecordingsList(
    vm: Maps,
    back: () -> Unit,
    preview: ((File, CandidateKind) -> Unit)?,
    models: (() -> Unit)? = null,
    compare: ((File) -> Unit)? = null,
) {
    val root = remember(vm) { recordingsDirectory(vm.app) }
    val active by activeRecordings.collectAsStateWithLifecycle()
    val removing by vm.recordingDeletions.collectAsStateWithLifecycle()
    val export by vm.recordingExport.collectAsStateWithLifecycle()
    val saving by vm.candidateSavingRun.collectAsStateWithLifecycle()
    val comparing by vm.comparisonRun.collectAsStateWithLifecycle()
    var runs by remember { mutableStateOf<List<SavedRecording>?>(null) }
    var deletions by remember { mutableIntStateOf(0) }
    var warning by rememberSaveable { mutableStateOf("") }
    var exporting by rememberSaveable { mutableStateOf("") }
    var deleting by rememberSaveable { mutableStateOf("") }
    val pick =
        rememberLauncherForActivityResult(CreateDocument("application/zip")) { uri ->
            if (uri != null) vm.exportRecording(uri, File(root, exporting))
            exporting = ""
        }
    LaunchedEffect(active, deletions) {
        runs = withContext(Dispatchers.IO) { listRecordings(root) }
    }
    val canCompare =
        comparing == null &&
            active.isEmpty() &&
            removing.isEmpty() &&
            saving == null &&
            export == null
    PageColumn {
        Header("Recordings", back)
        models?.let {
            TextButton(
                it,
                enabled = canCompare,
            ) {
                Text("Learned depth models")
            }
        }
        if (runs == null) Text("Loading…")
        else if (runs?.isEmpty() == true)
            Text("No recordings. Start one with Record data during a walk.")
        runs?.forEach { run ->
            val id = run.directory.name
            RecordingEntry(
                run,
                busy = recordingBusy(id, active, removing, saving, comparing),
                export = export,
                cancel = { vm.recordingExportJob?.cancel() },
                save = { warning = id },
                preview = preview?.let { choose -> { kind -> choose(run.directory, kind) } },
                compare = compare?.takeIf { canCompare }?.let { { it(run.directory) } },
                delete = { deleting = id },
            )
        }
    }
    runs
        ?.find { it.directory.name == warning }
        ?.let { run ->
            ExportWarning({ warning = "" }) {
                warning = ""
                exporting = run.directory.name
                pick.launch(run.fileName())
            }
        }
    runs
        ?.find { it.directory.name == deleting }
        ?.let { run ->
            DeleteWarning(run, { deleting = "" }) {
                deleting = ""
                vm.viewModelScope.launch {
                    vm.deleteRecording(run.directory)
                    deletions++
                }
            }
        }
}

@Suppress("FunctionNaming")
@Composable
private fun DeleteWarning(run: SavedRecording, dismiss: () -> Unit, delete: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Delete recording?") },
        text = {
            Text(
                "${run.title()}, ${sizeText(run.bytes)}. This also deletes local comparison packages. " +
                    "This cannot be undone.",
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { TextButton(delete) { Text("Delete") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}

@Suppress("FunctionNaming", "LongParameterList") // One list entry and actions.
@Composable
private fun RecordingEntry(
    run: SavedRecording,
    busy: String?,
    export: RecordingExport?,
    cancel: () -> Unit,
    save: () -> Unit,
    preview: ((CandidateKind) -> Unit)?,
    compare: (() -> Unit)?,
    delete: () -> Unit,
) {
    val title = run.title()
    val mine = export?.takeIf { it.run == run.directory.name }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider()
        Text(
            title,
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        Text(busy ?: run.details())
        if (mine != null) {
            LinearProgressIndicator({ mine.fraction }, Modifier.fillMaxWidth())
            Text("Exporting… ${(mine.fraction * PERCENT).toInt()}%")
            TextButton(cancel) { Text("Cancel export") }
        } else
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    save,
                    Modifier.semantics { contentDescription = "Export recording of $title" },
                    enabled = busy == null && export == null,
                ) {
                    Text("Export")
                }
                if (preview != null)
                    CandidateKind.entries.forEach { kind ->
                        TextButton(
                            { preview(kind) },
                            Modifier.semantics {
                                contentDescription = "Preview ${kind.label} for recording of $title"
                            },
                            enabled =
                                busy == null && export == null && run.state != RunState.DAMAGED,
                        ) {
                            Text("Preview ${kind.label}")
                        }
                    }
                if (compare != null && run.state == RunState.COMPLETE)
                    TextButton(
                        compare,
                        Modifier.testTag("recording-compare-${run.directory.name}").semantics {
                            contentDescription = "Compare recording of $title"
                        },
                        enabled = busy == null && export == null,
                    ) {
                        Text("Compare recording")
                    }
                TextButton(
                    delete,
                    Modifier.semantics { contentDescription = "Delete recording of $title" },
                    enabled = busy == null,
                ) {
                    Text("Delete")
                }
            }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ExportWarning(dismiss: () -> Unit, choose: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Export this recording?") },
        text = {
            Text(
                "The ZIP file is not encrypted. It can contain video of your home, its shape, the " +
                    "names and IDs of your network and of nearby ones, times and details of " +
                    "this phone. Anyone who has the file can read it.",
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(choose) { Text("Choose location") }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
    )
}
