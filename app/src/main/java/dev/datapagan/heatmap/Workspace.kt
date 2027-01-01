package dev.datapagan.heatmap

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.datapagan.heatmap.backup.BackupButton
import dev.datapagan.heatmap.network.Diagnostics
import dev.datapagan.heatmap.network.bindSsid
import dev.datapagan.heatmap.network.networkLabel
import dev.datapagan.heatmap.network.observedApChanges
import dev.datapagan.heatmap.network.withIdentifiers
import dev.datapagan.heatmap.plan.ChangeLegend
import dev.datapagan.heatmap.plan.CompareWith
import dev.datapagan.heatmap.plan.Legend
import dev.datapagan.heatmap.plan.PlanCanvas
import dev.datapagan.heatmap.plan.PlanEditor
import dev.datapagan.heatmap.plan.SelectionPanel
import dev.datapagan.heatmap.plan.erased
import dev.datapagan.heatmap.plan.snap
import dev.datapagan.heatmap.plan.withoutEstimates
import dev.datapagan.heatmap.rendering.Raster
import dev.datapagan.heatmap.rendering.compare
import dev.datapagan.heatmap.rendering.heat
import dev.datapagan.heatmap.viewer.ModelStyle
import dev.datapagan.heatmap.viewer.ModelViewer
import dev.datapagan.heatmap.viewer.ModelViewerInput
import dev.datapagan.heatmap.walk.wallGaps
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*

private const val EDIT_CONTROLS = .42f // of the height, below the plan

private fun Sample.summary() = buildList {
    Layer.entries.forEach { layer ->
        layer.read(this@summary)?.let { add("${layer.title} ${layer.text(it)}") }
    }
    if (rssiPossiblyStale) add("RSSI possibly stale")
    if (apIdentityAvailable == false) add("AP continuity unverified")
    if (apIdentityAvailable == null) add("AP continuity unknown (older reading)")
    when (pingOutcome) {
        PingOutcome.ConnectionChanged -> add("Ping discarded: Wi-Fi connection changed")
        PingOutcome.Unavailable -> add("Ping unavailable")
        else -> Unit
    }
    frequency?.let { add("$it MHz") }
    link?.let { add("$it Mbps link") }
    bssid?.let { add(it) }
}
    .joinToString("  ·  ")

private fun Survey.readingCount(band: String?) =
    "${samples.size} ${if (samples.size == 1) "reading" else "readings"}" +
        (band?.let { " · $it" } ?: "")

@Composable
fun Workspace(
    vm: Maps,
    f: Floor,
    prefs: Prefs,
    diag: Diagnostics,
    draw: Boolean,
    home: () -> Unit,
    settings: () -> Unit,
    message: (String) -> Unit,
    scan: (Wall?) -> Unit,
    request: (() -> Unit) -> Unit,
    snackbar: SnackbarHostState,
    backUp: () -> Unit,
) {
    var index by rememberSaveable(f.id) { mutableIntStateOf(f.surveys.lastIndex) }
    val s = f.surveys[index.coerceIn(f.surveys.indices)]
    var modelOpen by rememberSaveable(f.id, s.id) { mutableStateOf(false) }
    var band by rememberSaveable(s.id) { mutableStateOf<String?>(null) }
    val availableBands = remember(s) { s.availableBands() }
    val activeBand = band?.takeIf { it in availableBands }
    val visible = remember(s, activeBand) { s.filteredByBand(activeBand) }
    val bitmap by
        produceState<Bitmap?>(null, f.id) {
            if (f.image)
                value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(vm.image(f).path) }
        }
    var mode by rememberSaveable { mutableStateOf(if (draw) "Edit" else "Survey") }
    var baselineId by rememberSaveable(s.id) { mutableStateOf<String?>(null) }
    val baseline = f.surveys.find { it.id == baselineId && it.id != s.id }
    val before =
        remember(baseline, activeBand, mode) {
            baseline?.takeIf { mode == "Layers" }?.filteredByBand(activeBand)
        }
    var tool by rememberSaveable { mutableStateOf(if (f.image) "Scale" else "Room") }
    var selected by retain(f.id) { mutableStateOf<Pt?>(null) }
    var inspection by remember { mutableStateOf<Sample?>(null) }
    var removing by remember(s.id) { mutableStateOf<Sample?>(null) }
    var layer by rememberSaveable { mutableStateOf(Layer.Signal) }
    var alpha by rememberSaveable { mutableFloatStateOf(.72f) }
    var markers by rememberSaveable { mutableStateOf(true) }
    var reset by remember { mutableIntStateOf(0) }
    var distance by retain(f.id) { mutableStateOf<Wall?>(null) }
    var consent by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var measurementError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(s.id, band, availableBands) {
        if (band != null && activeBand == null) {
            band = null
            selected = null
            inspection = null
            removing = null
        }
    }
    val haptic = LocalHapticFeedback.current
    val undo = retain(f.id) { mutableStateListOf<List<Wall>>() }
    val redo = retain(f.id) { mutableStateListOf<List<Wall>>() }
    val leftOpen = retain(f.id) { mutableStateListOf<List<Wall>>() }
    val gaps =
        if (mode == "Edit") remember(f.walls) { wallGaps(f.walls) } - leftOpen.toSet()
        else emptyList()
    val scope = rememberCoroutineScope()
    // A new holder for new inputs, so an outdated raster is never shown.
    val computed =
        remember(f, visible, before, layer, prefs.radius, mode) { mutableStateOf<Raster?>(null) }
    LaunchedEffect(computed) {
        if (before != null) computed.value = f.compare(visible, before, layer, prefs.radius, 240)
        else if (
            mode != "Edit" && mode != "Align" && visible.samples.any { layer.read(it) != null }
        )
            computed.value = heat(f, visible, layer, prefs.radius, 240)
    }
    val raster by computed
    fun edit(walls: List<Wall>) {
        if (walls == f.walls) return
        undo.add(f.walls)
        if (undo.size > 75) undo.removeAt(0)
        redo.clear()
        vm.save(f.copy(walls = walls))
    }
    val editor = remember(f.id, prefs.feet) { PlanEditor(prefs::distance) { tool } }
    SideEffect {
        editor.walls = f.walls
        editor.commit = {
            selected = null // A tapped point may be on what has just changed.
            edit(it)
        }
    }
    LaunchedEffect(f.walls) { editor.settle() }
    fun change(next: String) {
        selected = null
        editor.picked = emptyList()
        inspection = null
        measurementError = null
        mode = next
    }
    fun record(speed: Boolean) {
        val pt = selected ?: return
        measurementError = null
        // Assign before running: an immediate read failure must not leave a completed job set.
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val reading = diag.read(pt)
                    // Validate before any external probe, and again against the current saved
                    // survey.
                    s.bindSsid(reading.ssid)
                    val result =
                        if (speed) diag.speed(reading, prefs) else diag.ping(reading, prefs)
                    val r = result.withIdentifiers(prefs.identifiers)
                    ensureActive()
                    val floor = vm.floors.value!!.first { it.id == f.id }
                    vm.save(
                        floor.copy(
                            surveys =
                                floor.surveys.map {
                                    if (it.id == s.id)
                                        it.bindSsid(reading.ssid).copy(samples = it.samples + r)
                                    else it
                                }
                        )
                    )
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    selected = null
                    if (activeBand != null && r.bandLabel() != activeBand) band = null
                    inspection = r
                    if (!speed && r.pingOutcome == PingOutcome.ConnectionChanged)
                        message("Signal saved. Ping discarded because Wi-Fi connection changed.")
                    else if (prefs.probe && !speed && r.loss == null)
                        message("Signal saved. Ping unavailable. Check router and local access.")
                    if (speed) layer = Layer.Download
                } catch (_: TimeoutCancellationException) {
                    measurementError = "Test timed out."
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    measurementError = e.message ?: "Could not measure Wi-Fi."
                } finally {
                    job = null
                }
            }
        job?.start()
    }

    fun selectAt(p: Pt) {
        val from = selected
        val corner = editor.cornerAt(p)
        selected = null
        if (from != null) {
            if (!editor.placeCorner(from, p)) message("Does not fit there.")
        } else if (corner != null) selected = corner else editor.pick(p)
    }
    fun drawAt(p: Pt) {
        val from = selected
        if (from == null) {
            editor.picked = emptyList()
            selected = f.walls.snap(p, editor.reach).p
        } else if (editor.drawBetween(from, p)) selected = null
    }
    fun tap(p: Pt) {
        // A comparison has no single reading to select.
        if (job != null || before != null) return
        measurementError = null
        val a = selected
        when (mode) {
            "Edit" -> {
                when (tool) {
                    "Select" -> selectAt(p)
                    "Erase" -> edit(f.walls.erased(p))
                    "Door" -> {
                        val walls = f.walls.insertDoor(p)
                        if (walls == f.walls) message("Tap a wall at least 90 cm long.")
                        else edit(walls)
                    }
                    "Scale" ->
                        if (a == null) selected = p
                        else if ((a - p).length() > .01f) {
                            selected = null
                            distance = Wall(a, p)
                        }
                    else -> drawAt(p)
                }
            }
            "Align" ->
                if (a == null) selected = p
                else if ((a - p).length() >= .75f) {
                    change("Survey")
                    scan(Wall(a, p))
                } else message("Choose points at least 75 cm apart.")
            else -> {
                val near =
                    visible.samples
                        .minByOrNull { (it.p - p).length() }
                        ?.takeIf { (it.p - p).length() < .32f }
                // Tapping a spot again steps through the readings stacked there.
                val r = near?.let {
                    val here = visible.samples.filter { it.p == near.p }
                    here[(here.indexOf(inspection) + 1) % here.size]
                }
                selected = r?.p ?: p
                inspection = r
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        Header(f.name, home) {
            TextButton({ reset++ }) { Text("Fit") }
            IconButton(onClick = settings, enabled = job == null) {
                Icon(Icons.Rounded.Settings, "Settings")
            }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val wide = maxWidth > maxHeight
            @Composable
            fun controls(modifier: Modifier) {
                // A new toolbar page or survey starts at its own controls, not the previous
                // page's scroll offset (especially when Details is much longer than Survey).
                val scroll = key(mode, s.id) { rememberScrollState() }
                Column(
                    modifier.verticalScroll(scroll).padding(vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (job != null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Measuring · stay at the selected point")
                        TextButton({ job?.cancel() }) { Text("Cancel test") }
                    } else {
                        Choices(listOf("Survey", "Edit", "Layers", "Details"), mode, ::change)
                        Text(s.networkLabel(), style = MaterialTheme.typography.bodySmall)
                        when (mode) {
                            "Align" ->
                                Text(
                                    if (selected == null) "Tap landmark A on the plan."
                                    else "Tap landmark B. You’ll walk between these spots."
                                )
                            "Survey" -> {
                                if (activeBand != null) Text("Band filter · $activeBand")
                                Text(
                                    measurementError
                                        ?: inspection?.summary()
                                        ?: if (selected == null)
                                            "Tap where you’re standing, or start a walk."
                                        else "Point selected · stay still while measuring.",
                                    modifier =
                                        Modifier.semantics {
                                            liveRegion = LiveRegionMode.Polite
                                        },
                                    color =
                                        if (measurementError == null) LocalContentColor.current
                                        else MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (selected == null)
                                        Button({
                                            if (
                                                f.image ||
                                                    f.walls.isNotEmpty() ||
                                                    f.surveys.any { it.samples.isNotEmpty() }
                                            )
                                                change("Align")
                                            else scan(null)
                                        }) {
                                            Text("Walk & Scan")
                                        }
                                    else {
                                        Button({ request { record(false) } }) { Text("Measure") }
                                        FilledTonalButton({ consent = true }) { Text("Speed test") }
                                        TextButton({ change("Survey") }) { Text("Clear") }
                                    }
                                    if (inspection != null)
                                        TextButton({ removing = inspection }) {
                                            Text("Remove reading")
                                        }
                                }
                                Legend(layer, visible.samples)
                            }
                            "Layers" -> {
                                Choices(
                                    listOf("All bands") + availableBands,
                                    activeBand ?: "All bands",
                                ) {
                                    band = it.takeUnless { label -> label == "All bands" }
                                    selected = null
                                    inspection = null
                                    removing = null
                                }
                                Text(visible.readingCount(activeBand))
                                Choices(Layer.entries.map { it.title }, layer.title) { label ->
                                    layer = Layer.entries.first { it.title == label }
                                }
                                CompareWith(f.surveys, s, baseline) {
                                    baselineId = it
                                    selected = null
                                    inspection = null
                                }
                                if (before == null) Legend(layer, visible.samples)
                                else ChangeLegend(layer, f.surveys, visible, before)
                                Text(
                                    inspection?.summary()
                                        ?: if (visible.samples.none { layer.read(it) != null })
                                            activeBand?.let { "No $it readings on this layer yet." }
                                                ?: "No readings on this layer yet."
                                        else if (before != null)
                                            "Stripes mark larger drops in quality, not every drop. " +
                                                "Blank areas are not covered by both surveys."
                                        else
                                            "Tap a marker to inspect. Blank areas have no estimate."
                                )
                                if (before == null) Toggle("Show points", markers) { markers = it }
                                Text("Overlay opacity · ${(alpha*100).toInt()}%")
                                val opacity = rememberSliderState(alpha)
                                Slider(
                                    state = opacity,
                                    onValueChange = {
                                        opacity.value = it
                                        alpha = it
                                    },
                                )
                            }
                            "Edit" -> {
                                Choices(
                                    listOf("Select", "Room", "Wall", "Door", "Erase").let {
                                        // The first step on an imported plan.
                                        if (f.image) listOf("Scale") + it else it + "Scale"
                                    },
                                    tool,
                                ) {
                                    tool = it
                                    selected = null
                                    if (it != "Select") editor.picked = emptyList()
                                }
                                gaps.firstOrNull()?.let { gap ->
                                    GapQuestion(
                                        gap.singleOrNull()?.let {
                                            prefs.distance((it.b - it.a).length())
                                        },
                                        gaps.size,
                                        { door ->
                                            edit(f.walls + gap.map { it.copy(door = door) })
                                        },
                                        { leftOpen.add(gap) },
                                    )
                                }
                                Text(
                                    when (tool) {
                                        "Scale" -> "Tap two points a known distance apart."
                                        "Room" -> "Drag across a room, or tap two opposite corners."
                                        "Door" -> "Tap a wall to add a door."
                                        "Erase" -> "Tap a wall or door to remove it."
                                        "Select" ->
                                            if (editor.picked.isEmpty())
                                                "Tap a wall, or inside a room, to select it."
                                            else
                                                "Drag it or a corner. Or tap a corner, then its new place."
                                        else -> "Drag to draw a wall, or tap its two ends."
                                    } +
                                        if (selected != null && tool != "Select")
                                            " First point set."
                                        else "",
                                    modifier =
                                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                                FlowRow {
                                    TextButton(
                                        {
                                            editor.picked = emptyList()
                                            redo.add(f.walls)
                                            vm.save(f.copy(walls = undo.removeAt(undo.lastIndex)))
                                        },
                                        enabled = undo.isNotEmpty(),
                                    ) {
                                        Text("Undo")
                                    }
                                    TextButton(
                                        {
                                            editor.picked = emptyList()
                                            undo.add(f.walls)
                                            vm.save(f.copy(walls = redo.removeAt(redo.lastIndex)))
                                        },
                                        enabled = redo.isNotEmpty(),
                                    ) {
                                        Text("Redo")
                                    }
                                    TextButton({ selected = null }) { Text("Clear point") }
                                }
                                SelectionPanel(editor, prefs, message)
                                Text(
                                    "Plan width · ${prefs.distance(f.width)}   /   " +
                                        "Grid · ${prefs.distance(.25f)}, finer when zoomed in"
                                )
                                val guessed = f.walls.count { it.estimated }
                                if (guessed > 0) {
                                    Text("Orange walls are approximate. Select one to correct it.")
                                    TextButton({
                                        editor.picked = emptyList()
                                        editor.commit(f.walls.withoutEstimates())
                                        message("Orange walls deleted. Undo brings them back.")
                                    }) {
                                        Text(
                                            if (guessed == 1) "Delete the orange wall"
                                            else "Delete all $guessed orange walls"
                                        )
                                    }
                                }
                            }
                            "Details" -> {
                                OutlinedButton({ modelOpen = true }) { Text("View 3D model") }
                                Details(vm, f, s, prefs, bitmap, layer, alpha, activeBand, backUp) {
                                    index = it
                                    change("Survey")
                                }
                            }
                        }
                    }
                }
            }
            @Composable
            fun map(modifier: Modifier) {
                // The overlay stays within the plan's existing bounds, not over the controls.
                Box(modifier) {
                    PlanCanvas(
                        Modifier.fillMaxSize(),
                        f,
                        visible,
                        bitmap,
                        raster,
                        alpha,
                        selected,
                        mode == "Edit" || !f.image,
                        markers && before == null,
                        layer,
                        reset,
                        gap = gaps.firstOrNull().orEmpty(),
                        comparison = before != null,
                        editor = editor.takeIf { mode == "Edit" },
                        tap = { tap(it) },
                    )
                    if (before != null && raster?.blank == true)
                        Surface(
                            Modifier.align(Alignment.Center).padding(24.dp),
                            MaterialTheme.shapes.medium,
                        ) {
                            Text(
                                "No area is covered by both surveys on this layer.",
                                Modifier.padding(12.dp).semantics {
                                    liveRegion = LiveRegionMode.Polite
                                },
                            )
                        }
                    SnackbarHost(snackbar, Modifier.align(Alignment.TopCenter))
                }
            }
            if (wide)
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    map(Modifier.weight(1f).fillMaxHeight())
                    controls(
                        Modifier.widthIn(max = minOf(360.dp, this@BoxWithConstraints.maxWidth / 2))
                            .fillMaxHeight()
                    )
                }
            else
                Column {
                    map(Modifier.weight(1f).fillMaxWidth())
                    controls(
                        Modifier.fillMaxWidth()
                            .then(
                                // Fixed while drawing, so a selection does not resize the plan.
                                this@BoxWithConstraints.maxHeight.let {
                                    if (mode == "Edit") Modifier.height(it * EDIT_CONTROLS)
                                    else Modifier.heightIn(max = it * .48f)
                                }
                            )
                    )
                }
        }
    }
    if (modelOpen) {
        ModelViewer(
            ModelViewerInput(
                f,
                visible,
                bitmap,
                ModelStyle(
                    layer,
                    prefs.radius,
                    alpha,
                    MaterialTheme.colorScheme.surfaceVariant.toArgb(),
                ),
                vm.cloud(s).takeIf { s.geometry },
            ),
            prefs,
        ) {
            modelOpen = false
        }
    }
    if (consent) {
        val browser = LocalUriHandler.current
        AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("Run internet speed test?") },
            text = {
                Column {
                    Text(
                        "Stay still. This tests the entire internet path. Target ${prefs.cap} MB each way, plus overhead and data already in flight. Data charges may apply."
                    )
                    if (prefs.server.isEmpty()) {
                        Text(
                            "M-Lab publicly publishes and retains test results indefinitely, including your public IP address and test time. Your floor plan stays here."
                        )
                        TextButton({ browser.openUri("https://www.measurementlab.net/privacy/") }) {
                            Text("M-Lab privacy policy")
                        }
                    } else Text("Your IP and test traffic will be visible to ${prefs.server}.")
                }
            },
            confirmButton = {
                Button({
                    consent = false
                    record(true)
                }) {
                    Text("Agree & test")
                }
            },
            dismissButton = { TextButton({ consent = false }) { Text("Cancel") } },
        )
    }
    removing
        ?.takeIf { it in visible.samples }
        ?.let { reading ->
            val here = visible.samples.filter { it.p == reading.p }
            AlertDialog(
                onDismissRequest = { removing = null },
                title = { Text("Remove this reading?") },
                text = {
                    Column {
                        Text(DateFormat.getDateTimeInstance().format(Date(reading.time)))
                        Text("x ${prefs.distance(reading.p.x)}, y ${prefs.distance(reading.p.y)}")
                        if (here.size > 1)
                            Text(
                                "Reading ${here.indexOf(reading) + 1} of ${here.size} at this spot"
                            )
                    }
                },
                confirmButton = {
                    Button({
                        val floor = vm.floors.value!!.first { it.id == f.id }
                        vm.save(
                            floor.copy(
                                surveys =
                                    floor.surveys.map {
                                        if (it.id == s.id)
                                            it.copy(
                                                samples = it.samples - reading,
                                                // For older surveys, this is only implied by their
                                                // readings.
                                                hasUnverifiedReadings = it.networkNotVerified,
                                            )
                                        else it
                                    }
                            )
                        )
                        removing = null
                        selected = null
                        inspection = null
                    }) {
                        Text("Remove")
                    }
                },
                dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
            )
        }
    distance?.let { line ->
        var length by rememberSaveable(line) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { distance = null },
            title = { Text("Set plan scale") },
            text = {
                Column {
                    OutlinedTextField(
                        length,
                        { length = it },
                        label = { Text("Actual length (${prefs.unit})") },
                        singleLine = true,
                    )
                    Text("Rescales walls and all survey positions on this floor.")
                }
            },
            confirmButton = {
                Button({
                    val meters = (length.replace(',', '.').toFloatOrNull() ?: 0f) / prefs.conversion
                    runCatching { f.scaled(meters / (line.a - line.b).length()) }
                        .onSuccess {
                            vm.save(it)
                            undo.clear()
                            redo.clear()
                            reset++
                        }
                        .onFailure {
                            message(
                                "Check the length. Floors with depth scans use fixed metric scale."
                            )
                        }
                    distance = null
                }) {
                    Text("Apply")
                }
            },
        )
    }
}

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
private fun GapQuestion(
    width: String?,
    left: Int,
    add: (door: Boolean) -> Unit,
    leave: () -> Unit,
) {
    // No width means a corner, which takes two walls and cannot be an opening.
    Text(
        if (width == null) "Corner missing here. Complete it with two walls?"
        else "Gap $width wide. Is it a wall or an opening?"
    )
    Text(
        if (left == 1) "1 gap left, dashed on the plan."
        else "$left gaps left. This one is dashed on the plan.",
        style = MaterialTheme.typography.bodySmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ add(false) }) { Text(if (width == null) "Add walls" else "Add wall") }
        if (width != null) Button({ add(true) }) { Text("Add opening") }
        TextButton(leave) { Text("Leave gap") }
    }
}

@Composable
private fun Details(
    vm: Maps,
    f: Floor,
    s: Survey,
    prefs: Prefs,
    bitmap: Bitmap?,
    layer: Layer,
    alpha: Float,
    band: String?,
    backUp: () -> Unit,
    select: (Int) -> Unit,
) {
    val visible = remember(s, band) { s.filteredByBand(band) }
    var format by rememberSaveable { mutableStateOf("") }
    val pick =
        rememberLauncherForActivityResult(CreateDocument("*/*")) { uri ->
            if (uri != null)
                vm.export(
                    uri,
                    ExportRequest(format, f, s, bitmap, layer, prefs, alpha, band = band),
                )
        }
    Text(
        "Android may cache RSSI. Readings unchanged for 5 seconds during frequent polling " +
            "are flagged as possibly stale, but a steady signal can also stay unchanged.",
        style = MaterialTheme.typography.bodySmall,
    )
    f.reconstructionOrigin?.let { ReconstructionDetails(it) }
    Text("Surveys · ${f.property}", style = MaterialTheme.typography.titleMedium)
    Choices(f.surveys.indices.map { "#${it+1}" }, "#${f.surveys.indexOf(s)+1}") {
        select(it.drop(1).toInt() - 1)
    }
    Text(
        "${DateFormat.getDateTimeInstance().format(Date(s.started))}  ·  ${visible.readingCount(band)}"
    )
    OutlinedButton({
        vm.save(f.copy(surveys = f.surveys + Survey()))
        select(f.surveys.size)
    }) {
        Text("New survey on this floor")
    }
    Layer.entries.forEach { l ->
        val values = visible.samples.mapNotNull { l.read(it) }
        if (values.isNotEmpty()) Text("${l.title} · ${l.text(values.average())} average")
    }
    val possibleStale = visible.samples.count { it.rssiPossiblyStale }
    if (possibleStale > 0) Text("$possibleStale readings have possibly stale RSSI")
    val unverifiedAp = visible.samples.count { it.apIdentityAvailable == false }
    if (unverifiedAp > 0)
        Text(
            "Access point ID unavailable: $unverifiedAp. AP continuity is unverified.",
            style = MaterialTheme.typography.bodySmall,
        )
    val changes = visible.samples.observedApChanges()
    if (changes > 0)
        Text("$changes observed access point changes between adjacent displayed readings")
    Text("Export", style = MaterialTheme.typography.titleMedium)
    if (band != null) Text("CSV and PLY exports include all bands. PNG uses the $band filter.")
    ExportDisclosure(prefs.identifiers)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("PNG", "CSV", "Wi-Fi", "Geometry").forEach { kind ->
            val cloud = kind == "Wi-Fi" || kind == "Geometry"
            FilledTonalButton(
                {
                    format = kind
                    pick.launch("survey-$kind.${if (cloud) "ply" else kind.lowercase()}")
                },
                enabled =
                    when (kind) {
                        "Geometry" -> s.geometry
                        "Wi-Fi",
                        "CSV" -> s.samples.isNotEmpty()
                        "PNG" -> !f.image || bitmap != null
                        else -> true
                    },
            ) {
                Text(kind + if (cloud) " PLY" else "")
            }
        }
        BackupButton(vm, backUp)
    }
    visible.samples.asReversed().take(50).forEach {
        Text(
            "${DateFormat.getTimeInstance().format(Date(it.time))} · ${it.summary()}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    // The survey to delete, or the whole floor; null while no dialog is open.
    var asking by remember { mutableStateOf<Removal?>(null) }
    val red = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ asking = Removal(s) }, colors = red) { Text("Delete survey") }
        TextButton({ asking = Removal(null) }, colors = red) { Text("Delete floor") }
    }
    val removal = asking ?: return
    val survey = removal.survey
    val what = if (survey == null) "floor" else "survey"
    AlertDialog(
        onDismissRequest = { asking = null },
        title = { Text("Delete $what?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${f.property} · ${f.name}")
                if (survey != null) {
                    Text(
                        "Survey #${f.surveys.indexOf(survey) + 1} · " +
                            DateFormat.getDateTimeInstance().format(Date(survey.started))
                    )
                    Text("Readings: ${survey.samples.size}")
                    if (survey.geometry) Text("Includes its depth scan.")
                    if (f.surveys.size == 1) Text("The floor and plan stay.")
                } else {
                    Text("Surveys: ${f.surveys.size}")
                    Text("Readings: ${f.surveys.sumOf { it.samples.size }}")
                    if (f.image) Text("Includes the plan image.")
                    val scans = f.surveys.count { it.geometry }
                    if (scans > 0) Text("Depth scans: $scans")
                }
                Text("This cannot be undone.", Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(
                {
                    vm.floors.value?.find { it.id == f.id }?.let { vm.delete(it, survey) }
                    asking = null
                },
                colors = red,
            ) {
                Text("Delete")
            }
        },
        dismissButton = { TextButton({ asking = null }) { Text("Cancel") } },
    )
}

@Suppress("FunctionNaming") // Compose entry point uses PascalCase.
@Composable
internal fun ExportDisclosure(identifiers: Boolean) {
    if (identifiers)
        Text(
            "CSV files will include access point IDs and test destinations. These can reveal " +
                "your location. Turn this off in Settings."
        )
    else
        Text(
            "CSV files omit access point IDs and test destinations. Exported survey positions " +
                "and measurements can still be sensitive."
        )
}

@Suppress("FunctionNaming")
@Composable
private fun ReconstructionDetails(origin: ReconstructionOrigin) {
    Text("Reconstructed estimate", style = MaterialTheme.typography.titleMedium)
    Text("${origin.engine} ${origin.engineVersion} · ${origin.status} · segment ${origin.segment}")
    Text("Evidence: ${origin.evidence.replace('_', ' ')} · poses: ${origin.poseBasis}")
    if (origin.coordinateFrame != null) Text("Coordinates: gravity-aligned anchor-relative metres")
    Text("Plan SHA-256: ${origin.artifactSha256}")
    origin.models.forEach { model -> Text("${model.name}: ${model.weightsSha256}") }
    Text(
        "Source Wi-Fi readings were not copied. This is the original geometry provenance, " +
            "not a verification of later edits."
    )
}
