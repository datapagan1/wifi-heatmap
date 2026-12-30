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
OPENBLAS_NUM_THREADS=1 python tools/reconstruction_surfel_filter.py --shared-sigma 0.03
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
