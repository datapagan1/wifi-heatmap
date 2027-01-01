# Physical survey performance trial

This protocol addresses [#39](https://github.com/datapagan1/wifi-heatmap/issues/39). It is a draft test method and **provisional** budgets for owner and contributor discussion, not performance results or supported-device guarantees. Use the same reviewed app build on at least two physical phones, including a Depth-capable phone (see [the walk protocol](walk-validation.md)). A standard emulator cannot measure real radio, camera, depth, battery or thermal behavior.

## Repeatable runs

Use a non-private test area and synthetic floor labels. Record exact device/variant, Android version, ARCore service version/availability, app commit, actual build type (debug or non-debuggable release), screen refresh rate and brightness, network band, initial battery and temperature, charging state, room temperature if available, plan dimensions, walls, readings, and mode. Do not retain or share serials, SSIDs, access-point IDs, home plans, raw logcat or raw camera recordings of private spaces. Deliberate capture tests use only a non-private test area; keep their raw data local. Disable identifier collection and active speed tests; keep the ping toggle identical in all compared runs.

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
python3 -m tools.validation.survey_performance manual-01.csv --build-type debug --samples 31 --interval 60
```

Fields include battery level/temperature, charge counter (if supported), powered state, platform thermal status, main-process total proportional-set-size memory (PSS), resident set size (RSS), Java/native resident heap summary and allocator-reported Heap Alloc, cumulative HWUI frame totals/janky frames and frame duration percentiles, and available space on `/data`. The start/end elapsed timestamps bracket each query group; the values are snapshots, not synchronous measurements. Unavailable fields are blank, not zero. Some commands may be unsupported on a given Android version. Select the actual installed build type; the tool records it on every row rather than guessing. If the device disconnects, earlier successfully written rows remain in the CSV; label the run incomplete. Do not upload unreviewed output. The script does not reset battery statistics, invoke privileged operations, or capture raw logs.

HWUI `dumpsys gfxinfo` is a diagnostic for Android-rendered UI, not the camera stream or OpenGL AR surface. Counters may reset if the app restarts, and histories/percentiles need not cover the whole run. Compare frame-count deltas only when cumulative counters are monotonic; do not subtract percentiles. Use a sanitized Perfetto trace or manual instrumented timings on a spare device if actual GL frame time is needed. A separate local stopwatch or instrumented debug measurement is needed for checkpoint latency, foreground/resume and first responsive action after export. Checkpoint evidence must verify durable state, not just the time a UI message appears. Report gaps rather than inventing measurements.

Summarize one complete or partial run offline with
`python3 -m tools.validation.survey_summary manual-01.csv`. The JSON reports sample count,
elapsed time from first query start to last query end, build type, collection mode, sampled memory and thermal
peaks, battery drop in percentage points and cumulative HWUI counter changes. The maximum
sampled UI p95 is the highest reported snapshot, not a percentile over the entire run. Missing metrics
are `null`. One sample cannot establish a change. A powered sample, unknown power state or
missing battery value invalidates the battery comparison. A missing counter, observed reset
or inconsistent frame count invalidates both frame deltas.

The collector leaves battery fields blank when Android reports `UPDATES STOPPED`.
It records unplugged only when AC, USB and wireless power are all explicitly off and
any additional reported source, such as a dock, is also off. Older CSVs lack the
source details needed to check this. Repeat uncertain battery runs with the updated collector.

Check sample times against the planned interval. The summary accepts long gaps between rows.
Power is observed only at sample times, so a brief connection to a charger can go unnoticed.
Frame deltas assume the same app process throughout. A restarted process can exceed the
previous counts before the next sample. Exclude affected comparisons if you suspect either
interruption. Keep partial runs labelled as such. A summary alone cannot establish that
a phone meets a performance budget.

## Encrypted backup memory and recovery gate

This is an agreed **pre-release gate**, not a timing claim. Run the full floor export and restore
on a supported constrained-memory physical phone, and on the Galaxy S24+ if available. Use a
disposable test profile or spare phone with **only synthetic data**. Do not clear the owner's
personal app, change system heap limits, intentionally fill storage or manufacture unsafe memory
pressure. Measure normal operation on the constrained device; if it fails, do not release v1 to
otherwise-supported devices until the backup format handles valid floors safely. The fixed
Argon2id 256 MiB / three passes / four lanes cost must not be reduced.

### Reproducible valid floor

```sh
python3 -m tools.validation.backup_trial_fixture near-limit.zip
# Smaller synthetic practice fixture:
python3 -m tools.validation.backup_trial_fixture practice.zip --surveys 2 --points-per-survey 100
```

The default is a **synthetic legacy import only**, not a new unencrypted backup option. It
creates 31 surveys, each with 180,000 finite, varied big-endian XYZ points in metres and a
synthetic RSSI observation. This is roughly 63.86 MiB of manifest + decompressed geometry,
just below the floor backup's 64 MiB **uncompressed** limit; ZIP compression makes the actual
file smaller. Keep the reported byte sizes and geometry digests. The exact compressed size
can vary with the compression library. It is not a recording-size limit for the separate
multimodal capture format.

1. Import the generated ZIP through **Restore floor from backup** on the test-only app profile.
   Check the floor, survey count, synthetic RSSI and geometry. No real floor should exist here.
2. Start a memory-only sample run, below, before selecting **Back up floor**. Save the generated
   passphrase separately and keep the resulting encrypted file locally; never log or post it.
   Record the time from the save action to confirmed success or visible error. Record actual
   encrypted file size. Repeat for restoration.
3. Try a wrong passphrase and a **copy** of the encrypted file with one final tag byte modified
   (never alter the good file). Neither attempt may create another floor or files. Then restore
   the good original with the correct passphrase; compare the complete floor and geometry.
4. Verify saved files and floors after restarting the app. A successful export must stay
   readable; an unsuccessful attempt must not leave a partial backup presented as saved or
   mutate any existing floors. Record any crash/process loss, memory error, manual cleanup
   notice, or provider-specific failure. On a constrained supported phone, failure on an
   otherwise valid near-limit backup is a release blocker, not evidence that a weaker KDF is
   needed.
5. For a debug-only byte-level check on this **test-only** profile, compare the SHA-256 multiset of
   stored geometry before and after the restore. The fixture prints
   `geometry_multiset_sha256` for one complete copy. With no other floors, the good restoration
   creates a second copy: each of the 31 distinct hashes must occur twice. The app assigns new
   survey IDs, so compare content, not filenames. A read-only local `run-as` hash check is
   possible on a debuggable build; never use it on a profile with private data or share the raw
   random filenames. On a non-debuggable build check the restored UI/geometry through the app
   and report separately which exact byte checks were possible.

On the debug-only disposable profile, the following read-only check prints just aggregate
counts and the digest of the distinct geometry hashes, not the UUID filenames. Before the
correct restore there must be 31 distinct hashes with multiplicity 1; afterwards 31 with
multiplicity 2. Compare the digest to the fixture's report. A failed command or different
counts are not a pass.

```sh
adb shell 'run-as dev.datapagan.heatmap sh -c "cd files && sha256sum *.xyz"' | python3 -c 'import sys,re,hashlib,collections; h=collections.Counter(bytes.fromhex(m.group(1)) for line in sys.stdin if (m:=re.match(r"^([0-9a-f]{64}) ",line))); print("distinct",len(h),"multiplicities",dict(collections.Counter(h.values())),"digest",hashlib.sha256(b"".join(sorted(h))).hexdigest())'
```

```sh
python3 -m tools.validation.survey_performance seal-01.csv --build-type debug --memory-only --samples 120 --interval 0.5
python3 -m tools.validation.survey_performance unseal-01.csv --build-type debug --memory-only --samples 120 --interval 0.5
```

The fast mode runs only `dumpsys meminfo` to minimize query overhead. Choose the actual build
type and a sampling interval of at least 0.25 s; actual cadence can be slower, especially on
slow phones. `elapsed_s` and `sample_end_s` bracket each host sample, not the exact instant of
an allocation. Report the largest **sampled** PSS, RSS and Java/native Heap Alloc values and
the sampling interval/timing gaps, not a guaranteed process high-water mark. The App Summary
Java/Native Heap values are resident memory, distinct from the detailed allocator Heap Alloc;
do not add them together or infer `Runtime.maxMemory()` from Heap Size. Some allocator layouts
or fields may be unavailable; leave them blank. Sample memory separately from unplugged
battery/thermal runs. The collector does not start/stop apps, change the heap or read files.

For a matched debug/test APK on a spare device, the already existing instrumentation test can
report the app process's actual maximum heap, large-heap flag, and pure maximum-size cipher
roundtrip (random 64 MiB ZIP-sized payload, **not** the complete floor/UI test):

```sh
adb shell am instrument -w -e class \
  'dev.datapagan.heatmap.BackupDeviceTest#roundTripOfTheLargestBackup' \
  dev.datapagan.heatmap.test/androidx.test.runner.AndroidJUnitRunner
```

Look for the printed heap limit, flag and actual `OK (1 test)` or failure. This does not measure a
non-debuggable build's heap limit or establish full-floor restore safety. Record actual
`Runtime.maxMemory` for each trial when it is available from the matching process; otherwise
mark it unavailable. Do not substitute system properties or emulator numbers. Record device
memory class if known, timings, initial/final thermal state, actual file sizes and whether
failure left existing floors and files untouched. No release authorization follows from this test.

The device suite also includes a moderate real-floor regression: three 180,000-point
synthetic scans (6,480,000 geometry bytes), an independent Wi-Fi-only survey, a plan PNG,
walls, timestamps and synthetic identifiers. It uses the actual app backup/restore and
native KDF, rejects a wrong passphrase and a modified authentication tag without adding
floor records or files, and verifies that the restored floor has distinct IDs, redacted
identifiers, identical geometry and image SHA-256, and is readable through a new store
instance. It cleans up only its own unique test property. Run on a **disposable
emulator/test profile, never a personal installation**:

```sh
adb shell am instrument -w -e class \
  'dev.datapagan.heatmap.BackupFloorDeviceTest#encryptsAndRestoresAnEntireFloorWithoutPartialImport' \
  dev.datapagan.heatmap.test/androidx.test.runner.AndroidJUnitRunner
```

This uses a local file URI and does not exercise the document picker/provider, another
phone, or the near-64 MiB real-floor memory limit. Those physical release gates remain.

## Foreground capture trial

Use the same non-private route and initial device conditions with capture off and with all
supported capture sources enabled. Repeat with camera video disabled on a device with a usable encoder,
and with raw/smoothed depth disabled separately. An unavailable video source
is not a successful camera-video trial. The independent switches must actually stop
their sources; disabled, permission denied and unsupported differ from a zero-count enabled
stream. Video is camera-only; no audio or bundled ARCore sensor/location side track. Do not
share the raw dataset. Inspect local aggregate counts, initial statuses, drops, video clip
and keyframe recovery, unlinked or unresolved poses, depth/feature/plane availability, disk
growth and sampled memory. Record actual observed rate over elapsed time, not the requested
rate. Pausing the survey inside the foreground walk does not stop a separately requested
recording, as disclosed on screen. Stop recording, leave the walk/app or lock the phone: the
recording must stop, release resources and never restart automatically. Already accepted
observations may drain, but no new observations may be admitted after the logical stop.
On an authorized disposable test profile, interrupt once and verify recoverable indexed prefixes without
invented samples; no forced storage filling. Compare throughput, frame delivery and thermal
state against the non-capture run. Simultaneous depth/video capability requires actual phone
evidence; emulator and synthetic codec trials cannot prove it.

After an explicit local export, extract the run in a private test directory and use:

```sh
python3 -m tools.capture.reader /path/to/recording --timing
```

This validates the recovered prefix and reports aggregate acquisition spans, source states,
counts and drops, native timestamp spans, and recorded pose-link availability/age. It does
not establish synchronized source clocks, actual continuous coverage or physical accuracy.
See the [format and diagnostic limitations](developer/capture-format.md#host-reader).

For a run containing complete video units, use the [local extractor and optional FFmpeg
decoder check](developer/capture-video.md#optional-real-decoder-check) on the first clip,
any later clip after rotation or a tracking segment change, and the recoverable clip from
the interrupted trial. Use a fresh private destination each time:

```sh
python3 -m tools.capture.video /path/to/recording /path/to/private-clip-0 --clip 0 --decode-check
```

Record codec, dimensions, stored and decoded frame counts, and decoder status. If FFmpeg
is unavailable, record that decoder validation is pending rather than treating structural
extraction as a pass. Inspect the decoded view against a non-private known target for
actual orientation and calibration separately: count agreement is not a pixel or timing
accuracy test. Preserve the source and sidecars locally; report only sanitized results.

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
