# Reconstruction benchmark

The synthetic fixture in #216 is a transparent, deterministic ray-cast test of a
asymmetric 7 × 6 m two-room metric apartment with 3 m and 4 m room widths, an off-center true 1 m doorway, lintel, blank or checker-textured
walls, floor and ceiling, optional cabinet occlusion, and a camera path through
the doorway. It is not photorealistic and does not model ARCore uncertainty.

```sh
python3 -m tools.evaluation.fixture /tmp/room-blank
python3 -m tools.evaluation.fixture /tmp/room-textured --textured
python3 -m tools.evaluation.fixture /tmp/room-empty --empty
python3 -m tools.evaluation.fixture /tmp/room-flat --flat
```

Each command creates a new directory (never overwrites). Use `--width` and
`--height` for larger learned-model inputs. The 24 views (including tilted and oblique views) have matching
intrinsics, metric camera-to-anchor and inverse matrices, IDs and known poses.
World X/Z is horizontal, Y up; camera coordinates follow OpenCV. Integer pixel
centers and optical-axis depth are calibrated to the same grid.

For each frame the manifest names the PPM RGB image, ground-truth uint16
little-endian axial depth in mm, camera-space float32 little-endian XYZ normals
toward the camera, semantic surface IDs (one byte per pixel), and separately
generated sparse noisy depth and confidence. Missing samples are zero.
Directional shading differentiates blank wall orientations; use `--flat` for
the deliberately featureless worst case. The controlled random dropout depends
on blank/textured walls. Each frame has a shared Gaussian additive error
(35 mm standard deviation), plus independent 20 mm Gaussian pixel noise.
These are not claimed to be a realistic phone sensor. The geometry is identical across blank
and textured variants. Use only the sparse input for reconstruction and reserve
dense depth, normals, wall/door labels and poses for evaluation.
The exported anchor-relative geometry and trajectory are synthetic, not a
capture file; don't report this as physical-device validation.

Next: shared surface/wall/door/path scoring, trajectory drift variants, CPU TSDF and
real public RGB-D evaluation. Do not select or exclude algorithms on this fixture
alone. No private home data or large external datasets belong in the repository.

## CPU TSDF reference and surface scores

This is a baseline research tool, not an Android engine. Explicit bounds and
voxel/truncation widths define a dense CPU grid. It integrates axial depth with
the supplied calibrated pose and source confidence, skips invalid pixels and
cells beyond the truncation band behind measured surfaces, and interpolates
zero crossings only between observed cells. It does not repair poses, estimate
walls or close doors. The two float arrays use eight bytes per voxel; the
reference is intentionally small rather than optimized for a whole building.
The output is a derived XYZ point PLY; no changes to input data.

```sh
python3 -m tools.evaluation.fixture /tmp/room-small --width 64 --height 48
python3 -m tools.reconstruction.tsdf /tmp/room-small /tmp/sparse.ply \
  --bounds -3.4 -.4 -3.4 4.4 3 3.4 --voxel .15 --truncation .3 --min-weight .7
python3 -m tools.reconstruction.tsdf /tmp/room-small /tmp/oracle.ply \
  --bounds -3.4 -.4 -3.4 4.4 3 3.4 --voxel .15 --truncation .3 --min-weight .7 --dense-oracle
python3 -m tools.evaluation.surface_score /tmp/room-small /tmp/sparse.ply
python3 -m tools.evaluation.surface_score /tmp/room-small /tmp/oracle.ply
```

The explicit dense oracle is a diagnostic upper-input-quality reference, **not**
a competitor using measured input. For an actual capture, select one
`--segment` and `--kind RAW` or `SMOOTHED` instead; it streams calibrated
native frames via the replay adapter. Choose bounds using observed geometry,
not a ground-truth plan. Outputs must be outside the source directory.

Scoring uses an exact finite rectangle distance to true surfaces (including
furniture faces), visible ground-truth points deduplicated by surface label
and 5 cm voxel, and prediction representatives at the same 5 cm spacing
(nearest supplied point to each voxel centre). No alignment is applied. Report
precision (fraction of sampled predicted points within tolerance) and visible
coverage (fraction of visible truth samples near a reconstructed point),
including per-label coverage. Empty output receives undefined precision and
zero coverage—not a perfect score. This is not wall/door topology scoring.
Do not score an incompatible fixture revision; regenerate it.

One early controlled blank furnished fixture, 64 × 48 / 24 views, 15 cm voxel,
30 cm truncation, minimum weight .7:

| Input | Precision ≤10 cm | Visible coverage ≤10 cm | Precision ≤20 cm | Visible coverage ≤20 cm |
|---|---:|---:|---:|---:|
| Sparse simulated measurements | 89.5% | 21.8% | 97.0% | 60.5% |
| Dense oracle | 94.4% | 88.2% | 97.3% | 94.3% |

1,830 vs 7,408 raw zero crossings; 1,740 vs 7,066 evaluated points. A small host
run used 448,592 bytes in grid arrays, around 0.3–0.4 s for integration and
extraction alone (not an Android benchmark). The thin partition is notably
incomplete even with ideal depth; an infinitesimally thin surface viewed from
both sides can cancel under signed fusion. A real thickness variant, additional
viewpoints, trajectory drift, plane fitting and wall/door/path scoring are
future independent tests. Don't rank engines based on one home or one tolerance.

Sensitivity check (same inputs, 10 cm voxels / 25 cm truncation, minimum weight
.7): sparse 92.2% precision / 40.2% coverage at 10 cm; dense 95.7% / 92.4%.
At 20 cm: sparse 97.9% / 82.3%, dense 98.1% / 94.7%. Grid arrays grew to
1,442,688 bytes; host integration/extraction about 1.0–1.3 s. Both voxel and
truncation settings changed, so this is not an isolated voxel-size ablation.

## Minimum weight of the app's measured engine

`measuredDepth()` has two settings. Both are for comparison only; neither is good enough for a
floor plan. Means over 30 simulated homes, [chosen by rules fixed beforehand](https://github.com/datapagan1/wifi-heatmap/issues/410#issuecomment-8290411546):

| | Fixed at 0.7 | Median of the surface (default) |
| --- | --- | --- |
| Many pictures | A few wrong ones draw walls | 86–95% of walls found, 9–37% false |
| A flat wall of 4.60 m with perfect depth, 9 pictures | 4.60 m | **2.60 m** |

The median can drop up to half of the surface, the less seen part, even where it is correct. Smaller parts
of the median and joining weaker cells to stronger ones
[kept the wall but brought the false walls back](https://github.com/datapagan1/wifi-heatmap/pull/418#issuecomment-8291322862).

## Metric floor-plan topology scores

For an engine that actually emits a floor plan (not raw points or a visual
splat), export a JSON document with `walls_xz_m` and `doors_xz_m`, each a list
of pairs of endpoints in the same anchor metres as the fixture. The solid
walls must already be split at openings; reported doors are a separate list.

```sh
python3 -m tools.evaluation.plan_score /tmp/room-small /tmp/plan.json
```

The scorer reports length-weighted wall precision and recall using midpoint
sampling at 2.5 cm, distance to a finite segment (default 15 cm tolerance), and
orientation (default 15° tolerance). Exact duplicates, including reversed
endpoints, are deduplicated; partially overlapping candidate segments still
count separately, so do not feed a duplicated wall representation. Door
precision/recall uses one-to-one matching of both endpoints in either order.
Declared doors do not excuse solid walls through them: separately report
interior opening coverage by parallel walls, any solid intersection of the
opening interior, and the number of solid wall segments crossing or touching
the known walked path (including collinear overlap). Endpoint margin excludes
correct jambs from the opening interior test. Empty plans have zero recall
rather than a perfect score. No alignment, scale fit or inferred topology.

### Wall-distance profile (optional)

A long wall just outside the default 15 cm cutoff can abruptly change the
score despite a small displacement. Add a fixed diagnostic profile without
changing the primary report or the door/path checks:

```sh
python3 -m tools.evaluation.plan_score /tmp/room-small /tmp/plan.json --wall-profile
```

The Python equivalent is `plan_report(..., wall_profile=True)`. For both
precision (predicted → truth) and recall (truth → predicted), the profile
reports the same length-weighted coverage at 5, 10, 15, 20 and 30 cm.
Distances are the nearest finite angle-compatible segment distances at the
same midpoint samples; no alignment, scale adjustment, or one-to-one
wall pairing. Each source wall and the aggregate include represented length,
angle-eligible length, mean nearest distance (conditional on eligible
length), length within 30 cm, and mean matched distance (conditional on
length within 30 cm). Distances are in metres; multiply by 100 for cm.
Means are weighted by represented sample length, null without support.
Unmatched or differently oriented walls remain in every coverage denominator;
do not rank by conditional error alone or select a favorable cutoff after
evaluation. This profile is opt-in to preserve existing benchmark reports.

### Finite-thickness partition and duplicate-wall stress tests

The default zero-thickness partition is an intentional stress case, not a
physically faithful model of interior walls. Use `--partition-thickness .2`
for a 20 cm wall with two observed faces, true jambs and soffit. The known
wall centerline/door and walked path stay the same; the 3D surface scorer
uses the recorded thickness, while the 2D scorer expects the centerline
reference. Do not mix scores across distinct fixture settings.

Controlled dense oracle diagnostic (same 64 × 48 / 24 views, voxel 10 cm,
truncation 25 cm, minimum weight .7, evaluation tolerance 10 cm):

| Partition thickness | Visible coverage (all surfaces) | Visible coverage (partition label 5) |
|---|---:|---:|
| 0 cm | 92.4% | 26.7% |
| 10 cm | 93.3% | 66.9% |
| 20 cm | 97.8% | 92.5% |
| 30 cm | 99.7% | 100% |

This controlled diagnostic supports two-sided signed cancellation as a
significant cause of the thin-wall failure; it is not evidence that real
walls are adequately reconstructed. Keep both stress and finite-thickness
variants, and compare measured-input variants separately.

The plan score also reports predicted-to-truth total wall-length ratio
and excess wall length. Five closely spaced copies of each true wall can
have perfect tolerance-based precision and recall yet a fivefold length
ratio. Always report those values together with declared door precision/
recall, obstruction and route crossings, not wall ratios alone.

### Held-out home (do not tune on it)

The default `--layout development` remains the original two-room rectangular
fixture (its generated raster payloads are unchanged). Use it to tune thresholds,
weights, calibration, or feature choices. Freeze those choices before running
`--layout heldout`, a different L-shaped three-room home with two perpendicular,
off-centre openings, 2.8 m ceiling, 2.05 m lintels, default 15 cm thick internal
walls, optional two differently placed cabinets, and a route turning through two
doors. There are 32 views at different yaw, pitch and height. The controlled
noise seed base differs (9000 instead of 1000). The northeast notch contains
no fabricated floor or ceiling. Label numbers are layout-specific; the manifest
defines them, along with layout name, wall/door centerlines, thickness and route.

```sh
python3 -m tools.evaluation.fixture /tmp/development --layout development \
  --partition-thickness .15 --empty --width 64 --height 48
python3 -m tools.evaluation.fixture /tmp/heldout --layout heldout \
  --empty --width 64 --height 48
python3 -m tools.reconstruction.tsdf /tmp/heldout /tmp/heldout-sparse.ply \
  --bounds -4.4 -.4 -3.4 3.4 3.2 4.4 --voxel .15 --truncation .3 --min-weight .7
python3 -m tools.evaluation.surface_score /tmp/heldout /tmp/heldout-sparse.ply
```

With those settings the held-out blank, empty sparse reference yielded 96.9%
precision / 17.0% visible coverage at 10 cm tolerance (99.5% / 51.1% at 20 cm).
This is a fixed-setting synthetic baseline, not a physical or learned-model result.
Compare learned and geometric methods on **the same** images, measured inputs,
poses, thresholds and sampling; report each layout separately. Do not select
parameters on the held-out result or use the dense oracle as input in a measured
competition. If later changes use held-out feedback for tuning, introduce a new
evaluation layout rather than continuing to call this independent. Both scorers
validate the declared known-layout geometry, retain the layout/partition metadata
in results, and refuse a development/held-out geometry mismatch.

### Trajectory drift and Wi-Fi spatial projection

Use a separate, source-hash-bound pose override file to assess drift without
editing the fixture, regenerating sensory data, or altering ground truth:

```sh
python3 -m tools.evaluation.pose inject /tmp/heldout /tmp/heldout-drift.json \
  --translation-m .5 --yaw-deg 6
python3 -m tools.evaluation.pose score /tmp/heldout /tmp/heldout-drift.json
python3 -m tools.reconstruction.tsdf /tmp/heldout /tmp/heldout-drifted.ply \
  --bounds -4.4 -.4 -3.4 3.4 3.2 4.4 --voxel .15 --truncation .3 --min-weight .7 \
  --pose-overrides /tmp/heldout-drift.json
python3 -m tools.evaluation.surface_score /tmp/heldout /tmp/heldout-drifted.ply
```

The controlled synthetic perturbation accumulates linearly with distance
walked: final horizontal translation along the fixed anchor direction
(0.8, 0, -0.6) and world yaw about each camera position. All views at one
stop receive the same displacement and yaw bias. Axial depth, RGB, noise,
intrinsics and truth poses are unchanged. This is a stress test, not a model
of phone SLAM drift. The reference refuses incomplete pose overrides rather
than quietly falling back to truth; real capture replay has its own source
and segment controls.

The scorer accepts alternative pose estimates using the same JSON schema and
fixture SHA-256; it checks proper inverse rigid matrices, exact segment/pose
IDs and duplicates. It reports direct absolute metric translation/rotation,
consecutive relative-pose translation/rotation (without bridging missing
poses or segments), and horizontal projection error at one synthetic
Wi-Fi pose link per route stop. Missing estimates are counted. There is no
alignment, no invented RSSI or claimed RF propagation. The latter is a
spatial-association test: a later corrected trajectory should move each
sample only via its own matching pose. Pose optimization is not implemented
by this diagnostic itself.

Example held-out empty shaded 64 × 48 fixture, fixed 15 cm voxel / 30 cm
truncation, minimum weight .7: injected final .5 m / 6° gives 0.313 m
absolute translation RMSE, 3.76° angle RMSE, 0.056 m consecutive relative
translation RMSE and 0.313 m Wi-Fi horizontal RMSE for 8 linked stops.
Measured-depth TSDF precision/visible coverage at 10 cm changes from
96.9%/17.0% with truth poses to 67.1%/10.0% with drift; at 20 cm changes
from 99.5%/51.1% to 81.8%/35.2%. Same depth samples and parameters in both
runs. A sparse reconstruction with distorted geometry can produce more
vertices (1,785 versus 1,523 here); count alone is not a quality metric.

## Predeclared randomized multi-home suite (v1)

The first two homes remain fixed known test cases; their generated RGB/depth/
normal/label/confidence raster bytes are unchanged. The new suite varies metric
geometry, appearance and camera path systematically, without hand-picking
successful reconstructions.

```sh
python3 -m tools.evaluation.fixture --split-manifest
python3 -m tools.evaluation.fixture /tmp/random-11000 --layout random-11000 --empty
```

The version-1 split is predeclared: development seeds **11000–11005**,
held-out **21000–21005**; each has exactly two rectangular three-room,
two L-shaped three-room and two central-corridor homes. Every home has two
off-center openings, varied metric dimensions, finite internal wall thickness
(10, 20 or 30 cm), different yaw/pitch/height/route, and different paint and
directional brightness. Geometry seed is the ID; appearance seed adds
10,000,000 and measurement-noise seed adds 20,000,000. Furniture placement
uses deterministic candidate positions and route clearance, not reconstruction
results. A custom random seed outside the split is labelled custom and never
accepted by the split aggregator. A future benchmark expansion should
introduce a new declared split/version, not silently replace these seeds.

Separate conditions: use the same width/height, `--empty`, `--flat`,
`--textured` and pose/input/noise policy across every member of a result.
Default randomized shading differs between homes; flat deliberately gives
the walls the same paint and disables shading (for the featureless stress case
leave `--textured` off). Geometry and measured depths/pose remain identical
across a given home's shading condition. The whole split was structurally
validated (two openings, walked route never intersecting solid centerlines,
and all 336 furnished view rasters have valid depth); this is not evaluation
of a reconstruction method on held-out data.

Generate the development and held-out sets in separate directories. Freeze
engine/model weights, calibration/gating, grid settings and all other
thresholds using development only, then evaluate **all** held-out homes once.
Do not inspect held-out model/geometry scores before freezing. Use the same
source observations and pose solution across compared engines, or report
pose-refining variants separately. Every manifest records the split,
generator version, seeds, topology and actual geometry/appearance choices.
The suggested broad grid bounds are synthetic fixture-derived convenience;
a real capture engine must estimate its own bounds from observed data.

### Full-split summary

Run each engine on each generated home. Keep surface and plan JSON scores
individually named and use matching fixture manifest hashes:

```sh
python3 -m tools.evaluation.suite_summary --split development \
  --surface ./development-scores/surface-*.json \
  --plan ./development-scores/plan-*.json
```

Plan results are optional only for engines that do not emit plan proposals;
do not infer metric planes from appearance-only splats. The aggregator refuses
missing, duplicate or wrong-split cases, differing render conditions, mixed
unplanned thickness settings, mismatched surface/plan fixture hashes, or
different scorer settings. It provides individual home scores, median and
worst home/value, undefined counts (not treated as perfect precision),
opening obstruction, path crossings and wall-length ratio deviation alongside
precision/recall. It does not authenticate engine settings or model weights;
record the frozen method and its source/pose/evidence provenance separately.

End-to-end development-only smoke run, 64 × 48 empty shaded fixtures, all
28 views per home, truth poses, fixed sparse TSDF .15 m voxel / .30 m
truncation / .7 support and default wall proposals. No held-out reconstruction
was run to set these results:

| Metric | Median over six homes | Worst |
|---|---:|---:|
| Surface precision at 10 cm | 98.4% | 95.1% (11000) |
| Visible coverage at 10 cm | 18.1% | 15.8% (11003) |
| Surface precision at 20 cm | 99.8% | 98.7% (11000) |
| Visible coverage at 20 cm | 50.3% | 41.0% (11003) |
| Wall precision at 15 cm | 98.9% | 90.5% (11003) |
| Wall recall at 15 cm | 36.1% | 23.9% (11003) |

No proposals crossed a walked path or obstructed a truth opening in those
six cases, and none declared doors. This is a pipeline sanity check, not a
full floor plan, real-device measurement, or candidate ranking. Report
actual runtime/memory for each engine separately (the scorer cannot infer
them from geometry).

### Measured host cost and fixed pose-drift stress

Run the locked reference on all twelve v1 homes (both splits, never a
selected subset):

```sh
python3 -m tools.evaluation.tsdf_suite /tmp/tsdf-cost-suite
```

This Linux-only runner uses the default 64 × 48 empty, directional, distributed
station fixtures and the same fixed broad ROI for every home
(`[-5, -.4, -5, 7, 3.4, 7]` metres). Sparse input only, .15 m voxel, .30 m
truncation, .7 minimum support, default wall proposals and floor Y=0. It runs
each home twice: with the known synthetic camera poses and with the existing
fixed endpoint .5 m / 6° drift injection. The wall-veto route is derived from
the translations of the **actual supplied pose solution** in each condition,
not the truth route when drift is enabled. No alignment, threshold adjustment,
learned model, or use of dense truth in reconstruction. The original fixture
and score files stay separate; the runner writes a new output directory.

`summary.json` includes the full per-home surface and plan scores, pose-error
report (drift only; truth error is zero by construction), PLY/plan bytes,
separate TSDF and wall-proposal wall time and process peak RSS in KiB, and the
existing split summary. A fresh interpreter is used per stage; elapsed time
includes module setup and output writing but excludes interpreter startup.
Peak RSS includes the process, not just grid arrays; wall and TSDF process
peaks cannot be added to estimate a phone's memory usage. If a stage fails,
the incomplete directory has logs but no final summary.

Frozen run on AMD EPYC 9V74, Python 3.12.16, Linux, engine commit
`162257217d54b92775a67536d21535991704359eaa26391fe19a92c95df3ac0e`:
median and worst-home scores, no parameter selection.

| Split / pose | Surface precision ≤10 cm, median / worst | Visible coverage ≤10 cm, median / worst | Wall precision, median / worst | Wall recall, median / worst |
| --- | ---: | ---: | ---: | ---: |
| Development / known | 98.6% / 96.1% | 18.6% / 16.6% | 99.3% / 91.9% | 33.1% / 23.7% |
| Development / drift | 78.4% / 73.0% | 13.7% / 12.0% | 47.3% / 29.4% | 14.4% / 6.5% |
| Held-out / known | 98.7% / 95.6% | 15.5% / 11.6% | 100% / 90.5% | 32.6% / 23.5% |
| Held-out / drift | 72.8% / 66.9% | 10.7% / 8.3% | 31.4% / 4.0% | 9.2% / 1.1% |

Measured first-run cost ranges across all twelve homes, per fresh process:

| Pose | TSDF seconds, median (range) | TSDF peak RSS (MiB) | Wall proposal seconds, median (range) | Wall proposal peak RSS (MiB) |
| --- | ---: | ---: | ---: | ---: |
| Known | .849 (.785–.951) | 10.5–10.8 | .230 (.167–.342) | 15.3–15.5 |
| Drift | .923 (.796–1.110) | 15.9–16.0 | .461 (.240–.674) | 15.3–15.6 |

Surface files ranged from 36,662 to 84,210 bytes; plan files 3,150 to 7,621
bytes. Timing and RSS depend on machine/load and are not expected to be
bit-reproducible, unlike the geometry and score files.

Across all 24 runs there were no path-crossing walls or truth-opening solid
intersections, but no doors were proposed either (zero door recall, undefined
precision). A few openings had partial parallel coverage. Drifted poses had
27.2–30.5 cm absolute translation RMSE and 3.27–3.66° rotation RMSE. The large
drop in wall precision/recall, even with synthetic geometry and perfect
intrinsics, is a reason to compare pose correction separately rather than
rank surface engines on known poses alone. The scale hold-out experiments
already used seeds 21000–21005; this baseline is not a new held-out scale test.
No real-phone or complete-floor-plan claim.

### Controlled spatial sampling profiles

Use the default `--sampling distributed` for the established sparse input,
`--sampling edges` for only RGB-contrast neighborhoods, and
`--sampling clustered` for up to four clusters near visible edges.
The latter two use image luma differences between adjacent pixels (threshold
8 of 255), a square neighborhood radius 1.5% of the shorter image dimension,
and for clustered an additional 8% radius around seeded visible edge centers.
No truth surface labels or depth discontinuities choose edge pixels. They
try to retain the default distributed sample count but **never fill missing
samples from outside the eligible regions**. A featureless view can have zero
measurements. The same per-pixel generated depth noise is used if a pixel is
selected in two profiles; the region-selection RNG is separate from sensor
noise. RGB, dense depth/normals, original poses, noise settings and geometry
are identical across sampling profiles. Each frame reports target and actual
retained counts; compare those as well as geometry.

These are transparent synthetic stress conditions, not measured ARCore
point-distribution models. Keep all other settings frozen and run each
profile as a separate condition across the complete split. The suite
aggregator rejects mixing profiles. A flat picture may have edge signal at
the floor/ceiling or furniture boundaries; it does not imply actual phone
depth is available there. No raw owner recordings are needed for this test.

### Optional illumination-falloff stress condition

The default directional shading remains unchanged for v1 comparisons
and historical reproducibility. Randomized homes may additionally use
`--illumination gradient` (non-flat only). Each room has a separately seeded
local overhead light with position, range and intensity in the manifest
(and an extra hall light for corridor layouts). A deterministic ambient plus
diffuse distance falloff varies brightness within a plain wall; no shadow,
occlusion, realistic BRDF, camera exposure or reflections are simulated.
This is schematic illumination variation, not photorealism. Distributed
measured input and all ground-truth geometry, depths, poses and noise
remain unchanged. RGB edge-concentrated selection may change naturally
with appearance; report it as a different condition. Freeze settings before
using this additional stress profile, do not mix it with the original
directional condition, and do not retroactively alter the registered split.

### Translating camera and procedural materials

The default camera still uses the original stationary views; the default
textured render is still the original wall checker. The following independent
conditions are available so a model is not judged only on sparse stationary
viewpoints or uniform painted surfaces:

- `--camera walking`: every existing polyline waypoint remains present;
  interpolate each connecting segment at at most 30 cm per adjacent keyframe,
  keeping the endpoint and never cutting across a corner. Heading follows a
  local route tangent with a fixed ±65° distance-dependent side-to-side sweep
  and gentle pitch variation; yaw changes by at most 30° between keyframes.
  The existing synthetic one-second frame clock is
  retained. This is a geometric walking-keyframe fixture, not a model of real
  phone motion, motion blur, exposure, rolling shutter or a continuous video.
- `--camera walking-return`: the same valid route plus its exact reverse, with
  the turn-around point included only once. The endpoint returns to the
  original position and height, but not necessarily its orientation. Useful
  for controlled same-mark endpoint tests (#239/#231); this is an out-and-back,
  not a new fully independent circuit or evidence of real loop detection.
  Route metadata and every rendered pose are checked against the selected
  profile. Original station and walking fixtures are unchanged.
- `--camera walking-revisit`: the same way back, but it stops 0.3 m before the
  start and turns, at most 30° per picture, until it looks 10° past the first
  view. `walking-return` faces the other way on its way back, so it hardly ever
  sees a view twice. Use this profile to test recognition of places
  ([#239](https://github.com/datapagan1/wifi-heatmap/issues/239)).
- `--layout twins-SEED`: two rooms side by side on one corridor with the same
  size, door, cabinet, colours, pattern and light. The `walking` route goes
  into both the same way and never returns to an earlier view, so every
  revisit accepted there is false. Real rooms are never this equal; it is the
  hardest case, not a typical one.
- `--textured --texture-profile material`: world-space nonperiodic broad paint
  variation, small paint repairs, fine plaster detail, contrasting wall bases,
  floor tile seams, cabinet grain and ceiling variation. All albedo is seeded,
  coordinate-consistent across views, independent of frame noise, and does not
  add or move surfaces. Compare against `--textured` (checker) with distributed
  sampling to keep per-frame depth, normals, labels, sparse values and confidence
  unchanged. Edge/clustered sampling may legitimately change which pixels are
  observed when RGB changes.

For example, one development home:
```sh
python3 -m tools.evaluation.fixture /tmp/walk-11000 \
  --layout random-11000 --width 448 --height 308 --camera walking \
  --textured --texture-profile material --illumination gradient
```

Compare stationary vs walking, checker vs material, and directional vs gradient
as separate factors where practical. The profile names are recorded by scoring
and split aggregation refuses mixed conditions. Legacy manifests and score
records default to stations/checker. Freeze the complete input profile and
engine before running the predeclared held-out split. More views mean different
measurement coverage; do not attribute any geometry gain purely to translation
or texture. Report actual frame counts, depth coverage, wall/topology metrics
and failures; the procedural textures are not photographs or evidence of
performance on an actual phone.

Development geometry-only visibility diagnostic, furnished default-thickness
homes, adjacent walking poses: uniformly trace the centers of a 24×16 pixel
grid with the documented camera FOV; count each hit if in the next camera's
frustum and the next ray returns to the same 3D hit (relative ray parameter
within 1e-5 of 1). The six development homes have 25, 36, 29, 34, 36 and 26
views; per-home median consecutive visibility is 59.0%, 63.3%, 65.1%, 57.6%,
60.9%, 59.9%, and minimum is 49.2%, 46.6%, 52.1%, 33.3%, 40.4%, 49.2%.
This is geometric overlap, not correspondence matching or learned-model
accuracy; some turns and openings still have poor overlap.

### Locked endpoint position-factor sensitivity (#239)

A separate fixed synthetic experiment, agreed before rendering seeds
42000–42005 in [#239](https://github.com/datapagan1/wifi-heatmap/issues/239),
isolates translation-only endpoint correction from learned depth:

```sh
python3 -m tools.evaluation.loop_suite /tmp/loop-42000 --workers 2
```

All six furnished 64 × 48 directional-light homes have distributed sparse
RAW depth and an out-and-back camera path. The original open walking path is
a separate false-return negative control. The prior TSDF suite's fixed
common ROI, 15 cm voxel, 30 cm truncation and 0.7 minimum weight are retained;
the ROI is a declared synthetic evaluation crop, not a practical estimate of
room bounds. The wall proposal stage gets the **estimated** route, not truth.
Each fixture's unchanged depth files and exact truth are used for scoring
and synthetic injection only.

For each home, compare exact poses, distance-linear 0.5 m translation and 6°
yaw drift, the same injection plus position error
(0.20 sin(2πf), 0, 0.15 sin(πf)) at route fraction f, a 0.50 m global X step
at the first frame with f ≥ 0.35, and heading drift integrated over the
true increments (midpoint yaw ramps 0 to +6°, same ramp applied to camera
orientation). Report each shape separately; a mean across shapes would
assume a real phone drift distribution we do not know.

For each return compare raw, hard time-uniform correction, and the soft
Gaussian endpoint factor. A genuine return observes (0,0,0) m; separately
use (+0.20,0,0) m as a wrong observation. Raw is shared between those
observations. The soft factor has 0.25 m² total per-axis increment variance
distributed by **estimated** step length (minimum 1 mm for repeated/very
short steps) and 0.01 m² independent observation variance per axis.
Neither correction changes orientation or fits a scale. The false-return
control starts with an exact non-returning trajectory and imposes a false
zero displacement solely to quantify damage, never as an eligible app loop.

Primary metric is per-home full-trajectory absolute RMS position error,
without alignment. A condition helps only when the mean of per-home RMS
errors decreases by at least 25% **and** no home worsens by more than 2 cm.
An exactly correct raw path has no relative improvement denominator.
Intermediate and endpoint errors, relative translation and rotation,
absolute rotation, horizontal Wi-Fi projection, 10/20 cm surface metrics,
15 cm wall precision/recall, predicted/true wall length, opening obstruction,
path crossings and per-stage Linux resource costs accompany that metric.
The endpoint is not independent validation: it is the measurement used for
correction. The 4% difference in total hard versus soft endpoint gain is
not itself a finding. Out-and-back views may draw the same walls twice and
are kinder than independent multi-room circuits; the wall-length ratio
helps detect this, but does not by itself identify duplicate walls.
The results are sensitivity experiments, not calibrated phone noise,
established loop detection, or a recommendation to set an app default.

#### Result: position alone is not enough

All 168 cases completed on the frozen six homes with the
[reviewed runner](https://github.com/datapagan1/wifi-heatmap/pull/307).
No settings were changed after the protocol was locked. The
[full aggregate report](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8254460271)
and [168 per-home rows](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8254464405)
include the wrong observations, both correction methods and resource costs.

| Drift shape, genuine return | Raw → soft mean RMS position error | Raw → soft wall precision / recall (15 cm) | Position gate |
| --- | ---: | ---: | --- |
| Linear | 29.0 → 1.2 cm | 36.6/34.8 → 67.4/57.1% | Pass |
| Nonlinear + linear | 24.8 → 16.9 cm | 41.5/37.2 → 64.6/55.5% | Pass |
| Abrupt step | 40.2 → 16.4 cm | 44.7/46.3 → 70.6/60.8% | Pass |
| Integrated heading drift | 12.4 → 19.4 cm | 58.6/50.0 → 49.9/43.1% | **Fail** |

![Grouped bars comparing raw and soft full-path RMS position error for four synthetic drift shapes. Linear, nonlinear and step improve; heading drift worsens.](loop-position-result.svg)

The heading case worsened by up to 9.72 cm in a single home; maximum
doorway coverage by predicted walls grew from 23.8% to 75%. This was
despite improvement at the endpoint. The correction still leaves camera
yaw wrong. A +20 cm wrong observation also harms a correct trajectory
(0 → 11.15 cm RMS); applying a false return to a correct **open** route
is much worse (0 → 286.65 cm RMS, 20 total true-path-crossing walls and
an entirely covered opening). Neither is an acceptable app loop.

Even with exact poses, mean wall precision/recall was only
81.9/69.6% and maximum opening coverage was 37.9%.
These results support researching independent orientation and
relative-motion constraints, not deploying the position factor as a default
or claiming room reconstruction is solved. Do not select one correction
by the small hard-versus-soft gain difference, average across drift shapes,
or retune on these six homes. This is a fixed synthetic sensitivity
comparison, not phone accuracy or proof of reliable loop detection.
