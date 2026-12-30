# Export an anchor-relative depth cloud

The experimental multimodal [capture format](capture-format.md) retains depth rather than only a
fused survey cloud. Use the standard-library Python exporter on an inactive recording or an
immutable copy:

```sh
python3 -m tools.capture.cloud ./recording ./segment-0-raw.ply --segment 0 --kind RAW
python3 -m tools.capture.cloud ./recording ./segment-0-smooth.ply --segment 0 --kind SMOOTHED --stride 4
```

Select exactly one session/anchor segment and depth source. For each validated depth observation
with both its observed camera and anchor transform, reconstruct valid depth samples in camera
coordinates, transform to that frame's world coordinates, then apply the inverse of that frame's
anchor transform. The output is metres in that selected anchor's coordinate system, **not** a
globally registered, fused or deduplicated model. ARCore's localization and anchor accuracy still
need physical-device validation. Never mix segments to hide drift or discontinuities.

The binary little-endian PLY contains float32 XYZ, and for raw depth the original uint8 confidence.
Zero depth and zero raw confidence are excluded; smoothed depth has no fabricated confidence.
The default keeps all valid points. Optional `--stride N` explicitly keeps every Nth valid point
within each frame; it does not change the stored source. There are no artificial frame or vertex
quotas. The tool checks actual storage before writing and reads depth payloads with bounded working
buffers; a compact byte-offset index looks up only the necessary observed poses.

The JSON result reports selected frames, omitted frames with no recorded pose, missing pose
reference or no anchor, vertices, source, segment, point stride and whether the recording was
completed. An interrupted recording uses only recoverable records; no pose is invented. The tool
refuses an existing output or a path inside the recording, and removes partial output on error.
It checks relevant source file signatures before and after the export, but the capture directory
must not be actively written during export. PLY geometry is sensitive; export and share deliberately.
