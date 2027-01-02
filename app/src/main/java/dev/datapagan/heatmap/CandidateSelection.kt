package dev.datapagan.heatmap

import android.content.pm.ApplicationInfo
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewModelScope
import dev.datapagan.heatmap.capture.CandidatePreviewPage
import dev.datapagan.heatmap.capture.CoveragePreviewPage
import dev.datapagan.heatmap.capture.RecordingsList
import dev.datapagan.heatmap.capture.inUse
import dev.datapagan.heatmap.capture.recordingsDirectory
import dev.datapagan.heatmap.reconstruction.LearnedModelsPage
import dev.datapagan.heatmap.reconstruction.MeasuredComparisonPage
import java.io.File
import kotlinx.coroutines.launch

private data class CandidateRequest(val run: File, val uri: Uri, val kind: CandidateKind)

private data class CandidateSelection(
    val request: CandidateRequest?,
    val choose: (File, CandidateKind) -> Unit,
    val close: () -> Unit,
)

@Composable
private fun rememberCandidateSelection(vm: Maps, root: File): CandidateSelection {
    var selected by rememberSaveable { mutableStateOf("") }
    var location by rememberSaveable { mutableStateOf<String?>(null) }
    var kind by rememberSaveable { mutableStateOf(CandidateKind.PLAN) }
    val close = {
        selected = ""
        location = null
    }
    val picker =
        rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
            val run = File(root, selected)
            if (uri == null) close()
            else if (selected.isEmpty() || !run.isDirectory || vm.inUse(run)) {
                close()
                vm.viewModelScope.launch { vm.report("Recording is not available for preview.") }
            } else location = uri.toString()
        }
    val request = location?.let { CandidateRequest(File(root, selected), Uri.parse(it), kind) }
    return CandidateSelection(
        request,
        { run, requested ->
            if (!vm.inUse(run)) {
                selected = run.name
                kind = requested
                picker.launch(null)
            }
        },
        close,
    )
}

@Suppress("FunctionNaming")
@Composable
internal fun RecordingsPage(vm: Maps, back: () -> Unit) {
    val context = LocalContext.current
    val root = remember { recordingsDirectory(context) }
    val candidate = rememberCandidateSelection(vm, root)
    val request = candidate.request
    var comparison by remember { mutableStateOf<File?>(null) }
    var models by rememberSaveable { mutableStateOf(false) }
    val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    if (!debug) RecordingsList(vm, back, null)
    else if (models) LearnedModelsPage { models = false }
    else if (comparison != null)
        MeasuredComparisonPage(vm, requireNotNull(comparison)) { comparison = null }
    else if (request == null)
        RecordingsList(vm, back, candidate.choose, models = { models = true }) { comparison = it }
    else if (vm.inUse(request.run, includeCandidateSave = false) || !request.run.isDirectory) {
        BackHandler(onBack = candidate.close)
        PageColumn {
            Header("Recording preview", candidate.close)
            Text("Recording is not available for preview.")
        }
    } else
        when (request.kind) {
            CandidateKind.PLAN ->
                CandidatePreviewPage(vm, request.run, request.uri, candidate.close)
            CandidateKind.COVERAGE -> CoveragePreviewPage(request.run, request.uri, candidate.close)
        }
}
