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

// WifiInfo returns a quoted UTF-8 name or hex bytes; preserve that representation and case.
internal fun knownSsid(ssid: String?) = ssid?.takeUnless {
    it.isEmpty() || it == "\"\"" || it == "<unknown ssid>"
}

internal fun Survey.bindSsid(current: String?): Survey {
    val name = knownSsid(current)
    check(name != null) {
        "Wi-Fi name unavailable. Allow precise location and turn on location services."
    }
    check(ssid != null || samples.isEmpty()) {
        "This older survey has no verified Wi-Fi name. Start a new survey in Details."
    }
    check(ssid == null || ssid == name) {
        "Different Wi-Fi network. Reconnect to the survey's Wi-Fi or start a new survey in Details."
    }
    return if (ssid == null) copy(ssid = name) else this
}
