package dev.datapagan.heatmap.capture

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.PageColumn
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val ENGINE_LABEL = 100
private const val ENGINE_VERSION_LABEL = 40
private const val PERCENT = 100.0

@Suppress("FunctionNaming")
@Composable
internal fun CandidatePreviewPage(vm: Maps, source: File, uri: Uri, back: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    var result by remember(source, uri) { mutableStateOf<CandidatePlanRead?>(null) }
    LaunchedEffect(source, uri) {
        result =
            withContext(Dispatchers.IO) {
                previewCandidateRead {
                    readCandidateTreePlan(
                        source,
                        DocumentCandidateTree(resolver, uri),
                        expectedSegment = null,
                    ) {
                        ensureActive()
                    }
                }
            }
    }
    BackHandler(onBack = back)
    PageColumn {
        Header("Reconstructed plan preview", back)
        when (val value = result) {
            null -> {
                Text("Checking the files…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(back) { Text("Cancel verification") }
            }
            CandidatePlanRead.Invalid ->
                Text(
                    "Could not verify this candidate for the selected recording. No changes were made."
                )
            CandidatePlanRead.NoMetricPlan ->
                Text(
                    "No metric plan was declared. An appearance or surface result is not a floor plan."
                )
            is CandidatePlanRead.FingerprintChecked -> {
                CandidatePlanContent(value)
                val saving by vm.candidateSavingRun.collectAsStateWithLifecycle()
                val floors by vm.floors.collectAsStateWithLifecycle()
                CandidateAcceptanceAction(value, floors != null && saving == null) {
                    vm.saveCandidateCopy(source, value)
                }
                if (saving == source.name) {
                    Text("Checking recording before saving…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton({ vm.candidateSaveJob?.cancel() }) { Text("Cancel save") }
                }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun CandidatePlanContent(value: CandidatePlanRead.FingerprintChecked) {
    val manifest = value.manifest
    val artifact = manifest.artifacts.single { it.kind == "wall_proposals" }
    val bounds = remember(value.plan) { value.plan.previewBounds() }
    Text("Estimated plan, not confirmed", style = MaterialTheme.typography.titleMedium)
    Text("Recording segment " + manifest.source.segment + " · result " + manifest.result.status)
    Text(
        "Engine: " +
            manifest.result.engine.take(ENGINE_LABEL) +
            " " +
            manifest.result.version.take(ENGINE_VERSION_LABEL)
    )
    Text(
        if (artifact.evidence == "learned_assisted") "Learned-assisted geometry"
        else "Measured-source geometry; reconstructed, not confirmed walls."
    )
    comparisonPreviewDetails(manifest.result, artifact).forEach { Text(it) }
    Text(
        "Pose basis: " +
            manifest.result.poseBasis +
            if (manifest.result.coordinateFrame == null) " · anchor-relative metres"
            else " · gravity-aligned anchor-relative metres"
    )
    Text(
        if (value.sourceIndex == CandidateSourceIndex.RECOVERED_UNVERIFIED)
            "Recovered source: selected indices are unverified."
        else "Source fingerprints and complete index counts matched."
    )
    Text(
        "Not a full payload, registration or accuracy check. Preview does not modify any floor or recording."
    )
    if (bounds == null) Text("No wall or door candidates.")
    else {
        Text(
            String.format(
                Locale.ROOT,
                "Candidate extent: %.2f m × %.2f m · +X right, +Z down",
                bounds.width,
                bounds.depth,
            )
        )
        CandidatePlanDrawing(value.plan, bounds, manifest.result.coordinateFrame != null)
    }
    Text(
        "Dashed walls: estimated (" +
            value.plan.walls.size +
            "). Solid door marks: candidate (" +
            value.plan.doors.size +
            ")."
    )
    val coverage = value.plan.coverage
    if (coverage == null) Text("Observation coverage: unknown.")
    else CandidateCoverageDetails(coverage)
}

@Suppress("FunctionNaming")
@Composable
private fun CandidateCoverageDetails(coverage: CandidateCoverage) {
    Text("Reported wall evidence", style = MaterialTheme.typography.titleMedium)
    Text(coverage.observationBasis.replace('_', ' ') + " · counts by " + coverage.countBasis)
    if (coverage.spans.isEmpty()) {
        Text("No observed candidate spans. Coverage is unknown.")
        return
    }
    var selected by remember(coverage) { mutableIntStateOf(0) }
    var band by remember(coverage) { mutableIntStateOf(0) }
    val span = coverage.spans[selected]
    Text(
        String.format(
            Locale.ROOT,
            "Wall %d · %.0f–%.0f%% of its length",
            span.wallIndex + 1,
            span.start * PERCENT,
            span.end * PERCENT,
        )
    )
    Row {
        TextButton(
            {
                selected--
                band = 0
            },
            enabled = selected > 0,
        ) {
            Text("Previous span")
        }
        TextButton(
            {
                selected++
                band = 0
            },
            enabled = selected < coverage.spans.lastIndex,
        ) {
            Text("Next span")
        }
    }
    val evidence = span.bands[band]
    Text(
        String.format(
            Locale.ROOT,
            "Height %.2f–%.2f m above estimated floor",
            coverage.heightEdges[band],
            coverage.heightEdges[band + 1],
        )
    )
    Text("Surface: " + evidence.surface + " · free space: " + evidence.freeSpace)
    Row {
        TextButton({ band-- }, enabled = band > 0) { Text("Lower band") }
        TextButton({ band++ }, enabled = band < span.bands.lastIndex) { Text("Higher band") }
    }
    Text("Reported counts, not confidence or confirmed walls. Unlisted regions are unknown.")
}

private fun CandidateProjection.path(spans: List<CandidateSpan>) =
    Path().apply {
        for (span in spans) {
            val a = point(span.from)
            val b = point(span.to)
            moveTo(a.x.toFloat(), a.z.toFloat())
            lineTo(b.x.toFloat(), b.z.toFloat())
        }
    }

@Suppress("FunctionNaming")
@Composable
private fun CandidatePlanDrawing(
    plan: CandidatePlan,
    bounds: CandidatePreviewBounds,
    levelled: Boolean,
) {
    val walls = MaterialTheme.colorScheme.onSurface
    val doors = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier.fillMaxWidth()
            .aspectRatio(1f)
            .padding(12.dp)
            .semantics {
                contentDescription =
                    if (levelled) "Estimated plan in gravity-aligned anchor X/Z coordinates"
                    else "Estimated plan in anchor X/Z coordinates"
            }
            .drawWithCache {
                val projection = bounds.projection(size.width.toDouble(), size.height.toDouble())
                val wallPath = projection?.path(plan.walls) ?: Path()
                val doorPath = projection?.path(plan.doors) ?: Path()
                val wallStroke =
                    Stroke(
                        2.dp.toPx(),
                        pathEffect =
                            PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 5.dp.toPx())),
                    )
                val doorStroke = Stroke(3.dp.toPx())
                onDrawBehind {
                    drawPath(wallPath, walls, style = wallStroke)
                    drawPath(doorPath, doors, style = doorStroke)
                }
            }
    ) {}
}

@Suppress("FunctionNaming")
@Composable
internal fun CandidateAcceptanceAction(
    value: CandidatePlanRead.FingerprintChecked,
    enabled: Boolean,
    save: () -> Unit,
) {
    if (!value.canCopy()) {
        Text(
            if (value.manifest.result.comparisonOnly)
                "Comparison only: this experimental geometry is not ready to save as an editable floor."
            else "This candidate cannot be saved as an editable floor."
        )
        return
    }
    var confirm by remember(value) { mutableStateOf(false) }
    Button({ confirm = true }, enabled = enabled) { Text("Save as new editable floor") }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Save a separate estimated floor?") },
            text = {
                Text(
                    "Only estimated walls and explicitly proposed openings will be copied into Reconstructed plans. " +
                        "Geometry may be incomplete. No Wi-Fi readings, " +
                        "original floor or recording will be changed."
                )
            },
            confirmButton = {
                TextButton(
                    {
                        confirm = false
                        save()
                    },
                    enabled = enabled,
                ) {
                    Text("Save new floor")
                }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
        )
    }
}
