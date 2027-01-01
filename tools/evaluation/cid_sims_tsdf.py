"""Reproduce the predeclared CID-SIMS projective TSDF comparison offline."""

import argparse
import json
from pathlib import Path

from tools.evaluation.cid_sims_depth import (
    DEPTH_RANGE_M,
    HASHES,
    calibration,
    interpolate_poses,
    locked_metadata,
    read_depth,
    read_poses,
    selection,
)
from tools.reconstruction.tsdf import TSDF

# Locked before independent laser scoring. Derived from the untrimmed
# native-depth extent, not the reference LAS.
LO = (-4.6, -9.9, -4.1)
HI = (14.8, 9.2, 2.9)
VOXEL_M = 0.1
TRUNCATION_M = 0.25


def project(camera, k, distortion):
    import numpy as np

    fx, fy, cx, cy = k
    k1, k2, p1, p2 = distortion
    x = camera[:, 0] / camera[:, 2]
    y = camera[:, 1] / camera[:, 2]
    r2 = x * x + y * y
    radial = 1 + k1 * r2 + k2 * r2 * r2
    xd = x * radial + 2 * p1 * x * y + p2 * (r2 + 2 * x * x)
    yd = y * radial + p1 * (r2 + 2 * y * y) + 2 * p2 * x * y
    return np.floor(np.column_stack((fx * xd + cx, fy * yd + cy)) + 0.5)


def projected_voxels(grid, depth, k, distortion, rotation, translation):
    """Yield observed voxels in fixed slice order, with axial depths and clipped SDF."""
    import numpy as np

    nx, ny, nz = grid.shape
    # Bound temporary projection memory independently of total grid size.
    y, z = np.meshgrid(grid.axes[1], grid.axes[2], indexing="ij")
    for ix in range(nx):
        world = np.column_stack((np.full(y.size, grid.axes[0][ix]), y.ravel(), z.ravel()))
        camera = (world - translation) @ rotation
        ids = np.flatnonzero(camera[:, 2] > 0)
        camera = camera[ids]
        uv = project(camera, k, distortion)
        inside = (
            (uv[:, 0] >= 0)
            & (uv[:, 0] < depth.shape[1])
            & (uv[:, 1] >= 0)
            & (uv[:, 1] < depth.shape[0])
        )
        ids, camera, uv = ids[inside], camera[inside], uv[inside].astype(np.int64)
        observed = depth[uv[:, 1], uv[:, 0]].astype(float) / 1000
        distance = observed - camera[:, 2]
        valid = (
            (observed >= DEPTH_RANGE_M[0])
            & (observed <= DEPTH_RANGE_M[1])
            & (distance >= -grid.truncation_m)
        )
        indexes = ix * ny * nz + ids[valid]
        values = np.minimum(1, distance[valid] / grid.truncation_m)
        yield indexes, observed[valid], camera[valid], values


def integrate(grid, depth, k, distortion, rotation, translation):
    """Vectorize the reference TSDF, only adding native distorted projection."""
    import numpy as np

    sums = np.frombuffer(grid.sums, dtype=np.float32)
    weights = np.frombuffer(grid.weights, dtype=np.float32)
    for indexes, _, _, values in projected_voxels(
        grid, depth, k, distortion, rotation, translation
    ):
        sums[indexes] += values
        weights[indexes] += 1


def reconstruct(root, metadata):
    import numpy as np

    selected = selection(metadata)
    k, d = calibration(metadata["calibration.yaml"])
    times, poses = read_poses(metadata["groundtruth.txt"].decode())
    rotations, translations = interpolate_poses(times, poses, [x[0] for x in selected])
    grid = TSDF(LO, HI, VOXEL_M, TRUNCATION_M)
    hashes, counts = {}, []
    for (_, _, depth_time), r, t in zip(selected, rotations, translations):
        name = f"depth/{depth_time}.png"
        depth, sha = read_depth(root / name)
        hashes[name] = sha
        counts.append(int(np.count_nonzero((depth >= 600) & (depth <= 6000))))
        integrate(grid, depth, k, d, r, t)
    results = {
        str(weight): np.asarray(list(grid.surface_points(weight)), dtype=float).reshape(-1, 3)
        for weight in (1, 2)
    }
    weights = np.frombuffer(grid.weights, dtype=np.float32)
    report = dict(
        metadata_sha256=HASHES,
        selected=selected,
        depth_sha256=hashes,
        depth_range_m=DEPTH_RANGE_M,
        grid_shape=grid.shape,
        bounds_m=[LO, HI],
        voxel_m=VOXEL_M,
        truncation_m=TRUNCATION_M,
        valid_per_picture=counts,
        valid_total=sum(counts),
        weights="one per observed native pixel; no fabricated confidence",
        observed_voxels={str(w): int(np.count_nonzero(weights >= w)) for w in (1, 2)},
        surface_points={w: len(points) for w, points in results.items()},
        pose_basis="publisher camera-to-world interpolation; no alignment/refit",
        pose_source="https://cid-sims.github.io/groundtruth/index.html",
    )
    return results, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    root, output = args.source, args.output
    if output.exists() or output.is_symlink() or output.resolve().is_relative_to(root.resolve()):
        parser.error("Choose a new private output outside the source")
    import numpy as np

    metadata = locked_metadata(root)
    results, report = reconstruct(root, metadata)
    if locked_metadata(root) != metadata:
        raise ValueError("Source metadata changed")
    output.mkdir()
    for weight, points in results.items():
        with (output / f"tsdf-weight{weight}.npy").open("xb") as stream:
            np.save(stream, points, allow_pickle=False)
    with (output / "report.json").open("x", encoding="utf-8") as stream:
        json.dump(report, stream, sort_keys=True, allow_nan=False, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
