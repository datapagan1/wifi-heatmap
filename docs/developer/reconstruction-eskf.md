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
OPENBLAS_NUM_THREADS=1 python tools/reconstruction_eskf.py --seed 20261230 --seconds 12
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
