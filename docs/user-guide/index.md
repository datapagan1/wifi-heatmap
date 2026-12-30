# Getting started

## Requirements and installation

Android 10 (API 29) or newer. Connect to the Wi-Fi network you want to measure. Manual Draw and Import modes work without camera permission or Google Play services. Camera Walk & Scan requires supported ARCore hardware and Google Play Services for AR; it may request installation or an update. ARCore Depth support is device-dependent and needed for depth geometry export. Do not assume every phone supports the experimental workflow. Check the [official Depth-compatible device snapshot and app test matrix](arcore-depth-devices.md).

This project is an early prototype. Build a debug APK using the [contributor setup](../developer/index.md), or download the `debug-apk` artifact from a successful [Android CI run](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml). The unsigned release rehearsal APK/AAB is not a distributable signed install. Use only a build from a trusted source; for debug installs follow the development instructions.

**Updating a debug installation:** Android requires a new APK to be signed with the same key as the installed app. Ordinary CI debug builds use temporary generated signing keys. If the owner has enabled repeatable internal test signing, use the separately signed `internal-test-apk` for subsequent test updates; see [repeatable internal test installs](../developer/testing-release.md#repeatable-internal-test-installs). Back up each floor you want to keep (**Details → Back up floor**) before attempting an update; see [backup and restore](privacy-and-recovery.md#back-up-and-restore-a-floor). If Android rejects an update due to a signing mismatch, do not uninstall or clear storage unless you accept losing any floor you have not backed up. Building successive debug versions with your own unchanged debug key can avoid this problem.

## Releases and updates

No release is published yet. This is the planned behaviour once releases exist.

- **Install:** download `WiFi-Heatmap.apk` and `SHA256SUMS` from the [releases page](https://github.com/datapagan1/wifi-heatmap/releases), then check the download in the same folder with `sha256sum --check --ignore-missing SHA256SUMS`.
- **Update:** [back up each floor](privacy-and-recovery.md#back-up-and-restore-a-floor) first, then install the new APK over the old one. This normally keeps your surveys, but it has only been rehearsed on emulators with a throwaway key, never between two real releases. If Android reports a signature mismatch, do not uninstall: that deletes all surveys. Check that the file came from the releases page.
- **Move from a debug build:** its key differs, so it cannot be updated to a release. [Back up each floor](privacy-and-recovery.md#back-up-and-restore-a-floor), uninstall, install the release and restore. Uninstalling deletes all surveys.
- **Version:** it is shown at the bottom of **Settings**.

## Report a bug

Use **Settings → Report a bug**. You can edit the whole text first; it holds what you type, the app version, Android version, phone model and, if the app already knows it, AR and Depth support. **Open on GitHub** sends it to GitHub, where issues are public; **Share or copy** hands it to an app you pick. The app keeps your text while you look elsewhere in it; **Discard my text** removes it.

## Choose a survey mode

Open **New survey**, enter a property and floor name, then choose a starting mode:

| Mode | Choose it when |
| --- | --- |
| [Walk & Scan](walk-and-scan.md) | You have a compatible phone and want to capture estimated room walls and Wi-Fi readings by walking. |
| [Draw](manual-and-import.md) | You want a simple floor plan or camera mapping is unavailable. |
| [Import](manual-and-import.md) | You already have a PNG, JPEG or PDF plan to calibrate and trace. |

Walk & Scan is selected by default only after support is confirmed. During the short compatibility check (up to three seconds) nothing is selected; you can choose immediately. Draw is the fallback if support cannot be confirmed. An explicit choice is never overridden by a late check. Compatibility checking may contact Google's ARCore service; manual modes do not require the separate AR runtime.

One survey covers one known Wi-Fi network name (SSID). You may roam between access points with the same SSID. Connecting to a different known SSID requires a separate survey. Read [network and measurement limits](metrics.md) before comparing coverage.

Use **Details** to start a new survey on the same saved floor plan; do not overwrite an existing survey to compare before/after changes. Open Layers to switch metrics, tap a measured dot to inspect it, and pinch to zoom or use Fit to recenter. Settings include units, appearance (including OLED Black), interpolation radius and probe options.


## View the plan in 3D

Open **Details → View 3D model** to orbit, pan and zoom the selected survey. The floor uses the same metric and band filter as the plan; gray walls are drawn or confirmed, and hatched amber walls are estimates. Doors stay open. Adjust the clearly labelled **assumed height** if needed; the 3D view does not change the saved plan or measure ceiling height.

On a survey with saved depth geometry, turn on **Saved points** for a separate teal point-cloud overlay. It displays the captured coordinates, not a reconstructed furniture mesh. This read-only viewer works offline on drawn, imported and walked plans, including devices without ARCore. Physical geometry accuracy still depends on the scan.
