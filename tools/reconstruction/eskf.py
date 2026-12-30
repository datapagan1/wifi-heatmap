"""15-state error-state Kalman reference for calibrated, independent observations.

This operates on time-aligned IMU intervals and independent 6D pose updates.
It deliberately does not consume ARCore poses or Android recording streams.
"""

import argparse
import json
import math
from pathlib import Path

P, V, TH, BA, BG = (slice(i, i + 3) for i in range(0, 15, 3))


def vector(value):
    import numpy as np

    result = np.asarray(value, dtype=float)
    if result.shape != (3,) or not np.isfinite(result).all():
        raise ValueError("Expected finite 3D vector")
    return result.copy()


def covariance(value, size):
    import numpy as np

    p = np.asarray(value, dtype=float)
    if (
        p.shape != (size, size)
        or not np.isfinite(p).all()
        or not np.allclose(p, p.T, rtol=1e-10, atol=1e-12)
    ):
        raise ValueError("Expected symmetric finite covariance")
    p = (p + p.T) / 2
    try:
        np.linalg.cholesky(p)
    except np.linalg.LinAlgError as error:
        raise ValueError("Covariance must be positive definite") from error
    return p


def rotation(value):
    import numpy as np

    r = np.asarray(value, dtype=float)
    if (
        r.shape != (3, 3)
        or not np.isfinite(r).all()
        or not np.allclose(r.T @ r, np.eye(3), atol=1e-7, rtol=0)
        or not math.isclose(np.linalg.det(r), 1.0, abs_tol=1e-7)
    ):
        raise ValueError("Expected proper rotation")
    return r.copy()


def skew(v):
    import numpy as np

    x, y, z = vector(v)
    return np.array([[0, -z, y], [z, 0, -x], [-y, x, 0]])


def exp_so3(delta):
    from scipy.spatial.transform import Rotation

    return Rotation.from_rotvec(delta).as_matrix()


def log_so3(r):
    from scipy.spatial.transform import Rotation

    return Rotation.from_matrix(r).as_rotvec()


def right_jacobian(delta):
    import numpy as np

    theta = np.linalg.norm(delta)
    k = skew(delta)
    if theta < 1e-5:
        return np.eye(3) - 0.5 * k + (1 / 6) * k @ k
    return (
        np.eye(3)
        - (1 - math.cos(theta)) / theta**2 * k
        + (theta - math.sin(theta)) / theta**3 * k @ k
    )


def nominal_step(p, v, r, ba, bg, accel, gyro, gravity, dt):
    omega = gyro - bg
    mid = r @ exp_so3(omega * (dt / 2))
    acceleration = mid @ (accel - ba) + gravity
    return (
        p + v * dt + 0.5 * acceleration * dt**2,
        v + acceleration * dt,
        r @ exp_so3(omega * dt),
        mid,
    )


class ESKF:
    """Nominal p,v,SO(3),ba,bg; local orientation error, additive other errors."""

    def __init__(self, *, p, v, r, ba, bg, cov, gravity, noise_density, max_dt=0.05):
        import numpy as np

        self.p, self.v, self.ba, self.bg = map(vector, (p, v, ba, bg))
        self.r = rotation(r)
        self.cov = covariance(cov, 15)
        self.gravity = vector(gravity)
        noise = np.asarray(noise_density, dtype=float)
        if noise.shape != (4,) or not np.isfinite(noise).all() or np.any(noise < 0):
            raise ValueError("Require four finite nonnegative IMU noise densities")
        if not math.isfinite(max_dt) or max_dt <= 0:
            raise ValueError("Require finite positive maximum continuous interval")
        self.noise = noise
        self.max_dt = max_dt

    def propagate(self, dt, accel, gyro):
        """One calibrated interval; no extrapolation across missing IMU."""
        import numpy as np
        from scipy.linalg import expm

        if not math.isfinite(dt) or not 0 < dt <= self.max_dt:
            raise ValueError("Invalid or discontinuous IMU interval; reinitialize after a gap")
        a, w = vector(accel), vector(gyro)
        p, v, r, mid = nominal_step(
            self.p, self.v, self.r, self.ba, self.bg, a, w, self.gravity, dt
        )
        f = np.zeros((15, 15))
        f[P, V] = np.eye(3)
        f[V, TH] = -mid @ skew(a - self.ba)
        f[V, BA] = -mid
        f[TH, TH] = -skew(w - self.bg)
        f[TH, BG] = -np.eye(3)
        g = np.zeros((15, 12))
        g[V, 0:3] = -mid
        g[TH, 3:6] = -np.eye(3)
        g[BA, 6:9] = np.eye(3)
        g[BG, 9:12] = np.eye(3)
        continuous = g @ np.diag(np.repeat(self.noise**2, 3)) @ g.T
        # Exact discretization for the frozen midpoint linearization.
        van_loan = np.zeros((30, 30))
        van_loan[:15, :15] = f
        van_loan[:15, 15:] = continuous
        van_loan[15:, 15:] = -f.T
        e = expm(van_loan * dt)
        phi = e[:15, :15]
        qd = e[:15, 15:] @ phi.T
        predicted = phi @ self.cov @ phi.T + qd
        self.cov = covariance((predicted + predicted.T) / 2, 15)
        self.p, self.v, self.r = p, v, r
        return phi  # Needed to propagate cross-covariance with a stochastic clone.

    def independent_pose_update(self, p, r, measurement_cov, *, gate=16.812):
        """Update with genuinely independent position and orientation information.

        Measurement covariance coordinates: world-frame position error,
        right/local orientation error around the nominal orientation. For
        small independent residual rotations only; callers must transform
        the orientation measurement covariance into this tangent space.
        """
        import numpy as np

        if not math.isfinite(gate) or gate <= 0:
            raise ValueError("Require finite positive innovation gate")
        measurement_cov = covariance(measurement_cov, 6)
        residual = np.concatenate((vector(p) - self.p, log_so3(self.r.T @ rotation(r))))
        h = np.zeros((6, 15))
        h[:3, P] = np.eye(3)
        h[3:, TH] = np.eye(3)
        s = h @ self.cov @ h.T + measurement_cov
        nis = float(residual @ np.linalg.solve(s, residual))
        if nis > gate:
            return dict(accepted=False, nis=nis)
        k = np.linalg.solve(s, (self.cov @ h.T).T).T
        delta = k @ residual
        # Joseph form, then reset local orientation error after injection.
        i_kh = np.eye(15) - k @ h
        post = i_kh @ self.cov @ i_kh.T + k @ measurement_cov @ k.T
        reset = np.eye(15)
        reset[TH, TH] = right_jacobian(delta[TH])
        post = reset @ post @ reset.T
        self.cov = covariance((post + post.T) / 2, 15)
        self.p += delta[P]
        self.v += delta[V]
        self.r = self.r @ exp_so3(delta[TH])
        self.ba += delta[BA]
        self.bg += delta[BG]
        return dict(accepted=True, nis=nis)

    def state_error(self, p, v, r, ba, bg):
        import numpy as np

        return np.concatenate(
            (p - self.p, v - self.v, log_so3(self.r.T @ r), ba - self.ba, bg - self.bg)
        )


class PositionCV:
    """Independent position-only constant-velocity reference with no IMU."""

    def __init__(self, p, v, cov, accel_density=0.5):
        import numpy as np

        self.state = np.concatenate((vector(p), vector(v)))
        self.cov = covariance(cov, 6)
        if not math.isfinite(accel_density) or accel_density <= 0:
            raise ValueError("Invalid process acceleration density")
        self.accel_density = accel_density

    def propagate(self, dt):
        import numpy as np

        if not math.isfinite(dt) or dt <= 0:
            raise ValueError("Invalid position prediction interval")
        f = np.eye(6)
        f[:3, 3:] = np.eye(3) * dt
        q = np.kron(
            np.array([[dt**3 / 3, dt**2 / 2], [dt**2 / 2, dt]]), np.eye(3) * self.accel_density**2
        )
        self.state = f @ self.state
        p = f @ self.cov @ f.T + q
        self.cov = covariance((p + p.T) / 2, 6)

    def update(self, p, measurement_cov, gate=11.345):
        import numpy as np

        if not math.isfinite(gate) or gate <= 0:
            raise ValueError("Invalid position gate")
        measurement_cov = covariance(measurement_cov, 3)
        h = np.hstack((np.eye(3), np.zeros((3, 3))))
        residual = vector(p) - self.state[:3]
        s = h @ self.cov @ h.T + measurement_cov
        if float(residual @ np.linalg.solve(s, residual)) > gate:
            return False
        k = np.linalg.solve(s, (self.cov @ h.T).T).T
        self.state += k @ residual
        a = np.eye(6) - k @ h
        p = a @ self.cov @ a.T + k @ measurement_cov @ k.T
        self.cov = covariance((p + p.T) / 2, 6)
        return True


def synthetic(seed=20261230, seconds=12):
    """Known metric, calibrated 100 Hz synthetic IMU and independent 10 Hz pose."""
    import numpy as np

    if type(seconds) is not int or seconds < 8:
        raise ValueError("Use an integer duration of at least eight seconds")
    rng = np.random.default_rng(seed)
    dt = 0.01
    gravity = np.array([0.0, 0.0, -9.81])
    noise = np.array([0.025, 0.003, 0.001, 0.0002])  # SI units / sqrt(Hz), bias random walks.
    initial_sigma = np.repeat([0.05, 0.08, 0.04, 0.08, 0.012], 3)
    initial_cov = np.diag(initial_sigma**2)
    truth0 = rng.normal(0, initial_sigma)
    p, v = truth0[P].copy(), truth0[V].copy()
    r = exp_so3(truth0[TH])
    ba, bg = truth0[BA].copy(), truth0[BG].copy()
    kwargs = dict(
        p=np.zeros(3),
        v=np.zeros(3),
        r=np.eye(3),
        ba=np.zeros(3),
        bg=np.zeros(3),
        cov=initial_cov,
        gravity=gravity,
        noise_density=noise,
    )
    filtered = ESKF(**kwargs)
    inertial = ESKF(**kwargs)
    pose_only = PositionCV(np.zeros(3), np.zeros(3), initial_cov[:6, :6])
    measurement_sigma = np.repeat([0.035, 0.015], 3)
    measurement_cov = np.diag(measurement_sigma**2)
    errors = {name: [] for name in ("filtered", "inertial", "position_only")}
    angles = {name: [] for name in ("filtered", "inertial")}
    relative = {name: [] for name in errors}
    poses = {name: [] for name in errors}
    true_positions = []
    nees = []
    nis = []
    rejected = accepted = 0
    raw_inlier_errors = []
    filtered_at_inlier_times = []
    gap_errors = []
    position_gap_errors = []
    position_at_inlier_times = []
    position_outlier_rejected = False
    outlier_rejected = False
    for i in range(1, seconds * 100 + 1):
        time = (i - 0.5) * dt
        omega = np.array(
            [
                0.13 * math.cos(0.7 * time),
                0.09 * math.sin(0.6 * time),
                0.18 + 0.1 * math.sin(0.3 * time),
            ]
        )
        desired = np.array(
            [0.45 * math.cos(0.45 * time), 0.3 * math.sin(0.7 * time), 0.12 * math.sin(0.4 * time)]
        )
        mid = r @ exp_so3(omega * dt / 2)
        specific = mid.T @ (desired - gravity)
        p, v, r, _ = nominal_step(p, v, r, np.zeros(3), np.zeros(3), specific, omega, gravity, dt)
        accel = specific + ba + rng.normal(0, noise[0] / math.sqrt(dt), 3)
        gyro = omega + bg + rng.normal(0, noise[1] / math.sqrt(dt), 3)
        ba += rng.normal(0, noise[2] * math.sqrt(dt), 3)
        bg += rng.normal(0, noise[3] * math.sqrt(dt), 3)
        filtered.propagate(dt, accel, gyro)
        inertial.propagate(dt, accel, gyro)
        pose_only.propagate(dt)
        # 2-second pose observation gap, IMU remains valid; one gross outlier.
        if i % 10 == 0 and not 400 <= i <= 600:
            mp = p + rng.normal(0, measurement_sigma[:3])
            mr = r @ exp_so3(rng.normal(0, measurement_sigma[3:]))
            if i == 300:
                mp += np.array([2.0, -1.0, 1.0])
            update = filtered.independent_pose_update(mp, mr, measurement_cov)
            cv_update = pose_only.update(mp, measurement_cov[:3, :3])
            if update["accepted"]:
                accepted += 1
                nis.append(update["nis"])
            else:
                rejected += 1
            if i == 300:
                outlier_rejected = not update["accepted"]
                position_outlier_rejected = not cv_update
            else:
                raw_inlier_errors.append(float(np.linalg.norm(mp - p)))
                filtered_at_inlier_times.append(float(np.linalg.norm(filtered.p - p)))
                position_at_inlier_times.append(float(np.linalg.norm(pose_only.state[:3] - p)))
        if 400 <= i <= 600:
            gap_errors.append(float(np.linalg.norm(filtered.p - p)))
            position_gap_errors.append(float(np.linalg.norm(pose_only.state[:3] - p)))
        true_positions.append(p.copy())
        for name, est in (("filtered", filtered), ("inertial", inertial)):
            error = est.state_error(p, v, r, ba, bg)
            errors[name].append(float(np.linalg.norm(error[P])))
            angles[name].append(float(np.linalg.norm(error[TH])))
            poses[name].append(est.p.copy())
            if i > 100:
                # Metric 1 s displacement error, no similarity alignment.
                relative[name].append(
                    float(
                        np.linalg.norm(
                            (poses[name][-1] - poses[name][-101]) - (p - true_positions[-101])
                        )
                    )
                )
            if name == "filtered":
                nees.append(float(error @ np.linalg.solve(est.cov, error)))
        errors["position_only"].append(float(np.linalg.norm(pose_only.state[:3] - p)))
        poses["position_only"].append(pose_only.state[:3].copy())
        if i > 100:
            relative["position_only"].append(
                float(
                    np.linalg.norm(
                        (poses["position_only"][-1] - poses["position_only"][-101])
                        - (p - true_positions[-101])
                    )
                )
            )

    def rms(values):
        return float(np.sqrt(np.mean(np.square(values))))

    result = {
        name: dict(
            ate_rmse_m=rms(errors[name]),
            end_error_m=errors[name][-1],
            rotation_rmse_deg=math.degrees(rms(angles[name])) if name in angles else None,
            one_second_displacement_rmse_m=rms(relative[name]),
        )
        for name in errors
    }
    result["filtered"].update(
        accepted_pose_updates=accepted,
        rejected_pose_updates=rejected,
        gross_outlier_rejected=outlier_rejected,
        max_pose_gap_error_m=max(gap_errors),
        same_time_inlier_raw_rmse_m=rms(raw_inlier_errors),
        same_time_inlier_filtered_rmse_m=rms(filtered_at_inlier_times),
        mean_accepted_nis=float(np.mean(nis)) if nis else None,
        mean_nees=float(np.mean(nees)),
        acceleration_bias_error_m_s2=float(np.linalg.norm(filtered.ba - ba)),
        gyro_bias_error_rad_s=float(np.linalg.norm(filtered.bg - bg)),
    )
    result["position_only"].update(
        gross_outlier_rejected=position_outlier_rejected,
        max_pose_gap_error_m=max(position_gap_errors),
        same_time_inlier_filtered_rmse_m=rms(position_at_inlier_times),
    )
    return dict(
        seed=seed,
        seconds=seconds,
        imu_hz=100,
        independent_pose_hz=10,
        pose_gap_s=[4, 6],
        results=result,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=20261230)
    parser.add_argument("--seconds", type=int, default=12)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    payload = json.dumps(synthetic(args.seed, args.seconds), allow_nan=False, indent=2) + "\n"
    if args.output:
        with args.output.open("x", encoding="utf-8") as file:
            file.write(payload)
    print(payload, end="")


if __name__ == "__main__":
    main()
