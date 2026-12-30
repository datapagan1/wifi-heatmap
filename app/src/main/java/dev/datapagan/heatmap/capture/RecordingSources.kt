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
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.annotation.RequiresApi
import dev.datapagan.heatmap.network.usableBssid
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

/** Sources that exist only while ARCore runs. */
private val CAMERA_SOURCES =
    setOf(
        CaptureStream.POSES,
        CaptureStream.TRACKING,
        CaptureStream.LIGHT,
        CaptureStream.CAMERA_INTRINSICS,
        CaptureStream.FEATURE_POINTS,
        CaptureStream.PLANES,
        CaptureStream.RAW_DEPTH,
        CaptureStream.SMOOTHED_DEPTH,
        CaptureStream.VIDEO,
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

/** [camera] is whether ARCore runs, [depth] whether it can measure depth. */
internal fun sourceStates(context: Context, off: Set<String>, camera: Boolean, depth: Boolean) =
    context.getSystemService(SensorManager::class.java).let { sensors ->
        val unavailable = buildSet {
            // Asked only if it matters: the vendor's codecs answer this.
            if (camera && CaptureStream.VIDEO.wire !in off && !videoAvailable())
                add(CaptureStream.VIDEO)
            if (!camera) addAll(CAMERA_SOURCES)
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
    val thread = HandlerThread("capture-sources").apply { start() }
    var recording: Recording? = null
    return runCatching {
        val handler = Handler(thread.looper)
        Recording(File(recordingsDirectory(context), id), info, onEnd = onEnd).apply {
            recording = this
            onStop { thread.quitSafely() }
            recordSensors(context, handler)
            start(CaptureStream.CONNECTED_IDENTITY) { recordIdentity(context, handler) }
            start(CaptureStream.WIFI_SCAN) { recordScans(context, handler) }
        }
    }
        .onFailure {
            recording?.stop()
            thread.quit()
        }
        .getOrThrow()
}

/** A source that cannot start is counted, and leaves the others running. */
private fun Recording.start(stream: CaptureStream, source: Recording.() -> Unit) {
    if (on(stream) && !stopped) runCatching { source() }.onFailure { fail(stream) }
}

private fun Recording.observe(stream: CaptureStream, read: () -> CaptureAux) {
    if (!stopped) runCatching(read).onSuccess(::aux).onFailure { fail(stream) }
}

private fun Recording.recordSensors(context: Context, handler: Handler) {
    val manager = context.getSystemService(SensorManager::class.java)
    SENSORS.forEach { (stream, type) ->
        start(stream) { recordSensor(manager, stream, manager.getDefaultSensor(type)!!, handler) }
    }
}

private fun Recording.recordSensor(
    manager: SensorManager,
    stream: CaptureStream,
    sensor: Sensor,
    handler: Handler,
) {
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
    check(manager.registerListener(listener, sensor, SENSOR_PERIOD_US, handler))
    onStop { manager.unregisterListener(listener) }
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

private fun identity(info: WifiInfo?, state: CaptureConnectionState): CaptureConnectedIdentity {
    val (ssid, encoding) = captureSsid(info?.ssid)
    return CaptureConnectedIdentity(
        SystemClock.elapsedRealtimeNanos(),
        ssid,
        usableBssid(info?.bssid),
        info?.frequency?.takeIf { it > 0 },
        info?.rssi?.takeIf { it in MIN_RSSI..MAX_RSSI },
        state,
        encoding,
    )
}

/** Reports each connected Wi-Fi network's own details, and the end of the last one. */
private class WifiWatch : ConnectivityManager.NetworkCallback {
    private val wifi: WifiManager
    private val record: (WifiInfo?, CaptureConnectionState) -> Unit
    private val networks = mutableSetOf<Network>() // Callback thread only.

    constructor(wifi: WifiManager, record: (WifiInfo?, CaptureConnectionState) -> Unit) : super() {
        this.wifi = wifi
        this.record = record
    }

    @RequiresApi(Build.VERSION_CODES.S)
    constructor(
        flags: Int,
        wifi: WifiManager,
        record: (WifiInfo?, CaptureConnectionState) -> Unit,
    ) : super(flags) {
        this.wifi = wifi
        this.record = record
    }

    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        networks.add(network)
        @Suppress("DEPRECATION")
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) caps.transportInfo as? WifiInfo
            // Not tied to a network, so it says nothing certain about one of several.
            else wifi.connectionInfo.takeIf { networks.size == 1 }
        record(info, CaptureConnectionState.CONNECTED)
    }

    override fun onLost(network: Network) {
        networks.remove(network)
        if (networks.isEmpty()) record(null, CaptureConnectionState.DISCONNECTED)
    }
}

private fun Recording.recordIdentity(context: Context, handler: Handler) {
    val wifi = context.getSystemService(WifiManager::class.java)
    val connections = context.getSystemService(ConnectivityManager::class.java)
    fun record(info: WifiInfo?, state: CaptureConnectionState) =
        observe(CaptureStream.CONNECTED_IDENTITY) { identity(info, state) }
    val callback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            WifiWatch(
                ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO,
                wifi,
                ::record,
            )
        else WifiWatch(wifi, ::record)
    // No callback arrives while there is no Wi-Fi, so say that nothing is known yet.
    val active = connections.getNetworkCapabilities(connections.activeNetwork)
    if (active?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true)
        record(null, CaptureConnectionState.UNKNOWN)
    val request =
        NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    connections.registerNetworkCallback(request, callback, handler)
    onStop { connections.unregisterNetworkCallback(callback) }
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
    val wifi = context.getSystemService(WifiManager::class.java)
    var batch = 0L
    var waiting = false // For the result of an accepted request. Handler thread only.
    val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (stopped) return
                val requested = waiting
                waiting = false
                // After a failed scan Android repeats its last results. They are not new. A refused
                // request was already counted.
                if (!intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, true)) {
                    if (requested) fail(CaptureStream.WIFI_SCAN)
                    return
                }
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
    onStop { context.unregisterReceiver(receiver) }
    val request =
        object : Runnable {
            override fun run() {
                if (stopped) return
                // False means that Android refused, usually because of its limit on scans.
                waiting = runCatching { wifi.startScan() }.getOrDefault(false)
                if (!waiting) fail(CaptureStream.WIFI_SCAN)
                if (!stopped) handler.postDelayed(this, SCAN_PERIOD_MS)
            }
        }
    handler.post(request)
    onStop { handler.removeCallbacks(request) }
}
