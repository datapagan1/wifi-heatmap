package dev.datapagan.heatmap.reconstruction

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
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
private const val LEARNED_ENGINE_VERSION = "learned-comparison-1"
private const val NETWORK_THREADS = 4

private sealed interface ComparisonStage {
    data object Working : ComparisonStage

    data class Segments(
        val values: List<ComparisonSegment>,
        val select: CompletableDeferred<ComparisonSegment>,
    ) : ComparisonStage

    data class Options(
        val methods: Set<ComparisonMethod>,
        val learnedUnavailable: String?,
        val prior: List<File>,
        val select: CompletableDeferred<ComparisonAction>,
    ) : ComparisonStage

    data class Confirm(
        val metadata: FloorObservations?,
        val count: Int,
        val rule: CompletableDeferred<MeasuredWeightRule>,
    ) : ComparisonStage

    data class ConfirmLearned(
        val metadata: FloorObservations?,
        val count: Int,
        val confirm: CompletableDeferred<Unit>,
    ) : ComparisonStage

    data class Result(val value: CandidatePlanRead.FingerprintChecked) : ComparisonStage

    data class RawReport(val value: RawConfidenceReport) : ComparisonStage

    data class Failure(val message: String) : ComparisonStage

    data object Cancelled : ComparisonStage
}

private sealed interface ComparisonAction {
    data object Measured : ComparisonAction

    data object Learned : ComparisonAction

    data object RawDiagnostic : ComparisonAction

    data class Previous(val file: File) : ComparisonAction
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

private fun Maps.resultParent(run: File, segment: Long, create: Boolean = true): File {
    val base = comparisonDirectory(app.noBackupFilesDir, run)
    val parent = File(base, segment.toString())
    require(parent.canonicalFile == File(base.canonicalFile, segment.toString()))
    if (create)
        require(parent.isDirectory || parent.mkdirs()) { "Could not create comparison directory" }
    return parent
}

@Suppress("LongMethod") // One cancellable sequence, held under the caller's reservation.
private suspend fun compareRecording(
    vm: Maps,
    run: File,
    progress: MutableStateFlow<String>,
    cancellation: LearnedCancellation,
    show: (ComparisonStage) -> Unit,
) {
    val segments =
        withContext(Dispatchers.IO) {
            val budget = comparisonReplayBudget(measuredMemoryAvailable(vm.app))
            comparisonSegments(run, budget.maxIndexRecords) { ensureActive() }
        }
    check(segments.isNotEmpty()) { "No recorded comparison input in this recording" }
    val selection = CompletableDeferred<ComparisonSegment>()
    show(ComparisonStage.Segments(segments, selection))
    val selectedSegment = selection.await()
    val segment = selectedSegment.id
    val parent = withContext(Dispatchers.IO) { vm.resultParent(run, segment, create = false) }
    val prior =
        withContext(Dispatchers.IO) {
            parent
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && it.name.startsWith("candidate-") }
                .sortedByDescending { it.lastModified() }
        }
    val action = CompletableDeferred<ComparisonAction>()
    val learnedUnavailable =
        if (ComparisonMethod.LEARNED_DEPTH in selectedSegment.methods)
            withContext(Dispatchers.IO) { learnedUnavailable(vm) }
        else null
    show(ComparisonStage.Options(selectedSegment.methods, learnedUnavailable, prior, action))
    val choice = action.await()
    show(ComparisonStage.Working)
    if (choice == ComparisonAction.RawDiagnostic) {
        progress.value = "Hashing the recording and checking raw depth/confidence…"
        val report =
            withContext(Dispatchers.IO) {
                val budget = comparisonReplayBudget(measuredMemoryAvailable(vm.app))
                rawConfidenceReport(run, segment, budget.maxFrameWorkingBytes) { ensureActive() }
            }
        show(ComparisonStage.RawReport(report))
        return
    }
    val output =
        when (choice) {
            is ComparisonAction.Previous -> choice.file
            ComparisonAction.RawDiagnostic -> error("Diagnostic does not publish an output")
            ComparisonAction.Learned -> {
                compareLearned(vm, run, segment, progress, cancellation, show)
            }
            ComparisonAction.Measured -> {
                withContext(Dispatchers.IO) { vm.resultParent(run, segment) }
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

private fun learnedUnavailable(vm: Maps): String? {
    if (!learnedDepthSupported()) return "Learned depth requires a 64-bit ARM phone."
    val installed = importedNetworks(learnedModelsDirectory(vm.app))
    val pair = NetworkPart.entries.groupBy { it.upright }.values.any(installed::containsAll)
    return if (pair) null else "Import a model pair in Recordings → Learned depth models first."
}

@Suppress(
    "LongParameterList",
    "LongMethod",
) // One reserved recording and its explicit learned choices.
private suspend fun compareLearned(
    vm: Maps,
    run: File,
    segment: Long,
    progress: MutableStateFlow<String>,
    cancellation: LearnedCancellation,
    show: (ComparisonStage) -> Unit,
): File {
    progress.value = "Hashing and validating recorded video…"
    val (index, limits) =
        withContext(Dispatchers.IO) {
            check(learnedUnavailable(vm) == null) {
                "Learned depth models or supported runtime are unavailable"
            }
            val budget = comparisonReplayBudget(measuredMemoryAvailable(vm.app))
            val limits = learnedPictureLimits(budget)
            val index =
                prepareColourReplay(run, segment, budget.maxIndexRecords, limits.unitBytes) {
                    ensureActive()
                }
            val required = requiredNetworkParts(index)
            val missing = required - importedNetworks(learnedModelsDirectory(vm.app))
            check(missing.isEmpty()) {
                "Import the missing model parts in Recordings → Learned depth models: " +
                    missing.joinToString { it.label() }
            }
            index to limits
        }
    val confirm = CompletableDeferred<Unit>()
    show(ComparisonStage.ConfirmLearned(index.floorObservations, index.selected.size, confirm))
    confirm.await()
    val floor = checkNotNull(confirmedFloor(index.floorObservations)) { "No stable cached floor" }
    show(ComparisonStage.Working)
    progress.value = "Checking model files and memory…"
    return withContext(Dispatchers.IO) {
        val work = File(vm.app.cacheDir, "learned-reconstruction")
        require(work.isDirectory || work.mkdirs()) { "Could not create temporary storage" }
        val parent = vm.resultParent(run, segment)
        val choice =
            LearnedRun(
                floor,
                limits,
                learnedModelsDirectory(vm.app),
                work,
                minOf(NETWORK_THREADS, Runtime.getRuntime().availableProcessors()),
                LEARNED_ENGINE_VERSION,
            )
        runLearnedComparison(
            index,
            choice,
            parent,
            { measuredMemoryAvailable(vm.app) },
            cancellation::running,
            { ensureActive() },
        ) { stage, count ->
            ensureActive()
            progress.value =
                when (stage) {
                    LearnedStage.PICTURES -> "Reading selected camera images · $count processed"
                    LearnedStage.NETWORK ->
                        "Estimating depth · $count groups processed or joining sizes"
                    LearnedStage.SURFACE ->
                        "Reconstructing · $count depth images processed; then checking output…"
                }
        }
    }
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
    val cancellation = remember(run) { LearnedCancellation() }
    val cancel: () -> Unit = {
        worker?.cancel()
        cancellation.cancel()
    }
    val leave: () -> Unit = {
        cancel()
        back()
    }
    val working = stage == ComparisonStage.Working
    DisposableEffect(view, working) {
        val previous = view.keepScreenOn
        if (working) view.keepScreenOn = true
        onDispose { if (working) view.keepScreenOn = previous }
    }
    DisposableEffect(lifecycle, run) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            cancel()
        }
    }
    LaunchedEffect(run) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !vm.canCompare(run)) {
            stage = ComparisonStage.Failure("Recording is busy or unavailable.")
            return@LaunchedEffect
        }
        worker = coroutineContext[Job]
        vm.comparisonRun.value = run.name
        try {
            compareRecording(vm, run, progress, cancellation) { stage = it }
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
    BackHandler(onBack = leave)
    PageColumn {
        Header("Recording comparison", leave)
        Text("Experimental local reconstruction. Original recording and floors remain unchanged.")
        when (val value = stage) {
            ComparisonStage.Working -> {
                Text(message)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(cancel) { Text("Cancel") }
            }
            is ComparisonStage.Segments -> {
                Text(
                    "Choose a recorded segment. Reconstruction and diagnostics are separate choices."
                )
                value.values.forEach { segment ->
                    FilledTonalButton({ value.select.complete(segment) }) {
                        Text("Segment ${segment.id}")
                    }
                }
            }
            is ComparisonStage.Options -> {
                if (ComparisonMethod.MEASURED_DEPTH in value.methods) {
                    FilledTonalButton({ value.select.complete(ComparisonAction.Measured) }) {
                        Text("New measured depth comparison")
                    }
                }
                if (ComparisonMethod.LEARNED_DEPTH in value.methods) {
                    FilledTonalButton(
                        { value.select.complete(ComparisonAction.Learned) },
                        enabled = value.learnedUnavailable == null,
                    ) {
                        Text("New learned depth comparison")
                    }
                    value.learnedUnavailable?.let { Text(it) }
                }
                if (ComparisonMethod.RAW_CONFIDENCE_DIAGNOSTIC in value.methods) {
                    FilledTonalButton({ value.select.complete(ComparisonAction.RawDiagnostic) }) {
                        Text("Raw depth confidence report")
                    }
                }
                value.prior.forEachIndexed { index, candidate ->
                    TextButton({ value.select.complete(ComparisonAction.Previous(candidate)) }) {
                        Text("Previous comparison ${index + 1}")
                    }
                }
            }
            is ComparisonStage.Confirm -> FloorConfirmation(value)
            is ComparisonStage.ConfirmLearned -> LearnedFloorConfirmation(value)
            is ComparisonStage.Result -> CandidatePlanContent(value.value)
            is ComparisonStage.RawReport -> SelectionContainer { Text(value.value.text()) }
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
    FloorObservationText(stage.metadata)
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

@Suppress("FunctionNaming")
@Composable
private fun FloorObservationText(metadata: FloorObservations?) {
    metadata?.let {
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
}

@Suppress("FunctionNaming")
@Composable
private fun LearnedFloorConfirmation(stage: ComparisonStage.ConfirmLearned) {
    Text("${stage.count} selected camera images · 0.20 m / 15° sampling")
    FloorObservationText(stage.metadata)
    if (confirmedFloor(stage.metadata) == null)
        Text("No stable cached floor (maximum late variation 0.10 m). Comparison refused.")
    else {
        Text(
            "Confirm this cached floor is plausible. Learned depth is experimental, not measured geometry. " +
                "The run uses a fixed wall weight, checks memory, and may take a long time."
        )
        FilledTonalButton({ stage.confirm.complete(Unit) }) {
            Text("Confirm floor · run learned comparison")
        }
    }
}
