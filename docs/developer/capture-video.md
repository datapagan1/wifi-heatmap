# Extract a recorded camera clip

The experimental [capture format](capture-format.md#camera-only-video) keeps camera-only encoder
access units and codec configuration in append-only binary files rather than relying on a
finalized MP4 container on the phone. The standard-library host extractor validates the
recording, then recovers one selected clip:

```sh
python3 tools/capture_reader.py ./recording
python3 tools/capture_video.py ./recording ./clip-0 --clip 0
```

Choose the zero-based clip ID within the validated clip count. Use an inactive run or an
immutable copy. The output path must not exist, must be outside the recording directory, and
its parent must exist. The tool checks actual available storage before writing and creates
a private directory. It does not modify the source. It removes its partial output on failure.

The directory contains:

| File | Contents |
| --- | --- |
| `clip.h264` or `clip.h265` | Original Annex B configuration bytes followed by each complete access unit in the stored **decode order**. No transcoding or invented frames. |
| `access_units.csv` | All original access-unit fields, including encoder PTS in microseconds, native frame and acquisition elapsed nanoseconds, segment, pose link, keyframe flag and coded-pixel intrinsics. Original source offset is unchanged; `output_offset` gives the absolute byte index of the access unit in the extracted elementary stream. `pose_link_state` is ABSENT, RESOLVED or UNRESOLVED. |
| `clip.json` | Original clip index fields, configuration byte range in the output, counts, codec and the run's completion/recovery status. |

The JSON summary distinguishes a completed recording from an interrupted one and reports any
unindexed video bytes at the **run** level. Only fully indexed access units with a valid clip
configuration are exported. An interrupted recording can omit access units or pose links;
the output does not invent missing observations. A clip with no complete access units is
refused. Format validation is structural, not a video decode or authenticated integrity check.

This is an elementary stream, **not an MP4 with original timing**. A compatible decoder may
play it at an assumed rate. The sidecar preserves the original PTS and acquisition clocks even
when presentation order differs from decode order. It does not invent DTS, per-sample duration,
constant frame rate, or native-clock synchronization. When correlating video with pose, depth
or Wi-Fi observations, use the recorded frame/segment links and timestamps. Do not equate PTS
with elapsed monotonic time. The recorded rotation is presentation metadata; intrinsics are
in coded pixel coordinates, not screen coordinates.

## Optional real decoder check

The structural reader does not decode video. Use FFmpeg 5.1 or later with
[`-fps_mode` support](https://ffmpeg.org/doxygen/5.1/ffmpeg__opt_8c_source.html)
(tested with 7.0.2 and 7.1.6) to additionally decode all complete units locally:

```sh
python3 tools/capture_video.py ./recording ./checked-clip-0 --clip 0 --decode-check
```

This uses strict decoder-error handling, passes through frame count without frame-rate
conversion and sends decoded frames to a null output. It does not create another video
or infer timing. Only the expected number of complete indexed access units, actual
decoded frame count and status appear in the report. `PASSED` means the decoder completed
without a reported error and the counts match; `COUNT_MISMATCH`, `FAILED` and `UNAVAILABLE`
return nonzero. An incompatible FFmpeg build may return `FAILED` even for a good clip;
verify the decoder version before interpreting that result. A missing executable does not
stop successful structural extraction.
On any failed decoder check the already-extracted clip and its timestamp sidecar are
preserved for local diagnosis. Raw decoder logs are not retained or printed.

This does not prove decoded pixels are correct, camera orientation, original presentation
timing, calibration, or sensor synchronization. Keep a decoder failure as a trial result
rather than inventing missing frames. The ordinary extraction command needs only Python.

Phone recording throughput, simultaneous depth/video capture, and actual interrupted playback
still require physical-device checks. Extracted video and timestamps are sensitive; share
them deliberately.

## Calibrated decoded RGB replay for reconstruction

The optional host-only RGB replay tool feeds original recorded Annex B access
units to the decoder individually, assigning their original encoder
microsecond PTS. It does not derive timing from a raw demuxer or match output
frame ordinal to input decode order. A delayed or B frame is associated by its
returned PTS to the exact submitted unit, then to that unit's recorded camera
pose and calibration. Duplicate/unmatched/missing PTS, missing decoded units,
dimension changes and corrupt decoded frames fail closed; an image without
a linked tracked pose, observed anchor or all intrinsics is counted and
excluded (it is still decoded to keep the stream valid).

Use an inactive recording on a private host. PyAV is an optional dependency
for this research tool only; the app, capture reader and normal host tests do
not require it. Tested with PyAV 19.1.0 in a separate environment:

```sh
python3 -m venv ./replay-env
./replay-env/bin/pip install av==19.1.0
./replay-env/bin/python tools/capture_rgb_replay.py ./recording ./rgb-clip-0 --clip 0
```

The new private output directory must be outside the source and must not
exist. It contains RGB PPMs in original coded pixel dimensions/orientation
(no scaling or display rotation), and `images.jsonl` with source-file hashes,
clip/segment, original access-unit and pose IDs, PTS and acquisition clocks,
coded-pixel intrinsics/rotation, and OpenCV camera-to-observed-anchor and
inverse matrices. The row-major matrices express metric position, not a
refined or globally aligned trajectory. No interpolation across missing
poses, imaginary tracks, or fake RGB frames. Original input is unchanged.
Output uses uncompressed RGB and can require substantial disk space;
actual write errors abort and remove generated partial output. No automatic
upload.

Real local decoder regression uses separate SPS/PPS (or VPS/SPS/PPS) and
packetized H.264 and H.265 with B frames, nonmonotone **decode-order** PTS and
known translated poses. It compares all selected coded pixels against an
independent ordinary decoder pass, including the delayed decoder flush. The
optional actual-codec tests only run when PyAV and FFmpeg/ffprobe encoders are
available; pure PTS tests run everywhere. No physical phone stream has been
verified yet.

The exact coded intrinsics are retained rather than claiming a COLMAP
conversion: COLMAP uses corner-based pixels while the ARCore principal-point
documentation does not settle the half-pixel origin convention (see
[ARCore issue #1643](https://github.com/google-ar/arcore-android-sdk/issues/1643)
and [COLMAP camera conventions](https://github.com/colmap/colmap/blob/main/doc/cameras.rst)).
A later COLMAP adapter should make this explicit and verify calibrated rays
instead of silently translating the principal point. No feature correspondences
or sparse points are generated by this tool.
