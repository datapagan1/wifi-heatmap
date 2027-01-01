"""Development-only depth agreement veto on the locked CID-SIMS apartment1_2 selection."""

import argparse
import json
import math
from pathlib import Path

from tools.evaluation.cid_sims_depth import (
    DEPTH_RANGE_M,
    HASHES,
    calibration,
    interpolate_poses,
    locked_metadata,
    native_points,
    native_rays,
    read_depth,
    read_poses,
    selection,
)
from tools.evaluation.cid_sims_laser import strict_points
from tools.evaluation.cid_sims_tsdf import TRUNCATION_M, VOXEL_M, integrate, project
from tools.reconstruction.tsdf import TSDF

MEMORY_BYTES = 4_000_000_000
SEPARATION_M = 0.20
ROI_MARGIN_CELLS = 3


def votes(points, depth, k, distortion, rotation, translation):
    """One vote per native image and crossing, never one vote per pixel."""
    import numpy as np

    points = strict_points(points)
    if depth.ndim != 2 or depth.dtype != np.uint16 or not depth.size:
        raise ValueError("Expected uint16 axial millimetre raster")
    rotation, translation = np.asarray(rotation), np.asarray(translation)
    if (
        rotation.shape != (3, 3)
        or translation.shape != (3,)
        or not np.isfinite(translation).all()
        or not np.allclose(rotation.T @ rotation, np.eye(3), atol=1e-6, rtol=0)
        or not np.isclose(np.linalg.det(rotation), 1, atol=1e-6, rtol=0)
    ):
        raise ValueError("Expected proper camera-to-world rotation and translation")
    if (
        len(k) != 4
        or len(distortion) != 4
        or not np.isfinite([*k, *distortion]).all()
        or min(k[:2]) <= 0
    ):
        raise ValueError("Expected finite native intrinsics and distortion")
    camera = (points - translation) @ rotation
    z = camera[:, 2]
    # Do not extrapolate the illustrative range model outside native valid depth.
    ids = np.flatnonzero((z >= DEPTH_RANGE_M[0]) & (z <= DEPTH_RANGE_M[1]))
    uv = project(camera[ids], k, distortion)
    h, w = depth.shape
    inside = (uv[:, 0] >= 0) & (uv[:, 0] < w) & (uv[:, 1] >= 0) & (uv[:, 1] < h)
    ids, uv = ids[inside], uv[inside].astype(np.int64)
    predicted = z[ids]
    tolerance = np.maximum(0.10, 2 * (0.01 + 0.003 * predicted**2))
    valid_count = np.zeros(len(ids), dtype=np.uint8)
    agrees = np.zeros(len(ids), dtype=bool)
    all_behind = np.ones(len(ids), dtype=bool)
    for dy in (-1, 0, 1):
        for dx in (-1, 0, 1):
            u, v = uv[:, 0] + dx, uv[:, 1] + dy
            in_image = (u >= 0) & (u < w) & (v >= 0) & (v < h)
            measured = depth[v.clip(0, h - 1), u.clip(0, w - 1)] / 1000
            valid = in_image & (measured >= DEPTH_RANGE_M[0]) & (measured <= DEPTH_RANGE_M[1])
            delta = measured - predicted
            valid_count += valid
            agrees |= valid & (np.abs(delta) <= tolerance)
            all_behind &= ~valid | (delta > tolerance)
    confirmed = np.zeros(len(points), dtype=bool)
    contradicted = confirmed.copy()
    confirmed[ids] = agrees
    contradicted[ids] = ~agrees & all_behind & (valid_count >= 5)
    return confirmed, contradicted


def separated_votes(votes_by_frame, camera_centres):
    """Exact existence of any pair of agreeing centres >=20cm apart, not only the first."""
    import numpy as np

    observed = np.asarray(votes_by_frame)
    centres = strict_points(np.asarray(camera_centres))
    if observed.ndim != 2 or observed.dtype != np.bool_ or len(observed) != len(centres):
        raise ValueError("Expected one boolean vote vector per camera centre")
    supported = np.zeros(observed.shape[1], dtype=bool)
    for i, centre in enumerate(centres):
        distant = np.linalg.norm(centres[:i] - centre, axis=1) >= SEPARATION_M
        if distant.any():
            supported |= observed[i] & observed[:i][distant].any(axis=0)
    return supported


def classify(confirmed, contradicted, centres):
    """Conflict is vetoed. Unverified is not positive evidence of free space."""
    import numpy as np

    confirmed, contradicted = np.asarray(confirmed), np.asarray(contradicted)
    if confirmed.shape != contradicted.shape or (confirmed & contradicted).any():
        raise ValueError("A frame cannot confirm and contradict the same crossing")
    support = separated_votes(confirmed, centres)
    veto = separated_votes(contradicted, centres)
    return {
        "corroborated": support & ~veto,
        "vetoed": veto,
        "unverified": ~support & ~veto,
        "conflict": support & veto,
    }


def snapped_bounds(lo, hi):
    """Snap untrimmed native measurements outward, then add three cells on every side."""
    import numpy as np

    lo, hi = np.asarray(lo), np.asarray(hi)
    if lo.shape != (3,) or hi.shape != (3,) or not np.isfinite([lo, hi]).all() or (lo > hi).any():
        raise ValueError("Expected finite native point bounds")
    lower = [math.floor(float(v) / VOXEL_M) - ROI_MARGIN_CELLS for v in lo]
    upper = [math.ceil(float(v) / VOXEL_M) + ROI_MARGIN_CELLS for v in hi]
    # Grid alone must fit; CLI additionally caps process address space, including temporaries.
    if math.prod(b - a for a, b in zip(lower, upper)) * 8 >= MEMORY_BYTES:
        raise ValueError("Fixed 4 GB ceiling exceeded, no adaptive ROI")
    return [v * VOXEL_M for v in lower], [v * VOXEL_M for v in upper]


def reconstruct(root, metadata):
    """Only the previously used development source is accepted; no held-out source support yet."""
    import numpy as np

    selected = selection(metadata)
    k, d = calibration(metadata["calibration.yaml"])
    times, poses = read_poses(metadata["groundtruth.txt"].decode())
    rotations, translations = interpolate_poses(times, poses, [x[0] for x in selected])
    rays, ray_error = native_rays(640, 480, k, d)
    hashes, counts, depths = {}, [], []
    lo, hi = np.full(3, np.inf), np.full(3, -np.inf)
    for (_, _, stamp), r, t in zip(selected, rotations, translations):
        name = f"depth/{stamp}.png"
        depth, sha = read_depth(root / name)
        hashes[name] = sha
        depths.append(depth)
        points = native_points(depth, rays, r, t)
        counts.append(len(points))
        if len(points):
            lo = np.minimum(lo, points.min(axis=0))
            hi = np.maximum(hi, points.max(axis=0))
    lower, upper = snapped_bounds(lo, hi)
    grid = TSDF(lower, upper, VOXEL_M, TRUNCATION_M)
    for depth, r, t in zip(depths, rotations, translations):
        integrate(grid, depth, k, d, r, t)
    baseline = np.asarray(list(grid.surface_points(2)), dtype=float).reshape(-1, 3)
    rival = np.asarray(list(grid.surface_points(3)), dtype=float).reshape(-1, 3)
    observed = [
        votes(baseline, depth, k, d, r, t) for depth, r, t in zip(depths, rotations, translations)
    ]
    confirmed, contradicted = map(np.asarray, zip(*observed))
    masks = classify(confirmed, contradicted, translations)
    result = {"seen2": baseline, "seen3": rival}
    result.update({name: baseline[mask] for name, mask in masks.items()})
    rival_keys = set(map(tuple, rival))
    shared = np.array([tuple(p) in rival_keys for p in baseline], dtype=bool)
    if shared.sum() != len(rival):
        raise ValueError("Seen3 is not a subset of seen2 crossings")
    result["shared_seen3_corroborated"] = baseline[shared & masks["corroborated"]]
    report = dict(
        dataset="CID-SIMS V6 apartment1_2 development only",
        metadata_sha256=HASHES,
        selected=selected,
        depth_sha256=hashes,
        depth_range_m=DEPTH_RANGE_M,
        valid_per_picture=counts,
        native_bounds_m=[lo.tolist(), hi.tolist()],
        bounds_m=[lower, upper],
        grid_shape=grid.shape,
        voxel_m=VOXEL_M,
        truncation_m=TRUNCATION_M,
        native_reprojection_max_px=ray_error,
        surface_points={name: len(points) for name, points in result.items()},
        frame_votes=dict(confirmed=int(confirmed.sum()), contradicted=int(contradicted.sum())),
        conflict_is_vetoed=True,
        same_frames_built_surface=True,
        memory_ceiling_bytes=MEMORY_BYTES,
    )
    return result, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    root, output = args.source, args.output
    if output.exists() or output.is_symlink() or output.resolve().is_relative_to(root.resolve()):
        parser.error("Choose a new private output outside the source")
    # Linux research host: refuse, not retune, if full process memory would exceed limit.
    import resource

    soft, hard = resource.getrlimit(resource.RLIMIT_AS)
    limit = min(v for v in (MEMORY_BYTES, soft, hard) if v != resource.RLIM_INFINITY)
    resource.setrlimit(resource.RLIMIT_AS, (limit, hard))
    import numpy as np

    metadata = locked_metadata(root)
    results, report = reconstruct(root, metadata)
    if locked_metadata(root) != metadata:
        raise ValueError("Source metadata changed")
    output.mkdir(mode=0o700)
    for name, points in results.items():
        with (output / f"{name}.npy").open("xb") as stream:
            np.save(stream, points, allow_pickle=False)
    with (output / "report.json").open("x", encoding="utf-8") as stream:
        json.dump(report, stream, sort_keys=True, allow_nan=False, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
