package dev.datapagan.heatmap.network

import dev.datapagan.heatmap.PingOutcome
import dev.datapagan.heatmap.Sample
import dev.datapagan.heatmap.Survey
import kotlinx.coroutines.CancellationException

/** [bssid], or null if it is null or the placeholder Android returns for a redacted one. */
internal fun usableBssid(bssid: String?) = bssid?.takeUnless { it == "02:00:00:00:00:00" }

/**
 * A network handle alone does not detect roaming between access points on the same network. Match
 * only the information Android makes available; a redacted BSSID cannot prove AP identity.
 */
internal fun Sample.matchesConnection(
    expectedNetwork: Long,
    currentNetwork: Long?,
    currentBssid: String?,
    currentFrequency: Int,
): Boolean =
    expectedNetwork == currentNetwork &&
        bssid == usableBssid(currentBssid) &&
        frequency == currentFrequency

/**
 * WifiInfo returns a quoted UTF-8 name or hex bytes; preserve that representation and case. Null if
 * the name is unknown.
 */
internal fun knownSsid(ssid: String?) = ssid?.takeUnless {
    it.isEmpty() || it == "\"\"" || it == "<unknown ssid>"
}

/**
 * Binds the survey to [current] if it has no network yet, and records whether a reading could not
 * be verified.
 *
 * @throws IllegalStateException if [current] is a known name other than the bound one.
 */
internal fun Survey.bindSsid(current: String?): Survey {
    val name = knownSsid(current)
    check(ssid == null || name == null || ssid == name) {
        "Different Wi-Fi network. Reconnect to the survey's Wi-Fi or start a new survey in Details."
    }
    // A later visible SSID constrains future known readings, not any earlier unknown readings.
    return copy(ssid = ssid ?: name, hasUnverifiedReadings = networkNotVerified || name == null)
}

internal fun Survey.networkLabel(): String = buildList {
    add("Wi-Fi")
    ssid?.let { add(it.removeSurrounding("\"")) }
    if (networkNotVerified) add("network not verified")
    else if (ssid == null) add("not measured yet")
}
    .joinToString(" · ")

/** Removes [Sample.bssid] and [Sample.target] unless [enabled]. */
internal fun Sample.withIdentifiers(enabled: Boolean): Sample =
    if (enabled) this else copy(bssid = null, target = null)

/**
 * A failed ping must not turn a valid signal reading into a missing reading, nor label a disabled
 * probe as a failure. Cancellation still stops the walk.
 */
internal suspend fun Sample.walkPing(enabled: Boolean, probe: suspend () -> Sample): Sample =
    if (!enabled) this
    else
        try {
            probe()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            copy(pingOutcome = PingOutcome.Unavailable)
        }

/** Number of consecutive sample pairs with two different known BSSIDs. */
internal fun List<Sample>.observedApChanges(): Int =
    zipWithNext().count { (a, b) ->
        val first = usableBssid(a.bssid)
        val second = usableBssid(b.bssid)
        !first.isNullOrBlank() && !second.isNullOrBlank() && first != second
    }
