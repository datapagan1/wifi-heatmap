"""Fixed TUM-VI camera-edge + native IMU replay, with separate mocap scores.

The filter gets only camera relative transforms and native IMU after the common
mocap initialization prefix. Camera covariance is illustrative; the edges share
images and are correlated, so sensitivity runs do not establish calibration.
"""

import argparse
import json
from pathlib import Path

from tools.reconstruction.eskf import ESKF, TH, P, log_so3
from tools.reconstruction.relative_eskf import RelativeESKF, camera_edge_to_imu
from tools.reconstruction.stereo_vo import rigid
from tools.reconstruction.tumvi import IMU_HEADER, POSE_HEADER, identity, read_csv

INFLATIONS = (1, 4, 16)
PREFIX_NS = 4_800_000_000
MAX_GAP_NS = 50_000_000


def verify_intervals(times, start, end):
    import numpy as np

    if start > end:
        raise ValueError("Reversed sensor interval")
    lo = int(np.searchsorted(times, start, side="right")) - 1
    hi = int(np.searchsorted(times, end, side="left"))
    if lo < 0 or hi >= len(times) or np.any(np.diff(times[lo : hi + 1]) >= MAX_GAP_NS):
        raise ValueError("Incomplete or discontinuous sensor interval")


def interval_samples(times, values, start, end):
    """Split at native IMU times and linearly interpolate the interval midpoint."""
    import numpy as np

    verify_intervals(times, start, end)
    a, b = np.searchsorted(times, [start, end], side="right")
    boundaries = [start, *[int(t) for t in times[a:b] if t < end], end]
    for left, right in zip(boundaries, boundaries[1:]):
        # Avoid float conversion of epoch nanoseconds: bracket using integer
        # offsets from the left boundary before interpolating.
        i = int(np.searchsorted(times, left, side="right")) - 1
        fraction = ((left - int(times[i])) + (right - left) / 2) / (
            int(times[i + 1]) - int(times[i])
        )
        sample = values[i] + fraction * (values[i + 1] - values[i])
        yield (right - left) / 1e9, sample[3:], sample[:3]


def pose_interpolator(times, values, origin):
    import numpy as np
    from scipy.spatial.transform import Rotation, Slerp

    if np.max(np.abs(np.linalg.norm(values[:, 3:], axis=1) - 1)) > 0.01:
        raise ValueError("Invalid mocap quaternion")
    t = (times - origin) / 1e9
    slerp = Slerp(t, Rotation.from_quat(values[:, [4, 5, 6, 3]]))

    def pose_at(ns):
        q = (np.asarray(ns, dtype=np.int64) - origin) / 1e9
        if np.any(q < t[0]) or np.any(q > t[-1]):
            raise ValueError("Mocap interpolation outside permitted interval")
        p = np.stack([np.interp(q, t, values[:, j]) for j in range(3)], axis=-1)
        return p, slerp(q).as_matrix()

    return pose_at


def initialize(
    imu_times,
    imu,
    prefix_times,
    prefix,
    first_camera,
    *,
    noise_density=(0.0028, 0.00016, 0.00086, 0.000022),
):
    """Only mocap at/before the first camera frame is available here."""
    import numpy as np

    if len(prefix_times) < 2 or prefix_times[-1] > first_camera:
        raise ValueError("Missing or future mocap initialization prefix")
    end = int(prefix_times[-1])
    start = end - PREFIX_NS
    verify_intervals(prefix_times, start, end)
    verify_intervals(imu_times, start, first_camera)
    pose_at = pose_interpolator(prefix_times, prefix, end)
    # Estimate gravity from the prefix kinematics, using the same scheme as
    # the mocap-proxy experiment; there is no future position fit.
    ts = imu_times[(imu_times >= start) & (imu_times <= end)]
    samples = imu[(imu_times >= start) & (imu_times <= end)]
    _, orientations = pose_at(ts)
    world_accel = np.einsum("nij,nj->ni", orientations, samples[:, 3:])
    seconds = (ts - ts[0]) / 1e9
    avg = np.trapezoid(world_accel, seconds, axis=0) / seconds[-1]
    positions, _ = pose_at([start, start + 100_000_000, end - 100_000_000, end])
    v_start = (positions[1] - positions[0]) / 0.1
    v_end = (positions[3] - positions[2]) / 0.1
    gravity = (v_end - v_start) / (PREFIX_NS / 1e9) - avg
    norm = np.linalg.norm(gravity)
    if not 8.8 < norm < 10.8:
        raise ValueError("Prefix gravity incompatible with IMU")
    p, r = pose_at(end)
    cov = np.diag(np.repeat([0.035, 0.1, 0.015, 0.1, 0.01], 3) ** 2)
    model = ESKF(
        p=p,
        v=v_end,
        r=r,
        ba=np.zeros(3),
        bg=np.zeros(3),
        cov=cov,
        gravity=9.81 * gravity / norm,
        noise_density=noise_density,
    )
    if end < first_camera:
        for dt, accel, gyro in interval_samples(imu_times, imu, end, first_camera):
            model.propagate(dt, accel, gyro)
    return dict(
        p=model.p,
        v=model.v,
        r=model.r,
        ba=model.ba,
        bg=model.bg,
        cov=model.cov,
        gravity=model.gravity,
        noise_density=model.noise,
    )


def world_pose(model):
    import numpy as np

    transform = np.eye(4)
    transform[:3, :3] = model.r
    transform[:3, 3] = model.p
    return transform


def pose_covariance(model):
    """Current position/world and orientation/right-local 6D marginal."""
    import numpy as np

    indices = np.r_[np.arange(15)[P], np.arange(15)[TH]]
    return model.cov[np.ix_(indices, indices)].copy()


def predict(
    estimate,
    imu_times,
    imu,
    initial,
    *,
    pair_parity=None,
    pose_covariances=None,
    update_events=None,
):
    import numpy as np

    if estimate.get("schema_version") != 1 or estimate.get("coordinate_frame") != "left camera":
        raise ValueError("Expected camera-only stereo estimate")
    if pair_parity is not None and (type(pair_parity) is not int or pair_parity not in (0, 1)):
        raise ValueError("Select even or odd camera-pair indices")
    times = estimate["timestamps_ns"]
    edges = estimate["edges"]
    if (
        len(times) < 2
        or len(edges) != len(times) - 1
        or any(type(t) is not int or not 0 < t <= 2**63 - 1 for t in times)
        or any(a >= b for a, b in zip(times, times[1:]))
    ):
        raise ValueError("Invalid visual timeline")
    camera_to_imu = rigid(estimate["camera_to_imu"])
    inertial = ESKF(**initial)
    filters = {f"relative_x{n}": RelativeESKF(ESKF(**initial)) for n in INFLATIONS}
    camera_cov = np.diag(np.repeat([0.02, 0.01], 3) ** 2)
    result = {name: [world_pose(f.model)] for name, f in filters.items()}
    counters = {name: dict(accepted=0, rejected=0, missing=0, nis=[]) for name in filters}
    if update_events is not None:
        update_events.update({name: [] for name in filters})
    if pose_covariances is not None:
        pose_covariances.update({name: [pose_covariance(f.model)] for name, f in filters.items()})
    result["inertial"] = [world_pose(inertial)]
    result["camera_chain"] = [world_pose(inertial)]
    for i, (start, end, edge) in enumerate(zip(times, times[1:], edges)):
        if (edge["previous_ns"], edge["current_ns"]) != (start, end):
            raise ValueError("Visual edge timestamp mismatch")
        for dt, accel, gyro in interval_samples(imu_times, imu, start, end):
            inertial.propagate(dt, accel, gyro)
            for f in filters.values():
                f.propagate(dt, accel, gyro)
        result["inertial"].append(world_pose(inertial))
        t = edge["transform_current_from_previous"]
        if pair_parity is not None and i % 2 != pair_parity:
            t = None  # Withheld edge, same missing-observation path as a real dropout.
        if t is not None:
            relative, covariance = camera_edge_to_imu(t, camera_to_imu, camera_cov)
        for inflation, (name, f) in zip(INFLATIONS, filters.items()):
            counter = counters[name]
            if t is None:
                f.clone_current()
                counter["missing"] += 1
                status = "missing"
            else:
                update = f.update(relative, covariance * inflation)
                status = "accepted" if update["accepted"] else "rejected"
                counter[status] += 1
                counter["nis"].append(update["nis"])
            if update_events is not None:
                update_events[name].append(status)
            result[name].append(world_pose(f.model))
            if pose_covariances is not None:
                pose_covariances[name].append(pose_covariance(f.model))
        last = result["camera_chain"][-1]
        result["camera_chain"].append(
            None if t is None or last is None else last @ np.linalg.inv(relative)
        )
    return result, counters


def score(times, predictions, mocap_times, mocap):
    import numpy as np

    verify_intervals(mocap_times, times[0], times[-1])
    positions, rotations = pose_interpolator(mocap_times, mocap, times[0])(times)
    scores = {}
    for name, poses in predictions.items():
        valid = [(i, p) for i, p in enumerate(poses) if i > 0 and p is not None]
        errors = [np.linalg.norm(p[:3, 3] - positions[i]) for i, p in valid]
        angles = [np.degrees(np.linalg.norm(log_so3(rotations[i].T @ p[:3, :3]))) for i, p in valid]
        scores[name] = dict(
            scored=len(valid),
            ate_rmse_m=float(np.sqrt(np.mean(np.square(errors)))) if errors else None,
            endpoint_error_m=float(errors[-1])
            if valid and valid[-1][0] == len(times) - 1
            else None,
            rotation_rmse_deg=float(np.sqrt(np.mean(np.square(angles)))) if angles else None,
        )
    return scores


def chi_square_description(values, dof):
    """Descriptive marginal reference only, not a serial-independence test."""
    import numpy as np
    from scipy.stats import chi2

    values = np.asarray(values, dtype=float)
    q95, q99 = float(chi2.ppf(0.95, dof)), float(chi2.ppf(0.99, dof))
    return dict(
        n=len(values),
        mean=float(values.mean()) if len(values) else None,
        median=float(np.median(values)) if len(values) else None,
        maximum=float(values.max()) if len(values) else None,
        q95_reference=q95,
        q99_reference=q99,
        above95=int(np.sum(values > q95)),
        above99=int(np.sum(values > q99)),
    )


def pose_consistency(times, predictions, covariances, counters, mocap_times, mocap):
    """Compare ground-truth errors to reported pose marginals after replay."""
    import numpy as np

    verify_intervals(mocap_times, times[0], times[-1])
    positions, rotations = pose_interpolator(mocap_times, mocap, times[0])(times)
    result = {}
    for name, history in covariances.items():
        poses = predictions[name]
        if len(poses) != len(history) or len(poses) != len(times):
            raise ValueError("Incomplete pose covariance history")
        full, pos, rot, sig_p, sig_r = [], [], [], [], []
        for i, (pose, c) in enumerate(zip(poses[1:], history[1:]), 1):
            ep = positions[i] - pose[:3, 3]
            er = log_so3(pose[:3, :3].T @ rotations[i])
            error = np.r_[ep, er]
            full.append(float(error @ np.linalg.solve(c, error)))
            pos.append(float(ep @ np.linalg.solve(c[:3, :3], ep)))
            rot.append(float(er @ np.linalg.solve(c[3:, 3:], er)))
            sig_p.append(float(np.sqrt(np.trace(c[:3, :3]) / 3)))
            sig_r.append(float(np.degrees(np.sqrt(np.trace(c[3:, 3:]) / 3))))
        result[name] = dict(
            pose_nees=chi_square_description(full, 6),
            position_nees=chi_square_description(pos, 3),
            rotation_nees=chi_square_description(rot, 3),
            median_position_sigma_m=float(np.median(sig_p)),
            median_rotation_sigma_deg=float(np.median(sig_r)),
            nis_agreement=chi_square_description(counters[name]["nis"], 6),
        )
    return result


def evaluate(estimate_path, imu_path, mocap_path, *, pair_parity=None, consistency=False):
    files = [Path(p) for p in (estimate_path, imu_path, mocap_path)]
    hashes = [identity(p) for p in files]
    estimate = json.loads(files[0].read_text())
    imu_times, imu = read_csv(files[1], IMU_HEADER)
    mocap_times, mocap = read_csv(files[2], POSE_HEADER)
    first = estimate["timestamps_ns"][0]
    prefix = mocap_times <= first
    initial = initialize(imu_times, imu, mocap_times[prefix], mocap[prefix], first)
    covariances = {} if consistency else None
    predictions, counters = predict(
        estimate, imu_times, imu, initial, pair_parity=pair_parity, pose_covariances=covariances
    )
    if pair_parity is not None:
        del predictions["camera_chain"]  # Deliberately broken chain is not comparable.
    scores = score(estimate["timestamps_ns"], predictions, mocap_times, mocap)
    if [identity(p) for p in files] != hashes:
        raise ValueError("Source changed during replay")
    result = dict(
        source_sha256=dict(zip(("visual_estimate", "imu", "mocap"), hashes)),
        timestamps_ns=estimate["timestamps_ns"],
        initialization="Shared prefix mocap at or before first camera time only; no trajectory alignment.",
        camera_sigma_position_m=0.02,
        camera_sigma_rotation_rad=0.01,
        measurement_covariance_inflations=INFLATIONS,
        caveat="Overlapping camera pairs have correlated residuals; inflation is sensitivity, not calibrated covariance.",
        scores=scores,
        updates=counters,
    )
    if pair_parity is not None:
        valid = [
            i
            for i, edge in enumerate(estimate["edges"])
            if edge["transform_current_from_previous"] is not None
        ]
        kept = sum(i % 2 == pair_parity for i in valid)
        result.update(
            pair_parity=pair_parity,
            retained_valid_edges=kept,
            withheld_valid_edges=len(valid) - kept,
            caveat="Disjoint retained image pairs remove direct image reuse, not all correlation; fewer updates confound comparison.",
        )
    if consistency:
        result["pose_consistency"] = pose_consistency(
            estimate["timestamps_ns"], predictions, covariances, counters, mocap_times, mocap
        )
        result["consistency_caveat"] = (
            "Marginal chi-square references are descriptive only; initialization, "
            "temporal dependence and illustrative covariance preclude calibration claims."
        )
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("estimate", type=Path)
    parser.add_argument("imu", type=Path)
    parser.add_argument("mocap", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument(
        "--pair-parity",
        type=int,
        choices=(0, 1),
        help="Diagnostic: retain only even or odd adjacent pairs; run both parities",
    )
    parser.add_argument(
        "--pose-consistency", action="store_true", help="Report pose marginal NEES and NIS"
    )
    args = parser.parse_args()
    result = evaluate(
        args.estimate,
        args.imu,
        args.mocap,
        pair_parity=args.pair_parity,
        consistency=args.pose_consistency,
    )
    args.out.write_text(json.dumps(result, indent=2) + "\n")


if __name__ == "__main__":
    main()
