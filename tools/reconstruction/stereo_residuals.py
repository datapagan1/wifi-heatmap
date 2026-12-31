"""Descriptive camera-only residual lag diagnostic against independent mocap.

This is scoring, not another estimator or a calibration procedure.
"""

import argparse
import json
from pathlib import Path

from tools.reconstruction.eskf import log_so3
from tools.reconstruction.stereo_vo import rigid
from tools.reconstruction.tumvi import POSE_HEADER, identity, read_csv
from tools.reconstruction.tumvi_relative import pose_interpolator, verify_intervals


def describe(errors):
    """Mean-center each vector sequence; preserve original edge indices."""
    import numpy as np

    if not errors:
        return dict(
            count=0,
            rms_vector=None,
            rms_components=None,
            mean_components=None,
            lag={str(i): dict(pairs=0, vector_correlation=None) for i in (1, 2, 3)},
        )
    a = np.stack(list(errors.values()))
    mean = a.mean(axis=0)
    centered = {i: v - mean for i, v in errors.items()}
    lag_results = {}
    for lag in (1, 2, 3):
        pairs = [(centered[i], centered[i + lag]) for i in centered if i + lag in centered]
        correlation = None
        if pairs:
            x, y = np.array(pairs).transpose(1, 0, 2)
            denominator = np.sqrt(np.sum(x * x) * np.sum(y * y))
            if denominator > 0:
                correlation = float(np.clip(np.sum(x * y) / denominator, -1, 1))
        lag_results[str(lag)] = dict(pairs=len(pairs), vector_correlation=correlation)
    return dict(
        count=len(a),
        rms_vector=float(np.sqrt(np.mean(np.sum(a * a, axis=1)))),
        rms_components=np.sqrt(np.mean(a * a, axis=0)).tolist(),
        mean_components=mean.tolist(),
        lag=lag_results,
    )


def residual_vectors(estimate, mocap_times, mocap):
    """Compare frozen previous-to-current edges in their native and world bases."""
    import numpy as np

    times = estimate["timestamps_ns"]
    edges = estimate["edges"]
    if (
        estimate.get("schema_version") != 1
        or estimate.get("coordinate_frame") != "left camera"
        or len(times) < 2
        or len(edges) != len(times) - 1
        or any(type(t) is not int or not 0 < t <= 2**63 - 1 for t in times)
        or any(a >= b for a, b in zip(times, times[1:]))
    ):
        raise ValueError("Invalid frozen relative camera timeline")
    verify_intervals(mocap_times, times[0], times[-1])
    positions, rotations = pose_interpolator(mocap_times, mocap, times[0])(times)
    extrinsic = rigid(estimate["camera_to_imu"])
    truth = []
    for p, r in zip(positions, rotations):
        w = np.eye(4)
        w[:3, :3], w[:3, 3] = r, p
        truth.append(w @ extrinsic)
    t_world, r_world, t_native, r_native = {}, {}, {}, {}
    for i, edge in enumerate(edges):
        if (edge["previous_ns"], edge["current_ns"]) != (times[i], times[i + 1]):
            raise ValueError("Visual edge timestamp mismatch")
        if edge["transform_current_from_previous"] is None:
            continue
        predicted = rigid(edge["transform_current_from_previous"])
        actual = np.linalg.inv(truth[i + 1]) @ truth[i]
        t = predicted[:3, 3] - actual[:3, 3]
        # Right perturbation lives in the previous camera orientation.
        r = log_so3(actual[:3, :3].T @ predicted[:3, :3])
        t_native[i], r_native[i] = t, r
        t_world[i] = truth[i + 1][:3, :3] @ t
        r_world[i] = truth[i][:3, :3] @ r
    return t_native, r_native, t_world, r_world


def residuals(estimate, mocap_times, mocap):
    t_native, r_native, t_world, r_world = residual_vectors(estimate, mocap_times, mocap)
    return dict(
        valid_edge_indices=list(t_native),
        translation_world_m=describe(t_world),
        rotation_world_rad=describe(r_world),
        translation_native_m=describe(t_native),
        rotation_native_rad=describe(r_native),
    )


def evaluate(estimate_path, mocap_path):
    files = [Path(estimate_path), Path(mocap_path)]
    hashes = [identity(p) for p in files]
    estimate = json.loads(files[0].read_text())
    times, mocap = read_csv(files[1], POSE_HEADER)
    result = residuals(estimate, times, mocap)
    if hashes != [identity(p) for p in files]:
        raise ValueError("Source changed during residual scoring")
    return dict(
        schema_version=1,
        source_sha256=dict(zip(("frozen_estimate", "mocap"), hashes)),
        caveat=(
            "Centered vector lag correlations are descriptive only; "
            "exact valid edge indices, no filling missing, no covariance fit or independence claim."
        ),
        **result,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("estimate", type=Path)
    parser.add_argument("mocap", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    result = evaluate(args.estimate, args.mocap)
    with args.out.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
