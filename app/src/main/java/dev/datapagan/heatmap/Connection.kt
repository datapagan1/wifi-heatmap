package dev.datapagan.heatmap

internal fun usableBssid(bssid: String?) = bssid?.takeUnless { it == "02:00:00:00:00:00" }

// A network handle alone does not detect roaming between access points on the same network.
// Match only the information Android makes available; a redacted BSSID cannot prove AP identity.
internal fun Sample.matchesConnection(
    expectedNetwork: Long,
    currentNetwork: Long?,
    currentBssid: String?,
    currentFrequency: Int,
): Boolean =
    expectedNetwork == currentNetwork &&
        bssid == usableBssid(currentBssid) &&
        frequency == currentFrequency
