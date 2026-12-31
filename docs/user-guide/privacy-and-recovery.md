# Privacy, storage, backup, exports and recovery

## Data and permissions

Plans, measurements, survey names and network name metadata are stored privately on the device until you export or back them up. WiFi Heatmap saves camera video only as part of a [data recording](#data-recordings) that you start. Camera permission is for Walk & Scan; manual surveys do not need it. The optional mapping feature uses [Google Play Services for AR (ARCore)](https://play.google.com/store/apps/details?id=com.google.ar.core) under the [Google Privacy Policy](https://policies.google.com/privacy) and [ARCore terms](https://developers.google.com/ar/develop/terms). Google describes collection of account or device identifiers, diagnostics and usage data by that service in its [ARCore data guide](https://developers.google.com/ar/develop/play-safety-label). Compatibility checks may contact Google. A notice appears before the first camera walk in an app session and is available under Settings → Privacy; choose Use manual to avoid starting the camera. Draw and Import do not require the AR runtime.

Precise location is optional and affects SSID/BSSID availability. The app requests it when identifier collection is enabled, or when you tap **Allow precise location** before a data recording; alternatively grant the app precise location through Android settings while leaving identifier persistence off. Even a granted permission may not expose every identifier. With identifier collection off, BSSID and probe destinations are not retained; enabling it permits those identifiers to be stored and exported. Unknown network names remain explicitly unverified. Android API 37 can require local-network permission for ping probes. Disabling probing still permits signal measurements.

A survey's SSID is local metadata and omitted from export. If identifier collection is enabled, CSV may contain BSSID and test targets. PNG includes property/floor names and the imported plan where present; a floor image, geometry point cloud or heatmap can disclose a private layout and locations. Share only the intended export, not the private database or raw files, and sanitize before public bug reports.

## Data recordings

A [data recording](walk-and-scan.md#record-data) starts only when you ask for it. It holds video from the camera without sound (unless you switch **Camera video** off), geometry derived from the camera, sensor readings and the names and IDs of your network and of nearby ones, whatever the identifier setting is. It is stored in the app's private files, is not encrypted, and is never uploaded or backed up, and floor exports and backups leave it out. It leaves the app only when you export it under **Settings, Recordings**; the exported ZIP is not encrypted and anyone who has it can read it. Delete recordings there one at a time. Deleting a floor does not delete them. Clearing the app's storage or uninstalling removes them all. A recording cut off by a crash is kept as incomplete.

## Active probes

Ping uses the local gateway unless configured otherwise and is enabled by default, including in automatic walks. Turn probing off in Settings before recording if you want a signal-only survey. Active speed tests require explicit consent: select a position in Survey, tap Speed test, read the disclosure and tap Agree & test. The default M-Lab NDT7 provider [publicly publishes and retains measurement results indefinitely](https://www.measurementlab.net/privacy/), including the public IP address and test time. Custom endpoints receive your IP and test traffic. Download and upload have separate configured data limits; protocol overhead and data already in flight can exceed them. Speed tests measure the full network path, not just the wireless link. The app checks visible Wi-Fi identity before, during and after a speed transfer and stops it when a change is detected; a brief change between checks or a redacted access-point ID may be undetectable. Some traffic may already be in flight when stopped.

## Exports

Use Details to export PNG (visual map with metric/legend), CSV (sample rows), Wi-Fi PLY (spatial readings) or, where a depth survey is available, geometry PLY. CSV and PLY coordinates are stored in metres; changing the on-screen units does not change these exports. PLY stores height on Z; unknown heights are projected to zero. PLY Y has the opposite sign to CSV Y so that 3D viewers do not mirror the plan. PLY files exported by builds from before this fix ([#93](https://github.com/datapagan1/wifi-heatmap/issues/93)) are mirrored; export them again. CSV text resembling spreadsheet formulas is escaped as a precaution; treat shared files as untrusted input.

Exports cannot be loaded back into the app. Use a backup for that.

## Back up and restore a floor

A backup is one `.whbackup` file with one floor: its plan, walls, doors, surveys, readings and depth scans. It is encrypted with a passphrase. **If you lose the passphrase, nobody can open the backup, and it cannot be reset.** Backups made by earlier builds are plain ZIP files that are **not encrypted**, so keep those somewhere private. PNG, CSV and PLY exports are not encrypted either.

To back up:

1. Open the floor and choose **Details**, then **Back up floor**.
2. Write down the passphrase the app shows. Capitals, spaces and hyphens do not matter when you type it back. Or choose **My own** and enter one of at least 12 characters twice. Length alone does not make a passphrase strong.
3. Tick **I have saved this passphrase**, tap **Choose location** and pick where to save the file.
4. Wait for **Backup saved.** This can take a few seconds. If the app reports an error, do not rely on that file.

If Android restarts the screen while you are choosing a location, the app has forgotten the passphrase on purpose. It shows a new one: save that one, then tap **Save backup**. The app does not store passphrases.

To restore, for example after a fresh install:

1. On the first screen, tap **Restore floor from backup**.
2. Pick the `.whbackup` file, or a ZIP backup from an earlier build.
3. For an encrypted file, enter its passphrase and tap **Restore**. A ZIP backup needs none.

Restore always adds a new floor and never changes an existing one. If the name is taken, " (restored)" is added to it.

A backup leaves out network names, access point IDs, test destinations and app settings. Restored readings therefore show **network not verified**. The first new reading binds the survey to the network you are on then, so start a new survey if that may be a different network. A file made by a newer version of the app, a damaged file or a very large floor is refused. Encrypting and opening a backup need 256 MiB of free memory for a moment; the app says so if there is not enough.

Uninstalling or clearing app storage removes the app's private files. Back up each floor you want to keep before doing so.

## Recover or retry

The first valid automatic reading, periodic checkpoints (about every 5 seconds), and pausing persist a walk draft. If interrupted, reopening the app offers **Keep survey** or **Discard**. Recovery preserves readings through the last successful checkpoint and plan estimates, not the interrupted AR tracking session or unsaved depth data.

![App recovery dialog offering to keep or discard a walk with 16 simulated readings.](../images/recovery.png)

*Simulated example: Keep survey restores the saved readings, not live tracking or depth.*

A persistent save warning means the current snapshot was not durably written. Tap Retry save and wait for confirmation. Pending edits appear immediately and may still exist only in memory until a successful write. Ordinary pending writes do not resize the map. If the database cannot open, the app offers Retry and Start fresh while preserving the previous database file. Do not clear storage as troubleshooting unless you accept data loss. To report a bug, use **Settings → Report a bug**: nothing is sent until you tap **Open on GitHub** or **Share or copy**, and it adds no survey data. Do not type SSIDs, private layouts or raw identifiers into it.

Delete a survey or floor only when intended; shared file references and unreadable database records can leave cleanup deferred for safety. A floor retains at least one survey slot.

### Preview a reconstructed recording

From Recordings, choose **Preview plan** on the recording you used for
post-capture reconstruction. Select the unpacked candidate directory (the
folder containing `reconstruction.json`, not the original recording ZIP).
The app matches the package to the selected recording and checks its declared
segment and artifact fingerprints. Verification can take time for large recordings;
cancel or go back without changing any files.

The read-only candidate preview shows estimated wall and door marks, metric
extent and anchor directions, reconstruction engine and pose basis, partial
or recovered status, and reported evidence counts when available. It is not
a confirmed floor plan and does not change your current floor, readings or
recording. No acceptance or automatic alignment is available at this stage.
