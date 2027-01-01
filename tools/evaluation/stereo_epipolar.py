"""Synthetic rotation-only stereo timing with unknown depths (#331).

For a rectified horizontal baseline, the right vertical coordinate of a
rotated left ray does not depend on depth. Assume calibrated intrinsics and
extrinsics, noiseless left-ray directions, known correspondences, noisy right
pixels, and known simulated noise scales. No translation, rolling shutter,
actual image matching, or phone measurements. Horizontal shift is deliberately
not estimated: vertical epipolar fit alone cannot identify it.
"""

import argparse
import json
from dataclasses import dataclass

from tools.evaluation.stereo_timing import Config


@dataclass(frozen=True)
class Experiment(Config):
    horizontal_shift_px: float = 0.0


def rays_at(rays, gyro, ms):
    import numpy as np
    from scipy.spatial.transform import Rotation

    return Rotation.from_rotvec(-np.asarray(gyro) * ms / 1000).apply(rays)


def vertical(rays, gyro, ms, f):
    rotated = rays_at(rays, gyro, ms)
    return f * rotated[:, 1] / rotated[:, 2]


def observations(seed, config, motion):
    import numpy as np

    rng = np.random.default_rng(seed)
    bias = np.array([0.010, -0.015, 0.005])
    calibrated = (bias + rng.normal(0, config.gyro_noise_rad_s, (200, 3))).mean(axis=0)
    shift = -0.3
    for i in range(config.frames):
        t = i / 30
        omega = {
            "excited": [0.45 * np.sin(2.3 * t), 0.52 * np.sin(3.1 * t + 0.4), 0.18 * np.sin(t)],
            "stationary": [0, 0, 0],
            "yaw_only": [0, 0.52 * np.sin(3.1 * t), 0],
        }[motion]
        gyro = omega + bias + rng.normal(0, config.gyro_noise_rad_s, 3) - calibrated
        rays = np.column_stack(
            (rng.uniform(-0.4, 0.4, (2 * config.points, 2)), np.ones(2 * config.points))
        )
        depth = rng.uniform(1, 3, len(rays))
        shift += rng.normal(0, config.shift_walk_px)
        jitter = rng.normal(0, config.jitter_ms)
        actual = rays_at(rays * depth[:, None], omega, config.offset_ms + jitter)
        actual[:, 0] -= config.baseline_m
        pixels = actual[:, :2] / actual[:, 2, None] * config.focal_px
        pixels += [config.horizontal_shift_px, shift]
        noisy = pixels + rng.normal(0, config.pixel_noise, pixels.shape)
        yield rays, depth, gyro, pixels, noisy, jitter


def experiment(seed, motion="excited", config=Experiment()):
    import numpy as np

    if not 3 <= config.initialization < config.frames or config.points < 3:
        raise ValueError("Need distinct initialization and evaluation frames")
    if min(config.pixel_noise, config.focal_px, config.baseline_m) <= 0 or config.jitter_ms < 0:
        raise ValueError("Positive geometry and detection noise required")
    frames = list(observations(seed, config, motion))
    angular = np.array([frame[2] for frame in frames[: config.initialization]])
    excitation = np.linalg.svd(angular - angular.mean(axis=0), compute_uv=False) / np.sqrt(
        len(angular)
    )
    if excitation[1] <= max(5 * config.gyro_noise_rad_s, 1e-6):
        return {"status": "unobservable", "motion": motion}
    f = config.focal_px
    state = np.zeros(2)
    cov = np.diag([50.0**2, 10.0**2])
    process = np.diag([0, config.shift_walk_px**2])
    residuals = {name: [] for name in ("global", "frame")}
    depth_errors = {name: [] for name in residuals}
    invalid = dict.fromkeys(residuals, 0)
    jitter_errors = []
    jitter_sigmas = []
    n = config.points
    for i, (rays, depth, gyro, clean, noisy, true_jitter) in enumerate(frames):
        # Only vertical fit observations and left rays enter the filter.
        fit = rays[:n]
        nominal = vertical(fit, gyro, 0, f)
        j = (vertical(fit, gyro, 0.01, f) - vertical(fit, gyro, -0.01, f)) / 0.02
        h = np.column_stack((j, np.ones(n), j))
        y = noisy[:n, 1] - nominal
        # A fresh per-frame nuisance offset, marginalized before the next update.
        prior = np.zeros((3, 3))
        prior[:2, :2] = cov + process
        prior[2, 2] = max(config.jitter_ms**2, 1e-18)
        mean = np.r_[state, 0.0]
        posterior = np.linalg.inv(np.linalg.inv(prior) + h.T @ h / config.pixel_noise**2)
        mean += posterior @ h.T @ (y - h @ mean) / config.pixel_noise**2
        state, cov = mean[:2], posterior[:2, :2]
        if i < config.initialization:
            continue
        jitter_errors.append(mean[2] - true_jitter)
        jitter_sigmas.append(np.sqrt(posterior[2, 2]))
        for name, offset in (("global", mean[0]), ("frame", mean[0] + mean[2])):
            # Distinct tracks, not used to fit either state or jitter.
            rotated = rays_at(rays[n:], gyro, offset)
            predicted_y = f * rotated[:, 1] / rotated[:, 2] + mean[1]
            residuals[name].extend(clean[n:, 1] - predicted_y)
            # Horizontal triangulation with assumed zero horizontal shift;
            # unknown horizontal shift can bias depth despite tiny vertical residual.
            disparity = f * rotated[:, 0] / rotated[:, 2] - noisy[n:, 0]
            valid = disparity > 0
            estimated = f * config.baseline_m / disparity[valid] / rotated[valid, 2]
            invalid[name] += int((~valid).sum())
            depth_errors[name].extend(estimated - depth[n:][valid])
    return {
        "status": "estimated",
        "motion": motion,
        "true_horizontal_shift_px": config.horizontal_shift_px,
        "offset_error_ms": float(state[0] - config.offset_ms),
        "jitter_rms_ms": float(np.sqrt(np.mean(np.square(jitter_errors)))),
        "jitter_posterior_sigma_median_ms": float(np.median(jitter_sigmas)),
        "metrics": {
            name: {
                "vertical_rms_px": float(np.sqrt(np.mean(np.square(residuals[name])))),
                "depth_median_absolute_error_m": float(np.median(np.abs(depth_errors[name])))
                if depth_errors[name]
                else None,
                "depth_invalid_count": invalid[name],
            }
            for name in residuals
        },
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=0)
    args = parser.parse_args()
    print(
        json.dumps(
            [
                experiment(args.seed, config=Experiment(jitter_ms=j, horizontal_shift_px=s))
                for j in (0.3, 1.0, 3.0)
                for s in (0.0, 0.5)
            ],
            indent=2,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
