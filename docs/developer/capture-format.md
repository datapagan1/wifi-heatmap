# Experimental multimodal capture format v1

This is the format for [#151](https://github.com/datapagan1/wifi-heatmap/issues/151). The Walk & Scan screen records it when the user taps **Record data**; nothing here has been validated on a physical device. A normal survey still stores its existing readings and bounded derived geometry. A capture run is a separate, local acquisition dataset: Wi-Fi observations, recorded depth frames from which point clouds can be reconstructed, and observed localization poses. This version implements Wi-Fi, depth, poses, connected/scan metadata, motion, tracking, light, camera calibration, native feature clouds, tracked planes and independent camera-only encoded video. No upload or background collection. A recording contains sensitive geometry, times, device metadata and potentially SSIDs/BSSIDs and is **not encrypted** by this format.

## Run layout

A newly created directory contains the following files. `Recording` calls the writer on one background thread, fed through a queue of at most 32 MB in memory, and checkpoints about every 5 seconds. What does not fit, or what a source fails to deliver, is counted in the drop counts. Runs are stored under the app's no-backup files in `captures/`; **Settings, Recordings** lists them, exports one as a ZIP (the files under a folder named by the run ID, ZIP64 when large) or deletes one.

| File | Contents |
| --- | --- |
| `manifest.json` | Immutable run metadata and schema version; start clock pair, mode, optional observed pose/depth intervals, versions/model, stream-status object. Unknown future stream names are reported, not parsed. |
| `poses.csv` | Sequential localization records, including non-tracking states. |
| `wifi.csv` | Sequential measurement records and optional pose association. |
| `depth.bin` | Packed raw or smoothed depth payloads and optional raw confidence. |
| `depth.csv` | Sequential index of depth payload offsets, lengths, calibration and corresponding pose. |
| `feature_points.csv/.bin` | Native sparse feature-point frames, confidence and IDs. |
| `planes.csv/.bin` | Plane observations and native polygon payloads. |
| `video_clips.csv`, `video_config.bin` | Per-clip codec and calibration metadata, codec-specific Annex B configuration bytes. |
| `video.csv`, `video.bin` | Encoded camera access-unit index and Annex B payload. |
| `complete.json` | Written only after successful finalization; end elapsed time, stop reason (STOPPED or STORAGE_FULL), exact stream counts and final dropped counts (separate raw/smoothed depth drops and their total). Missing means incomplete. |

CSV uses UTF-8, comma separators, fixed headers and LF-terminated complete records. All values are finite decimal numbers, booleans or named enum values; blank is unavailable, not zero. IDs are zero-based, contiguous **within each stream**, and are not globally ordered across streams. Time uses nanoseconds (`elapsedRealtimeNanos`) and milliseconds (Unix epoch); AR native frame/image nanoseconds remain separate. The start elapsed/wall pair is a mapping reference, not a claim that AR's native clock shares its origin. Preserve source observation timestamps even when events arrive in a different order.

## Localization and Wi-Fi

`poses.csv` records `id,elapsed_ns,frame_ns,segment,tracking`, observed camera translation `x,y,z` (metres), quaternion `qx,qy,qz,qw`, and the corresponding observed anchor transform (`anchor_*`). Use ARCore `Camera.getPose()`, not `getDisplayOrientedPose()`, for sensor-oriented depth pixels. The transforms are camera-to-current-world and anchor-to-current-world, right-handed ARCore axes (camera right/up/backward; positive Z points behind the camera). A segment distinguishes a session/anchor frame discontinuity. A non-tracking pose has blank camera and anchor values, not a zero pose. A tracked pose may have no valid anchor. `ground_y_m` and optional rigid plan registration `plan_tx_m,plan_ty_m,plan_cos,plan_sin` map horizontal AR X/Z to plan X/Y:

```text
plan_x = plan_tx + plan_cos*world_x - plan_sin*world_z
plan_y = plan_ty + plan_sin*world_x + plan_cos*world_z
```

These observed transforms are frame-dependent; registration does not make AR position globally accurate. Inverse anchor pose times camera pose is the anchor-relative transform **for that frame**, usable across frames only with the same valid anchor/segment. Neither frozen nor missing poses should be substituted.

`wifi.csv`: event ID, acquisition elapsed/wall timestamps, nullable prior `pose_id` and `pose_age_ns` (acquisition time minus pose observation time), matching-network state, RSSI dBm, frequency MHz, link Mbps, unchanged RSSI ms, AP identity availability (not its identifier), nullable ping ms, loss percent, download/upload Mbps, ping outcome, optional ping/speed start/end elapsed nanoseconds, plan X/Y metres and nullable height above floor. A manual event can have a plan position with no AR pose. The writer computes pose age from its own recorded pose time, and validates a tracked pose reference against a bounded cache of the last 4,096 committed pose records. Delayed radio events may refer to a still-cached earlier pose; if unavailable or expired, the feed records the observation without a pose rather than inventing one. Depth with a pose link requires the matched native frame, segment and valid tracking before any payload is written; depth without a recorded pose remains usable in its own camera frame. An unverified SSID does not become verified retrospectively; network enum is per-event and does not expose a name. Ping and speed values are active measurements only when attempted, not estimates from RSSI.

## Depth and point clouds

Each `depth.csv` record has an acquisition elapsed time, native AR camera frame timestamp `frame_ns`, native depth image timestamp `depth_ns`, optional matching prior pose ID (when present, must reference the same frame, segment and a tracked camera), independent segment ID, source kind `RAW` or `SMOOTHED`, dimensions, intrinsics `fx,fy,cx,cy` in the depth image's own pixel coordinates, byte offset and two payload lengths. Raw depth can be temporally reprojected and the image timestamp may differ from the current frame; retain both. No claim of per-pixel freshness or simultaneous radio measurement.

Each payload is tightly packed row-major unsigned 16-bit **little-endian** axial depth in millimetres, then for raw depth a same-sized unsigned 8-bit confidence plane. Zero depth is invalid; zero raw confidence is excluded from reconstruction. Smooth depth has no fabricated confidence plane. Both raw plus confidence and smoothed depth default to enabled where supported. The manifest maps each source (`poses`, `wifi`, `raw_depth`, `smoothed_depth`) to `ENABLED`, `DISABLED` (user choice), `PERMISSION_DENIED` or `UNAVAILABLE` at capture start. Enabled denotes attempted acquisition, not a guarantee of recorded data; the reader reports the actual recovered count separately. Inactive streams have header-only files (or no rows of that depth kind), and the writer rejects attempts to write them. An enabled source may still yield zero records. Missing pose IDs are permitted even when poses are enabled (e.g. tracking unavailable); world/anchor export refuses these frames rather than fabricating transforms. The live feed scales the camera texture intrinsics (depth images match the texture, not the CPU image) to depth-image dimensions and copies native pixels respecting row/pixel strides before releasing ARCore resources.

Offline camera-frame point reconstruction, metres:

```text
z = depth_mm / 1000
x_camera = (pixel_x - cx) * z / fx
y_camera = -(pixel_y - cy) * z / fy
z_camera = -z
```

Apply the camera pose to obtain the observed world frame, or additionally inverse anchor pose for valid anchor-relative coordinates. Do not combine world frames across anchor drift or relocalization; metadata/segments and physical validation are essential. Existing survey PLY is a separate fused/downsampled product, not this source stream. See [ARCore Raw Depth guidance](https://developers.google.com/ar/develop/java/depth/raw-depth) and [Pose](https://developers.google.com/ar/reference/java/com/google/ar/core/Pose).

## Additional local capture streams

Every following source has its own manifest status, and a UTF-8 `.jsonl` file named by that source. Each line is a compact independent JSON object, LF-terminated, with contiguous per-source `id` and `elapsed_ns`. JSON escaping preserves arbitrary names, including commas and newlines; null is unavailable, not zero. Headerless empty files are intentional. The final marker contains `aux_counts` and `aux_drops` by source; incomplete recordings report recovered counts only. There is no total capture cap; a 16 KiB bound on these fixed small metadata observations protects parsing, not image/point-cloud payloads.

| Source | Native observations |
| --- | --- |
| `accelerometer`, `gyroscope`, `magnetometer` | `sensor_ns` (native elapsed-time nanoseconds), three `values` in Android device axes, respectively m/s², rad/s and µT, nullable Android `accuracy`. |
| `accelerometer_uncalibrated`, `gyroscope_uncalibrated`, `magnetometer_uncalibrated` | Six native values: three uncalibrated axes, then three estimated bias/drift components in the corresponding units. Independent source status/switch. |
| `barometer` | Same timestamp and accuracy, one pressure value in hPa. |
| `connected_identity` | `ssid`, `bssid`, `frequency_mhz`, `rssi_dbm` as observed; `state` is CONNECTED, DISCONNECTED or UNKNOWN. Disconnected contains no AP data. Connected may have null identifiers if hidden/redacted; unavailable/redacted values are null, never placeholders treated as verified identity. |
| `wifi_scan` | `batch_id` identifies one delivered result set, `observed_us` is Android ScanResult time in microseconds since boot; SSID/BSSID, frequency, RSSI, capabilities, native Android `channel_width` and `wifi_standard` constants and `center_freq0_mhz`/`center_freq1_mhz`. An empty result has null observed timestamp and null AP fields. One row per delivered AP, no network identity inference. A scan that Android refuses or fails is counted as dropped, and its repeated old results are not recorded. |
| `tracking` | Native `frame_ns`, `segment`, tracking state and nullable failure reason. Independent of recorded poses. |
| `light` | Frame timestamp/segment, `valid`, nullable pixel intensity and four-channel color correction if available. Invalid estimates contain no fabricated values. |
| `camera_intrinsics` | Frame timestamp/segment, image dimensions and `fx,fy,cx,cy` for the CPU camera image, in its native pixel coordinates. Distinct from depth image intrinsics and future video track. |

Both radio sources store `ssid_encoding`: TEXT (no extra wrapper quotes), HEX (hexadecimal original non-UTF-8 SSID bytes, no added quotes), or null when the SSID is unavailable. Do not treat unknown or redacted identities as verified; empty text may indicate a hidden SSID.

Native sensor/scan/frame time is kept alongside acquisition/delivery elapsed time; do not silently assume time synchronization. Android may throttle scans or redact identifiers; the live feed must preserve actual availability and mark permission denial, drops and empty results. These sources belong only to deliberate foreground capture, all supported sources default on with independent switches. No changes to ordinary surveys, no background capture or upload. Host summary prints counts/status only, never raw IDs, locations or readings.

## Native feature points and planes

These independent, optionally linked AR sources preserve native geometry rather than deriving it from the depth image:

| Source | Index and payload |
| --- | --- |
| `feature_points` | `feature_points.csv`: id, acquisition elapsed nanoseconds, AR frame nanoseconds, segment, nullable matching pose ID, native point-cloud timestamp `point_ns`, point count and byte offset. `feature_points.bin`: per point, four little-endian float32 values X/Y/Z in observed AR world metres and confidence in [0,1], followed by native signed int32 point ID (20 bytes). An empty observation is a zero-count row. |
| `planes` | `planes.csv`: same frame prefix, session/segment-local plane ID, native type and tracking state, nullable subsuming plane ID, nullable center pose (position metres and xyzw quaternion), nullable extents X/Z in metres, vertex count and byte offset. `planes.bin`: little-endian float32 X/Z pairs relative to that observed center pose (8 bytes per vertex), not world coordinates. |

Record the native point timestamp independently; a cloud may have been produced before the acquisition frame. A pose link identifies the acquisition frame's observed coordinate system, not a simultaneous sensor reading. Preserve ARCore point IDs only within their reported session; plane IDs are assigned consistently by the live feed within each segment, including subsumption. Do not mix world coordinate frames across segment changes or apply an unrelated pose to the geometry. Tracking/pose switches are independent; when poses are unavailable, retain the native observations, but do not claim registered multi-frame geometry. Non-tracking plane rows preserve the observed state and available native values, not assumed current accurate geometry. No substitute polygon or plane is invented when data is unavailable.

The live feed records a point cloud when its timestamp is new. It records all current planes at the start of a run and of each segment, then every plane ARCore reports as updated, and numbers planes from zero in each segment. A tracked plane without a readable shape is counted as dropped; one that is not tracked is then recorded with null shape values. Neither source needs depth support.

Each stream has an independent manifest status, initial default on where supported, and its own index and binary payload. Counts represent observations (one cloud frame or one plane observation respectively), not vertices. The final marker contains `geometry_counts` and `geometry_drops` by source. Older experimental v1 runs with neither source declared remain readable. The writer emits payload before its index, with bounded working buffers and no artificial point, polygon or run-length quota; the reader checks finite values, actual byte lengths, matching pose/frame references and the recovered prefix.

## Camera-only video

The `video` source records only the AR camera texture encoded by the live feed: no audio,
additional sensor tracks, identifiers, location or bundled ARCore recording/replay data.
It has an independent setting and initial source status. The native recorder must honor this
setting; codec support and concurrent depth/video performance need real-phone tests. A bundled
ARCore dataset can contain sensor/API/location information, which would violate independent
source opt-outs. It is not part of this format.

- `video_clips.csv` has contiguous clip IDs, start acquisition elapsed nanoseconds, segment,
  H264 or H265 codec, coded width/height, clockwise presentation rotation (0/90/180/270
  degrees), offset and byte length in `video_config.bin`. The latter contains native
  codec-specific parameter sets in Annex B framing (SPS/PPS and VPS where applicable).
  Start a new clip when the encoder is restarted, the configuration changes or a segment
  changes. An empty clip may have configuration but no encoded access units.
- `video.csv` has contiguous access-unit IDs, clip ID, acquisition elapsed nanoseconds, native
  AR frame nanoseconds, segment, nullable matching pose ID, actual encoder presentation time
  in microseconds (`pts_us`), keyframe flag, nullable per-unit `fx,fy,cx,cy` in the
  **coded pixel coordinates**, offset and byte length in `video.bin`. The four intrinsics
  are all present or all unavailable. Rotation is presentation metadata, not a substitute
  for calibration: use texture intrinsics in the actual native encoded orientation, and
  account for scaling/crop; if the transformation or calibration is unknown, record null.
- `video.bin` stores each complete encoded access unit in encoder output/decode order.
  Presentation order may differ; do not assume PTS equals native frame or elapsed time,
  or fabricate a match. The live feed correlates actual submitted frame timestamps to
  encoded output; unmatched/dropped units are counted. The first recorded access unit in
  each clip must be a keyframe. The encoder normalizes any length-prefixed output to Annex B
  before appending. Codec configuration is separate from frame data. No MP4 index is needed
  on the phone for retaining a valid prefix. The [host extractor](capture-video.md) writes one clip and its exact timing sidecar; a future container mux must preserve presentation timing without inventing timestamps.
- The writer appends each binary payload before its index, with actual storage preflight and
  no arbitrary recording-wide size/duration limit. Completed runs validate exact
  `video_clip_count`, `video_count` (access units), and nonnegative `dropped_video`.
  Interrupted runs keep complete indexed clips and access units with valid configuration,
  report unindexed config/payload bytes and any lost pose associations; missing configuration
  ends the dependent video prefix. The reader validates framing/offsets/metadata only,
  not H.264/H.265 decode fidelity. Older experimental runs lacking the video source remain
  readable. The shared synthetic fixture checks byte layout, not actual playable video.

The app encodes the camera texture with MediaCodec through its input surface: H.265 if there is
a hardware encoder that opens, else H.264, at the texture size or the largest supported size of the same
shape, with a keyframe about every second and a target of 0.2 bits per pixel
at 30 frames per second (about 12 Mbit/s at 1920x1080), kept within the encoder's bitrate
range. `CaptureVideoDeviceTest` checks that the top of the encoder surface is coded row 0, and the app draws
texture `v = 0` there. That this is row 0 of the texture intrinsics, and the orientation of
ARCore's own texture, still need a phone. Frames are left out,
and counted, if 16 are already waiting in the encoder. After any loss, units are discarded and
counted up to the next keyframe. A new segment or rotation starts a new clip. The app asks for no B-frames (`KEY_MAX_B_FRAMES` 0). An encoder may ignore that: output that
arrives out of order is left out and counted, so `pts_us` never goes backwards within a clip.
MediaCodec's Annex B output is
stored unchanged; a unit without a start code is counted as lost, not converted. After a stop,
only frames that the encoder had already accepted are still written. The state
in the manifest is the one at the start: `UNAVAILABLE` only if no encoder reports support for
surface input. If one reports support but cannot open or fails later, `video` stays `ENABLED` and
every missing frame is in `dropped_video`. `ENABLED` with `video_count` 0 and drops therefore means
that no video was saved.

## Storage and interruption

- The writer exclusively creates a new directory. No fixed total bytes, pose-count or pixel-count limits are imposed by the format. The writer checks available storage before each record and reserves filesystem space for its completion marker. On low space it refuses the next whole record before writing; the live feed finishes the prefix with STORAGE_FULL and shows the user why. If available space changes during a write, an I/O failure leaves an incomplete but recoverable prefix. The live feed accounts for dropped events; never silently skip data. The reader checks actual payload lengths and uses a compact pose index and bounded reconstruction buffers, rather than assuming a maximum scan size.
- Append payload first, then its index; checkpoint syncs pose/Wi-Fi files and each binary payload before its index. A write failure poisons the writer rather than letting it append again after an uncertain partial write. Closing without successful atomic final marker leaves an incomplete run. Process interruption may lose uncheckpointed writes; no power-loss guarantee.
- The reader validates actual file lengths, bounded metadata and contiguous IDs, frame references/pose ages and final counts. In an incomplete run a torn last CSV row or final incomplete payload/index suffix ends the valid prefix of that stream. When a pose reference lies beyond the recovered pose prefix in an interrupted recording with poses enabled, intact dependent observations are retained and explicitly counted in `unresolved_pose_links`; world/anchor reconstruction refuses those missing links. References to an existing but incompatible pose remain invalid. It reports remaining unindexed depth/geometry bytes and incomplete status, never invents missing frames or drop counts. A completed recording rejects torn rows, unmatched payload or inconsistent counts. This is format validation, not authenticated integrity; future transport/export should checksum actual files.
- Recording never changes a floor. It is opt-in; save/cancel/recovery and export privacy must be independently tested on real phones.

## Host reader

From the repository root with Python 3 (standard library only):

```sh
python3 -m tools.capture.reader /path/to/recording
python3 -m tools.capture.reader /path/to/recording --timing
python3 -m tools.capture.reader /path/to/recording --depth-frame 0 --ply-out frame.ply
python3 -m tools.capture.reader /path/to/recording --depth-frame 0 --ply-out anchor.ply --space anchor
```

The first command reports counts only, and initial source statuses, without private positions or identifiers. The PLY command reconstructs one complete depth frame in metres (camera axes by default, optionally `world` for that observed frame or `anchor` when valid). It creates a new file, refuses overwrite and includes raw confidence when available. It does not merge multiple frames, model radio propagation, validate localization accuracy or encrypt private datasets.


Use `--timing` for aggregate coverage and association checks during a capture/device trial.
It includes only the same validated, recoverable rows as the normal reader. Every declared
known source has a count (scan rows, not scan requests; plane observations, not unique
planes), earliest/latest acquisition offsets from run start, observed
span, and adjacent repeats/decreases in **file order**. Null bounds mean no accepted
observations; a zero span can mean just one reading. On an incomplete recording, declared
run duration is null; recovered stream spans still describe available observations.

Native sensor, scan, AR frame, depth-image and feature-cloud timestamp spans are
reported separately in the units of their field names (`_ns` or `_us`). Native nulls
are excluded from those counts. The report never compares unrelated clock origins,
estimates synchronization or rate, or treats out-of-order writes as sensor faults:
delayed probes, scan batches, decoder ordering and segment changes can produce such
orderings. Video encoder PTS belongs to each clip and is preserved by the clip extractor,
not aggregated here. Run-relative acquisition offsets exclude later probe completion.

The report also counts tracked camera poses, independently of total pose records.
For Wi-Fi, depth, feature points, planes and video it counts resolved, absent
and unresolved recorded pose associations separately. Wi-Fi min/max pose age uses
only rows whose pose actually survived validation. A valid link describes the recorded
relationship, not measured physical simultaneity or accuracy. The report uses fixed
per-stream aggregates (in addition to the reader's existing compact index), with no
additional pass over payloads and no raw identifiers, positions, signal readings,
absolute wall/native timestamps or device strings. It supplements the physical trial,
not phone validation or proof of continuous coverage.

```sh
python3 -m unittest discover -s tools -t .
./gradlew testDebugUnitTest --tests '*CaptureWriterTest' --tests '*CaptureGeometryTest' --tests '*CaptureVideoTest'
```

A synthetic fixture under `tools/fixtures/capture-v1` is compared byte-for-byte by the Kotlin writer test and reconstructed by the Python reader test. Tests cover tracking-loss and depth-free pose records, raw/smoothed lengths and offsets, optional RF metrics, incomplete runs, hostile dimensions, and actual PLY point reconstruction.

Interrupted recordings retain the validated prefix of each stream, even if a power cut leaves a long zero-filled tail, malformed terminated record or missing file. The reader stops at the first invalid record and lists affected names in `cut_short_streams` (shared depth index is `depth`). It never skips ahead or silently claims completion. A completed recording remains strict.

## Depth replay for post-capture reconstruction

The selectable scene-reconstruction work ([#213](https://github.com/datapagan1/wifi-heatmap/issues/213), [#214](https://github.com/datapagan1/wifi-heatmap/issues/214)) uses the original local capture rather than the bounded saved survey PLY. The first host adapter validates and indexes one anchor segment without copying the depth payload:

```sh
python3 -m tools.capture.depth_replay /private/recording /private/depth-index.jsonl --segment 0 --kind BOTH
```

Select `RAW`, `SMOOTHED` or `BOTH`. The output is a **reference index**, not a self-contained recording, RGB dataset, fused cloud or floor plan. Keep the original inactive capture available and verify its recorded SHA-256 digests before using the index. It does not overwrite the source or an existing index. The terminal prints aggregate selection/exclusion counts only; the private index contains metric camera positions and must be treated as sensitive geometry.

- Header: version, selected segment/sources, recovered-versus-complete state, exact source file digests and binary conventions.
- Each frame: original ID and pose ID, three timestamps, native depth dimensions and pinhole intrinsics, byte offset/length into `depth.bin`, and the matching raw confidence range if available. Smoothed frames have no fabricated confidence. Source timestamps must increase within the selected segment and each kind from the first observed image, even if its pose or anchor is missing. A later reprojected repeat is excluded rather than attached to a different pose. Absent pose, unresolved pose, absent anchor and rejected timestamps have separate, mutually exclusive counts.
- `camera_to_anchor` and `anchor_to_camera` are row-major 4×4 rigid matrices in metres, with OpenCV camera axes (right, down, forward), and observed AR anchor coordinates for world axes. The inverse uses the same recorded poses; it is not a globally corrected trajectory. Do not mix segments or reproject Wi-Fi into a revised plan without the corresponding revised pose solution.
- End: counts of available and retained frames, plus exclusions by source. Recovered prefixes remain explicitly incomplete.

A CPU engine can use `depth_replay()` as a streaming context manager and map native little-endian uint16 axial millimetres and uint8 raw confidence by the offsets; no image duplication or artificial recording-wide size cap. For example, an optional NumPy consumer could memory-map one descriptor at a time. Do not combine raw/smoothed estimates as statistically independent observations without an explicit weighting model. Posed RGB keyframe export and COLMAP compatibility require verified mapping from decoded frame PTS to recorded access units, not an assumption that video decode order equals sensor time; that part is a separate follow-up.
