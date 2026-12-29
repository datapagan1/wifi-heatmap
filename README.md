# WiFi Heatmap

[![Android CI](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml)
[![Android devices](https://github.com/datapagan1/wifi-heatmap/actions/workflows/devices.yml/badge.svg)](https://github.com/datapagan1/wifi-heatmap/actions/workflows/devices.yml)
[![Security](https://github.com/datapagan1/wifi-heatmap/actions/workflows/security.yml/badge.svg?branch=main)](https://github.com/datapagan1/wifi-heatmap/actions/workflows/security.yml)
![Android 10 and newer](https://img.shields.io/badge/Android-10%2B-26734D)
[![LGPL 2.1](https://img.shields.io/badge/license-LGPL_2.1-blue)](LICENSE)

**WiFi Heatmap is an open-source Android app for mapping indoor Wi-Fi coverage.** Walk through a home, office or other indoor space, record the connection at known positions, and see where coverage is strong, weak or not yet measured. Repeat a survey after changing access-point placement to see how coverage changes.

## What it does

- **Camera-first floor mapping:** experimental Walk & Scan estimates walls from AR camera tracking and collects Wi-Fi readings as you move. Estimated walls and candidate gaps can be inspected and edited.
- **Manual fallbacks:** draw rooms and doors or import a PNG, JPEG or PDF plan and calibrate its scale. Manual surveys do not require a camera or Google Play services.
- **One network, multiple access points:** a survey maps a single Wi-Fi name (SSID); roaming across access points with the same SSID is supported. A different known SSID is not merged into that survey.
- **Coverage and connection metrics:** visualize signal strength, latency, packet loss, download and upload throughput where measurements exist. Colored estimates between readings are not measurements; unsampled areas remain distinct.
- **Before and after:** compare two surveys of the same floor on one map to see where a layer got better or worse.
- **Local control:** saved plans and readings stay on the device until exported; CSV, PNG and PLY exports are available. Active speed tests require consent.

**Early prototype for Android 10 and newer.** Walk & Scan requires an ARCore-compatible phone and the separate Google Play Services for AR runtime. Android may prompt you to install or update that runtime. Room geometry export requires ARCore Depth and a detected floor; camera-derived plans can be incomplete or inaccurate. The app maps the current Wi-Fi connection; it is not a scanner for every nearby network or an AP identity/security detector. Physical accuracy and release readiness are still under validation.

![The app showing a Wi-Fi signal survey of a six-room home. Signal is strong in the top-left room, weak in the bottom-right room and blank where nothing was measured.](docs/heatmap.png)

*Example with simulated readings. Dots mark measurements. Colors between dots are estimates. Yellow means stronger signal, purple means weaker signal and blank areas have no estimate.*

## Map your first floor

1. Tap **New survey**, name your home and floor, then choose a starting mode. Walk & Scan is selected when ARCore compatibility is confirmed; otherwise Draw is selected once the check finishes. While checking, no mode is selected; you can choose any mode immediately or wait up to three seconds. Checking compatibility may contact Google's ARCore service, but manual modes do not require the AR runtime or camera permission. You can choose a different mode at any time before continuing.

   | Mode | How it works |
   | --- | --- |
   | **Draw** | Tap opposite corners for a room or two endpoints for a wall. Tap a wall to add a 90 cm door. A door on a shared wall opens into both rooms. The grid snaps every 25 cm. |
   | **Import** | Pick a PNG, JPEG or PDF page. Use **Edit → Scale** to mark a known distance. Trace walls so the heatmap can account for them. |
   | **Walk & Scan** | Aim the camera at a textured floor and walk slowly. Rings on the standalone walk preview mark unmatched plane ends; these may be doorways or areas to scan again, not a judgment that a wall is missing. The final depth-fitted plan can differ. Watch your surroundings. Tap **Finish** to save. Check the estimated orange walls and redraw any mistakes. If a gap remains in a wall, **Edit** asks whether to add a wall, add an opening or leave it, and offers two walls for a missing corner. |

2. For a manual reading, open **Survey**, tap your position, then tap **Measure**. Stand still until it finishes. To walk an existing plan, mark two landmarks at least 75 cm apart and stand at each in order.
3. Switch between signal strength, ping, packet loss, download and upload in **Layers**. Tap a dot to inspect a reading. Pinch to zoom or tap **Fit** to recenter.
4. Use **Details** to export a PNG, a CSV of readings or a PLY point cloud. Start another survey there to reuse the floor plan.

Prefer a black background? Choose **Settings → OLED Black**. The map legend keeps the same colors in every theme.

## What to keep in mind

- Android can repeat cached signal readings. A router may ignore ping even when Wi-Fi works. A speed test measures the entire internet path, including your provider.
- Connected RSSI has no measurement timestamp in Android. During frequent polling, a value that stays unchanged for at least 5 seconds is flagged as possibly stale. This is a warning, not proof: stable readings are retained in the heatmap. CSV exports include the observed unchanged duration in milliseconds (blank for older surveys).
- A survey binds to the first available Wi-Fi name (SSID). Roaming within that name is allowed; reconnect or start a new survey in Details if a different known name is detected. Walk & Scan pauses readings from a different known network. Android may hide the Wi-Fi name without precise location access; this is optional, and unnamed readings are still saved. A survey containing any readings without a known name (including older surveys) remains labelled “network not verified”, even if a name is seen later. The name is stored privately with the survey and omitted from exports.
- Roaming between access points does not split a survey. If connection checks report a different network, access point or frequency, latency or throughput from that probe is not attached to the original signal reading. Access point changes on the same frequency may be undetectable when Android redacts BSSIDs.
- Reading details and CSV distinguish unavailable AP identity (roaming continuity cannot be confirmed), possibly stale RSSI, and ping results that were unavailable or discarded because connection checks changed. CSV adds non-identifying `ap_identity_available` and `ping_outcome` columns; blanks mean the status was not recorded or ping was not attempted.
- Walk & Scan saves a local draft after the first reading, about every five seconds as readings arrive, and when you pause. If the app closes, choose **Keep survey** or **Discard** on the next launch. Recovery keeps readings through the last successful save. It cannot restore live tracking or depth data.
- AR estimates can drift or mistake furniture for walls. If tracking is lost or the camera pose stops updating, new readings pause until a fresh pose is available. If loss happens before both alignment landmarks are marked, start again at landmark A. Finish the current walk to keep prior readings before switching to manual mode. Scale changes apply to all surveys on the floor and are locked after a depth scan.
- Plan edits and readings appear immediately. If a save fails, a persistent warning offers **Retry save** and stays visible until the retry succeeds. Ordinary pending writes do not resize the map. Unsaved changes exist only in memory until a successful write.
- Plans and measurements stay in the app's private storage until you export or back them up. Uninstalling clears that storage, so first use **Details → Back up floor**. The backup file is not encrypted. Access point IDs and test destinations are off by default. When they are on, CSV text that looks like a spreadsheet formula starts with an apostrophe. Camera footage isn't saved.
- Ping uses the local router unless you set another host. Speed tests require consent. The default provider, [M-Lab](https://www.measurementlab.net/privacy/), publishes and retains test results indefinitely, including your public IP address and test time. Data limits apply separately to each direction and exclude overhead and traffic already in flight.

## Roadmap

The [roadmap discussion](https://github.com/datapagan1/wifi-heatmap/issues/16) records priorities, open questions and decisions. Each milestone links to its current tickets.

| Stage | Goal |
| --- | --- |
| [01 · Reliable surveys](https://github.com/datapagan1/wifi-heatmap/milestone/1) | Protect saved work, recover interruptions and test manual surveying. |
| [02 · Wi-Fi measurements](https://github.com/datapagan1/wifi-heatmap/milestone/3) | Validate signal, actual speed and estimates between readings. |
| [03 · AR walking](https://github.com/datapagan1/wifi-heatmap/milestone/2) | Build complete rooms, then measure drift, alignment and wall accuracy on real phones. |
| [04 · Plans and sharing](https://github.com/datapagan1/wifi-heatmap/milestone/4) | Improve editing, accessibility, OLED layouts, comparisons and exports. |
| [05 · Beta and stable release](https://github.com/datapagan1/wifi-heatmap/milestone/5) | Review privacy, performance, upgrades and beta feedback before release. |

The experimental [live AR signal view](docs/ar-overlay.md) places measured RSSI points in the camera view. An optional translucent field estimates coverage only on the detected floor within a bounded local tile. It is not directional RF imaging, and physical validation remains pending.

Camera mapping with Walk & Scan is the current priority, including [building complete rooms](https://github.com/datapagan1/wifi-heatmap/issues/69). It stays experimental until its accuracy is measured on real phones. Draw and Import remain available without it.

## Build and test

Use JDK 21, Android SDK Platform 37.0, Build Tools 36.0.0, platform-tools and NDK 29.0.14206865. Set `ANDROID_HOME` or open the project in Android Studio.

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest lintDebug
```

You can also download the **debug-apk** artifact from a successful [Android CI run](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml). Normal CI also builds unsigned release APK/AAB rehearsal artifacts; these are not signed or published releases.

See [Contributing](CONTRIBUTING.md) for pull requests, testing, dependency updates and releases; [synthetic heatmap validation](docs/heatmap-validation.md) explains the estimator checks and their limitations. Start with the [documentation index](docs/index.md) for user and contributor guides, and [llms.txt](llms.txt) for a plain-text source index. The [documentation portal](portal/README.md) is in preview: download the `documentation-preview` artifact from a successful [Kotlin reference workflow](https://github.com/datapagan1/wifi-heatmap/actions/workflows/docs-reference.yml) and serve the extracted files locally. The preview includes user and contributor guides, local search and generated Kotlin reference; public publication is tracked in [#83](https://github.com/datapagan1/wifi-heatmap/issues/83).
