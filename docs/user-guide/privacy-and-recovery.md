# Privacy, storage, exports and recovery

## Data and permissions

Plans, measurements, survey names and network name metadata are stored privately on the device until exported. Camera footage is not saved. Camera permission is for Walk & Scan. Manual surveys do not need it. The ARCore compatibility/runtime path can contact Google; manual fallback does not require the AR runtime.

Precise location is optional and affects SSID/BSSID availability. The app requests it only when identifier collection is enabled; alternatively grant the app precise location through Android settings while leaving identifier persistence off. Even a granted permission may not expose every identifier. With identifier collection off, BSSID and probe destinations are not retained; enabling it permits those identifiers to be stored and exported. Unknown network names remain explicitly unverified. Android API 37 can require local-network permission for ping probes. Disabling probing still permits signal measurements.

A survey's SSID is local metadata and omitted from export. If identifier collection is enabled, CSV may contain BSSID and test targets. PNG includes property/floor names and the imported plan where present; a floor image, geometry point cloud or heatmap can disclose a private layout and locations. Share only the intended export, not the private database or raw files, and sanitize before public bug reports.

## Active probes

Ping uses the local gateway unless configured otherwise and is enabled by default, including in automatic walks. Turn probing off in Settings before recording if you want a signal-only survey. Active speed tests require explicit consent: select a position in Survey, tap Speed test, read the disclosure and tap Agree & test. The default M-Lab NDT7 provider [publicly publishes and retains measurement results indefinitely](https://www.measurementlab.net/privacy/), including the public IP address and test time. Custom endpoints receive your IP and test traffic. Download and upload have separate configured data limits; protocol overhead and data already in flight can exceed them. Speed tests measure the full network path, not just the wireless link.

## Exports

Use Details to export PNG (visual map with metric/legend), CSV (sample rows), Wi-Fi PLY (spatial readings) or, where a depth survey is available, geometry PLY. CSV and PLY coordinates are stored in metres; changing the on-screen units does not change these exports. PLY stores height on Z; unknown heights are projected to zero. PLY Y has the opposite sign to CSV Y so that 3D viewers do not mirror the plan. PLY files exported by builds from before this fix ([#93](https://github.com/datapagan1/wifi-heatmap/issues/93)) are mirrored; export them again. CSV text resembling spreadsheet formulas is escaped as a precaution; treat shared files as untrusted input.

Exports are not a complete restorable database backup. In-app backup/restore is tracked in [#30](https://github.com/datapagan1/wifi-heatmap/issues/30). Uninstalling or clearing app storage removes its private files; export what you need before doing so.

## Recover or retry

The first valid automatic reading, periodic checkpoints (about every 5 seconds), and pausing persist a walk draft. If interrupted, reopening the app offers **Keep survey** or **Discard**. Recovery preserves readings through the last successful checkpoint and plan estimates, not the interrupted AR tracking session or unsaved depth data.

A persistent save warning means the current snapshot was not durably written. Tap Retry save and wait for confirmation. Pending edits might still be visible in memory. If the database cannot open, the app offers Retry and Start fresh while preserving the previous database file. Do not clear storage as troubleshooting unless you accept data loss. For a bug report, note the app commit, Android version, mode and steps to reproduce, without sharing SSIDs, private layouts or raw identifiers.

Delete a survey or floor only when intended; shared file references and unreadable database records can leave cleanup deferred for safety. A floor retains at least one survey slot.
