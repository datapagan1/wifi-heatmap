package dev.datapagan.heatmap.capture

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.PageColumn
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Debug-only, source-bound summary; there is no geometry or acceptance action. */
@Suppress("FunctionNaming")
@Composable
internal fun CoveragePreviewPage(source: File, uri: Uri, back: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    var band by rememberSaveable(source, uri) { mutableIntStateOf(0) }
    var result by remember(source, uri, band) { mutableStateOf<ReadCoveragePackage?>(null) }
    var loading by remember(source, uri, band) { mutableStateOf(true) }
    LaunchedEffect(source, uri, band) {
        result =
            withContext(Dispatchers.IO) {
                previewCoverageRead {
                    readCoveragePackage(
                        source,
                        DocumentCandidateTree(resolver, uri),
                        expectedSegment = null,
                        band = band,
                    ) {
                        ensureActive()
                    }
                }
            }
        loading = false
    }
    BackHandler(onBack = back)
    PageColumn {
        Header("RAW coverage preview", back)
        val checked = result
        if (loading) {
            Text("Checking the recording and coverage files…")
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(back) { Text("Cancel verification") }
        } else if (checked == null) {
            Text("Could not verify this coverage package. No changes were made.")
        } else {
            CoverageSummary(checked)
            CoverageBandPicker(checked, { band = it })
        }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun CoverageBandPicker(value: ReadCoveragePackage, choose: (Int) -> Unit) {
    val count = value.metadata.grid.shape.ny
    var entry by remember(value) { mutableStateOf(value.band.toString()) }
    val next = entry.toIntOrNull()
    OutlinedTextField(
        value = entry,
        onValueChange = { entry = it },
        label = { Text("Height band (0–${count - 1})") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
    Text("Changing bands rechecks the recording and package; large recordings can take time.")
    TextButton(
        onClick = { next?.let(choose) },
        enabled = next != null && next in 0 until count && next != value.band,
    ) {
        Text("Verify selected band")
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun CoverageSummary(value: ReadCoveragePackage) {
    val metadata = value.metadata
    Text("Reported observations, not a confirmed map", style = MaterialTheme.typography.titleMedium)
    Text("Recording segment ${metadata.source.segment} · source RAW")
    Text(
        if (value.sourceIndex == CandidateSourceIndex.RECOVERED_UNVERIFIED)
            "Recovered source: selected indices are unverified."
        else "Source fingerprints and complete index counts matched."
    )
    Text(
        "Coverage row bytes matched the declared digest. Grid placement, thresholds and RAW " +
            "picture/pixel selection are producer-reported, not independently replayed."
    )
    Text(
        "Reported pictures: ${metadata.selection.pictures} · RAW confidence threshold " +
            "${metadata.minConfidence}"
    )
    Text("Grid: ${metadata.grid.shape.nx} × ${metadata.grid.shape.ny} × ${metadata.grid.shape.nz}")
    Text("Entire grid · cells", style = MaterialTheme.typography.titleMedium)
    CoverageCounts(value.counts.all)
    val (low, high) = metadata.grid.height(value.band)
    Text(
        String.format(Locale.ROOT, "Band %d · anchor Y %.2f–%.2f m · cells", value.band, low, high),
        style = MaterialTheme.typography.titleMedium,
    )
    CoverageCounts(value.counts.band)
    Text("Unknown is not free space. Conflicting cells report both kinds of evidence.")
    Text("Not a registration or accuracy check. No floor or recording has changed.")
}

@Suppress("FunctionNaming")
@Composable
private fun CoverageCounts(counts: CoverageCellCounts) {
    Text("Surface only: ${counts.surface} · free only: ${counts.free}")
    Text("Conflicting: ${counts.conflicting} · unknown: ${counts.unknown}")
}
