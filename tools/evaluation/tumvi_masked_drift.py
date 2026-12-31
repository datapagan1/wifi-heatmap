"""Observational-only TUM-VI drift score with a frozen reference bracket mask.

Unlike the strict complete-trajectory audit, this explicitly permits missing
reference observations. Predictions never receive post-initialization mocap.
No interpolation across missing reference intervals, no alignment or correction.
"""

import argparse
import json
from pathlib import Path

from tools.evaluation.tumvi_drift_shape import prediction_only, rms
from tools.reconstruction.eskf import log_so3
from tools.reconstruction.tumvi import IMU_HEADER, POSE_HEADER, identity, read_csv
from tools.reconstruction.tumvi_relative import (
    MAX_GAP_NS,
    initialize,
    pose_interpolator,
    predict,
)


def reference_mask(times, reference_times):
    """Require native bracketing samples <50 ms apart; no extrapolation."""
    import numpy as np

    times = np.asarray(times, dtype=np.int64)
    reference_times = np.asarray(reference_times, dtype=np.int64)
    right = np.searchsorted(reference_times, times, side="right")
    mask = (right > 0) & (right < len(reference_times))
    i = right[mask]
    mask[mask] = reference_times[i] - reference_times[i - 1] < MAX_GAP_NS
    mask[0] = False  # Initialization is never scored.
    return mask


def availability(times, mask):
    """Conservative gap duration bounded by adjacent scored timestamps or window ends."""
    import numpy as np

    times = np.asarray(times, dtype=np.int64)
    stamps = times[mask]
    boundaries = np.r_[times[0], stamps, times[-1]]
    count = len(stamps)
    total = len(times) - 1
    return dict(
        scored=count,
        total=total,
        coverage=count / total,
        max_unobserved_span_s=float(np.max(np.diff(boundaries)) / 1e9),
    )


def masked_score(times, estimates, mask, reference_at, world_up):
    import numpy as np

    times = np.asarray(times, dtype=np.int64)
    if len(estimates) != len(times):
        raise ValueError("Prediction timeline mismatch")
    usable = mask & np.asarray([pose is not None for pose in estimates])
    stamps = times[usable]
    stats = availability(times, usable)
    stats["pose_available"] = sum(pose is not None for pose in estimates[1:])
    stats["scored_mask"] = usable.tolist()
    stats["rms_over_observed_timestamps"] = None
    stats["last_observed_end"] = None
    stats["series"] = dict(
        elapsed_s=[], position_error_xyz_m=[], rotation_error_deg=[], signed_up_error_deg=[]
    )
    if not len(stamps):
        return stats
    truth_p, truth_r = reference_at(stamps)
    poses = np.asarray([estimates[i] for i in np.flatnonzero(usable)])
    p = poses[:, :3, 3] - truth_p
    rotation = np.array([log_so3(e @ t.T) for e, t in zip(poses[:, :3, :3], truth_r, strict=True)])
    up = np.asarray(world_up, dtype=float)
    up = up / np.linalg.norm(up)
    yaw = np.degrees(rotation @ up)
    angle = np.degrees(np.linalg.norm(rotation, axis=1))
    elapsed = (stamps - times[0]) / 1e9
    distance = np.linalg.norm(p, axis=1)
    if stats["coverage"] >= 0.8 and stats["max_unobserved_span_s"] <= 3:
        stats["rms_over_observed_timestamps"] = dict(
            position_m=rms(distance), rotation_deg=rms(angle), up_rotation_deg=rms(yaw)
        )
    if int(times[-1]) - int(stamps[-1]) <= 1_000_000_000:
        stats["last_observed_end"] = dict(
            elapsed_s=float(elapsed[-1]),
            position_m=float(distance[-1]),
            rotation_deg=float(angle[-1]),
            signed_up_deg=float(yaw[-1]),
            position_m_per_minute=float(distance[-1] * 60 / elapsed[-1]),
        )
    stats["series"] = dict(
        elapsed_s=elapsed.tolist(),
        position_error_xyz_m=p.tolist(),
        rotation_error_deg=angle.tolist(),
        signed_up_error_deg=yaw.tolist(),
    )
    return stats


def evaluate(estimate_path, imu_path, mocap_path):
    files = [Path(p) for p in (estimate_path, imu_path, mocap_path)]
    hashes = [identity(p) for p in files]
    estimate = json.loads(files[0].read_text())
    imu_times, imu = read_csv(files[1], IMU_HEADER)
    mocap_times, mocap = read_csv(files[2], POSE_HEADER)
    times = estimate["timestamps_ns"]
    first = times[0]
    prefix = mocap_times <= first
    result = dict(
        source_sha256=dict(zip(("visual_estimate", "imu", "mocap"), hashes)),
        timestamps_ns=times,
        caveat="Masked observational score on frozen lab windows, not a complete trajectory or phone result.",
    )
    try:
        initial = initialize(imu_times, imu, mocap_times[prefix], mocap[prefix], first)
    except ValueError as exc:
        result.update(status="invalid_initialization", reason=str(exc))
    else:
        events = {}
        predictions, counters = predict(estimate, imu_times, imu, initial, update_events=events)
        mask = reference_mask(times, mocap_times)
        reference_at = pose_interpolator(mocap_times, mocap, first)
        result.update(
            status="masked",
            reference=availability(times, mask),
            reference_mask=mask.tolist(),
            methods={
                name: masked_score(times, poses, mask, reference_at, -initial["gravity"])
                for name, poses in predictions.items()
            },
            updates=counters,
            update_events=events,
            prediction_only={name: prediction_only(times, e) for name, e in events.items()},
        )
    if [identity(p) for p in files] != hashes:
        raise ValueError("Source changed during replay")
    return result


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
