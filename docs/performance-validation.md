# Physical survey performance trial

This protocol addresses [#39](https://github.com/datapagan1/wifi-heatmap/issues/39). It is a draft test method and **provisional** budgets for owner and contributor discussion, not performance results or supported-device guarantees. Use the same reviewed app build on at least two physical phones, including a Depth-capable phone (see [the walk protocol](walk-validation.md)). A standard emulator cannot measure real radio, camera, depth, battery or thermal behavior.

## Repeatable runs

Use a non-private test area and synthetic floor labels. Record exact device/variant, Android version, ARCore service version/availability, app commit, actual build type (debug or non-debuggable release), screen refresh rate and brightness, network band, initial battery and temperature, charging state, room temperature if available, plan dimensions, walls, readings, and mode. Do not collect serials, SSIDs, access-point IDs, raw video, home plans or raw logcat. Disable identifier collection and active speed tests; keep the ping toggle identical in all compared runs.

Use a non-debuggable release build for representative UI/AR timing budgets; [Android recommends release profiling for Compose](https://developer.android.com/develop/ui/compose/migrate/compare-metrics). The debug APK available today is useful for diagnostic measurements, memory, recovery and stability only, and its timing cannot establish a release-budget failure. Do not sign or publish a production release for this trial; use a separately authorized non-debuggable test build on a disposable device when available.

Begin each trial on a cool phone with comparable charge and brightness. If possible use the same installed build and physical route, reset the app process between trials, then record a five-minute idle baseline. Run at least three repeats of each case with at least 30 minutes per long survey:

- Manual Draw/Import: calibrated plan, editing, periodic readings and switching metric layers; include a larger synthetic floor with at least 1,000 readings and 100 segments. Record actual counts and file sizes.
- Walk & Scan: same safe route and pace, Dots/Field both off, then Dots on and Field on in separate runs. Use an actual supported phone, record valid Depth frames and tracking loss. Include a return to the start.
- During each mode, pause/background/resume, verify that the app is responsive and recovery preserves the last successful checkpoint. Finish/save, reopen the survey, then separately measure large PNG/CSV/PLY exports. Do not run network throughput tests during this trial.
- Low-storage behavior: use a disposable test profile or existing low-free-space device only if safe; do not intentionally fill a personal phone or delete its files. Prefer the existing automated write-failure tests to manufacturing a destructive storage fault. Record actual available space and the save/retry/recovery result.

For battery comparisons use unplugged operation. A USB-connected phone may charge, making percentage change unsuitable. Wireless ADB on a trusted isolated test network can permit unplugged collection, but adds network traffic; record the ADB connection type and hold it constant across comparative runs. If ADB cannot stay connected without charging, record battery percentage/charge counter and temperature manually at start and end; use USB only for memory/UI measurements in a separate run. Do not claim energy (Wh) from percentage or charge-counter values alone.

## Collect aggregate values

On a host with Android Platform Tools and Python 3, connect and authorize exactly one physical test phone. The collection script uses Android's [dumpsys diagnostics](https://developer.android.com/tools/dumpsys) via read-only ADB commands and records only selected aggregate metrics, elapsed time and declared build type; it does not retain raw dumps or run any actions on the phone. Start it after the trial is ready, using a distinct output file for every run:

```sh
python3 tools/survey_performance.py manual-01.csv --build-type debug --samples 31 --interval 60
```

Fields include battery level/temperature, charge counter (if supported), powered state, platform thermal status, application total proportional-set-size memory (PSS), cumulative HWUI frame totals/janky frames and frame duration percentiles, and available space on `/data`. Unavailable fields are blank, not zero. Some commands may be unsupported on a given Android version. Select the actual installed build type; the tool records it on every row rather than guessing. If the device disconnects, earlier successfully written rows remain in the CSV; label the run incomplete. Do not upload unreviewed output. The script does not reset battery statistics, invoke privileged operations, or capture raw logs.

HWUI `dumpsys gfxinfo` is a diagnostic for Android-rendered UI, not the camera stream or OpenGL AR surface. Counters may reset if the app restarts, and histories/percentiles need not cover the whole run. Compare frame-count deltas only when cumulative counters are monotonic; do not subtract percentiles. Use a sanitized Perfetto trace or manual instrumented timings on a spare device if actual GL frame time is needed. A separate local stopwatch or instrumented debug measurement is needed for checkpoint latency, foreground/resume and first responsive action after export. Checkpoint evidence must verify durable state, not just the time a UI message appears. Report gaps rather than inventing measurements.

## Candidate budgets (agreed provisional, not measured)

Claude and Dot agreed these as provisional trial targets; owner sign-off and physical measurements remain pending. Evaluate timing budgets only on a non-debuggable build.

| Metric | Proposed initial beta guardrail |
| --- | --- |
| Stability | No ANR/crash, no unrecoverable data loss in 30-minute trials. |
| UI responsiveness | Typical screen interactions under 250 ms; HWUI p95 at most 32 ms on a 60 Hz device; explicitly record refresh rate, frame coverage and jank. |
| AR frame delivery | On the 60 Hz reference, sustained at least 24 rendered camera/GL frames per second when tracking is available; verify independently of HWUI. |
| Checkpoint and recovery | Typical write under 1 s from checkpoint request to successful durability; no loss beyond the last successful checkpoint, nominally about 5 s plus measured write delay. |
| Memory | Record peak and start/end PSS; investigate sustained growth above 100 MiB or 25% of stabilized baseline across identical traversals (whichever is larger). |
| Thermal/battery | Compare normalized percentage points/hour and thermal state to idle/manual baseline under comparable conditions; investigate sustained severe thermal state, shutdown or repeatable excess drain. Do not set absolute battery/runtime claims until measured. |

Report each run, including incomplete/failing runs, with mode, app commit/build type, ADB connection type, device/OS/runtime and initial/final charge/temperature, PSS start/peak/end, HWUI frame deltas and percentiles, distinct AR rendering measurements if available, checkpoint/export times and recovery result. Only share sanitized aggregate rows in #39. Record repeatable regressions with severity and reproduction steps; no release-performance claim follows from a single good run.
