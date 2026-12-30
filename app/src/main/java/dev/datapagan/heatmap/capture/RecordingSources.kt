// One function per source and the conversions they need.
@file:Suppress("TooManyFunctions")

package dev.datapagan.heatmap.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import dev.datapagan.heatmap.usableBssid
import java.io.File
import java.util.UUID

// 200 Hz, the fastest rate without HIGH_SAMPLING_RATE_SENSORS. SENSOR_DELAY_FASTEST throws in debug
// builds without it.
private const val SENSOR_PERIOD_US = 5_000
// Android allows a foreground app four scans in two minutes.
private const val SCAN_PERIOD_MS = 30_000L
private const val AXES = 3
// Three readings and three bias estimates.
private const val UNCALIBRATED_VALUES = 6
private const val MIN_RSSI = -126
private const val MAX_RSSI = -1
private const val HEX_RADIX = 16

private val SENSORS =
    mapOf(
        CaptureStream.ACCELEROMETER to Sensor.TYPE_ACCELEROMETER,
        CaptureStream.GYROSCOPE to Sensor.TYPE_GYROSCOPE,
        CaptureStream.MAGNETOMETER to Sensor.TYPE_MAGNETIC_FIELD,
        CaptureStream.BAROMETER to Sensor.TYPE_PRESSURE,
        CaptureStream.ACCELEROMETER_UNCALIBRATED to Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
        CaptureStream.GYROSCOPE_UNCALIBRATED to Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
        CaptureStream.MAGNETOMETER_UNCALIBRATED to Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
    )

private val NEEDS_LOCATION = setOf(CaptureStream.CONNECTED_IDENTITY, CaptureStream.WIFI_SCAN)

/** What the manifest says about each source at the start. [off] holds switched-off wire names. */
internal fun sourceStates(
    off: Set<String>,
    unavailable: Set<CaptureStream>,
    denied: Set<CaptureStream>,
) =
    CaptureStream.entries.associateWith {
        when {
            it.wire in off -> CaptureStreamState.DISABLED
            it in unavailable -> CaptureStreamState.UNAVAILABLE
            it in denied -> CaptureStreamState.PERMISSION_DENIED
            else -> CaptureStreamState.ENABLED
        }
    }

internal fun sourceStates(context: Context, off: Set<String>, depth: Boolean) =
    context.getSystemService(SensorManager::class.java).let { sensors ->
        val unavailable = buildSet {
            add(CaptureStream.VIDEO) // Not recorded yet.
            if (!depth) addAll(listOf(CaptureStream.RAW_DEPTH, CaptureStream.SMOOTHED_DEPTH))
            SENSORS.forEach { (stream, type) ->
                if (sensors.getDefaultSensor(type) == null) add(stream)
            }
            val location = context.getSystemService(LocationManager::class.java)
            if (!location.isLocationEnabled) add(CaptureStream.WIFI_SCAN)
        }
        val precise =
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        sourceStates(off, unavailable, if (precise) emptySet() else NEEDS_LOCATION)
    }

internal fun recordingsDirectory(context: Context) = File(context.noBackupFilesDir, "captures")

internal fun startRecording(
    context: Context,
    streams: Map<CaptureStream, CaptureStreamState>,
    mode: CaptureMode,
    onEnd: (RecordingResult) -> Unit,
): Recording {
    fun version(name: String) = runCatching {
        context.packageManager.getPackageInfo(name, 0).versionName
    }
        .getOrNull()
    val id = UUID.randomUUID().toString()
    val info =
        CaptureInfo(
            id,
            SystemClock.elapsedRealtimeNanos(),
            System.currentTimeMillis(),
            version(context.packageName).orEmpty(),
            Build.MODEL.orEmpty(),
            Build.VERSION.RELEASE.orEmpty(),
            version("com.google.ar.core"),
            mode,
            streams,
        )
    val recording = Recording(File(recordingsDirectory(context), id), info, onEnd = onEnd)
    val thread = HandlerThread("capture-sources").apply { start() }
    val handler = Handler(thread.looper)
    recording.recordSensors(context, handler)
    recording.recordIdentity(context, handler)
    recording.recordScans(context, handler)
    recording.onStop { thread.quitSafely() }
    return recording
}

private fun Recording.observe(stream: CaptureStream, read: () -> CaptureAux) {
    runCatching(read).onSuccess(::aux).onFailure { fail(stream) }
}

private fun Recording.recordSensors(context: Context, handler: Handler) {
    val manager = context.getSystemService(SensorManager::class.java)
    SENSORS.filterKeys(::on).forEach { (stream, type) ->
        val sensor = manager.getDefaultSensor(type) ?: return@forEach
        val size =
            when (stream) {
                CaptureStream.BAROMETER -> 1
                in UNCALIBRATED_STREAMS -> UNCALIBRATED_VALUES
                else -> AXES
            }
        val listener =
            object : SensorEventListener {
                // Non-finite values are refused by CaptureMotion and counted as dropped.
                override fun onSensorChanged(event: SensorEvent) =
                    observe(stream) {
                        CaptureMotion(
                            stream,
                            SystemClock.elapsedRealtimeNanos(),
                            event.timestamp,
                            event.values.take(size),
                            event.accuracy,
                        )
                    }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
        if (manager.registerListener(listener, sensor, SENSOR_PERIOD_US, handler))
            onStop { manager.unregisterListener(listener) }
        else fail(stream)
    }
}

/**
 * The name and encoding for WifiInfo and WifiSsid text: quoted UTF-8, or bare hex bytes. Null if
 * unknown or, before Android 13, not recoverable.
 */
internal fun captureSsid(raw: String?): Pair<String?, CaptureSsidEncoding?> =
    when {
        raw == null -> null to null
        raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"') ->
            textSsid(raw.substring(1, raw.length - 1))
        raw.isNotEmpty() &&
            raw.length % 2 == 0 &&
            raw.all { it.digitToIntOrNull(HEX_RADIX) != null } -> raw to CaptureSsidEncoding.HEX
        else -> null to null
    }

/** An unquoted name. A replacement character means the original bytes are lost. */
internal fun textSsid(name: String?): Pair<String?, CaptureSsidEncoding?> =
    if (name == null || name == "<unknown ssid>" || '\uFFFD' in name) null to null
    else name to CaptureSsidEncoding.TEXT

@Suppress("DEPRECATION")
private fun identity(wifi: WifiManager, state: CaptureConnectionState): CaptureConnectedIdentity {
    val now = SystemClock.elapsedRealtimeNanos()
    val info = if (state == CaptureConnectionState.CONNECTED) wifi.connectionInfo else null
    val (ssid, encoding) = captureSsid(info?.ssid)
    return CaptureConnectedIdentity(
        now,
        ssid,
        usableBssid(info?.bssid),
        info?.frequency?.takeIf { it > 0 },
        info?.rssi?.takeIf { it in MIN_RSSI..MAX_RSSI },
        state,
        encoding,
    )
}

private fun Recording.recordIdentity(context: Context, handler: Handler) {
    if (!on(CaptureStream.CONNECTED_IDENTITY)) return
    val wifi = context.getSystemService(WifiManager::class.java)
    val connections = context.getSystemService(ConnectivityManager::class.java)
    fun record(state: CaptureConnectionState) =
        observe(CaptureStream.CONNECTED_IDENTITY) { identity(wifi, state) }
    val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                record(CaptureConnectionState.CONNECTED)

            override fun onLost(network: Network) = record(CaptureConnectionState.DISCONNECTED)
        }
    // No callback arrives while there is no Wi-Fi, so say that nothing is known yet.
    val active = connections.getNetworkCapabilities(connections.activeNetwork)
    if (active?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true)
        record(CaptureConnectionState.UNKNOWN)
    val request =
        NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    runCatching { connections.registerNetworkCallback(request, callback, handler) }
        .onSuccess { onStop { connections.unregisterNetworkCallback(callback) } }
        .onFailure { fail(CaptureStream.CONNECTED_IDENTITY) }
}

@Suppress("DEPRECATION")
private fun scan(result: ScanResult, now: Long, batch: Long): CaptureScan {
    val (ssid, encoding) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            captureSsid(result.wifiSsid?.toString())
        else textSsid(result.SSID)
    return CaptureScan(
        now,
        batch,
        result.timestamp,
        ssid,
        usableBssid(result.BSSID),
        result.frequency,
        result.level,
        result.capabilities,
        CaptureScanDetails(
            result.channelWidth,
            result.centerFreq0,
            result.centerFreq1,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) result.wifiStandard else null,
        ),
        encoding,
    )
}

// Only reached when precise location is granted; a later revocation is counted as a drop.
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private fun Recording.recordScans(context: Context, handler: Handler) {
    if (!on(CaptureStream.WIFI_SCAN)) return
    val wifi = context.getSystemService(WifiManager::class.java)
    var batch = 0L
    val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                runCatching {
                    val now = SystemClock.elapsedRealtimeNanos()
                    val results = wifi.scanResults
                    if (results.isEmpty())
                        aux(CaptureScan(now, batch, null, null, null, null, null, null))
                    else
                        results.forEach {
                            observe(CaptureStream.WIFI_SCAN) { scan(it, now, batch) }
                        }
                    batch++
                }
                    .onFailure { fail(CaptureStream.WIFI_SCAN) }
            }
        }
    val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
    else context.registerReceiver(receiver, filter, null, handler)
    val request =
        object : Runnable {
            override fun run() {
                // False means Android throttled the request; the next one is in 30 s.
                runCatching { wifi.startScan() }.onFailure { fail(CaptureStream.WIFI_SCAN) }
                handler.postDelayed(this, SCAN_PERIOD_MS)
            }
        }
    handler.post(request)
    onStop {
        handler.removeCallbacks(request)
        context.unregisterReceiver(receiver)
    }
}
