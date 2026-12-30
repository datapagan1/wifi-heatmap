"""Calibrated public TUM-VI IMU with noisy mocap-derived pose proxies.

This is not a visual odometry benchmark: it tests real IMU timing and
mechanization against controlled synthetic external observations.
"""

import argparse
import csv
import hashlib
import json
from pathlib import Path

from tools.reconstruction.eskf import ESKF, PositionCV, exp_so3, log_so3


IMU_HEADER = (
    "#timestamp [ns]",
    "w_RS_S_x [rad s^-1]",
    "w_RS_S_y [rad s^-1]",
    "w_RS_S_z [rad s^-1]",
    "a_RS_S_x [m s^-2]",
    "a_RS_S_y [m s^-2]",
    "a_RS_S_z [m s^-2]",
)
POSE_HEADER = (
    "#timestamp [ns]",
    "p_RS_R_x [m]",
    "p_RS_R_y [m]",
    "p_RS_R_z [m]",
    "q_RS_w []",
    "q_RS_x []",
    "q_RS_y []",
    "q_RS_z []",
)


def read_csv(path, header):
    import numpy as np

    times, values = [], []
    with Path(path).open(newline="", encoding="utf-8") as stream:
        reader = csv.reader(stream)
        if tuple(s.strip() for s in next(reader, [])) != header:
            raise ValueError("Expected calibrated native TUM-VI CSV header")
        for r in reader:
            if len(r) != len(header) or not r[0].isascii() or not r[0].isdigit():
                raise ValueError("Malformed native sample")
            t = int(r[0])
            if not 0 < t <= 2**63 - 1 or times and t <= times[-1]:
                raise ValueError("Nonmonotonic native timestamp")
            times.append(t)
            values.append([float(x) for x in r[1:]])
    samples = np.asarray(values, dtype=float)
    if len(times) < 2 or not np.isfinite(samples).all():
        raise ValueError("Missing or nonfinite samples")
    return np.array(times, dtype=np.int64), samples


def identity(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def evaluate(imu_file, pose_file, seed=20261230):
    import numpy as np
    from scipy.spatial.transform import Rotation, Slerp

    files = (Path(imu_file), Path(pose_file))
    hashes = [identity(p) for p in files]
    it, imu = read_csv(files[0], IMU_HEADER)
    gt, pose = read_csv(files[1], POSE_HEADER)
    if np.max(np.abs(np.linalg.norm(pose[:, 3:], axis=1) - 1)) > 0.01:
        raise ValueError("Invalid mocap quaternion")
    origin = max(it[0], gt[0])
    ti = (it - origin) / 1e9
    tg = (gt - origin) / 1e9
    # Subtract exact integer timestamps before converting to seconds.
    rot = Rotation.from_quat(pose[:, [4, 5, 6, 3]])
    slerp = Slerp(tg, rot)

    def pos(t):
        return np.array([np.interp(t, tg, pose[:, j]) for j in range(3)]).T

    def vel(a, b):
        return (pos(b) - pos(a)) / (b - a)

    start = int(np.searchsorted(ti, 5.0))
    if start == len(ti):
        raise ValueError("No complete initialization prefix")
    t0 = ti[start]
    if min(ti[-1], tg[-1]) < t0 + 12:
        raise ValueError("No complete evaluation interval")
    end = int(np.searchsorted(ti, t0 + 12.0, side="right"))
    prefix = np.arange(np.searchsorted(ti, 0.1), start + 1)
    ts = ti[prefix]
    lo = int(np.searchsorted(tg, 0.1, side="right")) - 1
    hi = int(np.searchsorted(tg, ti[end - 1], side="left"))
    if lo < 0 or hi >= len(tg):
        raise ValueError("No complete mocap interpolation brackets")
    for times in (ts, ti[start:end], tg[lo : hi + 1]):
        if len(times) < 3 or max(np.diff(times)) >= 0.05:
            raise ValueError("Discontinuous IMU or mocap interval")
    # Require interpolation endpoints for the complete fixed interval.
    # Initial velocity estimates use only the preceding calibration prefix.
    world_accel = slerp(ts).apply(imu[prefix, 3:])
    mean_accel = np.trapezoid(world_accel, ts, axis=0) / (ts[-1] - ts[0])
    v_start = vel(ts[0], ts[0] + 0.1)
    v_end = vel(t0 - 0.1, t0)
    gravity_raw = (v_end - v_start) / (ts[-1] - ts[0]) - mean_accel
    if not 8.8 < np.linalg.norm(gravity_raw) < 10.8:
        raise ValueError("Prefix gravity estimate inconsistent; do not silently recalibrate")
    gravity = 9.81 * gravity_raw / np.linalg.norm(gravity_raw)
    rng = np.random.default_rng(seed)
    sigma = np.repeat([0.035, 0.10, 0.015, 0.1, 0.01], 3)
    cov = np.diag(sigma**2)
    p0 = pos(t0) + rng.normal(0, sigma[:3])
    r0 = slerp(t0).as_matrix() @ exp_so3(rng.normal(0, sigma[6:9]))
    kwargs = dict(
        p=p0,
        v=v_end,
        r=r0,
        ba=np.zeros(3),
        bg=np.zeros(3),
        cov=cov,
        gravity=gravity,
        noise_density=[0.0028, 0.00016, 0.00086, 0.000022],
    )
    filt = ESKF(**kwargs)
    inertial = ESKF(**kwargs)
    cv = PositionCV(p0, v_end, cov[:6, :6])
    sigm = np.repeat([0.035, 0.015], 3)
    mcov = np.diag(sigm**2)
    idxs = np.arange(start, end)
    t = ti[idxs] - t0
    truth = pos(ti[idxs])
    rtruth = slerp(ti[idxs]).as_matrix()
    est = {name: [] for name in ("eskf", "position_only", "inertial")}
    angles = {name: [] for name in ("eskf", "inertial")}
    update_indices = set()
    gap_indices = []
    next_tick = 1
    accepted = rejected = cv_accepted = cv_rejected = 0
    gross = cv_gross = False
    for j, i in enumerate(idxs):
        if j:
            dt = ti[i] - ti[i - 1]
            sample = (imu[i] + imu[i - 1]) * 0.5
            for model in (filt, inertial):
                model.propagate(dt, sample[3:], sample[:3])
            cv.propagate(dt)
            if t[j] >= next_tick * 0.1:
                tick = next_tick
                next_tick += 1
                if not 40 <= tick <= 60:
                    update_indices.add(j)
                    mp = truth[j] + rng.normal(0, sigm[:3])
                    mr = rtruth[j] @ exp_so3(rng.normal(0, sigm[3:]))
                    if tick == 30:
                        mp += np.array([2.0, -1.0, 1.0])
                    update = filt.independent_pose_update(mp, mr, mcov)
                    c = cv.update(mp, mcov[:3, :3])
                    accepted += update["accepted"]
                    rejected += not update["accepted"]
                    cv_accepted += c
                    cv_rejected += not c
                    if tick == 30:
                        gross = not update["accepted"]
                        cv_gross = not c
            if 4 <= t[j] <= 6:
                gap_indices.append(j)
        for name, model in (("eskf", filt), ("inertial", inertial)):
            est[name].append(model.p.copy())
            angles[name].append(np.linalg.norm(log_so3(model.r.T @ rtruth[j])))
        est["position_only"].append(cv.state[:3].copy())
    # No scoring at proxy timestamps or initialization. Neighboring
    # evaluation poses still come from the same mocap source, not a holdout.
    valid = np.array([j != 0 and j not in update_indices for j in range(len(t))])
    result = {}
    for name, points in est.items():
        error = np.linalg.norm(np.array(points) - truth, axis=1)
        result[name] = dict(
            ate_rmse_m=float(np.sqrt(np.mean(error[valid] ** 2))),
            end_error_m=float(error[-1]) if valid[-1] else None,
            max_pose_gap_error_m=float(max(error[gap_indices])),
        )
        if name in angles:
            result[name]["angle_rmse_deg"] = float(
                np.degrees(np.sqrt(np.mean(np.array(angles[name])[valid] ** 2)))
            )
    if [identity(p) for p in files] != hashes:
        raise ValueError("Input source changed during evaluation")
    return dict(
        seed=seed,
        source_sha256=dict(imu=hashes[0], mocap=hashes[1]),
        imu_samples=len(it),
        mocap_samples=len(gt),
        calibration_start_s=float(ts[0]),
        evaluation_start_s=float(t0),
        evaluation_duration_s=float(t[-1]),
        min_imu_dt_s=float(np.min(np.diff(t))),
        max_imu_dt_s=float(np.max(np.diff(t))),
        prefix_gravity_raw_m_s2=gravity_raw.tolist(),
        gravity_m_s2=gravity.tolist(),
        evaluated_pose_samples=int(valid.sum()),
        proxy_updates=len(update_indices),
        eskf_accepted=accepted,
        eskf_rejected=rejected,
        cv_accepted=cv_accepted,
        cv_rejected=cv_rejected,
        gross_outlier_rejected=gross,
        cv_gross_outlier_rejected=cv_gross,
        results=result,
        protocol="real IMU with synthetic mocap-derived pose proxies; no trajectory alignment",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("imu", type=Path)
    parser.add_argument("mocap", type=Path)
    parser.add_argument("--seed", type=int, default=20261230)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    payload = (
        json.dumps(evaluate(args.imu, args.mocap, args.seed), allow_nan=False, indent=2) + "\n"
    )
    if args.output:
        with args.output.open("x", encoding="utf-8") as stream:
            stream.write(payload)
    print(payload, end="")


if __name__ == "__main__":
    main()
