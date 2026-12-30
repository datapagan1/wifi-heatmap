# First physical phone trial

Allow about 15–20 minutes for this **smoke test**, not the full beta gate. Start with a
supported phone (the Galaxy S24+ appears in the [Depth catalog](../user-guide/arcore-depth-devices.md),
but has not been validated by this project). Use a non-private, well-lit indoor space
with a visible wall and a single Wi-Fi network.

## 1. Install the exact test build

Use the `debug-apk` artifact from the agreed, successful
[Android CI run](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml).
Record its commit, SHA-256, app version (Settings), phone model, Android version and
ARCore version if known. This is **not a release**. Use a disposable test device or
profile; do not uninstall or clear existing data to resolve a signature mismatch.
CI debug keys can differ. See [safe debug installation](../user-guide/index.md#requirements-and-installation).

## 2. Try the app

| Step | Observe |
| --- | --- |
| Manual | Turn probing off in Settings for a passive trial. New survey → Draw, name a synthetic floor, draw a rectangle in Edit → Room. Open Survey, tap a position and Measure. Check the reading and dot appear, then reopen the floor and check they remain. |
| Short walk | New survey → Walk & Scan on a separate synthetic floor. Read the AR privacy notice; allow camera access if comfortable. Move slowly through one short route, checking tracking, Dots, Field and readings. Keep the same Wi-Fi name. Unsupported AR/Depth is a finding, not a pass. |
| Record | While still in the walk, tap Record data. Review the disclosure; enable available sources for this test (precise location is optional but needed for identifiable Wi-Fi/scans). Record 20–30 seconds of the non-private route. Stop recording, note the result and missed counts; Finish the walk, reopen and inspect it. |
| Export | In Settings → Recordings confirm the run is complete or explicitly incomplete and no longer recording. Export its ZIP locally. The research ZIP is **unencrypted** and may contain identifiable network and camera data. Do not upload it, or record people or private spaces. |

## 3. Check recording locally

Extract the ZIP into a private directory on a computer. Use the repository checkout
matching the tested build and the host tools below (FFmpeg 5.1+ for decode):

```sh
python3 tools/capture_reader.py ./recording --timing
python3 tools/capture_video.py ./recording ./private-clip-0 --clip 0 --decode-check
```

Run the second command only if there are complete video units and a clip 0, with a
fresh destination. Note source states, counts and drops, codec/dimensions and decoded
versus indexed frames. Inspect the decoded view locally for orientation; a matching
count alone is not spatial or timing accuracy. If a source or decoder is unavailable,
record that distinctly. See [video extraction](capture-video.md) and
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
