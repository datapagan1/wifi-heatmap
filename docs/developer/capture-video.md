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
