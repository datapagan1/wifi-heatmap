"""Reproduce the locked CID-SIMS static surfel comparison, privately."""

import argparse
import json
from pathlib import Path

from tools.evaluation.cid_sims_depth import (
    DEPTH_RANGE_M,
    HASHES,
    calibration,
    interpolate_poses,
    locked_metadata,
    native_rays,
    read_depth,
    read_poses,
    selection,
)
from tools.reconstruction.surfel_filter import SurfelMap, skew

STRIDE = 32
OFFSET = 16
NORMAL_RADIUS = 2
MAX_DISCONTINUITY_M = 0.1


def sample_observations(depth, rays, r, t):
    """Fixed sparse native grid, local oriented normals, illustrative covariance."""
    import numpy as np

    z = depth.astype(float) / 1000
    valid = (z >= DEPTH_RANGE_M[0]) & (z <= DEPTH_RANGE_M[1])
    points = rays * z[..., None]
    h, w = z.shape
    for v in range(OFFSET, h - NORMAL_RADIUS, STRIDE):
        for u in range(OFFSET, w - NORMAL_RADIUS, STRIDE):
            p = points[v, u]
            neighbors = (
                (v, u - NORMAL_RADIUS),
                (v, u + NORMAL_RADIUS),
                (v - NORMAL_RADIUS, u),
                (v + NORMAL_RADIUS, u),
            )
            if not valid[v, u] or any(
                not valid[y, x] or abs(z[y, x] - z[v, u]) > MAX_DISCONTINUITY_M
                for y, x in neighbors
            ):
                continue
            left, right, up, down = (points[y, x] for y, x in neighbors)
            normal = np.cross(right - left, down - up)
            norm = np.linalg.norm(normal)
            if norm <= 1e-12:
                continue
            normal /= norm
            if normal @ p > 0:
                normal = -normal
            yield r @ p + t, covariance(rays, z[v, u], u, v, r), r @ normal


def covariance(rays, z, u, v, r):
    import numpy as np

    # Pixel uncertainty is defined in native distorted pixels. Central
    # differences of calibrated rays approximate the local inverse Jacobian.
    du = (rays[v, u + 1] - rays[v, u - 1]) / 2
    dv = (rays[v + 1, u] - rays[v - 1, u]) / 2
    j_depth = r @ np.column_stack((z * du, z * dv, rays[v, u]))
    sigma_z = 0.01 + 0.003 * z * z
    j_pose = np.column_stack((np.eye(3), -skew(r @ (rays[v, u] * z))))
    ray_cov = np.diag([1.0, 1.0, sigma_z**2])
    pose_cov = np.diag([0.02**2] * 3 + [np.deg2rad(0.5) ** 2] * 3)
    cov = j_depth @ ray_cov @ j_depth.T + j_pose @ pose_cov @ j_pose.T
    return (cov + cov.T) / 2


def reconstruct(root, metadata):
    import numpy as np

    selected = selection(metadata)
    k, d = calibration(metadata["calibration.yaml"])
    rays, error = native_rays(640, 480, k, d)
    times, poses = read_poses(metadata["groundtruth.txt"].decode())
    rotations, translations = interpolate_poses(times, poses, [x[0] for x in selected])
    maps = {mode: SurfelMap(mode=mode) for mode in ("independent", "ci")}
    raw, hashes, counts = [], {}, []
    for frame, ((_, _, depth_time), r, t) in enumerate(zip(selected, rotations, translations)):
        name = f"depth/{depth_time}.png"
        depth, sha = read_depth(root / name)
        hashes[name] = sha
        obs = list(sample_observations(depth, rays, r, t))
        raw.extend(point for point, _, _ in obs)
        counts.append(len(obs))
        for m in maps.values():
            m.add_frame(frame, obs)
    arrays = {"raw-sparse": np.asarray(raw, float).reshape(-1, 3)}
    summary = {}
    for mode, m in maps.items():
        supported = m.supported(2)
        arrays[f"{mode}-all"] = np.asarray([s.point for s in m.surfels], float).reshape(-1, 3)
        arrays[f"{mode}-supported"] = np.asarray([s.point for s in supported], float).reshape(-1, 3)
        sigma = [float(np.sqrt(s.normal @ s.covariance @ s.normal)) for s in supported]
        summary[mode] = dict(
            **m.counts,
            retained=len(m.surfels),
            supported=len(supported),
            median_supported_normal_sigma_m=float(np.median(sigma)) if sigma else None,
        )
    report = dict(
        metadata_sha256=HASHES,
        depth_sha256=hashes,
        selected=selected,
        reprojection_max_px=error,
        depth_range_m=DEPTH_RANGE_M,
        grid_stride_px=STRIDE,
        grid_offset_px=OFFSET,
        normal_radius_px=NORMAL_RADIUS,
        max_discontinuity_m=MAX_DISCONTINUITY_M,
        noise_model="illustrative: sigma_px=1, sigma_z=.01+.003*z^2 m, pose .02 m/.5 deg",
        pose_basis="publisher camera-to-world interpolation; no alignment/refit",
        pose_source="https://cid-sims.github.io/groundtruth/index.html",
        valid_per_picture=counts,
        valid_total=sum(counts),
        modes=summary,
    )
    return arrays, report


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
    arrays, report = reconstruct(root, metadata)
    if locked_metadata(root) != metadata:
        raise ValueError("Source metadata changed")
    output.mkdir()
    for name, points in arrays.items():
        with (output / f"{name}.npy").open("xb") as stream:
            np.save(stream, points, allow_pickle=False)
    with (output / "report.json").open("x", encoding="utf-8") as stream:
        json.dump(report, stream, sort_keys=True, allow_nan=False, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
