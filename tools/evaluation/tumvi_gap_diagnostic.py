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
from tools.reconstruction.tumvi_relative import (
    initialize,
    interval_samples,
    pose_interpolator,
    verify_intervals,
)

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
    return clone, {
        "velocity_m_s": initial["v"].tolist(),
        "gravity_m_s2": initial["gravity"].tolist(),
        "rotation": initial["r"].tolist(),
        "declared_sigma": initial["cov"].diagonal() ** 0.5,
    }


def prediction_record(clone, start_state):
    import numpy as np

    m = clone.model
    t, r, h = relative_prediction(m.p, m.r, clone.previous_p, clone.previous_r)
    joint = np.block([[m.cov, clone.cross], [clone.cross.T, clone.clone_cov]])
    return dict(
        relative_translation_m=t.tolist(),
        relative_rotation=r.tolist(),
        covariance=(h @ joint @ h.T).tolist(),
        start={**start_state, "declared_sigma": start_state["declared_sigma"].tolist()},
    )


def horizontal_basis(gravity):
    import numpy as np

    up = -np.asarray(gravity, dtype=float)
    up /= np.linalg.norm(up)
    axis = np.eye(3)[np.argmin(np.abs(up))]
    first = np.cross(up, axis)
    first /= np.linalg.norm(first)
    return first, np.cross(up, first), up


def start_diagnostic(prediction, imu_times, imu, ref_times, reference, start):
    """Post-prediction centered mocap velocity/gravity proxy, not independent truth."""
    import numpy as np

    state = prediction["start"]
    half, delta = SECOND // 2, SECOND // 10
    a, b = start - half, start + half
    try:
        verify_intervals(ref_times, a - delta, b + delta)
        verify_intervals(imu_times, a, b)
        pose_at = pose_interpolator(ref_times, reference, start)
        p, _ = pose_at([a - delta, a + delta, start - half, start + half, b - delta, b + delta])
        velocity = (p[3] - p[2]) / (2 * half / SECOND)
        v_a, v_b = (p[1] - p[0]) / (2 * delta / SECOND), (p[5] - p[4]) / (2 * delta / SECOND)
        mask = (imu_times >= a) & (imu_times <= b)
        ts = imu_times[mask]
        if len(ts) < 2:
            raise ValueError("Centered gravity proxy has insufficient samples")
        _, rot = pose_at(ts)
        accel = np.einsum("nij,nj->ni", rot, imu[mask, 3:])
        seconds = (ts - ts[0]) / SECOND
        g = (v_b - v_a) / ((b - a) / SECOND) - np.trapezoid(accel, seconds, axis=0) / seconds[-1]
        if not 8.8 < np.linalg.norm(g) < 10.8:
            raise ValueError("Centered gravity proxy incompatible with IMU")
    except ValueError as exc:
        return {"status": "unavailable", "reason": str(exc)}
    _, ref_r = pose_at([start])
    _, _, up = horizontal_basis(g)
    _, _, predicted_up = horizontal_basis(state["gravity_m_s2"])
    direction = np.rad2deg(np.arccos(np.clip(up @ predicted_up, -1, 1)))
    rotation_error = log_so3(np.asarray(state["rotation"]) @ ref_r[0].T)
    return dict(
        status="centered_mocap_imu_proxy_only",
        velocity_error_m_s=float(np.linalg.norm(velocity - state["velocity_m_s"])),
        speed_error_m_s=float(np.linalg.norm(state["velocity_m_s"]) - np.linalg.norm(velocity)),
        gravity_direction_error_deg=float(direction),
        start_heading_error_deg=float(np.rad2deg(rotation_error @ up)),
        start_tilt_error_deg=float(
            np.rad2deg(np.linalg.norm(rotation_error - (rotation_error @ up) * up))
        ),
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
    first, second, up = horizontal_basis(prediction["start"]["gravity_m_s2"])
    cov = np.diag(sigma**2)
    aliases = []
    for direction in (first, -first, second, -second):
        twin = edge.copy()
        twin[:3, 3] += r1.T @ (4.1 * direction)
        aliases.append(candidate_consistency(clone, twin, cov))
    turn = edge.copy()
    turn[:3, :3] = turn[:3, :3] @ exp_so3(r0.T @ up * np.deg2rad(30))
    s = r1 @ (np.array(prediction["covariance"]) + cov)[:3, :3] @ r1.T
    horizontal = np.stack((first, second))
    return dict(
        relative_error_m=float(np.linalg.norm(error)),
        relative_error_deg=float(np.rad2deg(np.linalg.norm(rotation_error))),
        sideways_sigma_m=np.sqrt(np.linalg.eigvalsh(horizontal @ s @ horizontal.T)).tolist(),
        up_sigma_m=float(np.sqrt(up @ s @ up)),
        correct=candidate_consistency(clone, edge, cov),
        horizontal_aliases=aliases,
        least_vetoed_alias=min(aliases, key=lambda report: report["nis"]),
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
        row.update(start_ns=start, end_ns=end, actual_duration_ns=end - start)
        try:
            clone, start_state = predict_gap(
                imu_times, imu, ref_times[: a + 1], reference[: a + 1], start, end
            )
        except ValueError as exc:
            row.update(status="prediction_unavailable", reason=str(exc))
            continue
        prediction = prediction_record(clone, start_state)
        digest = hashlib.sha256(
            json.dumps(prediction, sort_keys=True, allow_nan=False).encode()
        ).hexdigest()
        row.update(status="scored", prediction=prediction, prediction_sha256=digest)
        seed = [room, row["start_s"], row["duration_ns"] // 1_000_000]
        row["score"] = score_gap(clone, prediction, reference[a], reference[b], seed)
        row["start_diagnostic"] = start_diagnostic(
            prediction, imu_times, imu, ref_times, reference, start
        )
    if hashes != tuple(identity(p) for p in paths):
        raise ValueError("Source changed during execution")
    return dict(
        room=room,
        source_sha256=hashes,
        rows=rows,
        applied=False,
        caveat="Start from mocap; gravity estimated from past prefix, native calibrated clocks, centered velocity/gravity proxy only after prediction.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, required=True)
    parser.add_argument("--room", type=int, choices=(1, 2, 3), required=True)
    args = parser.parse_args()
    print(json.dumps(evaluate(args.directory, args.room), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
