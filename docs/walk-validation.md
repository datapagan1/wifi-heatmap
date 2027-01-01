# Physical Walk & Scan accuracy trial

This protocol addresses [#23](https://github.com/datapagan1/wifi-heatmap/issues/23). It is a test procedure, not measured evidence. Run it on at least two supported physical phones, not emulators. Record the app commit, Android and ARCore versions, phone model, Depth support, and whether the walk is standalone or aligned to an imported plan. Keep device identifiers, addresses, SSIDs, private floor plans and raw exports off the public issue.

For separate long-run battery, memory and responsiveness trials, use the [physical performance protocol](performance-validation.md).

## Route

1. Tape-measure a safe, textured test space. Mark A at the start, B at least 2 m away, and at least three held-out stops along perpendicular/angled routes. Record their measured 2D coordinates in metres (X and Y, not height). For a standalone route, use A as the origin, positive X from A toward B, and positive Y toward your **right** when facing from A to B (the plan/screen convention, matching ARCore X/Z). A right turn from A→B therefore increases Y. A conventional sketch with Y pointing up would mirror the route; rotation cannot correct that. Include a doorway and a return to A if practical. For an imported plan use the calibrated plan's own coordinate system, with X increasing right and Y increasing down on the plan (do not reorient its coordinates to A/B), and mark the same A/B in the in-app alignment tool, then return to A before starting the first recorded stop.
2. Connect to one Wi-Fi network. Disable identifier collection and active speed tests. Start a standalone Walk & Scan; hold the phone still at each marked location, above the marker, for about 8–10 seconds, with a consistent phone height and orientation. Repeat for an imported calibrated plan. Do not start a speed test or manually add readings.
3. At each stop record the start/end times of the **stationary** window using the same clock as the phone (Unix epoch milliseconds). Keep the windows separate, in route order. A and B must be the first two measured stops; the last stop repeats A. Record deliberate tracking interruptions and unexpected failures separately, including whether the app paused or lost readings. Do not chase live rings or move into obstacles while recording.
4. Finish, save, and export the survey as CSV. Keep the CSV and plan locally. Repeat each device/mode at least three times, including one run with an induced tracking interruption in a safe place; do not combine interrupted and uninterrupted runs in one accuracy result. Record the elapsed duration and tracking loss count, plus any recovery or re-marking required.

   The Walk & Scan status panel counts transitions away from a usable pose, including application interruptions; reason counts are entries into reported reason states (not frame counts). Normal initialization and intentional lifecycle pauses do not add losses. Record the displayed reasons, whether the camera preview moves, and whether the same route improves with Dots and Field off and recording disabled. Do not treat a different focus mode or a better message as proof of the cause.
5. Check the estimated walls and doorway widths against the tape measurements independently of the position accuracy report. Do not use the wall preview or fitted wall endpoints as ground truth.

Example reference CSV schema (illustrative values only, substitute measured coordinates and actual timestamps):

```csv
x_m,y_m,start_ms,end_ms
0,0,1000,9000
3,0,11000,19000
3,2,21000,29000
1,2,31000,39000
0,2,41000,49000
0,0,51000,59000
```

## Live AR signal view (separate visual/performance check)

During a safe standalone run, enable **Dots** and **Field** separately. Stand at a strong and a weak measured location, turn 90° and walk back, then view an observed floor patch beyond the configured radius and its 15% fading shoulder. Check that the dots remain distinct from the estimated floor color, stale hollow dots do not contribute to estimates, and unsupported/unobserved areas are transparent rather than weak-colored. Sweep the actual floor; if a table is misidentified as the floor, record it as a failure, not a coverage measurement. Check a wall/doorway and compare the estimated live field to the saved map; their inferred wall geometry may differ.

Pause, toggle the field off/on during an update, interrupt camera tracking safely, resume, and reorient. Record whether the field hides promptly and returns only with valid tracking/current evidence. Check for texture inversion, jumps, stale frames, frame stutter, and whether the survey continues if the field is unavailable. Test with and without Depth support; occlusion is not implemented. Record approximate refresh latency, visible frame rate/stutter and memory use with the field on/off on each phone, plus the number of readings, walls and observed floor extent. A screen recording is optional and should be made in a non-private test space with consent; share sanitized observations, not home footage. Walk beyond 4.5 m from the initial floor anchor on an observed same-level floor; verify the tile recentres under the phone without displaying an old texture in the new location. If no tracked floor is beneath the phone, continue safely past the local tile edge and check the outside-tile caption; return to observed floor and check recovery. Pause mid-update and check the paused caption. The single bounded field tile and physical pose accuracy are experimental ([#98](https://github.com/datapagan1/wifi-heatmap/issues/98)).

## Background, lock and resume (separate lifecycle check)

During a safe standalone and aligned walk, leave the app and return three times, once by locking and unlocking the screen. Wait for fresh tracking on each return. Record the reading count and timestamps before leaving, while backgrounded/locked and after resuming (use the exported CSV to check the background intervals). The camera should come back each time; readings should stop in the background and resume at roughly one per second, not faster, with earlier readings and positions preserved. Verify that an interrupted, unfinished two-landmark alignment requires marking A again if tracking was lost. Report duplicate sampling, failure to resume, unexpected position changes and any re-marking required, with the device/commit/runtime versions. The generation and freshness guards are tested on the JVM, but neither the JVM nor current emulators can create a real ARCore session; this phone trial is required for actual session lifecycle evidence (see [#22](https://github.com/datapagan1/wifi-heatmap/issues/22)).

## Offline evaluation

From the repository root, with Python 3 (standard library only):

```sh
python3 -m tools.validation.walk_accuracy walk.csv waypoints.csv
python3 -m tools.validation.walk_accuracy imported-walk.csv imported-waypoints.csv --imported
python3 -m unittest discover -s tools -t .
```

The evaluator reads only the automatic sample flag, timestamp and horizontal metre coordinates. At each stationary window it takes the coordinate-wise median of at least three automatic readings; it reports the count and indices of insufficient windows. It does not silently substitute zero error or infer a tracking failure from missing Wi-Fi samples. A missing window makes the run incomplete (nonzero exit code); remaining metrics are diagnostic only. If either standalone anchor is insufficient, it reports no held-out error.

For standalone scans, the first two stops supply translation and a **unit rotation**, without scaling. This puts the arbitrary AR frame into the tape-measured frame without hiding scale error. The first two stops are excluded from the error aggregate. Subsequent stops, including the return to A, are held out. The evaluator reports the absolute anchor-distance error, median and worst Euclidean horizontal error, and loop drift (distance between the first and last observed positions, independent of registration). For imported scans the app has already aligned to the plan, so no additional fitting is allowed and all stops contribute to error. The tool outputs counts and aggregate metre errors only, never raw coordinate pairs or Wi-Fi metadata.

For a quick scalar-only on-device check before the full tape-measured protocol,
use **Mark loop start** and **Mark loop return** on the same physical mark at
the same phone height. The report includes estimated horizontal, vertical,
3D endpoint displacement and duration; no coordinates are persisted by this
diagnostic. It requires fresh poses in one Walk generation and cancels the
unfinished mark on a camera or collection pause. A tracking loss does not cancel
it, but the result is marked as interrupted and not verified, with the number,
total and longest duration of the losses. A successful check is not independent physical ground truth: ARCore
world coordinates can themselves adjust, and inaccurate placement on the
physical mark changes the result. It is not a full ATE/RPE or wall accuracy
test, and does not replace the longer repeatable protocol.


## Record the result

For each run, share only a sanitized row like:

| Device / OS / ARCore | Mode | Runs | Tracking losses | Complete stops | Median error | Worst error | Loop drift | Notes |
| --- | --- | ---: | ---: | --- | ---: | ---: | ---: | --- |
| Test device A | Standalone | 1 | — | — | — | — | — | Not yet run |

Include the standalone anchor-distance error, whether Depth was available, the app commit, and any failed/repeated runs. Report per-run results, not just the best run. The provisional #21 targets (median at most 0.5 m, worst at most 1.5 m) still require owner confirmation. An incomplete run cannot demonstrate either target, and simulated geometry results cannot substitute for physical measurements.


### Investigating repeated tracking loss

The screen stays on throughout the foreground walk, even when not recording. Leaving the walk or
pausing the app releases this setting.

Normal surveying uses the camera's ARCore session default focus mode, rather than forcing
autofocus. See [ARCore focus guidance](https://developers.google.com/ar/reference/java/com/google/ar/core/Config.FocusMode).
If tracking repeatedly pauses, compare the same well-lit, textured route with and without
the AR overlays and without recording. On an attached test device, Google's
[performance guidance](https://developers.google.com/ar/develop/performance) recommends
checking for VIO CPU starvation. Immediately after reproducing, count matching messages
locally in the recent log buffer:

```sh
adb logcat -d -t 2000 | grep -c 'VIO frequency low'
```

The bounded buffer can miss older messages. A nonzero count supports a CPU-contention hypothesis;
it does not establish a cause on its own. Do not send full logcat or private data.


### Comparing tracking workloads

Open **Tracking report** in Walk & Scan, including if no position can be mapped. A saved walk also
shows its final report before returning to the floor. Copy the text or crop the screenshot to the
report only; the camera preview behind it may be private. No frames, positions, identifiers or raw
logs are included. Timing is in-memory for that walk, not persisted in the survey. Foreground active time, initial
startup before the first usable pose, resume initialization, observed loss time and longest loss
are measured from monotonic state transitions. Intentional lifecycle gaps are excluded; reasons
split loss time without counting a changed reason as a new loss. A report during an open loss
includes elapsed time so far. These are observed app states, not proof of unseen hardware tracking.

- **Frames tracked, not tracked and drops** count every new camera frame. The loss figures above them
  come from survey samples about 150 ms apart, so a pause of one frame can look longer there.
- Total callback, `Session.update` (which can wait for the camera), and app work after the update
  are separate elapsed wall-time measurements. Mean, maximum and count over 50 ms are shown for
  each; none is GPU completion time or ARCore visual-inertial odometry compute time.
- New camera frame intervals use host monotonic arrival times and increasing ARCore timestamps;
  repeats/older frames, zero timestamps and callback errors are counted separately. The configured
  camera FPS range and CPU/texture dimensions are not measured frame rate. Android thermal state
  is sampled at walk start and report time, not continuously or in degrees. Intentional
  background/lifecycle gaps are not included in the interval measure.
- Stand-alone depth walks report, separately for raw and smoothed depth, fresh images used, the fraction of sampled pixels
  qualified after confidence/range filtering, the count integrated after floor filtering, the 5 cm
  evidence cell count, old/reprojected and unavailable image attempts and how far depth runs behind the camera. They also report the walls that raw depth supports, those from smoothed depth only and those from detected surfaces, and capture attempts skipped
  while the bounded evidence worker was busy. The evidence floor is selected from plausible
  camera heights; stable floor changes and restarts are counted. A large confirmed downward change
  discards the earlier evidence and restarts, while other confirmed shifts keep previously
  floor-relative bands. A final mismatch is reported, not used to erase the map. A full grid or
  survey point-cloud budget is reported as partial. These are aggregate diagnostics, not raw images, locations or proof of wall
  accuracy. For the new extractor, inspect the plan locally and report false/missing walls
  qualitatively and tape-measured distances only; do not share private scans or recordings.
  The independent research recording and survey Geometry PLY remain separate from this grid.
  For acquisition diagnostics, an **eligible callback** is a fresh tracked camera frame during
  active depth-enabled surveying. Admission means an actual fresh image accepted by the bounded
  worker, not a sensor measurement at the camera frame time. Failed image acquisition retries count
  as attempts (not distinct missing frames); raw-confidence unavailability is a subset of failures.
  A wall admission from either source throttles both for 350 ms. When neither image is
  admitted, the next eligible callback can retry. A fresh raw image whose confidence image
  is unavailable does not advance the raw timestamp. Interval and busy skips are separate.
  Worker counts refer to batches of one or both sources. Peak dispatch and work times
  are separate maxima in milliseconds. Failed batches count uncaught worker failures.
  Per-image integration exceptions are recorded as invalid images.

  The longest simultaneous wall miss spans the first through last eligible callback
  without either admission, including interval and busy skips. Recovery time includes
  the next successful callback. A tracking, camera, collection, session or callback
  break ends the span. SILENCE means the eligible callback gap exceeded the tracking
  age limit or time regressed. Several break labels may precede the same span.
  Both unavailable counts paired depth-image refusals only. CONFIDENCE means the raw
  image arrived but its confidence did not. EXHAUSTED is a resource exception, not
  proof of a leaked image. Cloud counts here cover coincident wall attempts only,
  with ADMITTED indicating a fresh cloud image. None of these establish causation.

  The detailed bins follow the timing summary. Live snapshots can include a frame still
  in flight. Compare totals only once the worker has drained. Read each wall bin as
  **admitted / eligible / attempts / contributing images / new cells**.
  An image contributes if it marks at least one hit or free cell, even on a revisit.
  Newly retained cells measure growth after that frame's floor update. A floor restart
  can cause the same area to be counted again. Do not sum bins or sources to estimate
  floor area. The report keeps only aggregate counters for 30 s elapsed bins and 5 m
  estimated horizontal path bins, with overflow at 600 s and 100 m. Elapsed time since
  the first eligible callback includes pauses, but no gap or travel bridges a pause.
  Path advances on steps of at least 5 cm, with invalid positions counted separately.
  Distance is estimated independently at each sampling cadence, so compare trends,
  not exact alignment of cloud and wall bins.

  Gap durations are between observed admissions within the same contiguous
  eligible interval, with initial/no-image and tail durations separate; pauses, tracking loss or
  stale callbacks split intervals. Estimated horizontal travel in the longest interval is computed
  locally using steps of at least 5 cm from the last counted point, not measured distance or precise drift.
  Time beyond one second since admission (or segment start) is counted in milliseconds, with
  time within that second as a comparator. Motion classified from roughly one-second windows:
  moving ≥20 cm horizontal net displacement; otherwise turning ≥20° horizontal camera yaw;
  otherwise still. Partial windows or unavailable yaw/position are unknown unless movement is
  established. These are diagnostic estimates, not measured movement or sensor availability. No coordinates
  or raw images are included in these counts.
  Evidence-cell area counts unique 5 cm X/Z cells with any hit or free-space evidence, not actual
  room/floor area or completeness. Report rejected depth pixels, invalid/range, low confidence,
  absence of stable floor, endpoints outside height bands and the subset of free-only rays, plus
  the largest confirmed floor change in each direction (not absolute floor height).
  The saved survey cloud samples separately after the pose gate (150 ms) and more than
  350 ms since its last attempt, including failures. Cloud bins omit cell counts. Admission
  here means a newly timestamped image was processed, even if no point survived filtering.
  A repeated or older image may still be consumed but does not reset the fresh-image clock.
  Cloud motion has no yaw input, so only horizontal movement or unknown can be reported.
  Camera callback conditions can overlap. Paused counts callbacks with collection off,
  not time in the background. Coincident attempts do not establish camera contention.
- Report how many callbacks requested Depth, Dots, Field, recording and survey collection.
  Requested options are not evidence of actual rendering or output. Keep settings unchanged within
  each trial if comparing workloads.

**Light camera walk** in Settings removes most of our own work at once: depth, vertical planes,
dots, field, signal anchors, ping and recording. It also picks 30 fps with the same camera and image sizes
if the phone would use more. The report says when a walk was light. If losses drop clearly over
several matched walks, add the parts back one at a time to find the cause.

Camera walks register independent uncalibrated accelerometer and gyroscope listeners at 8 ms
(125 Hz requested) before ARCore session creation/resume, unregistering on stop or foreground exit.
This mitigated repeated tracking losses in a paired physical S24+ trial
([#183](https://github.com/datapagan1/wifi-heatmap/issues/183)); the underlying ARCore cause
and effectiveness on other devices are not established. The prior diagnostic build allowed an
off/on comparison: 549/1680 camera frames not tracked and 349 drops without listeners, versus
18/1222 and one drop with listeners. The installed ARCore version and settings were unchanged.
The tracking report shows each listener's registration outcomes, count and observed deliveries per
registered second, not ARCore's internal IMU rate. Values are never read, stored or uploaded by
these listeners. A missing or failed sensor does not block a walk. Retest the default build on
longer, multi-room routes and other supported phones; record any tracking, thermal or power
regressions without sharing raw logs or sensor values.

Repeat the same short well-lit route with recording off, then Dots/Field off, and record the
reason counts and timing for each. Compare multiple runs rather than claiming causation from one.
A recording-and-playback test may be helpful later, but [ARCore playback](https://developers.google.com/ar/develop/java/recording-and-playback/developer-guide)
does not guarantee deterministic trackables or poses and pausing discards input frames. Ordinary
research capture is not an ARCore replay file. No replay or recording is enabled by this report.
