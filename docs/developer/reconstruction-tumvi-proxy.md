# TUM-VI calibrated real IMU with controlled pose proxies

This is a complementary **real IMU** sanity test of the host ESKF, not
real visual odometry. Independent pose observations are simulated by
adding noise to a sparse set of motion-capture poses; the estimator is
evaluated at other IMU timestamps. Both originate in the same mocap
sequence, so this is not independent held-out visual ground truth.
No similarity alignment, scale adjustment, phone data or ARCore
observations are used.

Use the official [TUM VI dataset](https://cvg.cit.tum.de/data/datasets/visual-inertial-dataset),
Schubert et al., IROS 2018, [paper](https://arxiv.org/abs/1804.06120).
The authors license data under CC BY 4.0, provide full mocap reference
for room sequences, and document calibrated time alignment, sensor axes,
and ground truth in the IMU frame. Use the calibrated
`dataset-room1_512_16.tar` from the official Euroc/DSO 512×512 archive
directory, verifying its published checksum if downloaded in full.
Extract only the regular CSV members (do not unpack symlinks or
unnecessary images):

- `dataset-room1_512_16/mav0/imu0/data.csv`
- `dataset-room1_512_16/mav0/mocap0/data.csv`

The actual local QA retrieved both complete native CSV members over HTTPS
from a partially downloaded official tar (whole 1.7 GB archive timed out;
not a verified archive-level checksum). File SHA-256:
`8cd471ca2c1425260534228fbe0f3e27bd6711199dfce7c971447cdf184569e2` (IMU),
`24c577e2dcddcd54a4b5d9d988277d00b3b1b64785033bce93775da75eb95fa5`
(mocap). In a separately retrieved HTTP range from the archive end,
all 28,122 native IMU rows are present identically in the DSO `imu.txt`,
but DSO contains **2,821 additional rows**. The mocap payloads match
exactly. Use native MAV0 CSV, not DSO's expanded stream as if it were
additional native sensor evidence. No data are redistributed.

```sh
OPENBLAS_NUM_THREADS=1 python -m tools.reconstruction.tumvi \
  /path/to/imu0/data.csv /path/to/mocap0/data.csv
```

This fixed diagnostic takes the first common 5 s as a preceding
initialization prefix (roughly 0.1–5.003 s after overlap begins). Estimate
gravity direction from observed prefix IMU and mocap, using only
prefix velocity differences; normalize to 9.81 m/s². Initialize metric
pose from the prefix end with controlled noise; velocity is a preceding
0.1 s finite difference. This prefix observes reference poses and may
absorb residual acceleration bias; it is not blind real-device
calibration. Apply the original timestamped 200 Hz IMU over the following
12 s using adjacent sample averages. Author-provided inflated Kalibr
noise intensities are used as published, not tuned to error.
Native timestamps are parsed as exact 64-bit integers before conversion
to relative seconds. Interpolation requires contiguous bracketing
mocap, no extrapolation or discontinuity bridging.

Sparse mock pose updates at nominal 10 Hz consist of mocap position with
3.5 cm per-axis Gaussian noise and local orientation with 0.015 rad
noise, fixed RNG seed 20261230. Suppress updates during seconds 4–6,
inject a gross position outlier at 3 s. Evaluate at all non-proxy IMU
timestamps after initialization; no score at update times including
rejected updates. Compare the same ESKF/position-only/inertial baselines
from the synthetic reference. The recorded IMU and time alignment are
real, but proxy constraints are artificial; this does not demonstrate
camera feature extraction, ARCore independence, or robust real VIO.

## Actual development result

Room1, 28,122 native IMU and 16,541 mocap samples total. IMU increments
in selected window 4.998–5.035 ms; 2,294 IMU timestamps scored, 98 pose
proxies attempted. ESKF accepted 97, position-only 96; both rejected the
injected outlier. Prefix gravity estimate normalized to approximately
(-0.03265, 0.00558, -9.80994) m/s².

| Metric | ESKF | Position-only KF | Inertial only |
| --- | ---: | ---: | ---: |
| Absolute position RMSE (non-proxy times) | 0.0670 m | 0.2848 m | 6.0173 m |
| End position error | 0.0282 m | 0.1028 m | 13.5029 m |
| Max error during proxy outage | 0.2698 m | 1.2286 m | 3.3647 m |
| Orientation RMSE (non-proxy times) | 0.446° | — | 1.200° |

These are single-development-window diagnostics with a mocap-based
initialization prefix and artificial pose updates. Do not rank methods
or choose phone defaults on them. Next need actual independent visual
or depth constraints, multiple room sequences and frozen evaluation,
with no raw owner data, before considering on-device integration.
