package dev.datapagan.heatmap

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.datapagan.heatmap.capture.CaptureNetwork
import dev.datapagan.heatmap.capture.CapturePingOutcome
import dev.datapagan.heatmap.capture.CaptureStream
import dev.datapagan.heatmap.capture.CaptureStreamState
import dev.datapagan.heatmap.capture.CaptureWifi
import dev.datapagan.heatmap.capture.RecordingOutcome
import dev.datapagan.heatmap.capture.RecordingResult
import dev.datapagan.heatmap.capture.sourceStates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val MEGABYTE = 1_000_000.0
private const val MS_PER_SECOND = 1000
private const val SECONDS_PER_MINUTE = 60
private const val STATUS_PERIOD_MS = 500L

internal fun sizeText(bytes: Long) = "%.1f MB".format(bytes / MEGABYTE)

internal fun timeText(ms: Long): String {
    val seconds = ms / MS_PER_SECOND
    return "%d:%02d".format(seconds / SECONDS_PER_MINUTE, seconds % SECONDS_PER_MINUTE)
}

private val CaptureStream.label
    get() =
        when (this) {
            CaptureStream.POSES -> "Camera positions"
            CaptureStream.WIFI -> "Wi-Fi signal readings"
            CaptureStream.RAW_DEPTH -> "Raw depth and confidence"
            CaptureStream.SMOOTHED_DEPTH -> "Smoothed depth"
            CaptureStream.ACCELEROMETER -> "Accelerometer"
            CaptureStream.GYROSCOPE -> "Gyroscope"
            CaptureStream.MAGNETOMETER -> "Magnetometer"
            CaptureStream.BAROMETER -> "Barometer"
            CaptureStream.ACCELEROMETER_UNCALIBRATED -> "Uncalibrated accelerometer"
            CaptureStream.GYROSCOPE_UNCALIBRATED -> "Uncalibrated gyroscope"
            CaptureStream.MAGNETOMETER_UNCALIBRATED -> "Uncalibrated magnetometer"
            CaptureStream.CONNECTED_IDENTITY -> "Connected network name and ID"
            CaptureStream.WIFI_SCAN -> "Nearby network names and IDs"
            CaptureStream.TRACKING -> "Camera tracking state"
            CaptureStream.LIGHT -> "Light estimate"
            CaptureStream.CAMERA_INTRINSICS -> "Camera calibration"
            CaptureStream.FEATURE_POINTS -> "Feature points"
            CaptureStream.PLANES -> "Detected surfaces"
            CaptureStream.VIDEO -> "Camera video"
        }

/** What to tell the user once a recording has ended. */
internal fun recordingMessage(result: RecordingResult) = buildString {
    val size = "${timeText(result.durationMs)}, ${sizeText(result.bytes)}"
    append(
        when (result.outcome) {
            RecordingOutcome.SAVED -> "Recording saved in the app ($size)."
            RecordingOutcome.STORAGE_FULL ->
                "Recording stopped because the phone ran out of storage. Everything recorded up " +
                    "to then is saved in the app ($size)."
            RecordingOutcome.INCOMPLETE ->
                "The recording could not be completed. What was written is kept in the app " +
                    "($size). Check free storage."
            RecordingOutcome.NOT_STARTED -> "Recording could not start. Check free storage."
        }
    )
    if (result.outcome != RecordingOutcome.NOT_STARTED)
        append(" Export or delete it in Settings, Recordings.")
    if (result.drops.isNotEmpty())
        append(
            "\n\nSome data was missed: " +
                result.drops.entries.joinToString { "${it.key.label}: ${it.value}" }
        )
}

/** The Wi-Fi observation for the recording, without its probe results. */
internal fun captureWifi(
    reading: WifiReading?,
    surveySsid: String?,
    plan: Pt?,
    height: Float?,
): CaptureWifi {
    val sample = reading?.sample
    return CaptureWifi(
        elapsedNs = android.os.SystemClock.elapsedRealtimeNanos(),
        wallMs = System.currentTimeMillis(),
        network =
            when {
                reading == null -> CaptureNetwork.UNAVAILABLE
                reading.ssid == null || surveySsid == null -> CaptureNetwork.UNVERIFIED
                surveySsid != reading.ssid -> CaptureNetwork.CHANGED
                else -> CaptureNetwork.VERIFIED
            },
        rssi = sample?.rssi,
        frequency = sample?.frequency,
        link = sample?.link,
        unchangedMs = sample?.rssiUnchangedMs,
        apIdentityAvailable = sample?.apIdentityAvailable,
        planX = plan?.x,
        planY = plan?.y,
        height = height,
    )
}

/** Adds the probe results of [sample], which was pinged between the two times. */
internal fun CaptureWifi.probed(sample: Sample, startNs: Long, endNs: Long) =
    if (sample.pingOutcome == null) this
    else
        copy(
            ping = sample.ping,
            loss = sample.loss,
            pingOutcome = CapturePingOutcome.valueOf(sample.pingOutcome.name),
            pingStartNs = startNs,
            pingEndNs = endNs,
        )

/** The Record button, or the running recording with its Stop button. */
@Suppress("FunctionNaming")
@Composable
internal fun RecordBar(walk: Walk, enabled: Boolean, choose: () -> Unit) {
    val feed = walk.feed
    if (feed == null) {
        FilledTonalButton(choose, enabled = enabled) { Text("Record data") }
        return
    }
    var status by remember(feed) { mutableStateOf("0:00") }
    LaunchedEffect(feed) {
        walk.keepScreenOn = true
        try {
            while (!feed.recording.stopped) {
                val bytes = withContext(Dispatchers.IO) { feed.recording.bytes() }
                status = "${timeText(feed.recording.elapsedMs())} · ${sizeText(bytes)}"
                delay(STATUS_PERIOD_MS)
            }
            walk.endRecording()
        } finally {
            walk.keepScreenOn = false
        }
    }
    RecordingStatus(status, walk::endRecording)
}

@Suppress("FunctionNaming")
@Composable
internal fun RecordingStatus(status: String, stop: () -> Unit) {
    Text("● Recording $status")
    Button(stop) { Text("Stop recording") }
}

/** The notice and source switches, before a recording starts. */
@Suppress("FunctionNaming")
@Composable
internal fun RecordSheet(
    off: Set<String>,
    walk: Walk,
    setOff: (Set<String>) -> Unit,
    start: () -> Unit,
    cancel: () -> Unit,
) {
    val context = LocalContext.current
    val camera = walk.running
    // Changes after a permission answer, so that the states are read again.
    var asked by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(RequestMultiplePermissions()) { asked++ }
    val states =
        remember(off, camera, walk.depth, asked) { sourceStates(context, off, camera, walk.depth) }
    BackHandler(onBack = cancel)
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Record data", style = MaterialTheme.typography.titleLarge)
            Text(
                "Saves shapes and distances seen by the camera (no photos or video), sensor " +
                    "readings, and the names and IDs of your network and of nearby ones."
            )
            Text(
                "It stays in this app on this phone, is not encrypted and is not uploaded. It " +
                    "stops when you tap Stop or leave the walk or the app. Pausing the walk does not " +
                    "stop it."
            )
            Text(
                "Export or delete recordings in Settings, Recordings. Clearing the app's " +
                    "storage or uninstalling also removes them.",
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(start) { Text("Start recording") }
                TextButton(cancel) { Text("Cancel") }
            }
            if (!camera)
                Text("The camera is not tracking, so only Wi-Fi and phone sensors are recorded.")
            if (CaptureStreamState.PERMISSION_DENIED in states.values) {
                Text("Network names need precise location. Without it the rest is recorded.")
                OutlinedButton({
                    permission.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                        )
                    )
                }) {
                    Text("Allow precise location")
                }
            }
            // The app does not record video yet, so there is nothing to switch.
            states.minus(CaptureStream.VIDEO).forEach { (stream, state) ->
                SourceSwitch(stream, state) { on ->
                    setOff(if (on) off - stream.wire else off + stream.wire)
                }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun SourceSwitch(stream: CaptureStream, state: CaptureStreamState, set: (Boolean) -> Unit) {
    val on = state != CaptureStreamState.DISABLED
    val available = state != CaptureStreamState.UNAVAILABLE
    val note =
        when {
            state == CaptureStreamState.UNAVAILABLE ->
                if (stream == CaptureStream.WIFI_SCAN) "Turn on location in Android settings"
                else "Not available"
            state == CaptureStreamState.PERMISSION_DENIED -> "Needs precise location"
            stream == CaptureStream.POSES && !on -> "Depth cannot be joined into one 3D map"
            else -> null
        }
    Row(
        Modifier.fillMaxWidth()
            .toggleable(on && available, available, Role.Switch, onValueChange = set)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stream.label)
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        Switch(on && available, null, enabled = available)
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun RecordingNotice(vm: Maps) {
    val notice by vm.recordingNotice.collectAsStateWithLifecycle()
    notice?.let {
        AlertDialog(
            onDismissRequest = { vm.recordingNotice.value = null },
            title = { Text("Recording ended") },
            text = { Text(it, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton({ vm.recordingNotice.value = null }) { Text("OK") } },
        )
    }
}
