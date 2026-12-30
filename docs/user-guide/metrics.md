# Read a heatmap

The app reports the Wi-Fi connection the phone actually uses, not every network in the area. A colored dot marks a measured position. Colors between dots estimate the active metric using nearby valid readings; blank areas have no estimate. The legend is fixed across UI themes; yellow indicates better values on the active metric, blue/purple worse.

![A signal heatmap in Layers with dots at measured positions, colors between them, one blank room and the legend.](../images/metrics.png)

*Simulated example: dots are measurements, colors between them are estimates and the blank room has no estimate.*

| Layer | Unit | Interpretation |
| --- | --- | --- |
| Signal | dBm | Received signal power reported by Android; a less negative value is usually stronger. |
| Ping | ms | Round-trip latency to the configured endpoint (normally the local router). |
| Loss | % | Packet loss from the ping probe. |
| Download, upload | Mbps | Active throughput test over Wi-Fi and the wider network path. |

A low throughput value is not proof of weak radio coverage. A router may ignore ping even when Wi-Fi works. A missing measurement is not a zero result. The estimate blends nearby readings with full influence inside the configured radius and a short fade up to 15% farther away. Confirmed walls block interpolation, while estimated walls reduce influence rather than erase nearby readings. Doors leave an opening. Faded color indicates weaker visual support, not a measured confidence or a weaker signal; markers remain actual readings. It is not a full radio propagation model; wall mistakes, interference and sparse samples can make it inaccurate.

## Compare two surveys

When a floor has more than one survey, **Layers** offers **Compare with**. Open the newer survey (in **Details**), then choose the earlier one as the baseline. The map shows the open survey minus the baseline: blue is better, light neutral is unchanged and orange-brown is worse. Stripes also mark worse areas, so they can be told apart without color. They start at a tenth of the full color change, for example 2 dB for signal. That limit only keeps the map readable: smaller drops are still estimated and colored, and a stripe does not mean that a change is statistically significant. Better means a stronger signal, lower ping or loss, or higher throughput. The colors stop changing at 40% of the layer's legend range, for example 20 dB for signal or 40 ms for ping.

Only areas with an estimate in both surveys are colored. The band filter applies to both, and the legend warns if their bands or known network names differ, or if either network is not verified. Measured dots are hidden and cannot be selected while comparing. The PNG export does not include the comparison.

## Network name, APs and bands

Roaming among access points that broadcast the same SSID can remain in one survey. The app requests precise location only when the access-point identifier collection preference is enabled; with defaults, Android may hide SSID or BSSID and surveys may remain network not verified. You can optionally grant precise location in Android app settings without enabling identifier persistence, or enable identifier collection (which allows BSSID/test destinations to be stored and exported). Availability still depends on platform and connection; no guarantee of identity. See [privacy](privacy-and-recovery.md). Unknown SSID observations are saved but the survey remains marked network not verified; seeing the name later does not retroactively verify old readings. A different known name must not be mixed into that survey: reconnect to the intended network or start a new survey in Details. Walk & Scan pauses readings from a different known network.

In **Layers**, choose **All bands** or a band recorded in the survey. **Band unknown** includes missing and unrecognized frequencies. The filter applies to every metric, the map, markers and the readings in **Details**. A blank layer means there are no measurements for that metric in the selected band. Switching surveys or recording a reading outside the selected band resets the filter to **All bands**.

PNG shares the filtered map and labels the selected band. CSV and PLY exports still cover the whole survey. With **All bands** selected, the legend and PNG list the bands that contributed to the active metric.

A phone can change bands without moving. When comparing surveys, choose the same band and check the device, endpoint, time and sample position.

The app checks that network/AP/frequency are consistent when attaching ping or speed results. When Android redacts AP identity, roaming on the same frequency may be undetectable. A reading can explicitly say that AP identity was unavailable or a ping was rejected because the connection changed. Identifiers need not be retained to expose uncertainty. CSV includes the non-identifying `ap_identity_available` and `ping_outcome` columns; a blank means the status was not recorded or ping was not attempted.

## RSSI and repeatability

Android's connected RSSI has no measurement timestamp. During frequent polling, an unchanged value for at least 5 seconds is labelled possibly stale, not discarded: a genuinely stable signal can also stay unchanged. CSV exports include the observed unchanged duration in milliseconds (blank for older surveys). Readings are local estimates and diagnostics, not calibrated RF instrument measurements.

Repeat surveys under comparable conditions, preserve raw measurements and record changes to AP placement or other relevant settings. For a method of validating the mathematical estimate, see [synthetic heatmap validation](../heatmap-validation.md). For AR position error, see [physical walk validation](../walk-validation.md).
