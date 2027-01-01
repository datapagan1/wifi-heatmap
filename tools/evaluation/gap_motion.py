"""Development-only inertial consistency veto across a visual tracking break (#239).

The existing stochastic-clone ESKF propagates contiguous calibrated simulated
IMU. A candidate is tested against its relative prediction and covariance,
without ever updating the filter or asserting identity. Independent candidate
covariance and known noise/prior scales are assumptions, not phone calibration.
Missing IMU is unavailable evidence, never interpolated. The synthetic start
orientation is gravity-aligned, so roll/pitch uncertainty produces gravity
leakage while heading uncertainty does not directly tilt gravity.
"""

import argparse
import json
from dataclasses import dataclass

from tools.reconstruction.eskf import ESKF, covariance, exp_so3, log_so3, nominal_step, vector
from tools.reconstruction.relative_eskf import RelativeESKF, relative_prediction
from tools.reconstruction.stereo_vo import rigid

GATE = 16.812  # illustrative 99% chi-square(6), not a device threshold


@dataclass(frozen=True)
class Config:
    duration_s: float = 3.0
    dt: float = 0.02
    velocity_sigma_m_s: float = 0.2
    tilt_sigma_deg: float = 2.0
    heading_sigma_deg: float = 2.0
    accel_bias_sigma: float = 0.05
    gyro_bias_sigma: float = 0.003
    accel_density: float = 0.02
    gyro_density: float = 0.002
    prior_multiplier: float = 1.0  # actual initial errors only
    noise_multiplier: float = 1.0  # actual simulated noise only; fit assumptions unchanged


def gap_filter(model, samples, duration_s):
    """Synthetic duration-only helper; use timed_gap_filter for timestamped evidence."""
    import math

    samples = list(samples)
    if (
        not math.isfinite(duration_s)
        or duration_s <= 0
        or not samples
        or any(not math.isfinite(dt) or not 0 < dt <= model.max_dt for dt, _, _ in samples)
        or not math.isclose(sum(dt for dt, _, _ in samples), duration_s, rel_tol=0, abs_tol=1e-8)
    ):
        return None
    clone = RelativeESKF(model)
    for dt, accel, gyro in samples:
        clone.propagate(dt, accel, gyro)
    return clone


def timed_gap_filter(model, intervals, start_ns, end_ns, *, clock_verified):
    """Require exact, ordered coverage in a shared calibrated time base.

    Each interval is (start_ns, end_ns, calibrated_accel, calibrated_gyro).
    The caller must independently verify clock alignment and sample meaning.
    A clock declaration is not a clock calibration. No filling or reordering.
    """
    if (
        clock_verified is not True
        or type(start_ns) is not int
        or type(end_ns) is not int
        or not 0 <= start_ns < end_ns
    ):
        return None
    samples = []
    cursor = start_ns
    for first, last, accel, gyro in intervals:
        if (
            type(first) is not int
            or type(last) is not int
            or first != cursor
            or not first < last <= end_ns
            or (last - first) / 1e9 > model.max_dt
        ):
            return None
        try:
            a, w = vector(accel), vector(gyro)
        except (ValueError, TypeError):
            return None
        samples.append(((last - first) / 1e9, a, w))
        cursor = last
    if cursor != end_ns:
        return None
    return gap_filter(model, samples, (end_ns - start_ns) / 1e9)


def initial_sigmas(config):
    """Synthetic gravity-aligned start: x/y tilt, z heading, radians."""
    import numpy as np

    return np.array(
        [0.2] * 3
        + [config.velocity_sigma_m_s] * 3
        + [np.deg2rad(config.tilt_sigma_deg)] * 2
        + [np.deg2rad(config.heading_sigma_deg)]
        + [config.accel_bias_sigma] * 3
        + [config.gyro_bias_sigma] * 3
    )


def candidate_consistency(clone, edge, measurement_cov, gate=GATE):
    """Read-only relative innovation; 'consistent' is NOT accepted identity."""
    import math

    import numpy as np

    if not math.isfinite(gate) or gate <= 0:
        raise ValueError("Invalid innovation gate")
    if clone is None:
        return {"status": "imu_unavailable", "nis": None, "applied": False}
    edge = rigid(edge)
    measurement_cov = covariance(measurement_cov, 6)
    m = clone.model
    t, r, h = relative_prediction(m.p, m.r, clone.previous_p, clone.previous_r)
    residual = np.r_[edge[:3, 3] - t, log_so3(r.T @ edge[:3, :3])]
    joint = np.block([[m.cov, clone.cross], [clone.cross.T, clone.clone_cov]])
    s = h @ joint @ h.T + measurement_cov
    s = covariance((s + s.T) / 2, 6)
    nis = float(residual @ np.linalg.solve(s, residual))
    return dict(
        status="imu_veto" if nis > gate else "imu_consistent_only",
        nis=nis,
        position_sigma_m=np.sqrt(np.diag(s)[:3]).tolist(),
        rotation_sigma_deg=np.rad2deg(np.sqrt(np.diag(s)[3:])).tolist(),
        applied=False,
    )


def simulate(seed, config=Config()):
    """Synthetic sensor noise and uncertain start, with reference scored after prediction."""
    import numpy as np

    rng = np.random.default_rng(seed)
    n = round(config.duration_s / config.dt)
    if n < 1 or not np.isclose(n * config.dt, config.duration_s):
        raise ValueError("Use exact interval count")
    gravity = np.array([0, 0, -9.81])
    v = np.array([0.7, 0, 0])
    sigmas = initial_sigmas(config)
    model = ESKF(
        p=np.zeros(3),
        v=v,
        r=np.eye(3),
        ba=np.zeros(3),
        bg=np.zeros(3),
        cov=np.diag(sigmas**2),
        gravity=gravity,
        noise_density=[config.accel_density, config.gyro_density, 0, 0],
    )
    initial_error = rng.normal(0, sigmas * config.prior_multiplier)
    p, true_v, r, ba, bg = np.split(initial_error, 5)
    true_v = v + true_v
    r = exp_so3(r)
    first_p, first_r = p.copy(), r.copy()
    samples = []
    for i in range(n):
        t = i * config.dt
        world_accel = np.array([0.2 * np.sin(t), 0.1 * np.cos(2 * t), 0])
        gyro = np.array([0.03 * np.cos(t), 0.05 * np.sin(t), 0.15])
        mid = r @ exp_so3(gyro * config.dt / 2)
        accel = mid.T @ (world_accel - gravity)
        p, true_v, r, _ = nominal_step(
            p, true_v, r, np.zeros(3), np.zeros(3), accel, gyro, gravity, config.dt
        )
        samples.append(
            (
                config.dt,
                accel
                + ba
                + rng.normal(
                    0, config.accel_density * config.noise_multiplier / np.sqrt(config.dt), 3
                ),
                gyro
                + bg
                + rng.normal(
                    0, config.gyro_density * config.noise_multiplier / np.sqrt(config.dt), 3
                ),
            )
        )
    clone = gap_filter(model, samples, config.duration_s)
    # Synthetic candidate independent of IMU, using reference only to generate
    # a noisy "correct" relative edge and two coherent incorrect alternatives.
    sig = np.repeat([0.05, np.deg2rad(2)], 3)
    noisy = rng.normal(0, sig)
    edge = np.eye(4)
    edge[:3, 3] = r.T @ (first_p - p) + noisy[:3]
    edge[:3, :3] = r.T @ first_r @ exp_so3(noisy[3:])
    twin, turn = edge.copy(), edge.copy()
    twin[0, 3] += 4.1
    turn[:3, :3] = turn[:3, :3] @ exp_so3([0, 0, np.deg2rad(30)])
    cov = np.diag(sig**2)
    return {
        "seed": seed,
        "duration_s": config.duration_s,
        "correct": candidate_consistency(clone, edge, cov),
        "twin": candidate_consistency(clone, twin, cov),
        "wrong_heading": candidate_consistency(clone, turn, cov),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=0)
    args = parser.parse_args()
    print(
        json.dumps(
            [simulate(args.seed, Config(duration_s=t)) for t in (0.5, 1, 3, 8)],
            indent=2,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
