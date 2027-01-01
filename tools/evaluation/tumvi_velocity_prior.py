"""Development-only local camera velocity prior on retained TUM-VI edges (#239).

No earlier trajectory is rescored. Fixed past-only window and endpoint roster;
stereo metric relative edges and calibrated camera-to-IMU lever arm give a
local linear velocity estimate. No filter, fitted alignment or global heading.
Same-camera-time reference fit separates tracking error from lag. Centered
reference velocity proxies are not instantaneous truth.
"""

import argparse
import hashlib
import json
from pathlib import Path

from tools.reconstruction.stereo_vo import rigid
from tools.reconstruction.tumvi import POSE_HEADER, identity, read_csv
from tools.reconstruction.tumvi_relative import pose_interpolator, verify_intervals

SECOND = 1_000_000_000
TARGETS_S = tuple(range(10, 91, 10))
SPANS_NS = (500_000_000, SECOND, 2 * SECOND)
MAX_EXTRA_NS = 260_000_000
MIN_EDGE_NS, MAX_EDGE_NS = 200_000_000, 300_000_000

SOURCES = {
    1: (
        "b7b60431596772b0bbef248f849783bd984f2ddc7e8b02a976a87c0cebdaa393",
        "24c577e2dcddcd54a4b5d9d988277d00b3b1b64785033bce93775da75eb95fa5",
    ),
    2: (
        "4f9ac642e57ad89a3769cf0cfcfd586303842ddc4f080e05190636e2073b7f24",
        "da8e819b98d75398c86cc723f9236b9ae4e621f754f52073e0af78395bc43d5e",
    ),
    3: (
        "ab5c75bae8f55888bc4f8be185096571b2508a5eadfb0c69ba3326457f50ef29",
        "7fe5023521d9adc57dd999c600462328cec54c76f762ee507c85165a509d45de",
    ),
}


def endpoint(times, target):
    import numpy as np

    i = int(np.searchsorted(times, target, side="left"))
    return i if i < len(times) and int(times[i]) - target <= 250_000_000 else None


def velocity_from_edges(times, edges, camera_to_imu, end, span_ns):
    """Fit positions in the final IMU frame from contiguous earlier edges only."""
    import numpy as np

    finish = int(times[end])
    start = int(np.searchsorted(times[: end + 1], finish - span_ns, side="right")) - 1
    if start < 0 or finish - int(times[start]) > span_ns + MAX_EXTRA_NS:
        raise ValueError("window_unavailable")
    interval = np.asarray(times[start : end + 1], dtype=np.int64)
    if np.any((np.diff(interval) < MIN_EDGE_NS) | (np.diff(interval) > MAX_EDGE_NS)):
        raise ValueError("discontinuous_camera_timing")
    if len(interval) < 3:
        raise ValueError("too_few_camera_positions")
    camera_to_imu = rigid(camera_to_imu)
    inverse = np.linalg.inv(camera_to_imu)
    final_from_current = np.eye(4)
    positions = [final_from_current[:3, 3].copy()]
    for i in range(end - 1, start - 1, -1):
        edge = edges[i]
        if (edge["previous_ns"], edge["current_ns"]) != (int(times[i]), int(times[i + 1])):
            raise ValueError("edge_timestamp_mismatch")
        transform = edge["transform_current_from_previous"]
        if transform is None:
            raise ValueError("missing_stereo_edge")
        current_from_previous = camera_to_imu @ rigid(transform) @ inverse
        final_from_current = final_from_current @ current_from_previous
        positions.append(final_from_current[:3, 3].copy())
    positions = np.array(positions[::-1])
    seconds = (interval - finish) / SECOND
    design = np.column_stack((seconds, np.ones(len(seconds))))
    slope, offset = np.linalg.lstsq(design, positions, rcond=None)[0]
    residual = positions - (seconds[:, None] * slope + offset)
    return dict(
        status="predicted",
        start_ns=int(interval[0]),
        end_ns=finish,
        count=len(interval),
        camera_times_ns=interval.tolist(),
        velocity_final_imu_m_s=slope.tolist(),
        fit_rms_m=float(np.sqrt(np.mean(np.sum(residual**2, axis=1)))),
    )


def predict(estimate):
    times, edges = estimate["timestamps_ns"], estimate["edges"]
    if (
        estimate.get("schema_version") != 1
        or estimate.get("coordinate_frame") != "left camera"
        or not times
        or len(edges) != len(times) - 1
        or any(type(t) is not int or not 0 < t <= 2**63 - 1 for t in times)
        or any(a >= b for a, b in zip(times, times[1:]))
    ):
        raise ValueError("Invalid locked camera estimate")
    rows = []
    for seconds in TARGETS_S:
        end = endpoint(times, times[0] + seconds * SECOND)
        for span in SPANS_NS:
            row = dict(target_s=seconds, span_ns=span)
            rows.append(row)
            if end is None:
                row.update(status="unavailable", reason="endpoint_unavailable")
                continue
            row["end_ns"] = times[end]
            try:
                row.update(velocity_from_edges(times, edges, estimate["camera_to_imu"], end, span))
            except ValueError as exc:
                row.update(status="unavailable", reason=str(exc))
    return rows


def reference_pose_at(times, reference, query, end):
    """Interpolate only a complete, verified reference bracket."""
    import numpy as np

    verify_intervals(times, min(query), max(query))
    lo = int(np.searchsorted(times, min(query), side="right")) - 1
    hi = int(np.searchsorted(times, max(query), side="left")) + 1
    return pose_interpolator(times[lo:hi], reference[lo:hi], end)(query)


def directional_error(error, up):
    """Horizontal magnitude and signed vertical error in final reference IMU frame."""
    import numpy as np

    vertical = float(error @ up)
    return dict(
        error_m_s=error.tolist(),
        vector_error_m_s=float(np.linalg.norm(error)),
        horizontal_error_m_s=float(np.linalg.norm(error - vertical * up)),
        up_error_m_s=vertical,
    )


def score(rows, times, reference):
    import numpy as np

    scored = []
    for row in rows:
        result = dict(status="prediction_unavailable")
        scored.append(result)
        if row["status"] != "predicted":
            continue
        end = row["end_ns"]
        velocity = np.asarray(row["velocity_final_imu_m_s"])
        same_window = None
        fit = None
        try:
            camera_times = np.asarray(row["camera_times_ns"], dtype=np.int64)
            p, r = reference_pose_at(times, reference, camera_times, end)
            seconds = (camera_times - end) / SECOND
            design = np.column_stack((seconds, np.ones(len(seconds))))
            world_slope = np.linalg.lstsq(design, p - p[-1], rcond=None)[0][0]
            fit = r[-1].T @ world_slope
            up = r[-1].T @ np.array([0.0, 0.0, 1.0])
            same_window = dict(
                reference_velocity_m_s=fit.tolist(),
                **directional_error(velocity - fit, up),
            )
        except ValueError:
            pass
        values = {}
        for half in (100_000_000, 500_000_000):
            try:
                p, r = reference_pose_at(times, reference, [end - half, end, end + half], end)
            except ValueError:
                continue
            proxy = r[1].T @ ((p[2] - p[0]) / (2 * half / SECOND))
            up = r[1].T @ np.array([0.0, 0.0, 1.0])
            values[str(half)] = dict(
                centered_proxy_m_s=proxy.tolist(),
                **directional_error(velocity - proxy, up),
                speed_error_m_s=float(np.linalg.norm(velocity) - np.linalg.norm(proxy)),
                reference_window_minus_centered=(
                    directional_error(fit - proxy, up) if fit is not None else None
                ),
            )
        result.update(
            status="scored" if same_window or values else "reference_unavailable",
            same_camera_times=same_window,
            proxies=values,
        )
    return scored


def evaluate(directory, room):
    root = Path(directory)
    visual = root / f"room{room}-start25-duration105-visual.json"
    mocap = root / f"dataset-room{room}_512_16/mav0/mocap0/data.csv"
    hashes = (identity(visual), identity(mocap))
    if hashes != SOURCES[room]:
        raise ValueError("Locked source hash mismatch")
    rows = predict(json.loads(visual.read_bytes()))
    digest = hashlib.sha256(json.dumps(rows, sort_keys=True, allow_nan=False).encode()).hexdigest()
    times, reference = read_csv(mocap, POSE_HEADER)
    scored = score(rows, times, reference)
    if hashes != (identity(visual), identity(mocap)):
        raise ValueError("Source changed during evaluation")
    return dict(
        room=room,
        source_sha256=hashes,
        prediction_sha256=digest,
        prediction=rows,
        scored=scored,
        caveat="Past-only camera velocity in final IMU frame; reference fit at same camera times and centered proxies after prediction. World +Z is approximate up (prior TUM-VI gravity checks). All individual rows retained; not a covariance calibration or phone result.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, required=True)
    parser.add_argument("--room", type=int, choices=(1, 2, 3), required=True)
    args = parser.parse_args()
    print(json.dumps(evaluate(args.directory, args.room), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
