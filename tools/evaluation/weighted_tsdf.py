"""Exploratory inverse-variance projective TSDF on locked calibrated depth."""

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
from tools.evaluation.cid_sims_tsdf import HI, LO, TRUNCATION_M, VOXEL_M, project
from tools.reconstruction.tsdf import TSDF


def residual_variance(depth_m, camera):
    """Illustrative axial residual variance; no calibrated confidence or posterior."""
    import numpy as np

    # Small isotropic pose perturbations around camera centre: axial
    # orientation derivative has squared norm x^2 + y^2. Image reprojection
    # uncertainty (especially across depth discontinuities) is not modelled.
    return (
        (0.01 + 0.003 * depth_m**2) ** 2
        + 0.02**2
        + np.deg2rad(0.5) ** 2 * np.sum(camera[:, :2] ** 2, axis=1)
    )


class WeightedTSDF:
    def __init__(self, lo, hi, voxel_m, truncation_m):
        import numpy as np

        self.grid = TSDF(lo, hi, voxel_m, truncation_m)
        size = len(self.grid.sums)
        self.sums = np.zeros(size)
        self.information = np.zeros(size)
        self.counts = np.zeros(size, dtype=np.uint32)
        self.last_frame = -1

    def integrate(self, frame, depth, k, distortion, rotation, translation):
        import numpy as np

        if frame <= self.last_frame:
            raise ValueError("Frame indices must increase")
        if depth.ndim != 2 or depth.dtype != np.uint16:
            raise ValueError("Expected uint16 axial millimetre raster")
        grid = self.grid
        _, ny, nz = grid.shape
        y, z = np.meshgrid(grid.axes[1], grid.axes[2], indexing="ij")
        for ix, x in enumerate(grid.axes[0]):
            world = np.column_stack((np.full(y.size, x), y.ravel(), z.ravel()))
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
            weight = 1 / residual_variance(observed[valid], camera[valid])
            self.sums[indexes] += np.minimum(1, distance[valid] / grid.truncation_m) * weight
            self.information[indexes] += weight
            self.counts[indexes] += 1
        self.last_frame = frame

    def surface_points(self, min_count=1):
        import numpy as np

        # The reference extractor takes a sum/weight ratio. Use the actual
        # frame count as its weight, NOT accumulated inverse variance.
        # Unknown values are still zero and cannot create crossings.
        if min_count not in (1, 2):
            raise ValueError("Diagnostic supports minimum count 1 or 2")
        grid = self.grid
        sums = np.frombuffer(grid.sums, dtype=np.float32)
        weights = np.frombuffer(grid.weights, dtype=np.float32)
        np.copyto(weights, self.counts, casting="unsafe")
        sums[:] = 0
        observed = self.counts > 0
        sums[observed] = self.sums[observed] / self.information[observed] * self.counts[observed]
        return grid.surface_points(min_count)


def reconstruct(root, metadata):
    import numpy as np

    selected = selection(metadata)
    k, d = calibration(metadata["calibration.yaml"])
    times, poses = read_poses(metadata["groundtruth.txt"].decode())
    rotations, translations = interpolate_poses(times, poses, [x[0] for x in selected])
    grid = WeightedTSDF(LO, HI, VOXEL_M, TRUNCATION_M)
    hashes, counts = {}, []
    for frame, ((_, _, depth_time), r, t) in enumerate(zip(selected, rotations, translations)):
        name = f"depth/{depth_time}.png"
        depth, sha = read_depth(root / name)
        hashes[name] = sha
        counts.append(int(np.count_nonzero((depth >= 600) & (depth <= 6000))))
        grid.integrate(frame, depth, k, d, r, t)
    results = {
        str(n): np.asarray(list(grid.surface_points(n)), dtype=float).reshape(-1, 3) for n in (1, 2)
    }
    report = dict(
        metadata_sha256=HASHES,
        selected=selected,
        depth_sha256=hashes,
        depth_range_m=DEPTH_RANGE_M,
        grid_shape=grid.grid.shape,
        bounds_m=[LO, HI],
        voxel_m=VOXEL_M,
        truncation_m=TRUNCATION_M,
        valid_per_picture=counts,
        valid_total=sum(counts),
        weights="illustrative inverse axial variance, not calibrated posterior",
        variance_model="(.01+.003*z^2)^2+.02^2+rad(.5)^2*(camera_x^2+camera_y^2)",
        observed_voxels={str(n): int(np.count_nonzero(grid.counts >= n)) for n in (1, 2)},
        surface_points={n: len(points) for n, points in results.items()},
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
    for count, points in results.items():
        with (output / f"weighted-tsdf-count{count}.npy").open("xb") as stream:
            np.save(stream, points, allow_pickle=False)
    with (output / "report.json").open("x", encoding="utf-8") as stream:
        json.dump(report, stream, sort_keys=True, allow_nan=False, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
