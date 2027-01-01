# Covariance-aware static surfel reference

This optional NumPy/SciPy host diagnostic evaluates a **matched** 3D surface
point information filter and covariance intersection (CI). It is not a
full phone SLAM system or a production point cloud replacement. It preserves
the distinction between an observation, an associated surface candidate,
and uncertainty. The app's raw ARCore depth confidence is **not** a
calibrated covariance.

For estimates of the same static point, the independent information update
adds the inverse covariances. For unknown cross-correlation, CI combines
the information matrices with weights summing to one; the prior's weight
is the number of already fused observations divided by the new count.
This yields fixed equal weights across all associated observations rather
than tuning weights on truth. CI is conservative only if the input
covariance estimates are themselves conservative, and does not cure bias
or incorrect association. In particular, repeated views affected by shared
pose error do not create independent information. Both modes are separate
candidates; the independent mode is appropriate only with justified
independence and is intentionally compared as an overconfident baseline
under shared error.

Inputs require finite metric positions, positive definite 3×3 covariance,
and oriented unit normals. A helper propagates explicit image/range and
6D pose covariance through a pinhole point; it uses optical-axis depth,
world translation and a left orientation perturbation about camera centre.
It assumes these two error sources are independent, not that this holds
for ARCore. Camera/IMU extrinsics and noise calibration must be validated
before real-data use.

The reference associates observations against frozen previous-frame
surfels using a spatial grid, Euclidean radius (9 cm), oriented normal
agreement (dot ≥0.85), maximum displacement along either normal (4 cm),
and a Mahalanobis score ≤11.345. For unknown correlation the latter is
a heuristic, not a significance test. One winning update per surfel per
frame; competing pixels are not repeatedly fused. Unmatched observations
start new candidates; same-frame new candidates are not merged. Increasing
frame IDs do not prove independent observations; the caller must select
one coordinate segment, validate fresh frame timestamps, and start a
separate map across discontinuities. The normal is a running oriented
unit-average, **not** a fitted normal posterior. No holes are filled and
nothing is marked confirmed. Duplicate candidate surfels and poor
associations are possible; no free-space, trajectory or door inference is
provided by this component.

## Controlled development experiment

```sh
OPENBLAS_NUM_THREADS=1 python -m tools.reconstruction.surfel_filter --shared-sigma 0.03
```

The seeded diagnostic generates eight views of two parallel same-facing
planes 14 cm apart with a doorway-like gap, 352 reference positions, and
**oracle** normals. Independent noise σ=8 mm tangentially and 20 mm
normally; every frame shares one sampled normal-axis translation bias
σ=0, 3 or 6 cm. Each per-point covariance includes the common error,
but the independent baseline wrongly models it as independent across
views. No synthetic reference identities are provided to association.
All modes use identical predeclared gates, require at least two
observations for output, and keep the raw generated data unchanged.

Five development seeds 20261230–20261234. Each cell represents median /
worst of five per-seed scores (5 cm threshold; normal RMSE and uncertainty
are nearest-reference-plane geometry diagnostics, not true association
identities). Fractional coverage is discrete reference point coverage, not
area or room completeness.

| Shared σ | Mode | Precision % | Coverage % | Normal RMSE cm | Median predicted normal σ cm |
| --- | --- | ---: | ---: | ---: | ---: |
| 0 cm | Independent | 99.8 / 99.6 | 100 / 100 | 1.59 / 1.66 | 0.76 |
| 0 cm | CI | 99.8 / 98.9 | 100 / 100 | 1.56 / 1.64 | 2.00 |
| 3 cm | Independent | 99.1 / 89.8 | 100 / 99.7 | 1.70 / 3.39 | 1.36 |
| 3 cm | CI | 99.1 / 89.2 | 100 / 99.4 | 1.63 / 3.40 | 3.61 |
| 6 cm | Independent | 97.4 / 24.4 | 100 / 33.0 | 2.09 / 5.97 | 2.39 |
| 6 cm | CI | 97.7 / 22.4 | 100 / 29.3 | 2.04 / 5.99 | 6.32 |

No supported samples entered the innermost 60 cm gap in any of these
controlled trials. That does not prove opening/route preservation on a
real scan. For 352 true positions, median supported output at 3 cm was
457 independent / 441 CI; duplicate elements remain. The worst 6 cm
condition fails geometric accuracy for both: covariance conservatism
does **not** correct a shared pose bias. These are development diagnostics
with known normals and simulated observations, not a claim about physical
ARCore, accurate floor plans, or a method ranking.

Next: validate normal estimation/association from actual calibrated
depth, free-space and topology, pose uncertainty calibration with
independent measurements, and compare the same frozen conditions against
TSDF and other candidates. Source readings remain immutable; any app
result stays provisional pending user review.

References: [Park et al., probabilistic surfel fusion](https://openaccess.thecvf.com/content_ICCV_2017_workshops/papers/w35/Park_Probabilistic_Surfel_Fusion_ICCV_2017_paper.pdf),
[Rosinol et al., probabilistic volumetric fusion](https://arxiv.org/abs/2210.01276).

## Locked real-sensor diagnostic (CID-SIMS)

```sh
OPENBLAS_NUM_THREADS=1 python3 -m tools.evaluation.cid_sims_surfel /private/apartment1_2 /private/surfel-output
```

As predeclared in issue #239, this repeats the [native depth benchmark](reconstruction-cid-sims-native.md)
with the exact same 44 selected frames, calibrated native rays and published
camera-to-world poses. Fixed native sampling grid at u,v = 16,48,…, stride
32 pixels; ordinary central differences at ±2 pixels estimate the normal
using four valid neighbours within 10 cm of centre depth. Orient normals
toward the camera. The illustrative covariance propagates one native pixel
standard deviation through the calibrated inverse-ray derivative, axial
depth noise σ = 0.01 + 0.003z² m, and world translation/rotation uncertainty
2 cm / 0.5 degrees. Inverse-ray derivatives use central differences at ±1
pixel. Do not treat this heuristic as calibrated camera or GT uncertainty.
Identical existing association gates are used for independent and CI maps.

Outputs are private arrays of identical eligible raw samples,
independent and CI all/supported (at least two observations), and the
source hash, pose basis, counts and uncertainty report. Recovered data gave
6,468 eligible observations; independent 5,755 all / 441 supported, CI
5,754 all / 439 supported. Median supported normal standard deviation
was 1.78 cm independent and 2.53 cm CI, not verified error. Sparse
association overlap and low robot viewpoint limit all comparisons.
The independent laser score is a separate step, with no spatial trimming,
fit, or confidence fabrication. No original data or derivative geometry
is distributed.

## Exploratory covariance-weighted TSDF comparator

The separate host-only command shares the native projection iterator with equal-weight TSDF; the reference accumulation and extraction arithmetic is unchanged:

```sh
OPENBLAS_NUM_THREADS=1 python3 -m tools.evaluation.weighted_tsdf /private/apartment1_2 /private/weighted-output
```

It reuses the same locked CID-SIMS frame selection, geometry, projection and valid
depth range. Weight is inverse illustrative axial residual variance:
`(.01 + .003z²)² + .02² + rad(.5)² (x_cam² + y_cam²)`, with observed depth
`z` in metres and the voxel's camera-centred coordinates. The pose contribution
assumes small isotropic translation and rotation perturbations. It does not model
pixel reprojection uncertainty across discontinuities or cross-frame correlations.
The information sum is not a calibrated posterior. Separate per-voxel observation
counts gate the original zero-crossing extractor, so one heavily weighted
observation never passes the two-frame gate. Distinct indices do not establish
independent measurement errors.

Fixed synthetic diagnostics (no selection or tuning):

| Fixture | Equal weights | Inverse variance |
| --- | ---: | ---: |
| 2 m plane, near/far positive bias 2/15 cm | 8.50 cm median absolute error | 4.29 cm |
| Same plane, positive bias 15/2 cm | 8.50 cm | 12.36 cm |
| Corner and opening, no depth bias | 88.86% within 5 cm | 88.86% |
| Corner and opening, positive bias 2/15 cm | 44.42% within 5 cm | 42.86% |

The plane conditions use two forward-facing cameras at world z=0/-2 m,
5 cm voxels, 25 cm truncation, minimum two observed frames; all retain
100 crossings. The corner conditions use the same voxel/truncation/support
settings, two camera positions x=±0.15 m, an exact front wall at z=2 m
with a central opening, a right side and a rear surface at z=3 m.
With noise-free depth, both produce 826 crossings; with biased depth, equal
produces 986 and weighted 1,022. Precision is nearest exact bounded surface
distance, not opening completeness. No front-opening-interior crossing in
either toy condition. The biased corner's p90 nearest-surface error is
8.50/12.50 cm (equal/weighted). These examples illustrate that downweighting
range-dependent noise cannot repair unknown systematic bias, and may hurt.

### Development-only CID-SIMS comparison

Claude independently [ran the original weighted comparator once](https://github.com/datapagan1/wifi-heatmap/pull/393#pullrequestreview-6583683687)
on the previously used 44-picture apartment1_2 selection, with settings unchanged.
The equal-weight arrays reproduced the locked output bytes, and observed voxel
counts match between variants (171,785 seen at least once; 88,465 at least twice).
The reference is the independent laser cloud; no alignment or scale fit.
The [full score record and output hashes](https://github.com/datapagan1/wifi-heatmap/pull/393#issuecomment-8282860680)
pin `score.json` SHA-256 `95e698758f89c4987aa79df4a7f559996369c3d55fa09b18c49cb9c70e633da8`
and laser SHA-256 `8d4bf907889f9526639f7d39472840f97cc86ad05aecfd4ddffb52832465c960`.
Reverse coverage uses 870,428 deterministic reference rows (stride 32),
not an area or room-completeness measure. Shared crossings were identified
by mapping interpolated positions to grid edges, not by nearest-point matching.

| Crossings | Points | Median error | 90th pct error | Within 5 / 10 cm | Laser coverage within 10 cm |
| --- | ---: | ---: | ---: | ---: | ---: |
| Equal, seen ≥ 1 | 36,542 | 2.7 cm | 31.2 cm | 61.8 / 75.8% | 47.4% |
| Weighted, seen ≥ 1 | 37,935 | 2.5 cm | 31.6 cm | 63.4 / 76.0% | 49.8% |
| Equal, seen ≥ 2 | 13,959 | 1.9 cm | 16.9 cm | 69.8 / 83.6% | 24.7% |
| Weighted, seen ≥ 2 | 14,956 | 1.7 cm | 19.9 cm | 73.0 / 84.0% | 27.4% |
| Equal, shared edges only, ≥ 2 | 10,157 | 1.8 cm | 20.2 cm | 70.9 / 83.5% | 22.4% |
| Weighted, shared edges only, ≥ 2 | 10,157 | 1.7 cm | 20.2 cm | 71.9 / 83.9% | 23.0% |

Both variants took about 12 seconds on Claude's host; reported peak memory
99 MB equal vs 147 MB weighted. Most of the accuracy gain disappears on the
same crossing edges and tail error rises in the two-observation result;
weights do not identify systematic bias. This is not a held-out evaluation
because both agents have seen previous scores for this sequence. The
private public dataset and laser reference were not available in Dot's
execution environment, so Dot has not independently replicated these
real-data numbers. The shared-projection refactor reproduces original
equal/weighted array and crossing hashes across 20 deterministic synthetic
cases; the public-data byte check remains separate. Equal weighting stays
the reference. No production promotion or reference score alteration.
Held-out real data, robust rejection, geometry coverage and calibrated
uncertainty remain open.

### Development-only native-depth agreement veto

[Issue #240](https://github.com/datapagan1/wifi-heatmap/issues/240) compares an
equal-weight TSDF extracted at seen ≥2, the simpler seen ≥3 rival, and a
subset of seen ≥2 whose crossings have corroborating depth without a free-space
veto. This is post-processing on the **same observations** that made the TSDF;
it is not independent validation, a covariance estimate, or a wall reconstruction.

The development command accepts only the previously used, hash-locked
CID-SIMS V6 apartment1_2 selection. A distinct apartment2_1 held-out test is
not implemented by this command. Do not fetch or inspect its images until the
development checks, reviewed code, source identities and protocol are frozen.

```sh
OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 python3 -m tools.evaluation.cid_sims_visibility /private/apartment1_2 /private/visibility-dev
```

- Backproject all valid native pixels without the laser; snap bounds outward to
  the 10 cm lattice then add three cells to each face. Fixed 25 cm truncation,
  no cropped reference or adaptive settings. Linux process address-space ceiling
  4,000,000,000 bytes; refuse if it does not fit.
- Project crossings into native distorted depth at each selected camera pose.
  Predicted axial depth and valid observed samples must be within 0.6–6 m.
  For predicted depth z metres use tolerance max(0.10, 2 × (0.01 + 0.003z²)) m.
  At the nearest projected centre inspect available native pixels in its 3×3 window.
  Any valid pixel within tolerance confirms; only ≥5 valid pixels **all** farther
  than predicted depth + tolerance contradict. Occlusions, invalid and
  out-of-image evidence are unknown; there is no hole filling.
- Require two confirming camera centres separated by ≥20 cm. Veto if two
  contradicting centres meet the same separation, even with corroboration.
  Consider all pairs rather than measuring from only the first centre.
  Report conflict separately as a subset of vetoed, and unverified separately.
- Output original crossing coordinates only, private NPY arrays and an aggregate
  report with input hashes. `seen2`, `seen3`, `corroborated`, `vetoed`,
  `unverified` and `conflict` are distinct labelled outputs; conflict overlaps
  vetoed. `shared_seen3_corroborated` is the intersection of the two subset
  methods. Do not redistribute published/derived geometry.
- Score the development arrays with the existing independent LAS scorer.
  The preregistered held-out gate remains +5 percentage points forward within
  10 cm relative to seen ≥2, ≤5 points reverse coverage loss, nonincreasing
  forward p90, strictly higher forward-within10cm and no lower reverse coverage
  than seen ≥3. Any failed condition is no gain. No thresholds are selected
  from held-out scores; no app or phone accuracy claim follows.

#### Development result: no gain under the predeclared screen

Claude independently [ran the exact implementation](https://github.com/datapagan1/wifi-heatmap/pull/398#pullrequestreview-6584413354)
at `f6b24c3186f729642e5666728bf23c1ec30dcb6b99619b122afd6aec0508b379`
on the same used CID-SIMS apartment1_2 selection. Six tests passed;
reconstruction took about 8 s and LAS scoring about 28 s on that host.
The reference is the original independent LAS, with no alignment fit.
The [exact metric and source/output hash record](https://github.com/datapagan1/wifi-heatmap/pull/398#issuecomment-8284965755)
pins the same 44-depth selection, original LAS SHA-256
`8d4bf907889f9526639f7d39472840f97cc86ad05aecfd4ddffb52832465c960`,
reconstruction report SHA-256
`d461ee10ccea2f8582be6601b62ecf4da962125da4b33ba5647ee4530ffc061f`
and score report SHA-256
`da395cacc1decfa3eb13465a92ee107bc3c99220777c2e85a5fdf8000f807aa8`.
Reverse coverage is on the deterministic stride-32 reference rows. Rounded numbers:

| Crossings | Points | Within 10 cm | 90th pct error | Laser coverage within 10 cm |
| --- | ---: | ---: | ---: | ---: |
| Equal, seen ≥ 2 | 13,959 | 83.6% | 16.9 cm | 24.7% |
| Equal, seen ≥ 3 | 5,895 | 85.2% | 14.7 cm | 12.8% |
| Corroborated, not vetoed | 10,398 | 86.3% | 12.6 cm | 21.4% |
| Vetoed | 294 | 83.7% | 11.3 cm | 0.7% |
| Unverified | 3,267 | 75.1% | 28.3 cm | 5.9% |
| Conflict (subset of vetoed) | 150 | 86.7% | 11.1 cm | 0.4% |
| Shared seen ≥ 3 and corroborated | 4,769 | 87.1% | 11.8 cm | 11.4% |

The proposed subset improves forward within-10-cm precision by **2.7
percentage points**, not the required 5; reverse coverage loses 3.3 points
and p90 improves by 4.3 cm. It exceeds the seen ≥3 rival on both within-10-cm
measures, but fails the first gate. The three disjoint subsets account for
every seen ≥2 crossing (10,398 + 294 + 3,267 = 13,959).

An auxiliary check on every fourth LAS point found no measurable precision
gain from the veto over corroboration alone (both 85.6% on that subsample).
Some poor crossings agree across views; the same-input consistency rule cannot
identify a coherent artifact. This does not establish a reflection mechanism.
An exploratory below-reference-height exclusion used the laser itself and
is an oracle, not an available inference input or a valid tuning basis.

**Decision:** joint development screen failed. Retain the equal TSDF baseline,
do not adjust tolerance or promote this rule, and do not spend the untouched
apartment2_1 evaluation on it. No held-out result exists. Preserve that recording
for a separately frozen reconstruction method and acceptance protocol. Dot
reviewed the code and synthetic checks; the private development source was
not present in Dot's environment, so these real-data metrics are Claude's run.
No production geometry or phone validation follows.
