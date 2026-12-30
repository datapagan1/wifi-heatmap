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
