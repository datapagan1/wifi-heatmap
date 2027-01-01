package dev.datapagan.heatmap.reconstruction

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.PageColumn
import dev.datapagan.heatmap.capture.CandidatePlanContent
import dev.datapagan.heatmap.capture.CandidatePlanRead
import dev.datapagan.heatmap.capture.CaptureDepthKind
import dev.datapagan.heatmap.capture.activeRecordings
import dev.datapagan.heatmap.capture.comparisonDirectory
import dev.datapagan.heatmap.capture.inUse
import dev.datapagan.heatmap.capture.readCandidatePlan
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

private const val MEASURED_ENGINE_VERSION = "measured-comparison-1"

private sealed interface ComparisonStage {
    data object Working : ComparisonStage

    data class Segments(val values: List<Long>, val select: CompletableDeferred<Long>) :
        ComparisonStage

    data class Options(val prior: List<File>, val select: CompletableDeferred<File?>) :
        ComparisonStage

    data class Confirm(
        val metadata: FloorObservations?,
        val count: Int,
        val rule: CompletableDeferred<MeasuredWeightRule>,
    ) : ComparisonStage

    data class Result(val value: CandidatePlanRead.FingerprintChecked) : ComparisonStage

    data class Failure(val message: String) : ComparisonStage

    data object Cancelled : ComparisonStage
}

private fun Maps.canCompare(run: File) =
    !inUse(run) &&
        run.isDirectory &&
        comparisonRun.value == null &&
        activeRecordings.value.isEmpty() &&
        recordingDeletions.value.isEmpty() &&
        recordingExport.value == null &&
        candidateSavingRun.value == null &&
        !archiving.value

private fun Maps.resultParent(run: File, segment: Long): File {
    val base = comparisonDirectory(app.noBackupFilesDir, run)
    val parent = File(base, segment.toString())
    require(parent.canonicalFile == File(base.canonicalFile, segment.toString()))
    require(parent.isDirectory || parent.mkdirs()) { "Could not create comparison directory" }
    return parent
}

@Suppress("LongMethod") // One cancellable sequence, held under the caller's reservation.
private suspend fun compareRecording(
    vm: Maps,
    run: File,
    progress: MutableStateFlow<String>,
    show: (ComparisonStage) -> Unit,
) {
    val segments =
        withContext(Dispatchers.IO) {
            val budget = comparisonReplayBudget(measuredMemoryAvailable(vm.app))
            measuredSegments(run, budget.maxIndexRecords) { ensureActive() }
        }
    check(segments.isNotEmpty()) { "No linked smoothed depth in this recording" }
    val selection = CompletableDeferred<Long>()
    show(ComparisonStage.Segments(segments, selection))
    val segment = selection.await()
    val parent = withContext(Dispatchers.IO) { vm.resultParent(run, segment) }
    val prior =
        withContext(Dispatchers.IO) {
            parent
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && it.name.startsWith("candidate-") }
                .sortedByDescending { it.lastModified() }
        }
    val action = CompletableDeferred<File?>()
    show(ComparisonStage.Options(prior, action))
    val previous = action.await()
    show(ComparisonStage.Working)
    val output =
        previous
            ?: kotlin.run {
                progress.value = "Hashing and validating the recording…"
                val index =
                    withContext(Dispatchers.IO) {
                        prepareMeasuredComparison(
                            run,
                            segment,
                            CaptureDepthKind.SMOOTHED,
                            comparisonReplayBudget(measuredMemoryAvailable(vm.app)),
                        ) {
                            ensureActive()
                        }
                    }
                val rule = CompletableDeferred<MeasuredWeightRule>()
                show(
                    ComparisonStage.Confirm(
                        index.metadata.floorObservations,
                        index.frameCount,
                        rule,
                    )
                )
                val selected = rule.await()
                val floor =
                    checkNotNull(confirmedFloor(index.metadata.floorObservations)) {
                        "No stable cached floor"
                    }
                show(ComparisonStage.Working)
                progress.value = "Checking bounds and memory…"
                withContext(Dispatchers.IO) {
                    runMeasuredComparison(
                        index,
                        floor,
                        selected,
                        parent,
                        MEASURED_ENGINE_VERSION,
                        { measuredMemoryAvailable(vm.app) },
                        { ensureActive() },
                    ) { count ->
                        progress.value =
                            "Reconstructing · $count depth images processed; then checking output…"
                    }
                }
            }
    progress.value = "Verifying the comparison package…"
    val verified =
        withContext(Dispatchers.IO) {
            readCandidatePlan(run, output, segment) { ensureActive() }
        }
    check(verified is CandidatePlanRead.FingerprintChecked) {
        "Comparison could not be verified"
    }
    show(ComparisonStage.Result(verified))
}

/** Foreground only; cancellation waits for the current native call before releasing the source. */
@Suppress("FunctionNaming", "LongMethod", "TooGenericExceptionCaught", "CyclomaticComplexMethod")
@Composable
internal fun MeasuredComparisonPage(vm: Maps, run: File, back: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    var stage by remember(run) { mutableStateOf<ComparisonStage>(ComparisonStage.Working) }
    val progress = remember(run) { MutableStateFlow("Checking recorded segments…") }
    val message by progress.collectAsStateWithLifecycle()
    var worker by remember(run) { mutableStateOf<Job?>(null) }
    val working = stage == ComparisonStage.Working
    DisposableEffect(view, working) {
        val previous = view.keepScreenOn
        if (working) view.keepScreenOn = true
        onDispose { if (working) view.keepScreenOn = previous }
    }
    DisposableEffect(lifecycle, run) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) worker?.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(run) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !vm.canCompare(run)) {
            stage = ComparisonStage.Failure("Recording is busy or unavailable.")
            return@LaunchedEffect
        }
        worker = coroutineContext[Job]
        vm.comparisonRun.value = run.name
        try {
            compareRecording(vm, run, progress) { stage = it }
        } catch (_: CancellationException) {
            stage = ComparisonStage.Cancelled
        } catch (failure: IllegalStateException) {
            stage = ComparisonStage.Failure(failure.message ?: "Could not compare this recording")
        } catch (failure: IllegalArgumentException) {
            stage = ComparisonStage.Failure(failure.message ?: "Could not compare this recording")
        } catch (_: OutOfMemoryError) {
            stage =
                ComparisonStage.Failure(
                    "Not enough memory to compare this recording. Try again after closing other apps"
                )
        } catch (_: Exception) {
            stage = ComparisonStage.Failure("Could not read or reconstruct this recording")
        } finally {
            // LaunchedEffect runs on main; withContext waits for native code to return on cancel.
            vm.comparisonRun.value = null
            worker = null
        }
    }
    BackHandler(onBack = back)
    PageColumn {
        Header("Measured depth comparison", back)
        Text("Experimental local reconstruction. Original recording and floors remain unchanged.")
        when (val value = stage) {
            ComparisonStage.Working -> {
                Text(message)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({ worker?.cancel() }) { Text("Cancel") }
            }
            is ComparisonStage.Segments -> {
                Text(
                    "Choose a recorded segment with linked smoothed depth. Each segment is separate."
                )
                value.values.forEach { segment ->
                    FilledTonalButton({ value.select.complete(segment) }) {
                        Text("Segment $segment")
                    }
                }
            }
            is ComparisonStage.Options -> {
                FilledTonalButton({ value.select.complete(null) }) { Text("New comparison") }
                value.prior.forEachIndexed { index, candidate ->
                    TextButton({ value.select.complete(candidate) }) {
                        Text("Previous comparison ${index + 1}")
                    }
                }
            }
            is ComparisonStage.Confirm -> FloorConfirmation(value)
            is ComparisonStage.Result -> CandidatePlanContent(value.value)
            is ComparisonStage.Failure -> Text(value.message + ". Your recording was not changed.")
            ComparisonStage.Cancelled -> Text("Cancelled. Your recording was not changed.")
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun FloorConfirmation(stage: ComparisonStage.Confirm) {
    val floor = confirmedFloor(stage.metadata)
    Text("${stage.count} selected smoothed depth images · 0.30 m / 20° sampling")
    stage.metadata?.let {
        Text(
            String.format(
                Locale.ROOT,
                "Cached floor %.2f m; last 30 s variation %.2f m; overall range %.2f m.",
                it.lastY,
                it.lateMaxY - it.lateMinY,
                it.maxY - it.minY,
            )
        )
    }
    if (floor == null)
        Text("No stable cached floor (maximum late variation 0.10 m). Comparison refused.")
    else {
        Text(
            "Confirm this cached floor is plausible. It is an estimate, not a measured floor. " +
                "Fixed weight can retain more distant surfaces; median may remove weak evidence and real walls."
        )
        FilledTonalButton({ stage.rule.complete(MeasuredWeightRule.FIXED) }) {
            Text("Confirm floor · more walls (fixed 0.7)")
        }
        FilledTonalButton({ stage.rule.complete(MeasuredWeightRule.MEDIAN) }) {
            Text("Confirm floor · fewer walls (median)")
        }
    }
}
