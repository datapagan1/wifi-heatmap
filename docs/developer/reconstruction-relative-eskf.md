# Relative camera and inertial pose filter

Issue #240 now has a host reference using the **actual metric stereo camera
edges** from the [independent camera diagnostic](reconstruction-stereo-vo.md)
and calibrated TUM-VI IMU, not noisy ground-truth pose proxies.

## Method and reference frames

The 15-state [error-state filter](reconstruction-eskf.md) retains an exact
stochastic clone of the previous position and local orientation (six extra
error coordinates). The joint covariance includes the current/clone
cross-covariance, propagated by the IMU transition. A relative transform
updates the current marginal using the full joint covariance and Joseph
update before the clone is retired. A rejected or missing edge retires the
old clone without reusing its observation.

The prediction is previous IMU coordinates expressed in the current IMU
frame: `t = R_current^T (p_previous - p_current)`,
`R = R_current^T R_previous`. Relative camera transforms are conjugated by
the published camera-to-IMU calibration, including the translation lever
arm in covariance transport. A metric stereo baseline supplies scale;
there is no fitted scale or independent absolute position observation.
The exact copied clone may make the joint covariance singular, but the
positive measurement covariance makes the innovation invertible. Global
translation remains unobservable from relative edges.

## Reproduce the fixed development replay

Use the same frozen TUM-VI room1 camera estimate, public IMU and mocap
files described in the stereo and [IMU replay](reconstruction-tumvi-proxy.md)
guides. No new or selected-by-score images, no home data or raw files in
Git. All methods start at the same prefix-derived pose and velocity: only
mocap up to the first camera time is used, with 4.8 seconds of initialization
to estimate gravity and backward finite-difference velocity. Propagate
native IMU across integer-timestamp intervals split at camera boundaries.
After initialization, the relative filter receives only camera edges and
IMU. The scorer uses mocap separately, without trajectory alignment or
future calibration. Score the IMU frame at the 47 post-initialization camera
timestamps, not the camera-frame metric in the earlier diagnostic.

```sh
python3 -m tools.reconstruction.tumvi_relative \
  room1-visual.json mav0/imu0/data.csv mav0/mocap0/data.csv \
  --out room1-relative-eskf.json
python3 -m unittest tools.reconstruction.test_relative_eskf \
  tools.reconstruction.test_tumvi_relative
```

The observation covariance is illustrative: 2 cm translation and 0.01 rad
right orientation standard deviation in camera coordinates, propagated to
IMU coordinates. The three fixed covariance multipliers (1, 4, 16) test
sensitivity; do not choose a product default from this development clip.
Overlapping relative camera pairs use shared images, and the temporal
measurement-error correlation is **not** modeled. Inflation does not
establish calibrated confidence intervals.

## Measured result on room1

48 synchronized camera timestamps, 47 metric edges, 11.750 s from first to
last. Each relative run accepted all 47 edges, with no gaps or rejected
edges. All rows use the same common initial state and IMU-frame scoring.

| Method | Position ATE RMSE | Endpoint error | Rotation RMSE |
| --- | ---: | ---: | ---: |
| Inertial only | 138.42 cm | 302.24 cm | 0.184° |
| Camera chain only | 6.37 cm | 10.18 cm | 1.006° |
| Relative ESKF, covariance ×1 | 5.94 cm | 11.44 cm | 0.705° |
| Relative ESKF, covariance ×4 | 5.88 cm | 11.46 cm | 0.422° |
| Relative ESKF, covariance ×16 | 5.66 cm | 11.29 cm | 0.228° |

Fusion prevents the large inertial position drift and improves this clip's
position RMSE and rotation relative to the camera-only chain, but **endpoint
position is worse than the camera chain**, and inertial-only rotation is
slightly better. This is one short lab clip, not evidence that the relative
filter is universally better or that ×16 is optimal. Test additional locked
sequences and uncertainty under different devices before selecting a default;
ARCore already fuses sensors and must not be used as if independent of its IMU.

The fixed-input SHA-256 values are:

- camera estimate: `71745aa6ab6547027a8b8311693ef4a8e382adca4fb075b994a9b86794906859`
- IMU CSV: `8cd471ca2c1425260534228fbe0f3e27bd6711199dfce7c971447cdf184569e2`
- mocap CSV: `24c577e2dcddcd54a4b5d9d988277d00b3b1b64785033bce93775da75eb95fa5`
- replay JSON: `5b608a5097d0c4f3aae0358c6d9b1db24875330223b1cf88e3f8aadac291e15c`

Two executions produced byte-identical result JSON. Tests check finite
differences of both pose and extrinsic covariance Jacobians, cloned-state
gauge invariance, rejected/missing edge handling, epoch-level time
interpolation, sensor gaps and rejection of future mocap initialization.
This is experimental host research, not a phone feature or app accuracy claim.

## Locked additional sequences: room2 and room3

The [protocol was recorded before running the new sequences](https://github.com/datapagan1/wifi-heatmap/issues/240#issuecomment-8238329980).
Both official native 512×512 16-bit archives were selected in advance: first
synchronized camera time at least five seconds after sequence start, then
every fifth frame for twelve seconds. No camera thresholds, IMU parameters,
initialization or covariance settings changed from room1. Both clips have
48 timestamps and 47 post-initialization scoring times. Images and IMU/mocap
remain local; the frontend sees only camera images, indices and calibration.

Repeat the commands above and the camera estimator on `dataset-room2_512_16`
and `dataset-room3_512_16` from the official native archives (same calibration).
The full tar files matched the publisher's MD5 sidecars; their SHA-256 and
the input/output digests are recorded below. On each sequence, two independent
executions produced byte-identical camera-estimate and relative-replay JSON.

### Results (position in centimetres, rotation in degrees)

All rows use common IMU-frame initialization and scoring. Counts are
accepted/rejected/missing relative ESKF updates; camera-only rows show the
number of accepted visual edges, not filter updates. No trajectory fit.

| Sequence | Method | ATE RMSE | Endpoint | Rotation RMSE | Updates |
| --- | --- | ---: | ---: | ---: | --- |
| room2 | Inertial only | 150.06 | 314.60 | 0.354 | — |
| room2 | Camera chain only | 4.64 | 10.03 | 1.604 | 47/47 edges |
| room2 | Relative ESKF ×1 | 8.40 | 12.16 | 0.547 | 45/2/0 |
| room2 | Relative ESKF ×4 | 3.95 | 6.58 | 0.477 | 46/1/0 |
| room2 | Relative ESKF ×16 | 6.38 | 11.82 | 0.488 | 47/0/0 |
| room3 | Inertial only | 147.66 | 303.59 | 0.589 | — |
| room3 | Camera chain only | unavailable | unavailable | unavailable | 45/47 edges |
| room3 | Relative ESKF ×1 | 9.91 | 13.57 | 1.526 | 44/1/2 |
| room3 | Relative ESKF ×4 | 8.65 | 10.31 | 1.024 | 45/0/2 |
| room3 | Relative ESKF ×16 | 12.31 | 16.16 | 0.710 | 45/0/2 |

The room2 camera frontend accepted every edge, with relative translation and
rotation RMSE of 2.47 cm and 0.721°. Only ×4 improves all three trajectory
metrics versus the complete camera chain; ×1 and ×16 worsen position ATE
and endpoint, despite improving rotation. On room3 the first two adjacent
camera edges failed the fixed minimum-match gate. The camera-only chain
therefore scores **zero** contiguous post-initialization timestamps, even
though the remaining 45 stereo edges are usable (1.84 cm relative translation
RMSE, 0.580° relative rotation RMSE). The ESKF propagates IMU across missing
edges and then resumes relative updates: all 47 timestamps have a score.
There is no full camera-only trajectory to compare it against.

The results support testing camera/IMU fusion through visual dropouts, not
selecting ×4 as a product default from two short sequences. Inertial-only
rotation remained better than every fused rotation result on room2 and room3.
Neither covariance inflation nor the observed NIS values calibrate
confidence under shared-image correlation. Phone camera/IMU timing, metric
scale without stereo, longer trajectories and physical-device validation
remain distinct open problems.

### Reproducibility

Same published calibration YAML SHA-256
`3a0c0285f4d0a3a1678053b2e5912e3e250e78ac09bd009f6d7d8bba669d5703`.
NumPy 2.3.5, SciPy 1.17.0, OpenCV 5.1.0, PyYAML 6.0.3. Both windows
were 11.751 seconds from first to last selected timestamp.

- [room2 native archive](https://cdn3.vision.in.tum.de/tumvi/exported/euroc/512_16/dataset-room2_512_16.tar):
  MD5 `412ec1596f2973a5cefac6a351a43486`;
  SHA-256 `70343c5bbd9d674d0a2790bf934ee7d9cc08c1dea7cd77747a5557e4c94973f6`.
  - Timestamps: 1520530736400202045 to 1520530748151274518 ns.
  - IMU CSV: `e11f764c9c7f04b4a13f3f76a7f2964b133b31832697f59e06995d43c8c03f79`
  - Mocap CSV: `da8e819b98d75398c86cc723f9236b9ae4e621f754f52073e0af78395bc43d5e`
  - Camera estimate: `519a48c7618b5aef2027eb2f57f8dd87c740348260bff78155317cd6903eecac`
  - Camera score: `e7310eaf8962151518b62373dafcd16f24bc8de82bd0f434b3eab8e233776c0e`
  - Relative replay: `ec7b0e9c80c8b9d012dc9cb2f43387a6fe77bdccc937613a27f859f22da7fde9`
- [room3 native archive](https://cdn3.vision.in.tum.de/tumvi/exported/euroc/512_16/dataset-room3_512_16.tar):
  MD5 `f38c8f3e30f06a1fb28e6b47e8702fc8`;
  SHA-256 `66ff297e6600e882277d21e21af5ec9fb33864ec0b759dcc0b629cf551a3c824`.
  - Timestamps: 1520530967800078976 to 1520530979550673292 ns.
  - IMU CSV: `7f280b289400bd305acd14934236807a2877ea3ceace1fb3ae832bc73c4ca94b`
  - Mocap CSV: `7fe5023521d9adc57dd999c600462328cec54c76f762ee507c85165a509d45de`
  - Camera estimate: `a01374a13c8ca8671c333d15f45b5be1ac14be759f7b9426a5e025b6690a798f`
  - Camera score: `1fbd9d1905a24d17e87e8a253ed504350b91180daa2f988e4fe89c2bbb7bc514`
  - Relative replay: `9b3baec3534d14e0c306bc44f1dfd4a61b84c57594ce10563d4762ad6b673ace`

## Disjoint-image-pair sensitivity

The [ablation protocol was fixed before scores](https://github.com/datapagan1/wifi-heatmap/issues/240#issuecomment-8240979764).
Run both parities on each of the same three camera-estimate/IMU/mocap inputs:

```sh
for parity in 0 1; do
  python3 -m tools.reconstruction.tumvi_relative \
    room1-visual.json mav0/imu0/data.csv mav0/mocap0/data.csv \
    --pair-parity "$parity" --out "room1-parity${parity}.json"
done
```

Even indices retain edges 0→1, 2→3, and so on; odd indices retain edges
1→2, 3→4, and so on. Withheld edges take the existing missing-observation
path, not an interpolated camera constraint. Both runs keep the full 47
scoring timestamps, same initial state, native IMU, camera gate, illustrative
covariance multipliers and no trajectory fit. A deliberately broken camera
chain is omitted rather than compared to the full camera chain.

This removes direct image reuse in neighboring retained edges, but does not
make them statistically independent; scene structure, calibration and
motion can still correlate errors. It also approximately halves update
frequency, so this is not an isolated estimation of correlation's effect.

Each table entry gives ATE RMSE / endpoint error (cm) / rotation RMSE (°),
then accepted/rejected/missing updates. Room 3 includes its two original
frontend dropouts. The inertial scores remain exactly the same.

| Room | Covariance | Even-pair result | Updates | Odd-pair result | Updates |
| --- | --- | --- | --- | --- | --- |
| 1 | ×1 | 3.19 / 5.14 / 0.268 | 24/0/23 | 9.79 / 18.95 / 0.997 | 23/0/24 |
| 1 | ×4 | 3.15 / 5.17 / 0.215 | 24/0/23 | 9.80 / 19.13 / 0.461 | 23/0/24 |
| 1 | ×16 | 3.48 / 4.29 / 0.206 | 24/0/23 | 9.34 / 18.35 / 0.223 | 23/0/24 |
| 2 | ×1 | 5.82 / 9.69 / 0.731 | 23/1/23 | 9.74 / 16.08 / 0.585 | 23/0/24 |
| 2 | ×4 | 5.89 / 9.97 / 0.524 | 23/1/23 | 9.78 / 16.07 / 0.439 | 23/0/24 |
| 2 | ×16 | 12.84 / 34.69 / 0.510 | 24/0/23 | 11.67 / 17.50 / 0.411 | 23/0/24 |
| 3 | ×1 | 10.75 / 14.37 / 1.257 | 22/1/24 | 11.78 / 17.76 / 1.401 | 22/0/25 |
| 3 | ×4 | 9.21 / 8.03 / 0.884 | 23/0/24 | 15.93 / 24.80 / 0.854 | 22/0/25 |
| 3 | ×16 | 11.75 / 10.95 / 0.670 | 23/0/24 | 21.45 / 32.83 / 0.643 | 22/0/25 |

In room1, retaining even pairs substantially reduces position errors versus
the full-edge filter; the alternate parity instead worsens them. In room2
the full ×4 run still has lower ATE and endpoint than either half-rate run.
In room3 the even ×4/×16 runs improve endpoints relative to their full-edge
settings but odd runs are worse. All parity runs produce 47 scored timestamps
even with deliberate and actual missing edges. The results are sensitive to
which measurements arrive, rather than supporting blanket decimation or
a covariance/default choice. Study shared-image error covariance and longer
locked sequences instead of choosing the better parity after seeing truth.

No input files or parameters changed. Replaying the original evaluator without
the parity flag produces the same baseline outputs as above; parity results
were cross-checked against direct edge masking with the old evaluator.

Parity output SHA-256 values (even, odd; same input hashes listed above):

- room1:
  - `d53a129752ead91b8920a7e263adad9514e911f25444058b2738ff80f6e05bc7`
  - `d4c0d2a13983eb17b03c8207ba87a29bf45fc29dd9f4ade57ff30ca56d792fad`
- room2:
  - `5e824d7bf67c5184f6fe5f3d1933fae65d34f955872b4c9d869dabe5c4f1672c`
  - `904e867c2bca070e7351640b9e359a7cbb9b0ebdaa20c9a883ab5bd0a48ea40f`
- room3:
  - `a0b01a109b16f74492453081688530c9e4623c7c4edc1fd392bcbdebd68474dc`
  - `0b07aaeed53aa51b9ad49274fce39ba5d0f5a425f86c1965c984456c03ac85eb`

## Descriptive pose-marginal consistency diagnostic

The [protocol was fixed before these scores](https://github.com/datapagan1/wifi-heatmap/issues/240#issuecomment-8243864397).
Run the same three frozen sequences and both disjoint parities with
`--pose-consistency` added to the existing replay command. No estimator
initialization, gate, noise, covariance inflation or camera input changes.
The diagnostic records the current six-dimensional position/world and
orientation/right-local covariance marginal at each timestamp; it uses
mocap only after estimation, including for the error vector in that same
tangent convention. Full NEES includes the position–orientation cross
covariance; separate position and rotation NEES use their 3D marginals.
NIS includes rejected attempts as well as accepted measurements (not missing
or intentionally withheld edges). The original first initialization timestamp
is excluded from NEES. This is not a test of independent samples.

| Full replay | Pose NEES mean ×1 | ×4 | ×16 |
| --- | ---: | ---: | ---: |
| room1 | 0.44 | 0.15 | 0.07 |
| room2 | 1.32 | 0.50 | 0.30 |
| room3 | 2.39 | 1.04 | 0.61 |

The theoretical reference mean for a calibrated six-dimensional Gaussian
marginal is 6. Descriptively, across the nine overlapping sequence/parity
runs (423 scored timestamps per inflation), only one ×1 pose NEES exceeds
the marginal 95% reference; none at ×4 or ×16. Position and rotation ×1
marginals exceed their 3D reference at zero and three timestamps, respectively.
The full ×1 median per-axis position sigma is 10.5–10.8 cm across rooms;
×4 is 19.4–19.8 cm and ×16 is 36.7–36.9 cm. The two ×4 disjoint parities
increase median position sigma to about 26.5–27.2 cm. Across 278 attempted
innovations per inflation, the descriptive mean NIS is 1.615/0.419/0.112.
These counts and means combine overlapping observations and are **not**
independent-sample confidence tests or calibration.

The reported uncertainty is broad relative to the errors in these short,
mocap-initialized runs. Shrinking it purely to match NEES/NIS could be
misleading: room2 full ×4 improved actual trajectory versus ×1 despite the
broader uncertainty. We therefore do not select a covariance from these
results. Independent devices, longer trajectories and calibrated initialization
are still necessary. The reported historical scores and NIS counters exactly
match the previous locked runs; the independent instrumented diagnostic
report was repeated byte-identically (SHA-256
`09958c9372b7156751a55aadc1182de91c6dcb56ecbcace82dd8ffa637e60b5f`).

## Real trajectory drift-shape audit

The [development protocol in #239](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8255570233)
reuses the exact fixed room1/room2/room3 camera+IMU windows above to
characterize error **shape**, not to claim new validation or a phone drift
distribution. It leaves all original estimator parameters unchanged.

```sh
python3 -m tools.evaluation.tumvi_drift_shape room1-visual.json \
  mav0/imu0/data.csv mav0/mocap0/data.csv --out /tmp/room1-shape.json
```

The same initial mocap prefix, camera-only metric chain, inertial replay and
three relative ESKF configurations are retained. The scorer acts only after
the full predictions have been made. It reports no full-chain metrics for
an incomplete camera chain, and does not fit alignment or scale.
Position errors are estimated minus reference in the original world frame;
rotation errors are the world-frame SO(3) logarithm of estimated orientation
times reference transpose, projected onto the fixed initialized up direction
for a signed heading-like component (not an Euler yaw determination).
Post-initialization RMS, peak, endpoint and quarter-path components, adjacent
changes, error correlation and peak/end ratio characterize the trajectory.
The linear endpoint interpolation residual uses reference error for a
**diagnostic decomposition only**, never to correct predictions. A small
endpoint is not evidence that the whole path was good. The correlation is
descriptive and not a causal model or calibrated independent measurement.
Full per-timestamp error arrays and source digests accompany results.

The lab stereo rig provides metric constraints a monocular phone lacks,
and the three clips are short and previously used. This cannot determine
actual ARCore error shape or justify an automated same-mark correction.

### Longer windows with missing reference observations

The [locked follow-up](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8256482245)
ran nine 30 s windows and three overlapping 105 s windows on the same
three room recordings. All 12 stereo estimates completed, but the strict
complete-trajectory score refused every window: eight reference gaps
after initialization and four discontinuous initialization prefixes. We
retain those failures; we do not interpolate through missing reference.

[The agreed masked protocol](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8256966010)
then replays the **same frozen estimates** with the unchanged filter and
scores only post-initialization timestamps enclosed by native mocap samples
less than 50 ms apart. RMS over observed timestamps is reported only with
at least 80% coverage and no unobserved span over 3 s. The last observed
endpoint is available only within the final second; the rate per minute
uses its actual time, not the requested window length. An incomplete
camera-only chain remains incomplete. Neither gaps nor estimator states
are corrected by the reference.

```sh
python3 -m tools.evaluation.tumvi_masked_drift frozen-visual.json \
  mav0/imu0/data.csv mav0/mocap0/data.csv --out /tmp/masked.json
```

All 12 masked reports repeated byte-identically at [the locked scorer revision](https://github.com/datapagan1/wifi-heatmap/commit/077d102c624c4960fdc000ecd7f3c4e36bdfe7173726da923b9793d327a6db9c).
Eight windows had a valid initialization; four remained unavailable.
Reference coverage was 75.6–99.2%; the room2 30 s window at 25 s was
below the RMS coverage threshold. The 105 s windows overlap the shorter windows in the same room sequences,
so they are not independent samples.

| 105 s window | Scored / total | Observed RMS (m), ×1 / ×4 / ×16 | Last observed end (m), ×1 / ×4 / ×16 | Signed up error (°), ×1 / ×4 / ×16 |
| --- | ---: | --- | --- | --- |
| Room 1 | 409 / 419 | 0.581 / 0.651 / 0.864 | 1.163 / 1.207 / 1.383 | +7.43 / +7.03 / +6.45 |
| Room 2 | 359 / 419 | 0.279 / 0.352 / 0.416 | 0.375 / 0.300 / 0.365 | +0.19 / −0.78 / −2.78 |
| Room 3 | 359 / 419 | 0.219 / 0.229 / 0.286 | 0.346 / 0.404 / 0.680 | −4.97 / −10.05 / −12.10 |

![Grouped bars comparing the three filter configurations: the 105-second observed endpoint ranges from 0.30 to 1.38 metres across rooms.](tumvi-masked-endpoints.svg)

The longest interval between accepted camera corrections was about 1.50–2.75
s for these long windows. The larger heading error in some long windows
does not justify a universal endpoint correction or a choice of filter
weighting. Neither the short nor long windows constitute independent
phone validation, and we do not infer a linear drift law from the
endpoint. [Every per-window score, observed count, reference gap, camera
update count and output digest](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8257117074)
is retained. A fresh continuous-reference sequence and independent
visual-revisit constraints are the next experimental steps.
