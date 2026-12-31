"""Descriptive drift-shape audit of fixed calibrated TUM-VI camera/IMU replays.

No estimator receives post-initialization reference. Linear residuals are an
oracle *scoring decomposition*, never corrected trajectories. The world-up
rotation component is a projected SO(3) error, not an Euler compass heading.
"""

import argparse
import json
from pathlib import Path

from tools.reconstruction.eskf import log_so3
from tools.reconstruction.tumvi import IMU_HEADER, POSE_HEADER, identity, read_csv
from tools.reconstruction.tumvi_relative import (
    initialize,
    pose_interpolator,
    predict,
    score,
    verify_intervals,
)


def rms(values):
    import numpy as np

    return float(np.sqrt(np.mean(np.square(values))))


def correlation(a, b):
    import numpy as np

    if len(a) < 2 or np.std(a) < 1e-12 or np.std(b) < 1e-12:
        return None
    return float(np.corrcoef(a, b)[0, 1])


def drift_shape(times, estimates, truth_p, truth_r, world_up):
    """Report one complete chain without fitted alignment; missing is explicit."""
    import numpy as np

    count = sum(p is not None for p in estimates[1:])
    if len(estimates) != len(times) or not all(p is not None for p in estimates):
        return dict(complete=False, scored=count)
    poses = np.asarray(estimates)
    p = poses[:, :3, 3] - truth_p
    # World-frame error, not the right-local covariance error.
    rotation = np.array([log_so3(e @ t.T) for e, t in zip(poses[:, :3, :3], truth_r, strict=True)])
    up = np.asarray(world_up, dtype=float)
    up = up / np.linalg.norm(up)
    yaw = np.degrees(rotation @ up)
    angle = np.degrees(np.linalg.norm(rotation, axis=1))
    elapsed = (np.asarray(times, dtype=np.int64) - times[0]) / 1e9
    f = elapsed / elapsed[-1]
    distance = np.linalg.norm(p, axis=1)
    linear_p = p[0] + f[:, None] * (p[-1] - p[0])
    linear_yaw = yaw[0] + f * (yaw[-1] - yaw[0])
    # Reference only: quantify error not described by a time-linear endpoint model.
    pos_residual = np.linalg.norm(p - linear_p, axis=1)
    yaw_residual = yaw - linear_yaw
    quarters = []
    for i in range(4):
        mask = (f > i / 4) & (f <= (i + 1) / 4)
        quarters.append(
            dict(
                count=int(mask.sum()),
                pos_rms_m=rms(distance[mask]) if mask.any() else None,
                signed_up_mean_deg=float(yaw[mask].mean()) if mask.any() else None,
                up_rms_deg=rms(yaw[mask]) if mask.any() else None,
            )
        )
    return dict(
        complete=True,
        scored=count,
        position_rms_m=rms(distance[1:]),
        position_peak_m=float(distance[1:].max()),
        position_end_m=float(distance[-1]),
        position_end_m_per_minute=float(distance[-1] * 60 / elapsed[-1]),
        position_start_m=float(distance[0]),
        position_peak_to_end=float(distance[1:].max() / distance[-1])
        if distance[-1] > 1e-12
        else None,
        rotation_rms_deg=rms(angle[1:]),
        rotation_peak_deg=float(angle[1:].max()),
        rotation_end_deg=float(angle[-1]),
        up_rotation_rms_deg=rms(yaw[1:]),
        up_rotation_peak_abs_deg=float(np.abs(yaw[1:]).max()),
        signed_up_rotation_end_deg=float(yaw[-1]),
        max_adjacent_position_error_change_m=float(
            np.linalg.norm(np.diff(p, axis=0), axis=1).max()
        ),
        max_adjacent_up_error_change_deg=float(np.abs(np.diff(yaw)).max()),
        pos_linear_residual_rms_m=rms(pos_residual[1:]),
        up_linear_residual_rms_deg=rms(yaw_residual[1:]),
        abs_up_vs_position_error_correlation=correlation(np.abs(yaw[1:]), distance[1:]),
        quarters=quarters,
        series=dict(
            elapsed_s=elapsed.tolist(),
            position_error_xyz_m=p.tolist(),
            rotation_error_deg=angle.tolist(),
            signed_up_error_deg=yaw.tolist(),
        ),
    )


def prediction_only(times, events):
    """Intervals without an accepted camera correction, including trailing gaps."""
    if len(events) != len(times) - 1:
        raise ValueError("Update trace does not match timeline")
    total = longest = run = gap = max_gap = 0
    for start, end, status in zip(times, times[1:], events):
        step = end - start
        gap += step
        max_gap = max(max_gap, gap)
        if status == "accepted":
            run = gap = 0
        elif status in ("missing", "rejected"):
            total += step
            run += step
            longest = max(longest, run)
        else:
            raise ValueError("Invalid update status")
    return dict(
        total_uncorrected_s=total / 1e9,
        longest_uncorrected_s=longest / 1e9,
        max_between_corrections_s=max_gap / 1e9,
    )


def evaluate(estimate_path, imu_path, mocap_path):
    files = [Path(p) for p in (estimate_path, imu_path, mocap_path)]
    hashes = [identity(p) for p in files]
    estimate = json.loads(files[0].read_text())
    imu_times, imu = read_csv(files[1], IMU_HEADER)
    mocap_times, mocap = read_csv(files[2], POSE_HEADER)
    times = estimate["timestamps_ns"]
    first = times[0]
    prefix = mocap_times <= first
    initial = initialize(imu_times, imu, mocap_times[prefix], mocap[prefix], first)
    events = {}
    predictions, counters = predict(estimate, imu_times, imu, initial, update_events=events)
    # Scoring only after the estimate is complete.
    verify_intervals(mocap_times, times[0], times[-1])
    truth_p, truth_r = pose_interpolator(mocap_times, mocap, first)(times)
    reports = {
        name: drift_shape(times, poses, truth_p, truth_r, -initial["gravity"])
        for name, poses in predictions.items()
    }
    if [identity(p) for p in files] != hashes:
        raise ValueError("Source changed during replay")
    return dict(
        source_sha256=dict(zip(("visual_estimate", "imu", "mocap"), hashes)),
        timestamps_ns=times,
        updates=counters,
        update_events=events,
        prediction_only={name: prediction_only(times, e) for name, e in events.items()},
        original_score=score(times, predictions, mocap_times, mocap),
        drift=reports,
        caveat="Stereo+IMU lab reference; within-room windows, no phone drift inference. "
        "Endpoint-linear decomposition uses truth only for scoring; no alignment.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("estimate", type=Path)
    parser.add_argument("imu", type=Path)
    parser.add_argument("mocap", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    result = evaluate(args.estimate, args.imu, args.mocap)
    with args.out.open("x") as f:
        json.dump(result, f, indent=2, allow_nan=False)
        f.write("\n")


if __name__ == "__main__":
    main()
