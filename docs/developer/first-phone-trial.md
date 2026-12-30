# First physical phone trial

Allow about 15–20 minutes for this **smoke test**, not the full beta gate. Start with a
supported phone; check the [Depth catalog](../user-guide/arcore-depth-devices.md), which
is not proof of actual app compatibility. Use a non-private, well-lit indoor space
with a visible wall and a single Wi-Fi network.

## 1. Install the exact test build

Use the `debug-apk` artifact from the agreed, successful
[Android CI run](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml).
Sign in to GitHub, open the exact run, download `debug-apk` (a ZIP kept for 7 days),
and verify its SHA-256 against the handoff. Unzip it and open the APK on the phone.
If Android asks to allow installs from that particular app (for example the file
manager), allow it just for this trusted file, then turn the permission off again.

Record the build commit, APK SHA-256, app version (Settings), phone model, Android
version and ARCore version if known. This is **not a release**. Your own phone is fine
if WiFi Heatmap is not installed. If it is, [back up every floor](../user-guide/privacy-and-recovery.md#back-up-and-restore-a-floor)
before updating and preserve any recordings you need separately. Do not uninstall or
clear storage to resolve a signature mismatch: CI debug keys can differ. See
[safe debug installation](../user-guide/index.md#requirements-and-installation).

## 2. Try the app

| Step | Observe |
| --- | --- |
| Manual | Turn off **Ping while sampling** in Settings for a passive trial. New survey → Draw, name a synthetic floor, draw a rectangle in Edit → Room. Open Survey, tap a position and Measure. Check the reading and dot appear, then reopen the floor and check they remain. |
| Short walk | New survey → Walk & Scan on a separate synthetic floor. Read the AR privacy notice; allow camera access if comfortable. Move slowly through one short route, checking tracking, Dots, Field and readings. Keep the same Wi-Fi name. Unsupported AR/Depth is a finding, not a pass. Note tracking messages, loss and reason counts, and whether the preview moves. If tracking fails, retry the same route with Dots and Field off, without recording. |
| Record | While still in the walk, tap Record data. Review the disclosure; enable available sources for this test (precise location is optional but needed for identifiable Wi-Fi/scans). Tap **Start recording**, then record 20–30 seconds of the non-private route. Stop recording, note the result and missed counts; Finish the walk, reopen and inspect it. |
| Export | In Settings → Recordings confirm the run is complete or explicitly incomplete and no longer recording. Export its ZIP locally. The research ZIP is **unencrypted** and may contain identifiable network and camera data. Do not upload it, or record people or private spaces. |

## 3. Optional: check recording locally

A phone-only trial is useful; the recording can stay in the app until you have a
computer. If you export, extract the ZIP into a private directory. Use the repository
checkout matching the tested build and the host tools below (FFmpeg 5.1+ for decode).
Replace `./recording` with the extracted folder bearing the recording's own name:

```sh
python3 -m tools.capture.reader ./recording --timing
python3 -m tools.capture.video ./recording ./private-clip-0 --clip 0 --decode-check
```

Run the second command only if there are complete video units and a clip 0, with a
fresh destination. Note source states, counts and drops, codec/dimensions and decoded
versus indexed frames. Inspect the decoded view locally for orientation; a matching
count alone is not spatial or timing accuracy. If a source or decoder is unavailable,
record that distinctly. If you skip this step, mark decoder validation pending. See [video extraction](capture-video.md) and
[recording diagnostics](capture-format.md#host-reader).

## 4. Report only the result

Copy this compact record into [#40](https://github.com/datapagan1/wifi-heatmap/issues/40)
or share it privately with the project reviewers. No raw recording, SSID/BSSID, floor
image, network address, passphrase or logs.

- Build commit / SHA-256 / version:
- Phone / Android / ARCore / Depth:
- Manual / walk / recording / export: pass, fail or unavailable; brief symptoms:
- Source counts/drops; video codec, dimensions, indexed/decoded count, orientation:
- Crash, unexpected heat, privacy or stop issue:

Stop and report a crash, severe heat, a privacy concern, or loss of stored data.
Do not reset or stress a personal installation. The
[full beta evidence matrix](beta-readiness.md) still requires measured drift on two
phones, geometry, roaming, clean backup/restore and near-limit memory, accessibility,
long performance trials and owner release decisions.
