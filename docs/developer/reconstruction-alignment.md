# Secondary rigid alignment diagnostic

Absolute observed-anchor metric errors remain the primary reconstruction/
pose/Wi-Fi scores. A single global translation or yaw gauge offset may be
less important to the user if the resulting plan and Wi-Fi readings move
together; a distorted plan is not. This **secondary evaluation only**
isolates some of that distinction without selecting or applying a pose
correction to a user recording.

```sh
python3 tools/reconstruction_alignment.py /tmp/heldout /tmp/heldout-drift.json \
  --fit-pose 0 --fit-pose 28 --surface /tmp/heldout-drifted.ply
# Optional --plan /tmp/plan-candidates.json
```

Select independent matched pose IDs in one stable anchor segment, with
meaningful horizontal separation, before evaluating the other poses.
The code fits one proper gravity-preserving rigid transform (yaw and XYZ
translation, **no scale, reflections, per-room or per-wall fits**) from
those estimated and known fixture positions. Rotation is fitted from
position correspondences, not orientation. Missing/duplicate/degenerate
anchors are refused. Fitting poses are excluded from the secondary pose
and spatial Wi-Fi comparisons; the report also includes absolute errors
on the same non-fitting subset and the standard absolute all-pose score.
Relative pose errors are already rigid-invariant. If the remaining
non-fitting observations are missing, metrics are undefined.

The very same transform maps any supplied derived XYZ surface and vector
plan (X/Z) to the truth frame for a separate, clearly labelled aligned
score. The known truth remains unchanged. This measures geometric shape
after an evaluation-only gauge fit, not a practical correction: no files,
estimates, input frames or measurements are changed. Do not mix the
secondary results with absolute scores in the split summary or use them
to claim a real-world calibration success. Actual capture input generally
has no known pose anchors, so this tool is only a synthetic diagnostic.

Example, existing held-out 64 × 48 empty fixture, final injected .5m/6°
drift, fitting IDs 0/28, 30 non-fitting poses and six Wi-Fi links:
absolute translation RMSE 0.310 m, secondary 0.160 m; absolute horizontal
Wi-Fi projection 0.298 m, secondary 0.135 m; angle RMSE **worsens** from
3.72° to 5.32°. At 10 cm absolute surface precision/visible coverage
67.1%/10.0% versus aligned 74.1%/12.0%. The remaining errors and worse
orientation show that the drift is not simply a rigid global offset.
A rigid fit cannot remove scale error or local geometry distortion.
