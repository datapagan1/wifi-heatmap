package dev.datapagan.heatmap.network

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.*
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import dev.datapagan.heatmap.PingOutcome
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Sample
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * A [Sample] with the connection it was read from, so later probes can reject a changed one.
 *
 * @property ssid null if the name is unknown.
 */
internal data class WifiReading(val sample: Sample, val network: Network, val ssid: String?)

/** Reads the connected Wi-Fi and runs active tests over that network. */
class Diagnostics(private val app: Application) {
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val rssiTracker = RssiTracker()

    private fun network(): Network {
        val n = cm.activeNetwork
        check(
            n != null &&
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ==
                    true
        ) {
            "Connect to Wi-Fi before measuring."
        }
        return n
    }

    /**
     * Reads the current signal as a sample at [p] (plan or AR metres, as the caller uses them),
     * without probing.
     *
     * @param height metres, stored unchanged.
     * @param auto the value of [Sample.automatic].
     * @throws IllegalStateException if Wi-Fi is not connected, has no valid reading or changed
     *   during the read.
     */
    @Suppress("DEPRECATION")
    internal fun read(p: Pt, height: Float? = null, auto: Boolean = false): WifiReading {
        val n = network()
        // The system may redact BSSID without precise location. Never persist its placeholder.
        val w = wifi.connectionInfo
        check(w.rssi in -126..-1 && w.frequency > 0) { "Waiting for a valid Wi-Fi reading" }
        val bssid = usableBssid(w.bssid)
        val sample =
            Sample(
                p,
                height = height,
                rssi = w.rssi,
                frequency = w.frequency,
                link = w.linkSpeed.takeIf { it > 0 },
                automatic = auto,
                bssid = bssid,
                apIdentityAvailable = bssid != null,
            )
        check(cm.activeNetwork == n) { "Wi-Fi changed during reading" }
        return WifiReading(
            sample.copy(
                rssiUnchangedMs =
                    rssiTracker.observe(n.networkHandle, sample, SystemClock.elapsedRealtime())
            ),
            n,
            knownSsid(w.ssid),
        )
    }

    @Suppress("DEPRECATION")
    private fun isCurrent(reading: WifiReading): Boolean {
        if (cm.activeNetwork != reading.network) return false
        val w = wifi.connectionInfo
        return reading.ssid == knownSsid(w.ssid) &&
            reading.sample.matchesConnection(
                reading.network.networkHandle,
                cm.activeNetwork?.networkHandle,
                w.bssid,
                w.frequency,
            )
    }

    /**
     * Pings the target three times on `Dispatchers.IO` and returns the reading's sample with the
     * result. A failed ping or a changed connection is reported in [Sample.pingOutcome].
     * Cancellation is still thrown. The sample is unchanged if probing is off.
     */
    internal suspend fun ping(reading: WifiReading, prefs: Prefs): Sample =
        withContext(Dispatchers.IO) {
            val sample = reading.sample
            if (!prefs.probe) return@withContext sample
            val unavailable = sample.copy(pingOutcome = PingOutcome.Unavailable)
            val rejected = sample.copy(pingOutcome = PingOutcome.ConnectionChanged)
            if (
                Build.VERSION.SDK_INT >= 37 &&
                    app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) !=
                        PackageManager.PERMISSION_GRANTED
            )
                return@withContext unavailable
            if (!isCurrent(reading)) return@withContext rejected
            val n = reading.network
            val props = cm.getLinkProperties(n) ?: return@withContext unavailable
            val gateway =
                props.routes
                    .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                    ?.gateway
                    ?.hostAddress
            val host = prefs.host.ifBlank { gateway ?: return@withContext unavailable }
            if (!host.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")))
                return@withContext unavailable
            val address =
                runCatching {
                    n.getAllByName(host).filterIsInstance<Inet4Address>().first().hostAddress
                }
                    .getOrNull() ?: return@withContext unavailable
            val local =
                props.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
                    ?: return@withContext unavailable
            if (!isCurrent(reading)) return@withContext rejected
            val result = pingOutput(local, address)
            ensureActive()
            if (!isCurrent(reading)) return@withContext rejected
            if (result == null) unavailable
            else parsePing(result, sample, host.takeIf { prefs.identifiers })
        }

    /**
     * Runs an ndt7 download, then an upload, on `Dispatchers.IO` and returns the sample with both
     * rates in Mbps. Throws if a test fails or the Wi-Fi connection changes.
     */
    internal suspend fun speed(reading: WifiReading, prefs: Prefs): Sample =
        withContext(Dispatchers.IO) {
            val n = reading.network
            val sample = reading.sample
            val client =
                OkHttpClient.Builder()
                    .socketFactory(n.socketFactory)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String) =
                                n.getAllByName(hostname).toList()
                        }
                    )
                    .callTimeout(15, TimeUnit.SECONDS)
                    .build()
            try {
                check(isCurrent(reading)) { "Wi-Fi changed during test" }
                val urls =
                    if (prefs.server.isEmpty()) {
                        val req =
                            Request.Builder()
                                .url("https://locate.measurementlab.net/v2/nearest/ndt/ndt7")
                                .header("User-Agent", "WifiHeatmap")
                                .build()
                        val json =
                            client.newCall(req).execute().use {
                                check(it.isSuccessful) { "M-Lab discovery failed (${it.code})" }
                                JSONObject(it.body.string())
                            }
                        json.getJSONArray("results").getJSONObject(0).getJSONObject("urls")
                    } else null
                suspend fun test(direction: String): Float {
                    ensureActive()
                    check(isCurrent(reading)) { "Wi-Fi changed during test" }
                    val path = "/ndt/v7/$direction"
                    val url = urls?.getString("wss://$path") ?: "wss://${prefs.server}$path"
                    require(url.startsWith("wss://"))
                    val req =
                        Request.Builder()
                            .url(url)
                            .header("User-Agent", "WifiHeatmap")
                            .header("Sec-WebSocket-Protocol", "net.measurementlab.ndt.v7")
                            .build()
                    return withTimeout(20000) {
                        whileConnectionCurrent({ isCurrent(reading) }) {
                            transfer(client, req, direction == "upload", prefs.cap * 1_000_000L)
                        }
                    }
                }
                val down = test("download")
                val up = test("upload")
                check(isCurrent(reading)) { "Wi-Fi changed during test" }
                sample.copy(down = down, up = up, target = prefs.server.ifEmpty { "M-Lab" })
            } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
            }
        }
}

private const val PING_PROCESS_TIMEOUT_SECONDS = 3L

private fun pingOutput(local: String, address: String): String? = runCatching {
    val process =
        ProcessBuilder(
                "/system/bin/ping",
                "-n",
                "-I",
                local,
                "-c",
                "3",
                "-i",
                "0.25",
                "-W",
                "1",
                "-w",
                "2",
                address,
            )
            .redirectErrorStream(true)
            .start()
    try {
        if (!process.waitFor(PING_PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            return@runCatching null
        process.inputStream.bufferedReader().use { it.readText() }
    } finally {
        process.destroy()
    }
}
    .getOrNull()

private const val CONNECTION_CHECK_MS = 250L

/**
 * Runs [operation] while polling [current] independently of WebSocket callbacks: a stalled transfer
 * may have no frames at all. A failed child check cancels the enclosing transfer, which closes its
 * socket in finally.
 */
internal suspend fun <T> whileConnectionCurrent(
    current: () -> Boolean,
    operation: suspend () -> T,
): T = coroutineScope {
    fun checkConnection() = check(current()) { "Wi-Fi changed during test" }
    checkConnection()
    val monitor =
        launch(Dispatchers.IO) {
            while (isActive) {
                delay(CONNECTION_CHECK_MS)
                checkConnection()
            }
        }
    try {
        val result = operation()
        checkConnection()
        result
    } finally {
        monitor.cancel()
    }
}

private enum class UploadSource(val group: String, val byteField: String) {
    APP("AppInfo", "NumBytes"),
    TCP("TCPInfo", "BytesReceived"),
}

private data class UploadCounters(
    val source: UploadSource,
    val micros: Long,
    val bytes: Long,
    val rateMicros: Long,
)

private const val MICROS_PER_MILLISECOND = 1000L

// optLong accepts strings/fractions and silently returns zero for missing data.
private fun JSONObject.integer(key: String) =
    when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

// Linux TCP_INFO's LastDataRecv includes control frames. Check before multiplying to
// avoid overflow and a zero/negative denominator; invalid optional data leaves time unchanged.
private fun trimTcpIdle(micros: Long, idleMs: Long?): Long =
    if (idleMs != null && micros > 0 && idleMs in 0..(micros - 1) / MICROS_PER_MILLISECOND)
        micros - idleMs * MICROS_PER_MILLISECOND
    else micros

// NDT7 uses int64 cumulative counters. TCPInfo counts transport bytes including WebSocket/TLS
// overhead, whereas AppInfo counts only application payload. Never combine their series.
private fun uploadCounters(text: String, selected: UploadSource?): UploadCounters? {
    val report = JSONObject(text)
    val source = selected ?: if (report.has("AppInfo")) UploadSource.APP else UploadSource.TCP
    if (!report.has(source.group)) return null
    val info = report.getJSONObject(source.group)
    // TCPInfo's individual fields are optional. An incomplete report gives no measurement.
    val incomplete =
        source == UploadSource.TCP && (!info.has("ElapsedTime") || !info.has(source.byteField))

    return if (incomplete) null
    else {
        val micros = checkNotNull(info.integer("ElapsedTime"))
        val bytes = checkNotNull(info.integer(source.byteField))
        val rateMicros =
            if (source == UploadSource.TCP) trimTcpIdle(micros, info.integer("LastDataRecv"))
            else micros
        UploadCounters(source, micros, bytes, rateMicros)
    }
}

/**
 * One ndt7 transfer of about [cap] bytes; returns Mbps. Use server-reported received bytes for
 * upload. Queued bytes are not throughput. There is no overall timeout; the caller sets one.
 */
internal suspend fun transfer(
    client: WebSocket.Factory,
    req: Request,
    upload: Boolean,
    cap: Long,
    nowNanos: () -> Long = System::nanoTime,
): Float = coroutineScope {
    val result = CompletableDeferred<Float>()
    var rate = 0f
    var start = 0L
    var received = 0L
    var uploadSource: UploadSource? = null
    var uploadMicros = 0L
    var uploadBytes = 0L
    val socket =
        client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    start = nowNanos()
                    if (upload)
                        launch(Dispatchers.IO) {
                            val block = kotlin.random.Random.nextBytes(65536).toByteString()
                            var sent = 0L
                            while (
                                isActive &&
                                    !result.isCompleted &&
                                    sent < cap &&
                                    nowNanos() - start < 10_000_000_000L
                            ) {
                                if (webSocket.queueSize() > 512 * 1024) {
                                    delay(2)
                                    continue
                                }
                                val size = minOf(cap - sent, block.size.toLong()).toInt()
                                if (!webSocket.send(block.substring(0, size))) break
                                sent += size
                            }
                        }
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    if (upload) return
                    received += bytes.size
                    val elapsed = nowNanos() - start
                    if (elapsed > 0) rate = received * 8000f / elapsed
                    if (received >= cap) finish()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!upload) return
                    runCatching {
                        uploadCounters(text, uploadSource)?.let { counters ->
                            val (source, us, bytes) = counters
                            check(us >= uploadMicros && bytes >= uploadBytes)
                            check(source != UploadSource.APP || bytes <= cap)
                            check(us != 0L || bytes == 0L)
                            uploadSource = source
                            uploadMicros = us
                            uploadBytes = bytes
                            if (counters.rateMicros > 0 && bytes > 0)
                                rate = bytes * 8f / counters.rateMicros
                            if (bytes >= cap) finish()
                        }
                    }
                        .onFailure {
                            result.completeExceptionally(
                                IllegalStateException("Invalid upload measurement")
                            )
                        }
                }

                private fun finish() {
                    if (rate > 0f) result.complete(rate)
                    else result.completeExceptionally(IllegalStateException("No throughput data"))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (code == 1000) finish()
                    else
                        result.completeExceptionally(
                            IllegalStateException("Speed test interrupted")
                        )
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    result.completeExceptionally(
                        IllegalStateException("Speed test connection failed")
                    )
                }
            },
        )
    try {
        result.await()
    } finally {
        socket.cancel()
    }
}

/**
 * Adds the output of the system `ping` command to [sample]: average time in ms and loss in percent.
 * [host] becomes [Sample.target].
 */
internal fun parsePing(result: String, sample: Sample, host: String?): Sample {
    // An OS permission failure provides no information about packet loss.
    if ("packets transmitted" !in result) return sample.copy(pingOutcome = PingOutcome.Unavailable)
    val replies =
        Regex("""time[=<]([0-9.]+)""")
            .findAll(result)
            .mapNotNull { it.groupValues[1].toFloatOrNull() }
            .toList()
    val loss =
        Regex("""([0-9.]+)% packet loss""").find(result)?.groupValues?.get(1)?.toFloatOrNull()
    return if (loss == null && replies.isEmpty()) sample.copy(pingOutcome = PingOutcome.Unavailable)
    else
        sample.copy(
            ping = replies.takeIf { it.isNotEmpty() }?.average()?.toFloat(),
            loss = loss,
            target = host,
            pingOutcome = PingOutcome.Measured,
        )
}
