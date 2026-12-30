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
