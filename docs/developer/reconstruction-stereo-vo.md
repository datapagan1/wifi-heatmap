# Camera-only calibrated stereo pose reference

Issue #239 needs actual visual constraints separate from measured IMU, not
another filter variant fed the same already-fused ARCore poses. This optional
host diagnostic estimates metric relative transforms from the public TUM-VI
stereo rig. It is not a phone stereo requirement, a complete VIO system,
SLAM, a calibrated uncertainty estimate, or an Android/app engine.

## Inputs and split

Use the calibrated native EuRoC-format
[room1 512×512 sequence](https://cdn3.vision.in.tum.de/tumvi/exported/euroc/512_16/dataset-room1_512_16.tar)
and official
[pinhole/equidistant 512 calibration](https://cvg.cit.tum.de/_media/data/datasets/visual-inertial-dataset/pinhole-equi-512.zip).
The [TUM-VI dataset site](https://cvg.cit.tum.de/data/datasets/visual-inertial-dataset)
describes the calibrated timestamps, IMU-frame motion capture and cameras.
Credit Schubert et al., *The TUM VI Benchmark for Evaluating Visual-Inertial
Odometry*, IEEE RA-L 2018; dataset CC BY 4.0. No imagery, calibration archive
or ground truth is included in this repository.

The frontend uses only the native camera indices, synchronized 16-bit grayscale
images and published calibration. It refuses mismatched native stereo timestamps,
missing selected files, discontinuous camera timing or inconsistent stereo
extrinsics. The fixed development window begins at the first synchronized
camera timestamp at least five seconds from the start, then takes every fifth
native 20 Hz frame within the following twelve seconds. No camera timestamp or
image is selected based on mocap, and no score is computed during estimation.
The example calibration from the official site defines camera/IMU transforms;
the calibrated mocap was produced with its published dataset calibration,
so small extrinsic calibration differences may affect the pose score.

## Fixed camera-only baseline

- Use the published fisheye intrinsics to resample each image to a virtual
  512×512 pinhole image, (f_x=f_y=190), integer-pixel principal point
  (255.5, 255.5), retaining only the central FOV. Convert each native frame to
  8 bit using its own 99.5-percentile intensity scale.
- SIFT up to 2,000 features; mutual two-neighbor ratio test 0.75. Triangulate
  corresponding left/right points with the known **metric camera-to-camera
  baseline** (not a fitted scale from mocap). Require 0.2–8 m axial depth in both
  cameras, at least 1° parallax, under 1 px reprojection error in both views.
- Match the previous left camera's triangulated features to the next left
  image and estimate the current-from-previous camera transform with PnP RANSAC
  (1,000 iterations, 2 px threshold, 0.999 confidence, minimum 16 inliers and
  35% inlier fraction), iterative refit and renewed positive-depth/reprojection
  validation. Failed edges are explicit and never silently bridged.
- Separate monocular baseline on the same pair of left images: mutual SIFT
  matches and calibrated essential-matrix RANSAC (1.5 px, 0.999 confidence,
  1,000 iterations); positive-depth recovery must retain at least 16 matches
  and 35% of the input. This reports rotation and **unit direction only**;
  it neither borrows stereo scale nor estimates metric position. Direction
  error is evaluated only for actual translation at least 3 cm; report both
  eligible and accepted counts. No chain is assembled from unknown scales.
- Preserve all selected frame timestamps, source file hashes, calibration hash,
  every edge and rejection reason. The camera-only frontend reads neither
  motion capture nor IMU measurements. No image, pose or point data are uploaded.
- The separate scorer uses mocap only after writing the camera-only estimate.
  Interpolate world-from-IMU to exact camera times using linear position and
  SO(3) SLERP, transform to the left camera frame, score all accepted relative
  edges, and score a chained trajectory aligned to the **first** reference pose
  only (stop that chain at the first failure). No scale fit, no trajectory
  alignment, no future reference pose used to initialize or correct the frontend.

Use a Python environment with optional NumPy/SciPy/OpenCV-headless/PyYAML.
From the repository root, using locally extracted native files:

```sh
python -m tools.reconstruction.stereo_vo estimate /data/dataset-room1_512_16 \
    /data/pinhole-equi-512/camchain-imucam-imucalib.yaml /tmp/room1-visual.json
python -m tools.reconstruction.stereo_vo score /tmp/room1-visual.json \
    /data/dataset-room1_512_16/mav0/mocap0/data.csv
```

The stereo rig provides metric scale independent of IMU or mocap. A monocular
phone cannot assume that baseline; metric scale must come from other valid
constraints. The visual edges also share image frames, so even these camera-only
relative estimates are **not independent absolute six-dimensional pose
measurements** for the ESKF. An actual fusion method should model relative
measurements, cross-correlations and scale; do not pretend a chained visual
trajectory has freshly independent noise at each timestamp. Raw Android sensor
and camera clocks/extrinsics remain separately unresolved.

## Observed room1 development run

The full official native tar was downloaded via the TUM CDN. Its MD5
`51d2b8d93ee4ada47ec0b2d10115dcf8` matches the publisher's sidecar; SHA-256
`20354392eab5cc82c9770ed29cf0130c5acce0db54a257571499008fb34c398f`.
Calibration archive SHA-256
`75a86682894465e1bdf17d922517c559cba5b516599bca5387146a4bf6a97135`;
calibration YAML SHA-256
`3a0c0285f4d0a3a1678053b2e5912e3e250e78ac09bd009f6d7d8bba669d5703`.
Both camera CSVs and 96 selected regular PNG members were verified/extracted
locally; the native IMU and mocap CSV hashes also match the prior
[real IMU proxy experiment](reconstruction-tumvi-proxy.md).
NumPy 2.3.5, OpenCV 5.1.0; 48 stereo pairs (47 consecutive edges),
timestamps 1520530313199730433 to 1520530324950025714 ns, 249.385–250.579 ms
apart, metric baseline 0.101087 m. No IMU values are passed to this frontend.

| Metric | Stereo metric PnP | Monocular essential matrix |
| --- | ---: | ---: |
| Accepted / attempted relative rotations | 47 / 47 | 41 / 47 |
| Rotation RMSE / median / max | 0.360° / 0.203° / 1.535° | 3.567° / 0.696° / 9.172° |
| Relative translation RMSE / median / max | 1.097 / 0.518 / 5.228 cm | not metric |
| Unit translation direction RMSE / median / max | not scored | 38.67° / 5.79° / 95.61° |
| Accepted / eligible monocular directions (motion ≥3 cm) | — | 41 / 44 |
| Chained translation RMSE / median / max | 6.283 / 6.127 / 11.601 cm | no metric chain |
| Chained rotation RMSE / median / max | 1.007° / 0.767° / 1.862° | no chain |
| Chained endpoint error | 9.919 cm | — |

Stereo inliers per accepted edge 27–158 (median 71), triangulated previous
left points 41–226 (median 121). All six monocular rejections were failed
cheirality. Even the accepted monocular direction can be wrong by 96°; the
median alone is misleading. Chaining stereo has meaningful cumulative drift
even though each pair is accurate. The camera-only result was repeated
byte-for-byte in the same environment (estimate SHA-256
`71745aa6ab6547027a8b8311693ef4a8e382adca4fb075b994a9b86794906859`).
Runtime approximately 5.8 s for the 48 pairs on the development CPU,
excluding archive download/extraction. This is one short development window
with an actual known stereo baseline; not a model comparison, S24+ validation,
or proof that an independent camera constraint fusion will improve the app.

## Residual dependence diagnostic

On a frozen camera estimate, optionally score native residuals and their
lag-1/2/3 vector correlations against independent mocap:

```bash
python -m tools.reconstruction.stereo_residuals estimate.json \
  dataset/mav0/mocap0/data.csv --out residuals.json
```

The diagnostic uses the original edge indices, excludes missing pairs without
filling them, and reports counts, component RMS, vector RMS and per-room
mean-centered normalized vector dot products. Translation residuals live in
the current camera orientation; right-local rotation residuals live in the
previous camera orientation. Both are also rotated to a common world
orientation using the scoring reference, never fed to the estimator.

[Before this test](https://github.com/datapagan1/wifi-heatmap/issues/240#issuecomment-8244408456),
the three previously locked TUM-VI room windows were kept fixed:

| Clip | Translation lag 1/2/3 | Rotation lag 1/2/3 |
| --- | --- | --- |
| room1 | +0.050 / +0.045 / −0.219 | −0.159 / +0.025 / −0.222 |
| room2 | −0.003 / −0.042 / −0.279 | −0.144 / +0.069 / −0.207 |
| room3 | +0.063 / +0.062 / −0.226 | +0.032 / −0.006 / −0.232 |

These common-world correlations use 42–46 valid edge pairs per lag. In each
short clip, direct image sharing at lag 1 is not uniformly more strongly
associated with residuals than lag 3. This is **descriptive, not evidence of
statistical significance or independence**: shared truth, serial motion, scene
and camera geometry can all create dependence. Native component RMS also
varies among clips, so these results do not fit a covariance, select a camera
pair parity, or establish a phone accuracy claim. The earlier translational
and rotational RMS scores were independently reproduced before this diagnostic.

## Explicit longer camera windows (research only)

The original fixed 5 s buffer and 12 s window remain the default; the
same native timestamps, frame stride, calibration, feature thresholds
and default estimate serialization are unchanged. For predeclared
additional windows, specify integer seconds from the first camera
timestamp and a complete duration:

```sh
python3 -m tools.reconstruction.stereo_vo estimate /data/dataset-room1_512_16 \
  /data/pinhole-equi-512/camchain-imucam-imucalib.yaml /tmp/room1-25s-visual.json \
  --start-seconds 25 --duration-seconds 30
```

The first native timestamp at or after the requested offset anchors the
duration. Each fifth native stereo frame is retained as before. Both
camera indices must match exactly, and missing/irregular native timestamps
within a window or incomplete requested durations are refused, not
silently shortened. The output for a non-default window records the
explicit offset, duration and frame stride alongside the unmodified
native index hashes and chosen timestamps.

Choose windows and scoring before looking at reference errors; do not
select clips by how well a trajectory scored. The subsequent
camera/IMU replay still requires its own reference-covered prefix and
may refuse a window whose sensor or mocap interval is incomplete. This
is a host research mechanism, not a new Android engine or measured
phone update rate.

## Continuous-reference Monado research (host only)

The [Monado SLAM dataset](https://huggingface.co/datasets/collabora/monado-slam-datasets)
provides synchronized 30 Hz Odyssey+ stereo, calibrated 1 kHz IMU and an
external Lighthouse reference via a rigid tracked controller. Its data are
not phone ARCore observations. The first 120-second window on
`MOO06_inspect_hard` was frozen by metadata availability before scoring.

The unrestricted SIFT/mutual-ratio baseline and the fixed-gate attrition
diagnostic produced byte-identical estimates. Of 480 intervals, only 21
had metric PnP estimates; 317 had fewer than 16 previous stereo points, 131
more had too few temporal metric matches, and 11 failed RANSAC. Of 8,545
mutual stereo descriptor pairs across 481 selected stereo pairs, 6,667 (78%)
passed the unchanged depth, parallax and reprojection gates. The bottleneck
was primarily before triangulation. Median symmetric epipolar distance of
raw reciprocal pairs was 0.419 pixels (median of nonempty per-frame medians
0.454 pixels); 6,739/8,545 were within 2 pixels, with a large 106.3-pixel
95th-percentile mismatch tail. All 6,667 original geometrically accepted
matches were within 2 pixels in this particular window. This supports a
matching bottleneck, not proof of correct calibration. That one baseline establishes no filter covariance
or matcher winner.

The next research option restricts the reciprocal descriptor-ratio search
using the fundamental matrix of the calibrated **shared virtual pinhole**
stereo pair. Both point-to-epipolar-line distances must be at most 2 pixels;
each reciprocal ratio test still needs two eligible descriptors. The fixed 2 px
hypothesis is motivated by the two original 1 px reprojection tolerances; for
nonrectified views it is not a guarantee of retaining every geometrically valid
pair. The existing triangulation, temporal matching and metric PnP gates are unchanged.
No nearest-neighbor fallback or monocular scale is used. A synthetic repeated
texture on one epipolar line demonstrates a failure: the unrestricted matcher
retains two correct depths and zero wrong depths; the guided matcher retains
three points, one at the wrong depth. The ratio can become easier to pass
when its rivals are removed. A larger correspondence count alone is not
evidence of improved localization.

```sh
python3 -m tools.reconstruction.monado_stereo estimate SEQUENCE CALIBRATION.json visual.json \
  --filename-offset-ns VERIFIED_FILENAME_OFFSET \
  --start-seconds FROZEN_START --duration-seconds FROZEN_DURATION \
  --epipolar-guided-stereo
```

Omit the last flag for the original unrestricted baseline. The guided JSON
records its matcher and fixed distance/ratio settings. First compare on
distinct metadata-selected development and held-out sequences, not by
retuning the already scored MOO06 window. Report accepted metric edges,
false or missing measurements and external-reference trajectory errors
together. This option is experimental and has no Android integration or
accuracy claim. See [#239](https://github.com/datapagan1/wifi-heatmap/issues/239).

### Locked comparison criteria

For the separately frozen MOO05 and MOO13 30-second/4 Hz windows, an
accepted metric edge is correct only when the external-reference relative
translation-vector error is at most 0.030 m and the SO(3) rotation
difference is at most 1.5 degrees. Correct edges are divided by **all
120 intervals**, not just accepted ones. Missing or rejected edges are not
correct. Call it a clear gain only if the guided correct share is strictly
higher on both sequences and neither sequence's wrong share among accepted
edges increases by more than five percentage points. Undefined wrong
shares cannot satisfy that gate. This is diagnostic, not validation of a
production default; less than 50% metric coverage is explicitly sparse,
and all-time fused errors are reported separately.

Freeze both camera estimates before reading the reference values for scoring.
An independent gyro/reference clock diagnostic must precede scoring and be
bound to each exact reference hash and time window. The unshifted primary is
retained; when the diagnostic optimum or block-resampled bound exceeds 0.5 ms,
report both signs at that magnitude, and mark the verdict not decided if
any combination changes it or the shifted reference cannot be scored. A
clock fit never supplies a new calibrated offset.

A separate evaluator checks matched source hashes, identical timestamps,
calibration, matcher settings and two distinct recordings. It reports every
interval, error distributions, missing spans and the fixed decision gate.

```sh
python3 -m tools.evaluation.stereo_matcher_quality \
  --pair easy-original.json easy-guided.json easy-gt.csv \
  --pair fast-original.json fast-guided.json fast-gt.csv \
  --clock-check clock-check.json --out matcher-quality.json
```

### Locked results

Both first-aligned 30-second windows were selected from native timestamps
and independently checked before any camera estimate. MOO05 is an easier
inspection sequence; MOO13 is a fast-motion sequence (gyroscope RMS 0.85
versus 4.55 rad/s). Each matcher ran exactly once per sequence. The
clock check found small positive reference timestamp-add residuals
of 3.3 and 3.4 ms respectively, not the much larger published shifts;
native timestamps remained the primary reference.

![Stacked bars of correct, wrong and missing metric edges, each out of 120 intervals. Guided matching increases correct counts from 26 to 66 on MOO05 and from 8 to 12 on MOO13. Fast motion remains sparse.](monado-matcher-edges.svg)

| Sequence | Matcher | Correct / all | Accepted wrong / accepted | Missing | Longest missing |
| --- | --- | ---: | ---: | ---: | ---: |
| MOO05 | Unrestricted | 26/120 (21.7%) | 4/30 (13.3%) | 90 | 3.99 s |
| MOO05 | Guided | 66/120 (55.0%) | 9/75 (12.0%) | 45 | 1.26 s |
| MOO13 | Unrestricted | 8/120 (6.7%) | 6/14 (42.9%) | 106 | 13.75 s |
| MOO13 | Guided | 12/120 (10.0%) | 6/18 (33.3%) | 102 | 13.02 s |

**The locked metric-edge decision is clear gain**, including every tested
combination of clock-sensitivity signs at ±3.3/4.2 ms (MOO05) and ±3.4/3.8
ms (MOO13). Scoring the same frozen estimates again produced identical
JSON. The guided-only versus unrestricted-only correct counts were 45
versus 5 on MOO05, but just 7 versus 3 on MOO13. Adjacent edges share
images, so these are not independent samples; the fast-motion evidence is
weak and neither result establishes generalization. All four camera-only
chains were incomplete and fast guided acceptance was only 18/120 (15%).

The fused all-time prediction errors are mixed. For inflation ×1/×4/×16,
easier-sequence endpoint error worsened from 0.26/0.23/0.55 m to
0.45/0.47/0.66 m, despite lower peak error. Fast-sequence endpoints improved
from 7.42/9.72/10.97 m to 1.89/1.56/1.35 m, but RMS position error still
ranged from 3.77 to 4.09 m. This is sparse prediction with large missing
spans, not reliable metric tracking. No covariance or production default
is selected.

Fast-motion stereo points improved (median 11 to 22), while temporal
metric matches remained at a median of one per interval. This identifies
temporal association as a next research question, not proof that any
particular remedy succeeds. These are two headset recordings, not phone
or floor-plan accuracy tests.

See the [complete aggregate and frozen estimate identities](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8259835650)
and [all 240 per-interval scores](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8259838197).
