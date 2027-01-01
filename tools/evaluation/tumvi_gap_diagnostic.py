"""Public TUM-VI development-only inertial gap characterization (#239).

No previous visual trajectory is rescored. Fixed timing-only gap roster, past
mocap initialization as an optimistic lab proxy, real calibrated native IMU,
exact endpoint reference only after prediction. Independent synthetic candidate
noise is illustrative; no real phone covariance or relocalization claim.
"""

import argparse
import hashlib
import json
from pathlib import Path

from tools.evaluation.gap_motion import candidate_consistency, timed_gap_filter
from tools.reconstruction.eskf import ESKF, exp_so3, log_so3
from tools.reconstruction.relative_eskf import relative_prediction
from tools.reconstruction.tumvi import IMU_HEADER, POSE_HEADER, identity, read_csv
from tools.reconstruction.tumvi_relative import initialize, interval_samples

SECOND = 1_000_000_000
REFERENCE_TOLERANCE_NS = 10_000_000
MAX_NATIVE_IMU_GAP_NS = 7_500_000  # 200 Hz nominal, no bridge over a missing sample
STARTS = tuple(range(25, 116, 10))
DURATIONS_NS = (500_000_000, SECOND, 3 * SECOND, 8 * SECOND)
SOURCE_HASHES = {
    1: (
        "8cd471ca2c1425260534228fbe0f3e27bd6711199dfce7c971447cdf184569e2",
        "24c577e2dcddcd54a4b5d9d988277d00b3b1b64785033bce93775da75eb95fa5",
    ),
    2: (
        "e11f764c9c7f04b4a13f3f76a7f2964b133b31832697f59e06995d43c8c03f79",
        "da8e819b98d75398c86cc723f9236b9ae4e621f754f52073e0af78395bc43d5e",
    ),
    3: (
        "7f280b289400bd305acd14934236807a2877ea3ceace1fb3ae832bc73c4ca94b",
        "7fe5023521d9adc57dd999c600462328cec54c76f762ee507c85165a509d45de",
    ),
}


def endpoint(times, target):
    """First exact reference timestamp no more than 10ms past the target."""
    import numpy as np

    i = int(np.searchsorted(times, target, side="left"))
    return i if i < len(times) and int(times[i]) - target <= REFERENCE_TOLERANCE_NS else None


def roster(imu_start, ref_times):
    rows = []
    for seconds in STARTS:
        start = endpoint(ref_times, imu_start + seconds * SECOND)
        for duration in DURATIONS_NS:
            end = None if start is None else endpoint(ref_times, int(ref_times[start]) + duration)
            rows.append(
                dict(start_s=seconds, duration_ns=duration, start_index=start, end_index=end)
            )
    return rows


def timed_intervals(times, imu, start, end):
    """Bracket exact endpoints at native timestamps; refuse likely missing IMU."""
    import numpy as np

    lo = int(np.searchsorted(times, start, side="right")) - 1
    hi = int(np.searchsorted(times, end, side="left"))
    if (
        lo < 0
        or hi >= len(times)
        or start >= end
        or np.any(np.diff(times[lo : hi + 1]) > MAX_NATIVE_IMU_GAP_NS)
    ):
        raise ValueError("Missing or discontinuous native IMU")
    a, b = np.searchsorted(times, [start, end], side="right")
    boundaries = [start, *[int(t) for t in times[a:b] if t < end], end]
    intervals = []
    for (first, last), (dt, accel, gyro) in zip(
        zip(boundaries, boundaries[1:]), interval_samples(times, imu, start, end), strict=True
    ):
        if abs(dt - (last - first) / SECOND) > 1e-12:
            raise ValueError("Native timestamp/interval discrepancy")
        intervals.append((first, last, accel, gyro))
    return intervals


def predict_gap(imu_times, imu, prefix_times, prefix, start, end):
    """No post-start reference values available to this function."""
    initial = initialize(imu_times, imu, prefix_times, prefix, start)
    intervals = timed_intervals(imu_times, imu, start, end)
    model = ESKF(**initial)
    clone = timed_gap_filter(model, intervals, start, end, clock_verified=True)
    if clone is None:
        raise ValueError("Incomplete timestamp coverage")
    return clone


def prediction_record(clone):
    import numpy as np

    m = clone.model
    t, r, h = relative_prediction(m.p, m.r, clone.previous_p, clone.previous_r)
    joint = np.block([[m.cov, clone.cross], [clone.cross.T, clone.clone_cov]])
    return dict(
        relative_translation_m=t.tolist(),
        relative_rotation=r.tolist(),
        covariance=(h @ joint @ h.T).tolist(),
    )


def score_gap(clone, prediction, reference_start, reference_end, seed):
    """Reference endpoint and synthetic proxy noise enter only after prediction."""
    import numpy as np
    from scipy.spatial.transform import Rotation

    p0, p1 = reference_start[:3], reference_end[:3]
    r0 = Rotation.from_quat(reference_start[[4, 5, 6, 3]]).as_matrix()
    r1 = Rotation.from_quat(reference_end[[4, 5, 6, 3]]).as_matrix()
    t, r = r1.T @ (p0 - p1), r1.T @ r0
    error = t - np.array(prediction["relative_translation_m"])
    rotation_error = log_so3(np.array(prediction["relative_rotation"]).T @ r)
    sigma = np.repeat([0.05, np.deg2rad(2)], 3)
    noise = np.random.default_rng(seed).normal(0, sigma)
    edge = np.eye(4)
    edge[:3, 3] = t + noise[:3]
    edge[:3, :3] = r @ exp_so3(noise[3:])
    twin, turn = edge.copy(), edge.copy()
    twin[0, 3] += 4.1
    turn[:3, :3] = turn[:3, :3] @ exp_so3([0, 0, np.deg2rad(30)])
    cov = np.diag(sigma**2)
    return dict(
        relative_error_m=float(np.linalg.norm(error)),
        relative_error_deg=float(np.rad2deg(np.linalg.norm(rotation_error))),
        correct=candidate_consistency(clone, edge, cov),
        alias=candidate_consistency(clone, twin, cov),
        wrong_turn=candidate_consistency(clone, turn, cov),
    )


def evaluate(directory, room):
    root = Path(directory) / f"dataset-room{room}_512_16" / "mav0"
    paths = [root / "imu0/data.csv", root / "mocap0/data.csv"]
    hashes = tuple(identity(p) for p in paths)
    if hashes != SOURCE_HASHES[room]:
        raise ValueError("Source checkpoint hash mismatch")
    imu_times, imu = read_csv(paths[0], IMU_HEADER)
    ref_times, reference = read_csv(paths[1], POSE_HEADER)
    rows = []
    for planned in roster(int(imu_times[0]), ref_times):
        row = dict(planned)
        rows.append(row)
        a, b = row["start_index"], row["end_index"]
        if a is None or b is None:
            row.update(status="reference_endpoint_unavailable")
            continue
        start, end = int(ref_times[a]), int(ref_times[b])
        row.update(start_ns=start, end_ns=end)
        try:
            clone = predict_gap(imu_times, imu, ref_times[: a + 1], reference[: a + 1], start, end)
        except ValueError as exc:
            row.update(status="prediction_unavailable", reason=str(exc))
            continue
        prediction = prediction_record(clone)
        digest = hashlib.sha256(
            json.dumps(prediction, sort_keys=True, allow_nan=False).encode()
        ).hexdigest()
        row.update(status="scored", prediction=prediction, prediction_sha256=digest)
        seed = [room, row["start_s"], row["duration_ns"] // 1_000_000]
        row["score"] = score_gap(clone, prediction, reference[a], reference[b], seed)
    if hashes != tuple(identity(p) for p in paths):
        raise ValueError("Source changed during execution")
    return dict(room=room, source_sha256=hashes, rows=rows, applied=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, required=True)
    parser.add_argument("--room", type=int, choices=(1, 2, 3), required=True)
    args = parser.parse_args()
    print(json.dumps(evaluate(args.directory, args.room), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
