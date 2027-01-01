package dev.datapagan.heatmap.walk

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Layer
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.WALK_CHECKPOINT_INTERVAL_MS
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.capture.ArFeed
import dev.datapagan.heatmap.capture.CaptureMode
import dev.datapagan.heatmap.capture.RecordBar
import dev.datapagan.heatmap.capture.RecordSheet
import dev.datapagan.heatmap.capture.captureWifi
import dev.datapagan.heatmap.capture.probed
import dev.datapagan.heatmap.capture.recordingMessage
import dev.datapagan.heatmap.capture.sourceStates
import dev.datapagan.heatmap.capture.startRecording
import dev.datapagan.heatmap.cloud
import dev.datapagan.heatmap.evidence.clearOfPath
import dev.datapagan.heatmap.network.Diagnostics
import dev.datapagan.heatmap.network.bindSsid
import dev.datapagan.heatmap.network.networkLabel
import dev.datapagan.heatmap.network.walkPing
import dev.datapagan.heatmap.network.withIdentifiers
import dev.datapagan.heatmap.overlay.FloorVisibility
import dev.datapagan.heatmap.projectForWalk
import dev.datapagan.heatmap.tracking.LandmarkProgress
import dev.datapagan.heatmap.tracking.LoopCheck
import dev.datapagan.heatmap.tracking.LoopCheckControls
import dev.datapagan.heatmap.tracking.Tracking
import dev.datapagan.heatmap.tracking.continuesAlignment
import dev.datapagan.heatmap.tracking.freshPosition
import dev.datapagan.heatmap.walkDraft
import dev.datapagan.heatmap.writeCloud
import kotlin.math.*
import kotlinx.coroutines.*

@Composable
fun WalkScreen(
    vm: Maps,
    f: Floor,
    prefs: Prefs,
    diag: Diagnostics,
    landmarks: Wall?,
    exit: () -> Unit,
    message: (String) -> Unit,
) {
    val context = requireNotNull(LocalActivity.current)
    val owner = LocalLifecycleOwner.current
    val comparing by vm.comparisonRun.collectAsStateWithLifecycle()
    var state by remember { mutableStateOf(Tracking("Starting camera…")) }
    var active by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var comparison by remember { mutableStateOf<FinishedWalk?>(null) }
    var comparisonStatus by remember { mutableStateOf(ComparisonStatus.READY) }
    var confirm by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var trackingReport by remember { mutableStateOf<String?>(null) }
    var loopCheck by remember { mutableStateOf(LoopCheck()) }
    var saved by remember { mutableStateOf<String?>(null) }
    var landmarkProgress by remember { mutableStateOf(LandmarkProgress()) }
    var alignmentFrame by remember { mutableStateOf<Long?>(null) }
    var alignmentLosses by remember { mutableStateOf(0) }
    var transform by remember {
        mutableStateOf(if (landmarks == null) Registration.identity else null)
    }
    val walk = remember { Walk(context, prefs.lightWalk, landmarks == null) { state = it } }
    val samples = remember { mutableStateListOf<Sample>() }
    val path = remember { mutableStateListOf<Pt>() }
    val scope = rememberCoroutineScope()
    var base by
        remember(f.id) {
            mutableStateOf(
                f.surveys.lastOrNull()?.takeIf { it.samples.isEmpty() && !it.geometry } ?: Survey()
            )
        }
    var lastCheckpoint by remember { mutableStateOf(0L) }
    var lastGood by remember { mutableStateOf(state) }
    var signal by remember { mutableStateOf("Waiting for Wi-Fi") }
    var showSignal by remember { mutableStateOf(!walk.light) }
    var showField by remember { mutableStateOf(!walk.light) }
    var guide by remember { mutableStateOf(landmarks == null && !walk.light) }
    val ready = active && !paused && !saving && !guide && transform != null
    SideEffect {
        walk.collecting = !paused && !saving && !guide
        walk.signalOverlay.enabled = showSignal
        walk.floorOverlay.radius = prefs.radius
        walk.floorOverlay.enabled = showField && transform != null
        walk.alignment = transform.takeIf { landmarks != null }
    }
    fun report() = walk.trackingReport(context) + (loopCheck.report?.let { "\n$it" } ?: "")
    fun resetAlignment() {
        landmarkProgress = landmarkProgress.interrupted()
        alignmentFrame = null
    }
    fun checkpoint(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val alignment = transform?.takeIf { samples.isNotEmpty() }
        val due =
            force || lastCheckpoint == 0L || now - lastCheckpoint >= WALK_CHECKPOINT_INTERVAL_MS
        if (!saving && alignment != null && due) {
            val latest = state.takeIf { it.freshPosition(now) != null } ?: lastGood
            val survey =
                base.copy(
                    samples = samples.projectForWalk(alignment, latest.floor),
                    geometry = false,
                )
            vm.checkpoint(
                f.copy(
                    walkDraft =
                        walkDraft(
                            survey,
                            if (walk.depth || walk.evidencePath.saturated) emptyList()
                            else latest.walls.clearOfPath(walk.evidencePath.snapshot()),
                            path,
                            landmarks != null,
                        )
                )
            )
            lastCheckpoint = now
        }
    }
    fun interrupt(reason: String) {
        if (paused) return
        checkpoint(force = true)
        loopCheck = loopCheck.cancel(reason)
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    active = true
                    walk.keepScreenOn = !saving
                    if (!saving) walk.start()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    checkpoint(force = true)
                    loopCheck = loopCheck.cancel("camera paused")
                    active = false
                    walk.keepScreenOn = false
                    walk.stop()
                    if (transform == null) resetAlignment()
                    state = Tracking("Paused")
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            walk.keepScreenOn = false
            walk.release()
        }
    }
    LaunchedEffect(state, ready) {
        val current = walk.latestTracking
        loopCheck = loopCheck.observe(walk.trackingGeneration)
        val at = current.freshPosition(SystemClock.elapsedRealtime())
        if (transform == null) {
            if (
                at == null ||
                    !current.continuesAlignment(alignmentFrame) ||
                    alignmentLosses != current.health.losses
            )
                resetAlignment()
            alignmentLosses = current.health.losses
            alignmentFrame = current.observedAtMs?.takeIf { at != null }
        }
        if (at == null) return@LaunchedEffect
        if (ready) {
            lastGood = current
            if (path.isEmpty() || (at.p - path.last()).length() > .15f) path.add(at.p)
        }
    }
    LaunchedEffect(ready) {
        if (!ready) return@LaunchedEffect
        while (isActive) {
            val current = walk.latestTracking
            val at = current.freshPosition(SystemClock.elapsedRealtime())
            if (at != null) {
                try {
                    val recording = walk.feed?.recording
                    val plan = transform?.takeIf { landmarks != null }?.map(at.p)
                    val height = current.floor?.let { at.z - it }
                    val reading = runCatching {
                        diag.read(at.p, at.z, true)
                    }
                        .onFailure {
                            recording?.run {
                                complete(wifi(captureWifi(null, null, plan, height)))
                            }
                        }
                        .getOrThrow()
                    val row = recording?.wifi(captureWifi(reading, base.ssid, plan, height))
                    base =
                        runCatching { base.bindSsid(reading.ssid) }
                            .onFailure { row?.let { recording.complete(it) } }
                            .getOrThrow()
                    val raw = reading.sample.withIdentifiers(prefs.identifiers)
                    val i = samples.size
                    samples.add(raw)
                    walk.signalOverlay.mark(current.signalPosition, raw.rssi, raw.rssiPossiblyStale)
                    checkpoint()
                    signal =
                        "${raw.rssi} dBm" + if (raw.rssiPossiblyStale) " · possibly stale" else ""
                    val probe = launch {
                        val start = SystemClock.elapsedRealtimeNanos()
                        val result =
                            raw.walkPing(prefs.probe && !walk.light) { diag.ping(reading, prefs) }
                        val end = SystemClock.elapsedRealtimeNanos()
                        row?.let { recording.complete(it, it.event.probed(result, start, end)) }
                        if (isActive) samples[i] = result.withIdentifiers(prefs.identifiers)
                    }
                    // A cancelled ping still leaves the observation itself in the recording.
                    probe.invokeOnCompletion { row?.let { recording.complete(it) } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    signal = e.message ?: "Wi-Fi unavailable"
                } catch (_: Exception) {
                    signal = "Wi-Fi unavailable"
                }
            } else signal = "Sampling paused · waiting for tracking"
            delay(1000)
        }
    }
    // While the walk takes no readings, a recording still observes the connection.
    LaunchedEffect(walk.feed, ready) {
        val recording = walk.feed?.recording ?: return@LaunchedEffect
        while (!recording.stopped) {
            if (
                !ready || walk.latestTracking.freshPosition(SystemClock.elapsedRealtime()) == null
            ) {
                val reading = runCatching { diag.read(Pt(0f, 0f)) }.getOrNull()
                recording.complete(recording.wifi(captureWifi(reading, base.ssid, null, null)))
            }
            delay(1000)
        }
    }
    fun resumeWalk() {
        comparison = null
        comparisonStatus = ComparisonStatus.READY
        saving = false
        checkpoint(force = true)
        walk.wallSummary = ""
        if (active) {
            walk.keepScreenOn = true
            walk.start()
        }
    }

    suspend fun persist(finished: FinishedWalk, choice: WalkWallChoice): Boolean {
        val ground = finished.ground
        if (finished.survey.geometry && ground != null) {
            withContext(Dispatchers.IO) {
                val points = walk.cloud.project(finished.alignment, ground)
                writeCloud(vm.cloud(finished.survey), points)
            }
        }
        val draft = finished.draft(choice, landmarks != null)
        if (!vm.saveWalk(draft.recover(f))) return false
        if (finished.choices.size > 1)
            walk.wallSummary =
                walk.wallSummary +
                    "\nSelected wall plan: ${choice.label}\n" +
                    finished.choices.joinToString("\n") { "Walls (${it.label}): ${it.sources}" }
        saved =
            "Saved ${finished.survey.samples.size} readings." +
                when {
                    walk.light -> ""
                    choice.walls.isEmpty() && landmarks == null ->
                        " No walls saved. Add them in Edit, Draw."
                    else -> " Check orange wall estimates in Edit."
                }
        comparison = null
        trackingReport = report()
        return true
    }

    fun saveSelected(finished: FinishedWalk, choice: WalkWallChoice) {
        if (comparisonStatus == ComparisonStatus.SAVING) return
        comparisonStatus = ComparisonStatus.SAVING
        scope.launch {
            try {
                if (!persist(finished, choice)) comparisonStatus = ComparisonStatus.FAILED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                comparisonStatus = ComparisonStatus.FAILED
            } finally {
                if (comparisonStatus == ComparisonStatus.SAVING)
                    comparisonStatus = ComparisonStatus.READY
            }
        }
    }

    fun finish() {
        val alignment = transform ?: return
        val latest = lastGood
        val ground = latest.floor
        checkpoint(force = true)
        saving = true
        loopCheck = loopCheck.cancel("walk ended before the return was marked")
        walk.stop()
        walk.keepScreenOn = false
        scope.launch {
            try {
                val survey =
                    base.copy(
                        samples = samples.projectForWalk(alignment, ground),
                        geometry = walk.cloud.size > 0 && ground != null,
                    )
                val choices =
                    withContext(Dispatchers.IO) {
                        walk.rawDepthInput.awaitIdle()
                        walk.finishChoices(
                            latest.walls.takeIf { landmarks == null },
                            alignment,
                        )
                    }
                val finished = FinishedWalk(survey, alignment, ground, path.toList(), choices)
                if (choices.size > 1) {
                    val previewLength =
                        latest.walls.sumOf { (it.b - it.a).length().toDouble() }.roundToInt()
                    walk.wallSummary =
                        "\nWalls on the small map: ${latest.walls.size} ($previewLength m)"
                    // Commit an unfinished draft, not a selected plan, before presenting the
                    // choice.
                    // A recreated activity can then offer Keep/Discard even without live evidence.
                    comparisonStatus =
                        if (vm.saveWalk(f.copy(walkDraft = finished.recoveryDraft())))
                            ComparisonStatus.READY
                        else ComparisonStatus.RECOVERY_FAILED
                    comparison = finished
                } else if (!persist(finished, choices.single())) {
                    resumeWalk()
                    message("Could not save walk. Check free space and retry.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                resumeWalk()
                message("Could not save walk. Check free space and retry.")
            }
        }
    }
    fun leave() {
        if (path.isEmpty() && samples.isEmpty()) exit() else confirm = true
    }
    BackHandler { if (!saving) leave() }
    if (guide) ScanGuide(started = paused || path.isNotEmpty()) { guide = false }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Side by side when wide, else half the height each, so the panels never overlap.
        val wide = maxWidth > maxHeight
        val panel =
            if (wide) Modifier.widthIn(max = maxWidth / 2)
            else Modifier.heightIn(max = maxHeight / 2)
        AndroidView(factory = { walk }, modifier = Modifier.fillMaxSize())
        Surface(
            Modifier.align(if (wide) Alignment.TopStart else Alignment.TopCenter)
                .then(panel)
                .padding(12.dp)
                .testTag("walkStatus"),
            shape = RoundedCornerShape(24.dp),
            color = Color.Black.copy(.8f),
            contentColor = Color.White,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (walk.light)
                    Text("Light walk · signal only", style = MaterialTheme.typography.bodySmall)
                else RecordBar(walk, active && !saving && comparing == null) { choosing = true }
                Text(
                    if (paused) "Paused" else state.message,
                    style = MaterialTheme.typography.titleLarge,
                )
                if (ready) depthHint(walk.rawDepthInput.depthAgeMs)?.let { Text(it) }
                Text("$signal  ·  ${samples.size} readings")
                Text(state.health.summary(), style = MaterialTheme.typography.bodySmall)
                TextButton(
                    {
                        trackingReport = report()
                    },
                    enabled = !saving,
                ) {
                    Text("Tracking report")
                }
                if (!walk.light)
                    TextButton(
                        {
                            interrupt("scan guide opened")
                            guide = true
                        },
                        enabled = !saving,
                    ) {
                        Text("How to scan")
                    }
                LoopCheckControls(
                    loopCheck,
                    walk,
                    active && !paused && !saving && state.position != null,
                ) {
                    loopCheck = it
                }
                Text(base.networkLabel(), style = MaterialTheme.typography.bodySmall)
                if (transform != null && walk.signalOverlay.renderFailed)
                    Text("AR dots unavailable", style = MaterialTheme.typography.bodySmall)
                else if (transform != null && showSignal && walk.signalOverlay.renderAvailable)
                    Text(
                        "Dots: -90 dBm purple, -40 yellow; hollow may be stale.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                if (transform != null && showField)
                    Text(
                        when {
                            walk.floorOverlay.failed -> "AR floor estimate unavailable"
                            paused || saving || !active -> "Floor estimate paused"
                            walk.floorOverlay.visibility == FloorVisibility.Outside ->
                                "Outside floor tile · move over tracked floor to relocate"
                            walk.floorOverlay.visibility == FloorVisibility.Visible ->
                                if (showSignal && walk.signalOverlay.renderAvailable)
                                    "Floor: estimated signal · no depth occlusion"
                                else "Floor estimate: -90 dBm purple, -40 yellow · no occlusion"
                            else -> "Floor estimate waiting for tracked floor and fresh readings"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                Text(
                    if (state.depth) "${state.count} depth points"
                    else "Plane tracking · no depth cloud"
                )
            }
        }
        Surface(
            Modifier.align(if (wide) Alignment.BottomEnd else Alignment.BottomCenter)
                .then(panel)
                .padding(12.dp)
                .testTag("walkControls"),
            shape = RoundedCornerShape(26.dp),
        ) {
            Column(
                // Reversed, so a clipped panel starts at its buttons.
                Modifier.verticalScroll(rememberScrollState(), reverseScrolling = true)
                    .padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (transform == null) {
                    val target = if (landmarkProgress.first == null) "A" else "B"
                    Text("Stand at landmark $target and hold your phone steady.")
                    if (landmarkProgress.needsRemark)
                        Text(
                            "Tracking was interrupted. Mark landmark A again before continuing.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    Button(
                        enabled = state.freshPosition(SystemClock.elapsedRealtime()) != null,
                        onClick = {
                            val current = walk.latestTracking
                            val p = current.freshPosition(SystemClock.elapsedRealtime())?.p
                            if (p == null) {
                                resetAlignment()
                                message(
                                    "Tracking paused. Reacquire tracking and mark landmark A again."
                                )
                                return@Button
                            }
                            if (
                                !current.continuesAlignment(alignmentFrame) ||
                                    alignmentLosses != current.health.losses
                            ) {
                                // This tap may have been intended for B. Require a deliberate new
                                // A.
                                resetAlignment()
                                return@Button
                            }
                            val first = landmarkProgress.first
                            if (first == null) landmarkProgress = landmarkProgress.markFirst(p)
                            else {
                                runCatching { Registration.between(Wall(first, p), landmarks!!) }
                                    .onSuccess { transform = it }
                                    .onFailure {
                                        message(it.message!!)
                                        landmarkProgress = LandmarkProgress()
                                    }
                            }
                        },
                    ) {
                        Text("Mark position")
                    }
                } else {
                    val walls = lastGood.walls
                    val ends =
                        remember(walls, landmarks) {
                            if (landmarks == null) candidateWallEnds(walls) else emptyList()
                        }
                    val endInk = MaterialTheme.colorScheme.tertiary
                    val ink = MaterialTheme.colorScheme.onSurface
                    Canvas(Modifier.fillMaxWidth().height(100.dp)) {
                        val pos = state.position?.p ?: path.lastOrNull() ?: return@Canvas
                        val k = size.height / 7
                        fun point(p: Pt) = center + Offset((p.x - pos.x) * k, (p.y - pos.y) * k)
                        clipRect {
                            drawSeen(pos, k, walk.rawDepthInput.seen, endInk)
                            walls.forEach { drawLine(ink, point(it.a), point(it.b), 4f) }
                            path.zipWithNext { a, b ->
                                drawLine(ink.copy(.5f), point(a), point(b), 2f)
                            }
                            samples.forEach { r ->
                                drawCircle(
                                    Color(
                                        0xff000000.toInt() or Layer.Signal.rgb(r.rssi!!.toFloat())
                                    ),
                                    7f,
                                    point(r.p),
                                )
                            }
                            ends.forEach {
                                drawCircle(
                                    endInk,
                                    radius = 5.dp.toPx(),
                                    center = point(it),
                                    style = Stroke(width = 2.dp.toPx()),
                                )
                            }
                            drawCircle(ink, 8f, center)
                        }
                    }
                    if (landmarks == null && state.depth)
                        Text(
                            "Shaded: depth evidence kept, paler if only smoothed. Blank: unknown.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    if (landmarks == null && !walk.light)
                        Text(
                            if (ends.isNotEmpty())
                                "Open wall ends (rings): ${ends.size}. May be doorways."
                            else "Live plane preview only. Check the saved wall estimates.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    Text(
                        "Move slowly. Watch your surroundings.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                ) {
                    TextButton({ leave() }, enabled = !saving) { Text("Manual") }
                    if (transform != null) {
                        if (walk.signalOverlay.renderAvailable && !walk.light)
                            FilterChip(
                                selected = showSignal,
                                onClick = { showSignal = !showSignal },
                                label = { Text(if (showSignal) "Dots on" else "Dots off") },
                                enabled = !saving,
                            )
                        if (walk.floorOverlay.available && !walk.light)
                            FilterChip(
                                selected = showField,
                                onClick = { showField = !showField },
                                label = { Text(if (showField) "Field on" else "Field off") },
                                enabled = !saving,
                            )
                        FilledTonalButton(
                            {
                                interrupt("walk paused")
                                paused = !paused
                            },
                            enabled = !saving,
                        ) {
                            Text(if (paused) "Resume" else "Pause")
                        }
                        Button({ finish() }, enabled = path.isNotEmpty() && !saving) {
                            Text("Finish")
                        }
                    }
                }
            }
        }
    }
    comparison?.let { finished ->
        WallComparisonDialog(
            finished.choices,
            finished.route,
            comparisonStatus,
            { saveSelected(finished, it) },
            { resumeWalk() },
        )
    }
    trackingReport?.let { report ->
        fun close() {
            trackingReport = null
            saved?.let {
                exit()
                message(it)
            }
        }
        AlertDialog(
            onDismissRequest = { close() },
            title = {
                Text(if (saved != null) "Walk saved · tracking report" else "Tracking report")
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectionContainer { Text(report) }
                    Text(
                        "Elapsed callback time, not GPU or ARCore tracking compute time. " +
                            "Copy this report or crop a screenshot to just its text before sharing.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton({ close() }) { Text("Done") } },
        )
    }
    if (choosing)
        RecordSheet(
            prefs.recordingOff,
            walk,
            { vm.settings(prefs.copy(recordingOff = it)) },
            {
                choosing = false
                val mode = if (landmarks == null) CaptureMode.STANDALONE else CaptureMode.ALIGNED
                // Read again: permission, location or the camera may have changed since.
                val streams = sourceStates(context, prefs.recordingOff, walk.running, walk.depth)
                if (active && !saving && vm.comparisonRun.value == null)
                    walk.feed =
                        ArFeed(
                            startRecording(context.applicationContext, streams, mode) {
                                vm.recordingNotice.value = recordingMessage(it)
                            }
                        )
            },
        ) {
            choosing = false
        }
    if (confirm)
        AlertDialog(
            onDismissRequest = { if (!saving) confirm = false },
            title = { Text("Discard this walk?") },
            text = { Text("Finish the walk first to save your readings.") },
            confirmButton = {
                TextButton(
                    {
                        if (saving) return@TextButton
                        saving = true
                        scope.launch {
                            if (vm.saveWalk(f.copy(walkDraft = null))) exit()
                            else {
                                saving = false
                                confirm = false
                                message("Could not discard walk. Check free space and retry.")
                            }
                        }
                    },
                    enabled = !saving,
                ) {
                    Text("Discard")
                }
            },
            dismissButton = {
                TextButton({ if (!saving) confirm = false }, enabled = !saving) { Text("Stay") }
            },
        )
}
