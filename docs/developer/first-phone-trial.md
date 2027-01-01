# First physical phone trial

Allow about 20–30 minutes for this combined **smoke test**, not the full beta gate. Start with a
supported phone; check the [Depth catalog](../user-guide/arcore-depth-devices.md), which
is not proof of actual app compatibility. Use a safe, well-lit indoor space with a visible wall and a single Wi-Fi network.
Home is fine: surveys and recordings stay on the phone unless you choose to export them.
Do not record other people or share private data.

## 1. Install the exact test build

Use the explicitly identified `internal-test-apk` artifact from the agreed, successful
[Android CI run](https://github.com/datapagan1/wifi-heatmap/actions/workflows/ci.yml).
For repeat tests, use the same test-signing identity, not an ordinary temporary-key
`debug-apk`. Sign in to GitHub, open the exact run, download the named ZIP (kept for 7 days)
and verify its SHA-256 against the handoff. Unzip it, verify `SHA256SUMS`, `BUILD-COMMIT`
and `CERT-SHA256` against the handoff as described in
[repeatable test installs](testing-release.md#repeatable-internal-test-installs),
then open the APK on the phone.
If Android asks to allow installs from that particular app (for example the file
manager), allow it just for this trusted file, then turn the permission off again.

Record the build commit, APK SHA-256, app version (Settings), phone model, Android
version and ARCore version if known. This is **not a release**. Your own phone is fine
if WiFi Heatmap is not installed. If it is, [back up every floor](../user-guide/privacy-and-recovery.md#back-up-and-restore-a-floor)
before updating and preserve any recordings you need separately. Do not uninstall or
clear storage to resolve a signature mismatch: CI debug keys can differ. See
[safe debug installation](../user-guide/index.md#requirements-and-installation).

## 2. One combined normal-app session

Use new disposable test floors, not your existing surveys; a manually drawn test floor can
be synthetic, a camera walk uses the real space. Turn off **Ping while sampling** for this
passive trial. You can stop at any point. A failed or unavailable step is a useful result:
note it and go on to the next safe step. The standalone Depth trial is separate and does
not need repeating for this session.

1. **Manual + backup (#30, #150).** New survey → Draw, draw a rectangle in Edit → Room.
   In Survey tap a position and Measure; reopen the floor and check the sample is kept.
   Open Details → Back up floor; save the encrypted backup locally and keep its passphrase
   privately. From the first screen choose Restore floor from backup. Confirm that a new
   editable floor appears, original untouched, with the same walls, scale and readings.

2. **Walk + loop (#23, #69, #92, #98, #198, #231).** New survey → Walk & Scan on a new test
   floor. Read the notice and allow the camera if comfortable. Wait for fresh tracking at a
   physical mark and tap **Mark loop start**. Walk a short safe loop, observe Dots and Field,
   return to that same mark and phone height, then tap **Mark loop return**. Note estimated
   horizontal, vertical and 3D displacement, duration and loss count. Keep the same Wi-Fi
   name; use Pause/Resume only outside the loop. Note whether walls, doorways, measured dots
   and estimated field look plausible. Finish to preserve readings. If tracking fails, stop
   and optionally repeat with Dots and Field off; the failure is still a finding.

3. **Interrupted walk (#17).** Start a separate walk on a new test floor. After the first
   valid reading, wait about ten seconds for checkpoints. Swipe the app away from recent
   apps, or use Android Settings → Apps → WiFi Heatmap → **Force stop** to end its process.
   Force stop is not Clear storage; never clear data or uninstall. Reopen, check that
   Keep survey / Discard is offered and choose Keep survey. Verify retained readings and
   the earlier test floor remains unchanged. If recents did not end the process, mark not
   tested or use Force stop. Discard and normal Finish checks remain in the full gate.

4. **Edit + display (#184, #208, #209).** On the drawn floor drag a new wall or room,
   tap-select it, drag a shared corner or resize, undo and redo. Inspect snapping, door
   placement and dimensions. Look at the heatmap between several measured points and its
   edges. Details → View 3D model: check orbit/zoom, open door and distinction between
   confirmed and estimated walls. Note any clipping, holes or false coverage.

5. **Capture (#151).** Start a new Walk & Scan, tap Record data, review the disclosure,
   enable sources you are comfortable with, and tap **Start recording**. Record around one
   minute on a safe route where you have permission to record, stop, note source states and
   missed counts, then Finish. Settings → Recordings should show a completed or explicitly
   incomplete run. Leave it on the phone; export is optional and its ZIP is **unencrypted**.
   Never share recordings.

The full [measured walk protocol](../walk-validation.md) still needs known distances and
multiple devices (including a Depth fallback); a small same-mark endpoint error does not
prove intermediate pose accuracy. #198 retains the wall, doorway, Depth fallback and local
geometry/tape checks previously tracked in #24. Do not send images or geometry files.

### Distinct checks, not part of the walk

- **Roaming (#25):** only if there are at least two active access points with the same SSID.
  Disable identifier collection for the trial; confirm uncertainty is shown and normal
  same-network surveying continues. Report whether a roam was observed, not any identifiers.
  If a roaming network is unavailable, mark not tested.
- **TalkBack (#34):** on the disposable drawn floor, follow the
  [short TalkBack walkthrough](../user-guide/manual-and-import.md#use-the-floor-plan-with-talkback)
  separately, including portrait/landscape at 200% font size.
- **Controlled throughput, latency and loss (#26):** requires a controlled endpoint;
  an ordinary internet test does not provide reference bytes, timing or loss.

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
- Manual / encrypted backup + restore / interrupted walk: pass, fail, unavailable or not tested; brief symptoms:
- Walk: tracking losses; estimated horizontal/vertical/3D loop metres and seconds; Dots/Field/walls/doorway appearance:
- Edit / heatmap / 3D model: pass, fail or not tested; brief symptoms:
- Recording / optional local export: pass, fail, unavailable or not tested:
- Roaming / TalkBack / controlled endpoint: pass, fail or not tested; brief symptoms:
- Source counts/drops; video codec, dimensions, indexed/decoded count, orientation:
- Crash, unexpected heat, privacy or stop issue:

Stop and report a crash, severe heat, a privacy concern, or loss of stored data.
Do not reset or stress a personal installation. The
[full beta evidence matrix](beta-readiness.md) still requires measured drift on two
phones, geometry, roaming, clean backup/restore and near-limit memory, accessibility,
long performance trials and owner release decisions.
