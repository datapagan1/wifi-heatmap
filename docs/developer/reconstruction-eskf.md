# Controlled visual-inertial ESKF reference

This optional NumPy/SciPy host reference is a calibrated, **independent
measurement** error-state Kalman experiment. It does not consume ARCore
poses or phone recordings, replace live tracking, or establish that a
phone's inertial drift can be corrected by filtering an already fused pose.

The nominal state is position, velocity, body-to-world SO(3) orientation,
accelerometer bias and gyroscope bias. The 15-dimensional error state
uses world translation/velocity errors, right/local orientation error and
additive body-axis bias errors. Acceleration is specific force: the
nominal world acceleration is `R(a_m-b_a)+g`, with explicit gravity.
A calibrated, synchronous IMU sample represents one continuous interval;
midpoint attitude is used for nominal and linearized propagation.
The frozen linearized continuous system is discretized using the Van
Loan matrix exponential for transition and process noise. The four input
noise densities are accelerometer, gyro, accelerometer bias random walk,
gyro bias random walk, respectively, in their corresponding SI density
units; not ARCore confidence.

An **independent** pose observation provides metric world position and a
rotation, with a 6D covariance expressed in world-position and local
orientation error coordinates. Local rotation residual is the SO(3)
log; small residuals only (measurement covariance must be transformed
to the correct tangent coordinates by the caller). The update uses a
6D innovation gate, Joseph-form covariance and the right-Jacobian
orientation-error reset. It estimates bias rather than merely smoothing
the accelerometer. Invalid/discontinuous IMU intervals >50 ms are refused,
not interpolated. The caller must reinitialize or explicitly separate
segments after missing IMU, not bridge them with the same filter. Lack of
independent pose observations is different: valid continuous IMU can
predict but uncertainty grows; a prediction is not a measured pose.

[ARCore](https://developers.google.com/ar/develop/fundamentals) already
fuses visual and inertial measurements; treating its pose and the same
Android IMU as independent is not valid. The
[IMU replay index](capture-imu-replay.md) preserves native time and
discontinuities, but does not yet verify camera association, clock offset,
IMU-camera extrinsics/lever arm, device noise or independent constraints.
Those must be demonstrated first. This first reference uses none of the
owner's data. Do not silently run it on recordings.

## Synthetic development trial

```sh
OPENBLAS_NUM_THREADS=1 python -m tools.reconstruction.eskf --seed 20261230 --seconds 12
```

Known continuous synthetic trajectory, 100 Hz calibrated IMU, gravity
(0,0,-9.81) in this synthetic world (not a phone anchor), independent
10 Hz metric pose with σ3.5 cm position and σ0.015 rad local rotation per
axis, Gaussian IMU errors and bias random walks. Initial truth error is
drawn from the declared covariance; the simulation and estimator use the
same midpoint motion model, deliberately a controlled sanity test. Pose
observations are absent between seconds 4–6 (IMU remains continuous),
and one deliberately gross position outlier is injected at 3 s. No
alignment or fitted scale is used in evaluation. The independent update
gate is 16.812 (99% chi-square threshold for six dimensions under the
model). Inertial-only propagation starts from the same uncertain initial
state and uses the same IMU but no independent pose fixes; it is a
sanity baseline, **not** a competitor to ARCore or calibrated VIO. A
position-only constant-velocity Kalman filter uses the same independent
position observations and 3D innovation gate 11.345, with predeclared
white acceleration process density 0.5 m/s²/√Hz; it receives no IMU and
provides no orientation or bias estimates.

Five fixed development seeds 20261230–20261234, 12 seconds. Median / worst
per-seed outcomes:

| Metric | ESKF | Position-only KF | Inertial only |
| --- | ---: | ---: | ---: |
| Absolute position RMSE | 0.073 / 0.137 m | 0.159 / 0.180 m | 37.85 / 45.57 m |
| 1 s displacement RMSE | 0.089 / 0.160 m | 0.202 / 0.214 m | 8.32 / 10.68 m |
| End position error | 0.016 / 0.048 m | 0.038 / 0.072 m | 85.76 / 108.49 m |
| Rotation RMSE | 0.68 / 0.74° | — | 7.23 / 11.42° |

On non-injected observation times only, median raw pose RMSE 5.88 cm vs
filtered 3.40 cm (same observation used by the filter, not an independent
holdout comparison). During the pose hiatus, median maximum error 25.6 cm,
worst 54.8 cm; position-only KF median 61.8 cm, worst 71.8 cm.
Both filters rejected all five gross outliers; additional legitimate
updates were rejected in two trials (96–98 accepted of 99 attempted).
Mean accepted NIS median 5.88, mean 15D NEES median 13.89; these are
descriptive over dependent timesteps, not statistical acceptance or
device noise calibration. Bias error after 12 s median 0.020 m/s² and
0.0013 rad/s. An endpoint can be good while intermediate position is
wrong. No default, loop or floor-plan accuracy claim.

Tests check stationary/rotating nominal behavior, integrated continuous
acceleration noise, finite-difference right-reset Jacobian, independent
pose update with covariance and gross outlier rejection, a position-only
baseline, and known
synthetic trajectory. Next benchmark on distinct calibrated public IMU/vision
sequences with actual independent constraints and compare ESKF, UKF,
preintegration/factor-graph smoothing and recorded pose baselines. Only
after verified pose geometry should downstream surfaces and Wi-Fi be
reprojected from the same derived trajectory, still candidate-only.

References: [Solà, Quaternion kinematics for the error-state Kalman filter](https://arxiv.org/abs/1711.02508),
[Forster et al., On-manifold preintegration](https://arxiv.org/abs/1512.02363),
[Schubert et al., TUM VI benchmark](https://arxiv.org/abs/1804.06120).

## Position-only endpoint factor (experimental baseline)

The optional `tools.reconstruction.loop_position.smooth_loop` operates on
one continuous metric trajectory and a separately observed end-minus-start
displacement. A person deliberately returning to a physical mark at the same
height (#231) can provide a noisy zero displacement; an apparently closed
estimated path cannot provide such an observation. Neither supplies an
orientation constraint. Callers must establish actual tracking continuity
and a loop observation before invoking this function.

The correction to relative position is modeled as a zero-mean random walk
with independent diagonal increments. If their cumulative variance at
frame i is Q[i], and the independent endpoint measurement has strictly
positive variance R, conditioning the correction on the endpoint innovation
d gives, per axis:

- correction mean = Q[i] × d / (Q[last] + R);
- conditional correction variance = Q[i] × (1 − Q[i] / (Q[last] + R)).

The innovation is the observed displacement minus the recorded displacement.
The first position fixes the gauge; the result never changes orientation
or mutates the recorded positions. Large R makes the endpoint weak, rather
than forcing a snap to the start. This is equivalent to a linear Gaussian
factor graph with one endpoint factor under the stated assumptions; it is
not a calibrated covariance for ARCore or an SE(3) loop-closure detector.

The tests compare each mean and marginal variance against a separately
constructed dense information matrix, a soft noisy return against known
linear drift, and a false return on an open route (which demonstrably makes
the correct trajectory worse). Run:

```sh
python3 -W error -m unittest tools.reconstruction.test_loop_position
```

No new home was used or scored. A future benchmark must lock fresh truly
closed trajectories, include nonuniform drift, rotation drift, missed
endpoints, intermediate and endpoint pose error, and Wi-Fi projection plus
wall/door/path metrics. An improved endpoint alone is not evidence of
better mapping. Keep this translation-only baseline independent of
future ESKF/relative-pose and full pose-graph smoothers (#239).

## Independent relative-heading endpoint factor (experimental baseline)

The separate `tools.reconstruction.loop_yaw.smooth_loop_yaw` accepts
estimated positions and yaw, independent observed end-minus-start yaw, and
positive angular increment/measurement variances in radians squared.
It is a scalar small-error angular random-walk correction, not an ESKF
integrated into the phone. The shortest wrapped endpoint innovation assumes
the correct angular branch; exactly ambiguous half-turn innovations are
rejected. Same position is **not** evidence of same heading. No yaw measurement
is synthesized from a loop claim, and the original start gauge stays fixed.

With cumulative angular variance `Q_i`, total `Q_N`, and independent
measurement variance `R`, the yaw correction is
`Q_i / (Q_N + R)` times the wrapped innovation. The conditional yaw correction
variance is `Q_i * (1 - Q_i / (Q_N + R))`.
Each **estimated** position increment is rotated in the horizontal X/Z plane
by the midpoint of the two neighboring yaw corrections and accumulated from
the original start. This is equivalent to reprojecting estimated local
increments with corrected heading in the declared Y-up, positive
forward-to-right yaw convention. It does not derive a metric trajectory
from truth or from heading alone. Roll/pitch are not estimated; the vertical
and step-length components are preserved through this rotation. A separate
position factor can be applied afterward, but its variances do not become
joint pose covariance.

The model does not resolve nonmonotonic heading drift with zero endpoint
error, bad observations, unmeasured yaw ambiguity, or correlation between
translation and orientation. It lacks real observation gating and has not
been evaluated on a locked home split or phone; no app setting changes.
Toy tests check the independent dense information solution, branch crossing,
midpoint integration and harm from an erroneous yaw observation.

```sh
python3 -W error -m unittest tools.reconstruction.test_loop_yaw
```
