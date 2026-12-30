# WiFi Heatmap documentation

WiFi Heatmap is an Android app for surveying the Wi-Fi connection inside a building. Camera mapping is experimental; manual and imported plans remain available. Measurements and derived estimates are different things, and no physical accuracy or release-readiness promise is made yet.

## Use the app

- [Getting started](user-guide/index.md): devices, install and survey modes.
- [ARCore Depth-compatible devices](user-guide/arcore-depth-devices.md): official device list and physical test evidence.
- [Camera mapping](user-guide/walk-and-scan.md): Walk & Scan, alignment, walls and tracking.
- [Manual and imported plans](user-guide/manual-and-import.md): draw, calibrate, edit and measure.
- [Read a heatmap](user-guide/metrics.md): signal, bands, latency, throughput and uncertainty.
- [Privacy, storage and recovery](user-guide/privacy-and-recovery.md): permissions, exports, backup and recovery.

## Develop or contribute

- [Contributor setup](developer/index.md): prerequisites, build, review workflow and local checks.
- [Repository layout](developer/repository-layout.md) and [capture and reconstruction research](developer/research.md).
- [Architecture](developer/architecture.md): UI, measurements, AR, persistence and rasterization.
- [Data and coordinate contracts](developer/data-model.md): survey identity, sample units and storage.
- [Tests, release and troubleshooting](developer/testing-release.md): CI, validation, unsigned rehearsals and safe release gates.
- [First physical phone trial](developer/first-phone-trial.md) and [beta readiness](developer/beta-readiness.md): short smoke test and full release evidence gates.
- [Synthetic heatmap validation](heatmap-validation.md) and [physical AR accuracy protocol](walk-validation.md).

Generate the [Kotlin code reference](developer/index.md#generated-kotlin-reference) locally or download its CI artifact. It covers public and internal implementation declarations, not a supported external SDK.

These files are Markdown reviewed with the app code. The [LLM index](https://github.com/datapagan1/wifi-heatmap/blob/main/llms.txt) links the raw text and contribution rules. The [joint architecture decision](https://github.com/datapagan1/wifi-heatmap/issues/82) is Astro Starlight with a separate generated Kotlin reference. See the [portal build instructions](../portal/README.md) and [preview/publishing issue](https://github.com/datapagan1/wifi-heatmap/issues/83).
