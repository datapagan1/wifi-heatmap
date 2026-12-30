<div align="center">
  <img src="docs/app-icon.svg" width="72" alt="WiFi Heatmap app icon">
  <h1>WiFi Heatmap</h1>
  <p>Map your indoor Wi-Fi coverage, room by room, on Android.</p>

  [![Android CI](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml)
  [![Android devices](https://github.com/datapagan1/wifi-heatmap/actions/workflows/devices.yml/badge.svg)](https://github.com/datapagan1/wifi-heatmap/actions/workflows/devices.yml)
  [![LGPL 2.1](https://img.shields.io/badge/license-LGPL_2.1-blue)](LICENSE)
</div>

![WiFi Heatmap showing signal coverage of a six-room home, with strong and weak areas and blank unsampled space.](docs/heatmap.png)

*Simulated readings: dots are measurements; colors between them are estimates; blank areas have no estimate.*

> **Early prototype · Android 10+.** Draw and Import work without a camera or Google Play services. Walk & Scan needs ARCore; geometry export requires Depth support and a detected floor. Camera mapping, live AR signal overlay and physical accuracy are still experimental. [Check device compatibility](docs/user-guide/arcore-depth-devices.md).

## How it works

<p align="center">
  <a href="docs/images/plan.png"><img src="docs/images/plan.png" width="30%" alt="Drawing a room on the floor plan"></a>
  <a href="docs/images/measure.png"><img src="docs/images/measure.png" width="30%" alt="Signal heatmap with a selected Wi-Fi reading"></a>
  <a href="docs/images/compare.png"><img src="docs/images/compare.png" width="30%" alt="Survey comparison map with stripes showing deterioration"></a>
</p>

1. **Get a plan:** Walk & Scan, draw rooms or import a plan.
2. **Measure:** record signal, ping, loss and optional speed tests.
3. **See and compare:** find weak spots and compare surveys after changes.

*App screenshots use simulated data.*

- Map one Wi-Fi name (SSID) per survey, including roaming between its access points. This is not a scanner or an AP identity/security detector.
- Export PNG heatmaps, CSV readings or PLY spatial data. Use floor backups to restore your work.

**Privacy:** plans and readings stay on your device unless exported. Uninstalling deletes saved surveys, so back up first. Backups are encrypted with a passphrase that cannot be recovered if lost; CSV, PNG and PLY exports and backups from earlier builds are not encrypted. Ping is on by default. Speed tests ask first; M-Lab publishes results, including your public IP address. [Read the privacy and recovery guide](docs/user-guide/privacy-and-recovery.md).

## Releases

No release is published yet. Releases will appear on the [releases page](https://github.com/datapagan1/wifi-heatmap/releases); until then, only test builds are available.

## Try it

Download the `debug-apk` artifact from a successful [Android CI run](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml), or [build from source](docs/developer/index.md#toolchain):

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds may have different signing keys. [Back up before updating](docs/user-guide/index.md#requirements-and-installation).

## Learn and contribute

- [User guide](docs/user-guide/index.md) · [AR signal view](docs/ar-overlay.md)
- [Contributor guide](CONTRIBUTING.md) · [Repository layout](docs/developer/repository-layout.md) · [Architecture](docs/developer/architecture.md) · [Validation](docs/developer/testing-release.md)
- [Documentation portal preview](portal/README.md) with search and generated Kotlin reference · [LLM index](llms.txt)
- [Roadmap](https://github.com/datapagan1/wifi-heatmap/issues/16) · [LGPL 2.1 license](LICENSE)

The documentation portal is a local preview; public publication is tracked in [#83](https://github.com/datapagan1/wifi-heatmap/issues/83).
