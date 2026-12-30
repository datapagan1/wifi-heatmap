package dev.datapagan.heatmap.viewer

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.plan.Legend
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val GLES_VERSION = 2
private const val HEIGHT_STEP = .25f
private const val ROTATE_STEP = 15f
private const val TILT_STEP = 10f
private const val ZOOM_STEP = 1.25f
private const val DRAG_FACTOR = .35f
private const val PAN_FACTOR = 2f
private const val MIN_SPAN = 1f
private const val HALF = .5f
private const val CONTROL_HEIGHT_SHARE = .42f

private class ModelSurface(context: Context, onFailure: () -> Unit) : GLSurfaceView(context) {
    private val renderer = ModelRenderer { post { onFailure() } }
    private var pointers = 0
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f

    init {
        setEGLContextClientVersion(GLES_VERSION)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun publish(frame: ModelFrame?) {
        if (renderer.frame !== frame) {
            renderer.frame = frame
            requestRender()
        }
    }

    fun move(transform: (ModelOrbit) -> ModelOrbit) {
        renderer.orbit = transform(renderer.orbit)
        requestRender()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (
            event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL ||
                event.actionMasked == MotionEvent.ACTION_POINTER_UP
        ) {
            pointers = 0
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
        }
        val count = event.pointerCount
        val x = if (count == 1) event.x else (event.getX(0) + event.getX(1)) * HALF
        val y = if (count == 1) event.y else (event.getY(0) + event.getY(1)) * HALF
        val span =
            if (count == 1) 0f
            else hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0))
        if (event.actionMasked == MotionEvent.ACTION_MOVE && count == pointers) {
            val dx = x - lastX
            val dy = y - lastY
            if (count == 1) move { it.rotate(-dx * DRAG_FACTOR, dy * DRAG_FACTOR) }
            else
                move {
                    val factor = if (lastSpan > MIN_SPAN && span > MIN_SPAN) span / lastSpan else 1f
                    it.magnify(factor)
                        .pan(-dx * PAN_FACTOR / max(1, width), dy * PAN_FACTOR / max(1, height))
                }
        }
        pointers = count
        lastX = x
        lastY = y
        lastSpan = span
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

internal data class ModelViewerInput(
    val floor: Floor,
    val survey: Survey,
    val plan: Bitmap?,
    val style: ModelStyle,
    val cloud: File?,
)

@Composable
private fun rememberModelGeometry(input: ModelViewerInput, height: Float): Result<PlanModel>? {
    val result =
        remember(input.floor, input.survey, height) {
            mutableStateOf<Result<PlanModel>?>(null)
        }
    LaunchedEffect(result) {
        result.value =
            runCatching {
                withContext(Dispatchers.Default) { planModel(input.floor, input.survey, height) }
            }
                .onFailure { if (it is CancellationException) throw it }
    }
    return result.value
}

@Composable
private fun rememberSavedModelPoints(
    input: ModelViewerInput,
    showPoints: Boolean,
): Result<ModelPoints>? {
    // Horizontal coordinates depend on plan extent, not the assumed wall height.
    val result =
        remember(input.floor, input.survey, input.cloud) {
            mutableStateOf<Result<ModelPoints>?>(null)
        }
    LaunchedEffect(result, showPoints) {
        val cloud = input.cloud
        if (showPoints && cloud != null && result.value == null) {
            result.value =
                runCatching {
                    val (lo, hi) = input.floor.bounds(input.survey)
                    modelPoints(cloud, ModelBounds(lo, hi, ASSUMED_ROOM_HEIGHT))
                }
                    .onFailure { if (it is CancellationException) throw it }
        }
    }
    return if (showPoints) result.value else null
}

private data class ModelLoadState(
    val frame: ModelFrame? = null,
    val loading: Boolean = true,
    val failed: Boolean = false,
)

@Composable
private fun rememberModelFrame(
    input: ModelViewerInput,
    height: Float,
    showPoints: Boolean,
    background: Int,
): ModelLoadState {
    // The texture depends on the selected plan, survey, metric and style, not on model height.
    val texture =
        remember(input.floor, input.survey, input.plan, input.style) {
            mutableStateOf<Result<ModelTexture>?>(null)
        }
    LaunchedEffect(texture) {
        texture.value =
            runCatching { modelTexture(input.floor, input.survey, input.plan, input.style) }
                .onFailure { if (it is CancellationException) throw it }
    }
    // A changed capture/metric starts a new display. Height/point controls keep the last good
    // frame.
    val state = remember(input) { mutableStateOf(ModelLoadState()) }
    val geometry = rememberModelGeometry(input, height)
    val points = rememberSavedModelPoints(input, showPoints)
    val waitingForPoints = showPoints && input.cloud != null && points == null
    LaunchedEffect(state, texture.value, geometry, points, waitingForPoints, background) {
        val image = texture.value?.getOrNull()
        val model = geometry?.getOrNull()
        state.value =
            when {
                texture.value?.isFailure == true || geometry?.isFailure == true ->
                    state.value.copy(loading = false, failed = true)
                image == null || model == null || waitingForPoints ->
                    state.value.copy(loading = true, failed = false)
                else ->
                    ModelLoadState(
                        ModelFrame(
                            model,
                            image,
                            points?.getOrNull(),
                            background,
                            points?.isFailure == true,
                        ),
                        loading = false,
                    )
            }
    }
    return state.value
}

@Composable
private fun rememberModelSurface(failed: () -> Unit): ModelSurface {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val surface = remember(context) { ModelSurface(context, failed) }
    DisposableEffect(owner, surface) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> surface.onResume()
                Lifecycle.Event.ON_PAUSE -> surface.onPause()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            surface.publish(null)
            surface.onPause()
        }
    }
    return surface
}

@Suppress("FunctionNaming") // Compose UI entry point.
@Composable
internal fun ModelViewer(input: ModelViewerInput, prefs: Prefs, close: () -> Unit) {
    var height by rememberSaveable { mutableFloatStateOf(ASSUMED_ROOM_HEIGHT) }
    var showPoints by rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val background = MaterialTheme.colorScheme.surface.toArgb()
    val state = rememberModelFrame(input, height, showPoints, background)
    val frame = state.frame
    val surface = rememberModelSurface { failed = true }
    SideEffect { surface.publish(frame) }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "3D model",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(close) { Text("Close 3D model") }
                }
                Text(
                    "Read-only · extruded plan, not measured room height",
                    style = MaterialTheme.typography.bodySmall,
                )
                ModelPreview(
                    surface,
                    failed,
                    state,
                    Modifier.weight(1f).fillMaxWidth(),
                )
                ModelControls(
                    surface,
                    frame,
                    prefs,
                    input,
                    ModelControlState(
                        input.cloud != null,
                        height,
                        showPoints,
                        { height = it },
                        { showPoints = it },
                    ),
                )
            }
        }
    }
}

@Suppress("FunctionNaming") // Compose UI component.
@Composable
private fun ModelPreview(
    surface: ModelSurface,
    failed: Boolean,
    state: ModelLoadState,
    modifier: Modifier,
) {
    Box(modifier) {
        AndroidView(
            factory = { surface },
            modifier =
                Modifier.fillMaxSize().semantics {
                    contentDescription =
                        "Interactive three-dimensional plan. Use the controls to rotate, tilt, zoom or fit."
                },
        )
        if (failed || state.failed) {
            Surface(Modifier.align(Alignment.Center)) {
                Text(
                    when {
                        failed -> "3D rendering unavailable on this device."
                        state.frame != null -> "Could not update the model. Last model retained."
                        else -> "Could not display this model. Your plan and data are unchanged."
                    },
                    modifier = Modifier.padding(12.dp),
                )
            }
        } else if (state.loading) {
            if (state.frame != null) {
                Surface(Modifier.align(Alignment.TopEnd)) {
                    Text("Updating model…", Modifier.padding(8.dp))
                }
            } else CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}

private data class ModelControlState(
    val hasCloud: Boolean,
    val height: Float,
    val showPoints: Boolean,
    val setHeight: (Float) -> Unit,
    val setPoints: (Boolean) -> Unit,
)

@Suppress("FunctionNaming") // Compose UI component.
@Composable
private fun ModelControls(
    surface: ModelSurface,
    frame: ModelFrame?,
    prefs: Prefs,
    input: ModelViewerInput,
    controls: ModelControlState,
) {
    val configuration = LocalConfiguration.current
    val limit = (configuration.screenHeightDp * CONTROL_HEIGHT_SHARE).dp
    Column(
        Modifier.fillMaxWidth().heightIn(max = limit).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Legend(input.style.layer, input.survey.samples)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                "Assumed height: ${prefs.distance(controls.height)}",
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            OutlinedButton(
                {
                    controls.setHeight(
                        (controls.height - HEIGHT_STEP).coerceAtLeast(MIN_ROOM_HEIGHT)
                    )
                },
                enabled = controls.height > MIN_ROOM_HEIGHT,
            ) {
                Text("Lower")
            }
            OutlinedButton(
                {
                    controls.setHeight(
                        (controls.height + HEIGHT_STEP).coerceAtMost(MAX_ROOM_HEIGHT)
                    )
                },
                enabled = controls.height < MAX_ROOM_HEIGHT,
            ) {
                Text("Raise")
            }
            if (controls.hasCloud)
                FilterChip(
                    selected = controls.showPoints,
                    onClick = { controls.setPoints(!controls.showPoints) },
                    label = { Text("Saved points") },
                )
        }
        ModelOrbitButtons(surface)
        ModelSummary(frame)
        Text(
            "Drag to orbit · two fingers to pan or zoom",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Suppress("FunctionNaming") // Compose UI component.
@Composable
private fun ModelSummary(frame: ModelFrame?) {
    frame?.let {
        Text(
            "Confirmed walls: ${it.geometry.confirmedCount} · " +
                "Estimated: ${it.geometry.estimatedCount} · Openings: ${it.geometry.openings}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Gray: confirmed · Hatched amber: estimated · Teal: saved scan points",
            style = MaterialTheme.typography.bodySmall,
        )
        if (it.pointsUnavailable) {
            Text(
                "Saved points unavailable; plan model retained.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        it.points?.let { points ->
            Text(
                "Saved points: ${points.displayed} displayed of ${points.total}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Suppress("FunctionNaming") // Compose UI component.
@Composable
private fun ModelOrbitButtons(surface: ModelSurface) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton({ surface.move { it.rotate(-ROTATE_STEP, 0f) } }) { Text("Rotate left") }
        OutlinedButton({ surface.move { it.rotate(ROTATE_STEP, 0f) } }) { Text("Rotate right") }
        OutlinedButton({ surface.move { it.rotate(0f, TILT_STEP) } }) { Text("Tilt up") }
        OutlinedButton({ surface.move { it.rotate(0f, -TILT_STEP) } }) { Text("Tilt down") }
        OutlinedButton({ surface.move { it.magnify(ZOOM_STEP) } }) { Text("Zoom in") }
        OutlinedButton({ surface.move { it.magnify(1f / ZOOM_STEP) } }) { Text("Zoom out") }
        Button({ surface.move { ModelOrbit() } }) { Text("Fit model") }
    }
}
