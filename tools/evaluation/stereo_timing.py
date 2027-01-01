"""Synthetic rotation-only two-camera timing/shift calibration (#331).

Known metric target points in the left camera at each nominal exposure, known
rigid baseline and intrinsics, and local gyro measurements. No image matching,
rolling-shutter correction, translation, or estimation of the global trajectory.
The experiment deliberately distinguishes jitter shared by a frame from
independent feature noise. The filter is given the true synthetic noise
scales; real measurements require checking/estimating them from innovations.
It is not a real-phone calibration or depth claim.
"""

import argparse
import json
from dataclasses import dataclass


@dataclass(frozen=True)
class Config:
    frames: int = 180
    points: int = 40
    initialization: int = 60
    focal_px: float = 900.0
    baseline_m: float = 0.015
    offset_ms: float = 8.0
    jitter_ms: float = 0.3
    pixel_noise: float = 0.25
    gyro_noise_rad_s: float = 0.002
    shift_walk_px: float = 0.015


def project(points, omega, offset_ms, focal_px, baseline_m):
    """Right-camera projection after body rotation about the left camera centre."""
    import numpy as np
    from scipy.spatial.transform import Rotation

    points = Rotation.from_rotvec(-np.asarray(omega) * offset_ms / 1000).apply(points)
    points = points - np.array([baseline_m, 0, 0])
    if np.any(points[:, 2] <= 0):
        raise ValueError("Target behind camera")
    return focal_px * points[:, :2] / points[:, 2, None]


def linearization(points, omega, config):
    import numpy as np

    def at(offset):
        return project(points, omega, offset, config.focal_px, config.baseline_m)

    nominal = at(0)
    # Offset parameter in milliseconds; principal point shift in pixels.
    derivative = ((at(0.01) - at(-0.01)) / 0.02).reshape(-1)
    shift = np.tile(np.eye(2), (len(points), 1))
    return nominal, np.column_stack((derivative, shift))


def whiten(design, residual, pixel_noise, jitter_ms):
    """R = sigma_pixel² I + sigma_jitter² j j^T; don't count jitter N times."""
    import numpy as np

    j = design[:, 0]
    length = np.linalg.norm(j)
    h, y = design / pixel_noise, residual / pixel_noise
    if length == 0:
        return h, y
    u = j / length
    scale = pixel_noise / np.hypot(pixel_noise, jitter_ms * length) - 1
    return h + scale * np.outer(u, u @ h), y + scale * u * (u @ y)


def simulate(seed, motion, config=Config()):
    """Synthetic matching with separate fit and evaluation points in each frame."""
    import numpy as np

    if motion not in ("excited", "stationary", "narrow_constant"):
        raise ValueError("Unknown motion")
    rng = np.random.default_rng(seed)
    bias = np.array([0.010, -0.015, 0.005])  # rad/s, stationary calibration below
    measured_bias = (bias + rng.normal(0, config.gyro_noise_rad_s, (200, 3))).mean(axis=0)
    shift = np.array([0.5, -0.3])
    for i in range(config.frames):
        t = i / 30
        if motion == "excited":
            omega = np.array(
                [0.45 * np.sin(2.3 * t), 0.52 * np.sin(3.1 * t + 0.4), 0.18 * np.sin(t)]
            )
        elif motion == "stationary":
            omega = np.zeros(3)
        else:
            omega = np.array([0, 0.52, 0])
        gyro = omega + bias + rng.normal(0, config.gyro_noise_rad_s, 3) - measured_bias
        # Narrow constant deliberately removes almost all spatial excitation.
        span = 0.001 if motion == "narrow_constant" else 0.4
        depth = rng.uniform(1, 3, 2 * config.points)
        xy = rng.uniform(-span, span, (2 * config.points, 2)) * depth[:, None]
        points = np.column_stack((xy, depth))
        shift += rng.normal(0, config.shift_walk_px, 2)
        jitter = rng.normal(0, config.jitter_ms)
        actual = (
            project(points, omega, config.offset_ms + jitter, config.focal_px, config.baseline_m)
            + shift
        )
        nominal, design = linearization(points, gyro, config)
        fit_n = 2 * config.points
        residual = (actual - nominal).reshape(-1)
        noisy = residual[:fit_n] + rng.normal(0, config.pixel_noise, fit_n)
        h, y = whiten(design[:fit_n], noisy, config.pixel_noise, config.jitter_ms)
        # Evaluation tracks are not used in the filter update. Evaluate against
        # actual displaced projection without independent feature detection noise.
        yield h, y, design[fit_n:], residual[fit_n:], np.r_[config.offset_ms, shift], gyro


def initialize(frames, gyro_noise_rad_s):
    """Conditioning is in physically interpretable ms/px coordinates."""
    import numpy as np

    h = np.concatenate([f[0] for f in frames])
    y = np.concatenate([f[1] for f in frames])
    singular = np.linalg.svd(h, compute_uv=False)
    angular = np.asarray([f[-1] for f in frames])
    excitation = np.linalg.svd(angular - angular.mean(axis=0), compute_uv=False) / np.sqrt(
        len(angular)
    )
    # Noisy stationary gyro readings can falsely make the timing column
    # full rank. Require actual variation about two axes above the nominal
    # gyro noise floor, independent of how many features were tracked.
    if excitation[1] <= max(5 * gyro_noise_rad_s, 1e-6):
        return None, None, singular
    if singular[-1] <= 0 or singular[0] / singular[-1] > 1000:
        return None, None, singular
    cov = np.linalg.inv(h.T @ h)
    if np.sqrt(cov[0, 0]) > 2.0:  # illustrative pilot refusal, not a phone threshold
        return None, None, singular
    return np.linalg.lstsq(h, y, rcond=None)[0], cov, singular


def study(seed, motion, config=Config()):
    import numpy as np

    if not 3 <= config.initialization < config.frames or config.points < 3:
        raise ValueError("Need distinct initialization and evaluation frames")
    if min(config.pixel_noise, config.focal_px, config.baseline_m) <= 0:
        raise ValueError("Positive geometry and detection noise required")
    frames = list(simulate(seed, motion, config))
    fixed, _, singular = initialize(frames[: config.initialization], config.gyro_noise_rad_s)
    result = dict(seed=seed, motion=motion, singular_values=singular.tolist())
    if fixed is None:
        return result | dict(status="unobservable")
    # The static batch ignores shift drift during initialization, so its
    # covariance is not a valid filter prior. Process the entire series once
    # from a wide prior rather than inheriting that overconfident covariance.
    state, covariance = np.zeros(3), np.diag([50.0**2, 10.0**2, 10.0**2])
    # Offset fixed; shift is allowed to drift. Model covariance not a guarantee.
    process = np.diag([0, config.shift_walk_px**2, config.shift_walk_px**2])
    series = {key: [] for key in ("uncorrected", "batch", "kalman")}
    errors, uncertainties = [], []
    for i, (h, y, eval_h, eval_y, truth, _) in enumerate(frames):
        prior = covariance + process
        # Information-form small Kalman update with whitened measurements.
        covariance = np.linalg.inv(np.linalg.inv(prior) + h.T @ h)
        state += covariance @ h.T @ (y - h @ state)
        if i < config.initialization:
            continue
        for key, x in (("uncorrected", np.zeros(3)), ("batch", fixed), ("kalman", state)):
            series[key].extend((eval_y - eval_h @ x).reshape(-1, 2))
        errors.append(state - truth)
        uncertainties.append(np.sqrt(np.diag(covariance)))
    errors, uncertainties = np.asarray(errors), np.asarray(uncertainties)
    metrics = {}
    for key, values in series.items():
        values = np.asarray(values)
        metrics[key] = dict(
            rms_px=float(np.sqrt(np.mean(values**2))),
            bias_px=np.mean(values, axis=0).tolist(),
            p95_norm_px=float(np.percentile(np.linalg.norm(values, axis=1), 95)),
        )
    return result | dict(
        status="estimated",
        evaluation_frames=config.frames - config.initialization,
        initial_state_ms_px=fixed.tolist(),
        final_state_ms_px=state.tolist(),
        state_rms_error_ms_px=np.sqrt(np.mean(errors**2, axis=0)).tolist(),
        final_sigma_ms_px=uncertainties[-1].tolist(),
        final_standardized_error=(errors[-1] / uncertainties[-1]).tolist(),
        metrics=metrics,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=0)
    args = parser.parse_args()
    print(
        json.dumps(
            [study(args.seed, motion) for motion in ("excited", "stationary", "narrow_constant")],
            indent=2,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
