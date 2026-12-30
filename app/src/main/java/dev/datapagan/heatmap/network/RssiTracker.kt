package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.Sample

internal const val RSSI_STALE_AFTER_MS = 5_000L
private const val RSSI_MAX_GAP_MS = 2_000L

/**
 * WifiInfo provides a value, not its measurement timestamp. An unchanged run is a warning
 * heuristic, never proof that the hardware did not take a new measurement.
 */
internal class RssiTracker {
    private data class Reading(
        val network: Long,
        val bssid: String?,
        val frequency: Int?,
        val rssi: Int?,
    )

    private var previous: Reading? = null
    private var lastMs = 0L
    private var sinceMs = 0L

    /**
     * Returns how many milliseconds the network, BSSID, frequency and RSSI have been unchanged. The
     * run restarts after a gap of 2 s or more between calls. Thread-safe.
     */
    @Synchronized
    fun observe(network: Long, sample: Sample, nowMs: Long): Long {
        val reading = Reading(network, sample.bssid, sample.frequency, sample.rssi)
        // The walk polls every second. Do not infer continuity over missed polls,
        // pauses or widely spaced manual samples.
        if (reading != previous || nowMs - lastMs !in 0L..<RSSI_MAX_GAP_MS) sinceMs = nowMs
        previous = reading
        lastMs = nowMs
        return nowMs - sinceMs
    }
}
