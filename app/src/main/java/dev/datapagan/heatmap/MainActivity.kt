package dev.datapagan.heatmap

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.datapagan.heatmap.backup.BackupPage
import dev.datapagan.heatmap.backup.RestoreButton
import dev.datapagan.heatmap.backup.UnlockPage
import dev.datapagan.heatmap.capture.RecordingNotice
import dev.datapagan.heatmap.network.Diagnostics
import dev.datapagan.heatmap.rendering.importPlan
import dev.datapagan.heatmap.settings.ArPrivacyNotice
import dev.datapagan.heatmap.settings.BugReportPage
import dev.datapagan.heatmap.settings.LightWalkSetting
import dev.datapagan.heatmap.settings.NoticesPage
import dev.datapagan.heatmap.settings.SettingsAppearance
import dev.datapagan.heatmap.settings.SettingsPrivacy
import dev.datapagan.heatmap.walk.WalkScreen
import dev.datapagan.heatmap.walk.WalkSupport
import dev.datapagan.heatmap.walk.checkWalkSupport
import dev.datapagan.heatmap.walk.surveyStartMode
import kotlinx.coroutines.*

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val vm: Maps by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val prefs by vm.prefs.collectAsStateWithLifecycle()
            HeatTheme(prefs) { App(vm, prefs) }
        }
    }

    internal companion object {
        val dark =
            darkColorScheme(
                primary = Color(0xff83e7ca),
                onPrimary = Color(0xff00382c),
                primaryContainer = Color(0xff124c40),
                onPrimaryContainer = Color(0xffaff7dc),
                secondary = Color(0xffb1ccc0),
                onSecondary = Color(0xff1d352c),
                secondaryContainer = Color(0xff334b42),
                onSecondaryContainer = Color(0xffcde8dc),
                tertiary = Color(0xffa7cce0),
                onTertiary = Color(0xff0b3445),
                surface = Color(0xff0f1514),
                onSurface = Color(0xffdee4e0),
                onSurfaceVariant = Color(0xffbec9c3),
                surfaceContainerLow = Color(0xff171d1b),
                surfaceContainer = Color(0xff1a2220),
                surfaceContainerHigh = Color(0xff252c2a),
                surfaceContainerHighest = Color(0xff303735),
                outline = Color(0xff89938e),
                outlineVariant = Color(0xff3f4945),
                inverseSurface = Color(0xffdee4e0),
                inverseOnSurface = Color(0xff2c322f),
                inversePrimary = Color(0xff006b56),
            )
        val light =
            lightColorScheme(
                primary = Color(0xff006b56),
                onPrimary = Color.White,
                primaryContainer = Color(0xffacf4dc),
                onPrimaryContainer = Color(0xff00382c),
                secondary = Color(0xff4b635a),
                onSecondary = Color.White,
                secondaryContainer = Color(0xffcde8dc),
                onSecondaryContainer = Color(0xff082018),
                tertiary = Color(0xff3f6374),
                onTertiary = Color.White,
                surface = Color(0xfff6faf6),
                onSurface = Color(0xff171d1b),
                onSurfaceVariant = Color(0xff3f4945),
                surfaceContainerLow = Color(0xffeff5f1),
                surfaceContainer = Color(0xffe6eee9),
                surfaceContainerHigh = Color(0xffe0e9e4),
                surfaceContainerHighest = Color(0xffdae3de),
                outline = Color(0xff6f7975),
                outlineVariant = Color(0xffbec9c3),
                inverseSurface = Color(0xff2c322f),
                inverseOnSurface = Color(0xffecf2ee),
                inversePrimary = Color(0xff83e7ca),
            )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HeatTheme(p: Prefs, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? ComponentActivity
    val oled = p.theme == "OLED Black"
    val dark = oled || p.theme == "Dark" || (p.theme == "System" && isSystemInDarkTheme())
    val colors =
        when {
            p.dynamic && Build.VERSION.SDK_INT >= 31 ->
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            dark -> MainActivity.dark
            else -> MainActivity.light
        }
    val scheme =
        if (oled)
            colors.copy(
                surface = Color.Black,
                background = Color.Black,
                surfaceContainerLowest = Color.Black,
                surfaceContainerLow = Color.Black,
                surfaceContainer = Color(0xff111111),
                surfaceContainerHigh = Color(0xff191919),
                surfaceContainerHighest = Color(0xff222222),
            )
        else colors
    SideEffect {
        val style = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
        activity?.enableEdgeToEdge(style, style)
    }
    MaterialExpressiveTheme(colorScheme = scheme, content = content)
}

enum class Page {
    Home,
    Create,
    Settings,
    Notices,
    Map,
    Walk,
    Report,
    Backup,
    Recordings,
}

private val pageSaver =
    Saver<Page, String>(
        save = { if (it == Page.Walk) Page.Map.name else it.name },
        restore = Page::valueOf,
    )

@Composable
fun App(vm: Maps, prefs: Prefs) {
    val floors by vm.floors.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val unreadable by vm.unreadable.collectAsStateWithLifecycle()
    val loadFailed by vm.loadFailed.collectAsStateWithLifecycle()
    val walkSaving by vm.walkSaving.collectAsStateWithLifecycle()
    val locked by vm.locked.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var page by rememberSaveable(stateSaver = pageSaver) { mutableStateOf(Page.Home) }
    var id by rememberSaveable { mutableStateOf("") }
    var settingsBack by rememberSaveable(stateSaver = pageSaver) { mutableStateOf(Page.Home) }
    var draw by rememberSaveable { mutableStateOf(false) }
    // Held here so leaving the report page does not discard what was typed.
    var report by rememberSaveable { mutableStateOf<String?>(null) }
    var landmarks by remember { mutableStateOf<Wall?>(null) }
    val f = floors?.find { it.id == id }
    val pendingDraft = floors?.recoverableDraft(if (page == Page.Walk) id else null)
    val diag = remember { Diagnostics(vm.app) }
    fun message(text: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text)
        }
    }
    LaunchedEffect(error) {
        error?.let {
            snackbar.currentSnackbarData?.dismiss()
            // Clear only once shown, so queued outcomes follow and recreation shows it again.
            snackbar.showSnackbar(it)
            vm.error.compareAndSet(it, null)
        }
    }
    fun home() {
        page = Page.Home
        landmarks = null
    }
    fun settings() {
        settingsBack = page
        page = Page.Settings
    }
    fun back() {
        when (page) {
            Page.Notices,
            Page.Report,
            Page.Recordings -> page = Page.Settings
            Page.Settings -> page = settingsBack
            Page.Walk,
            Page.Backup -> page = Page.Map
            else -> home()
        }
    }
    BackHandler(page != Page.Home) { back() }
    // A deleted floor has no page to show. Ask the view model: `floors` can lag behind a new floor.
    LaunchedEffect(floors, page) {
        val gone = vm.floors.value?.none { it.id == id } == true
        if (gone && page in listOf(Page.Map, Page.Walk, Page.Backup)) home()
    }
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissions =
        rememberLauncherForActivityResult(RequestMultiplePermissions()) {
            val callback = afterPermission
            afterPermission = null
            callback?.invoke()
        }
    fun request(ar: Boolean, action: () -> Unit) {
        val needed = buildList {
            if (ar) add(Manifest.permission.CAMERA)
            if (
                prefs.identifiers &&
                    vm.app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
                        PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (prefs.probe && Build.VERSION.SDK_INT >= 37)
                add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
            .filter {
                it == Manifest.permission.ACCESS_COARSE_LOCATION ||
                    vm.app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
        if (needed.isEmpty()) action()
        else {
            afterPermission = action
            permissions.launch(needed.toTypedArray())
        }
    }
    var arNoticeSeen by rememberSaveable { mutableStateOf(false) }
    var pendingScan by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun startScan(pair: Wall?) =
        request(true) {
            if (
                vm.app.checkSelfPermission(Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
            ) {
                landmarks = pair
                page = Page.Walk
            } else {
                page = Page.Map
                message("Camera access is needed for AR. Tap the map to survey manually.")
            }
        }
    fun scan(pair: Wall?) {
        if (arNoticeSeen) startScan(pair) else pendingScan = { startScan(pair) }
    }
    RecordingNotice(vm)
    val mapVisible = page == Page.Map && f != null && pendingDraft == null && !walkSaving
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { if (!mapVisible) SnackbarHost(snackbar) },
        bottomBar = { SaveStatus(vm) },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            if (floors == null && loadFailed) {
                var confirmFresh by rememberSaveable { mutableStateOf(false) }
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "Could not open saved surveys. The survey file has been kept, but recent " +
                            "changes may be missing. Check free storage, then retry. Clearing the " +
                            "app's storage would delete the file."
                    )
                    Button(onClick = { vm.retries.trySend(false) }) { Text("Retry") }
                    TextButton(onClick = { confirmFresh = true }) { Text("Start fresh") }
                }
                if (confirmFresh)
                    AlertDialog(
                        onDismissRequest = { confirmFresh = false },
                        title = { Text("Start with an empty list?") },
                        text = {
                            Text(
                                "Your old surveys will not appear in the app. The old file is kept on " +
                                    "this device, but clearing the app's storage or uninstalling " +
                                    "would delete it."
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    confirmFresh = false
                                    vm.retries.trySend(true)
                                }
                            ) {
                                Text("Start empty")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmFresh = false }) { Text("Cancel") }
                        },
                    )
            } else if (floors == null || (walkSaving && page != Page.Walk))
                CircularProgressIndicator()
            else if (pendingDraft == null) {
                val chosen = locked
                if (chosen != null) UnlockPage(vm, chosen)
                else
                    when (page) {
                        Page.Home ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.weight(1f)) {
                                    Home(
                                        floors!!,
                                        { page = Page.Create },
                                        ::settings,
                                        {
                                            id = it.id
                                            draw = false
                                            page = Page.Map
                                        },
                                        unreadable,
                                    )
                                }
                                RestoreButton(vm)
                            }
                        Page.Create ->
                            Create(vm, floors!!, ::back) { floor, mode ->
                                vm.save(floor)
                                id = floor.id
                                draw = mode == "Draw"
                                page = Page.Map
                                if (mode == "Walk & Scan") scan(null)
                            }
                        Page.Settings -> Settings(prefs, vm::settings, ::back) { page = it }
                        Page.Notices -> NoticesPage(::back)
                        Page.Report -> BugReportPage(report, { report = it }, ::back)
                        Page.Recordings -> RecordingsPage(vm, ::back)
                        Page.Map ->
                            if (f != null)
                                Workspace(
                                    vm,
                                    f,
                                    prefs,
                                    diag,
                                    draw,
                                    ::home,
                                    ::settings,
                                    ::message,
                                    ::scan,
                                    { request(false, it) },
                                    snackbar,
                                    { page = Page.Backup },
                                )
                        Page.Walk ->
                            if (f != null)
                                WalkScreen(vm, f, prefs, diag, landmarks, ::back, ::message)
                        Page.Backup -> if (f != null) BackupPage(vm, f, ::back)
                    }
            }
        }
    }
    pendingScan?.let { start ->
        AlertDialog(
            onDismissRequest = { pendingScan = null },
            title = { Text("Camera mapping privacy") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) { ArPrivacyNotice() }
            },
            confirmButton = {
                TextButton({
                    pendingScan = null
                    arNoticeSeen = true
                    start()
                }) {
                    Text("Continue to camera")
                }
            },
            dismissButton = {
                TextButton({ pendingScan = null }) { Text("Use manual") }
            },
        )
    }
    if (pendingDraft != null) {
        val draft = pendingDraft.walkDraft!!
        var saving by remember(pendingDraft.id) { mutableStateOf(false) }
        var failed by remember(pendingDraft.id) { mutableStateOf(false) }
        fun resolve(keep: Boolean) {
            if (saving || walkSaving) return
            saving = true
            failed = false
            scope.launch {
                val resolved =
                    if (keep) draft.recover(pendingDraft) else pendingDraft.copy(walkDraft = null)
                if (!vm.saveWalk(resolved)) {
                    saving = false
                    failed = true
                }
            }
        }
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Recover interrupted walk?") },
            text = {
                Column {
                    Text("${pendingDraft.property} · ${pendingDraft.name}")
                    Text(
                        "Keep ${draft.survey.samples.size} readings as a survey? Live tracking and depth data " +
                            "can't be restored."
                    )
                    if (failed) Text("Could not save your choice. Check free storage and retry.")
                }
            },
            confirmButton = {
                TextButton(enabled = !saving && !walkSaving, onClick = { resolve(true) }) {
                    Text("Keep survey")
                }
            },
            dismissButton = {
                TextButton(enabled = !saving && !walkSaving, onClick = { resolve(false) }) {
                    Text("Discard")
                }
            },
        )
    }
}

@Composable
fun Header(title: String, back: () -> Unit, extra: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        Text(
            title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        extra()
    }
}

@Composable
fun PageColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.widthIn(max = 760.dp)
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

@Composable
internal fun Home(
    floors: List<Floor>,
    create: () -> Unit,
    settings: () -> Unit,
    open: (Floor) -> Unit,
    unreadable: Int = 0,
) {
    PageColumn {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "WiFi Heatmap",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            FilledTonalIconButton(onClick = settings) { Icon(Icons.Rounded.Settings, "Settings") }
        }
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(34.dp),
        ) {
            Column(Modifier.fillMaxWidth().padding(24.dp)) {
                // Short windows (landscape phones) need the room for the New survey button.
                if (LocalConfiguration.current.screenHeightDp.dp >= 480.dp) Illustration()
                Text(
                    "Map your Wi-Fi",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text("Find weak spots, room by room.", Modifier.padding(top = 4.dp, bottom = 20.dp))
                Button(onClick = create, Modifier.height(56.dp).fillMaxWidth()) {
                    Icon(Icons.Rounded.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text("New survey", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        Text(
            "Your places",
            Modifier.padding(top = 10.dp),
            style = MaterialTheme.typography.headlineSmall,
        )
        if (unreadable > 0)
            Text(
                "Unreadable saved floors: $unreadable. Their data is kept on this device.",
                color = MaterialTheme.colorScheme.error,
            )
        if (floors.isEmpty())
            Text(
                "Your saved floors and surveys will appear here. Everything is stored on this device.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        for ((place, plans) in
            floors.sortedByDescending { it.surveys.last().started }.groupBy { it.property }) {
            Text(
                place,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            plans.forEach { f ->
                Surface(
                    onClick = { open(f) },
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Home, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.padding(start = 16.dp).weight(1f)) {
                            Text(f.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${f.surveys.size} surveys  ·  ${f.surveys.last().samples.size} points in latest",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Illustration() {
    val ink = MaterialTheme.colorScheme.onPrimaryContainer
    Canvas(Modifier.fillMaxWidth().height(166.dp)) {
        val k = minOf(size.width / 280, size.height / 166)
        translate(center.x - 140 * k, center.y - 83 * k) {
            scale(k, k, Offset.Zero) {
                rotate(-8f, Offset(140f, 83f)) {
                    drawRoundRect(
                        ink.copy(.09f),
                        Offset(42f, 28f),
                        Size(204f, 116f),
                        CornerRadius(15f),
                    )
                    val hub = Offset(114f, 72f)
                    for (i in 0..22) for (j in 0..11) {
                        val pt = Offset(53f + i * 8, 39f + j * 8)
                        val v = -40 - (pt - hub).getDistance() * .45f
                        drawCircle(Color(0xff000000.toInt() or Layer.Signal.rgb(v)), 3.3f, pt)
                    }
                    drawRoundRect(
                        ink,
                        Offset(42f, 24f),
                        Size(204f, 116f),
                        CornerRadius(12f),
                        style = Stroke(4f),
                    )
                    fun line(x: Float, y: Float, u: Float, v: Float) =
                        drawLine(ink, Offset(x, y), Offset(u, v), 4f, StrokeCap.Round)
                    line(165f, 24f, 165f, 56f)
                    line(165f, 82f, 165f, 140f)
                    line(165f, 82f, 246f, 82f)
                    line(42f, 100f, 88f, 100f)
                    line(118f, 100f, 165f, 100f)
                    drawCircle(Color(0xff133431), 23f, hub)
                    for (r in listOf(10f, 16f)) drawArc(
                        Color.White,
                        -136f,
                        92f,
                        false,
                        hub + Offset(-r, 6 - r),
                        Size(2 * r, 2 * r),
                        style = Stroke(3f, cap = StrokeCap.Round),
                    )
                    drawCircle(Color.White, 2.6f, hub + Offset(0f, 5f))
                }
            }
        }
    }
}

@Composable
private fun Create(
    vm: Maps,
    floors: List<Floor>,
    back: () -> Unit,
    finish: (Floor, String) -> Unit,
) {
    var house by rememberSaveable { mutableStateOf(floors.lastOrNull()?.property ?: "Home") }
    var typedName by rememberSaveable { mutableStateOf<String?>(null) }
    val name = typedName ?: floors.freeFloorName(house.trim())
    var chosenMode by rememberSaveable { mutableStateOf<String?>(null) }
    val walkSupport by produceState(WalkSupport.Checking) { value = checkWalkSupport(vm.app) }
    val mode = surveyStartMode(walkSupport, chosenMode)
    var uri by remember { mutableStateOf<Uri?>(null) }
    var pdf by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf("1") }
    val scope = rememberCoroutineScope()
    val resolver = vm.app.contentResolver
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val pick =
        rememberLauncherForActivityResult(OpenDocument()) {
            if (it != null) {
                try {
                    pdf = resolver.getType(it) == "application/pdf"
                    uri = it
                    page = "1"
                    error = ""
                } catch (e: Exception) {
                    error = "Could not open plan. ${e.message.orEmpty()}".trim()
                }
            }
        }
    PageColumn {
        Header("New survey", back)
        OutlinedTextField(
            house,
            { house = it.take(60) },
            Modifier.fillMaxWidth(),
            label = { Text("Property") },
            singleLine = true,
        )
        Choices(floors.map { it.property }.distinct(), house) { house = it }
        OutlinedTextField(
            name,
            { typedName = it.take(60) },
            Modifier.fillMaxWidth(),
            label = { Text("Floor") },
            singleLine = true,
        )
        Text("Start with", style = MaterialTheme.typography.titleLarge)
        listOf(
                "Walk & Scan" to
                    when (walkSupport) {
                        WalkSupport.Supported ->
                            "Use your camera to map walls and signal (experimental)."
                        WalkSupport.Checking -> "Camera mapping · checking device support."
                        WalkSupport.Unsupported ->
                            "ARCore is not supported on this phone. Draw or import instead."
                        WalkSupport.Unknown ->
                            "Camera compatibility not confirmed. Draw or import are available."
                    },
                "Import" to "Choose a PNG, JPEG or PDF floor plan.",
                "Draw" to "Sketch rooms and doors on a grid.",
            )
            .forEach { (title, desc) ->
                Surface(
                    onClick = { chosenMode = title },
                    enabled = !busy,
                    shape = RoundedCornerShape(22.dp),
                    color =
                        if (mode == title) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(mode == title, null)
                        Column(Modifier.padding(start = 14.dp)) {
                            Text(title, style = MaterialTheme.typography.titleMedium)
                            Text(desc, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        if (mode == "Import") {
            OutlinedButton(
                onClick = { pick.launch(arrayOf("application/pdf", "image/png", "image/jpeg")) },
                enabled = !busy,
            ) {
                Text(if (uri == null) "Choose plan" else "Plan selected · Change")
            }
            if (pdf)
                OutlinedTextField(
                    page,
                    { page = it.filter(Char::isDigit) },
                    label = { Text("PDF page") },
                    singleLine = true,
                )
        }
        if (mode == "Walk & Scan")
            Text(
                "Requires Google Play Services for AR (ARCore) and camera access. " +
                    "Depth capture depends on your phone. Camera video is saved only when you record data. " +
                    "Privacy details appear before the first camera walk."
            )
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        Button(
            enabled =
                !busy &&
                    mode != null &&
                    house.isNotBlank() &&
                    name.isNotBlank() &&
                    (mode != "Import" || uri != null),
            modifier = Modifier.fillMaxWidth().height(56.dp),
            onClick = {
                val selectedMode = mode ?: return@Button
                val base = Floor(house.trim(), name.trim())
                if (floors.any { it.name == base.name && it.property == base.property }) {
                    error = "Open this floor from Your places to add another survey."
                } else if (selectedMode != "Import") finish(base, selectedMode)
                else {
                    val source = requireNotNull(uri)
                    val selectedPage = page.toIntOrNull() ?: 0
                    busy = true
                    error = ""
                    scope.launch {
                        try {
                            val plan =
                                importPlan(resolver, source, selectedPage, base, vm.image(base))
                            finish(plan, "Draw")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = "Could not read plan. ${e.message.orEmpty()}".trim()
                        } finally {
                            busy = false
                        }
                    }
                }
            },
        ) {
            Text(if (busy) "Loading…" else "Continue")
        }
    }
}

@Composable
fun Choices(items: List<String>, current: String, select: (String) -> Unit) {
    if (items.isEmpty()) return
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEach { FilterChip(it == current, { select(it) }, { Text(it) }) }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Settings(
    p: Prefs,
    save: (Prefs) -> Unit,
    back: () -> Unit,
    open: (Page) -> Unit,
) {
    var host by rememberSaveable { mutableStateOf(p.host) }
    var server by rememberSaveable { mutableStateOf(p.server) }
    PageColumn {
        Header("Settings", back)
        SettingsAppearance(p, save)
        Text("Measurements", style = MaterialTheme.typography.titleLarge)
        Choices(listOf("Meters", "Feet"), if (p.feet) "Feet" else "Meters") {
            save(p.copy(feet = it == "Feet"))
        }
        Text("Heatmap radius · ${p.distance(p.radius)}")
        Text("Estimates fade over a further 15% of this radius.")
        val radius = rememberSliderState(p.radius, 17, 1f..10f)
        Slider(
            state = radius,
            onValueChange = {
                radius.value = it
                save(p.copy(radius = it))
            },
        )
        Toggle("Ping while sampling", p.probe) { save(p.copy(probe = it)) }
        LightWalkSetting(p, save)
        OutlinedTextField(
            host,
            { host = it.trim() },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Ping host · blank for router") },
        )
        OutlinedTextField(
            server,
            { server = it.trim() },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("NDT7 host · blank for M-Lab") },
        )
        val valid =
            listOf(host, server).all {
                it.isBlank() || it.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}"))
            }
        if (!valid)
            Text(
                "Use an IPv4 address or host name without a path.",
                color = MaterialTheme.colorScheme.error,
            )
        FilledTonalButton(
            { save(p.copy(host = host, server = server)) },
            enabled = valid && (host != p.host || server != p.server),
        ) {
            Text("Save hosts")
        }
        Text("Speed test target per direction")
        Choices(listOf("10 MB", "50 MB", "100 MB"), "${p.cap} MB") {
            save(p.copy(cap = it.substringBefore(" ").toInt()))
        }
        SettingsPrivacy(p, save, open)
    }
}

@Composable
fun Toggle(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, change)
    }
}
