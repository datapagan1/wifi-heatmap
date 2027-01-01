"""Truth-association oracle for the already-used #372 dropout measurements.

Tests plane information, not recognizer or wall inference: association uses
synthetic truth, pose is exact, wall extent and doorways are never inferred.
All #372 ordered measurement hashes must match the pinned original report.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.evaluation import fixture, revisit_native_render, wall_faces
from tools.evaluation import wall_depth_dropout as dropout

EXPECTED = {
    56000: "b230392d824f7a41f4164d160c79c82ac9c0ad51bbc662f8ba7daf90c89e750e",
    56001: "1a2a35dbe9add8154a305b79d4caa908fb10219fa1c84ddfd22f6b69dbdd8333",
    56002: "555178a158822b437da25cae7e21e122ff481f23e64d28b9f483ccb27b4140fe",
}
ALONG_M = 0.05
HEIGHT_M = 0.10
UPRIGHT_MARGIN_M = 0.20
UPRIGHT_CONDITIONS = ("edge_two", "edge_all", "matched_edge_two", "matched_edge_all")


def world_points(depth, camera, pose):
    import numpy as np

    v, u = np.indices(depth.shape)
    return (
        np.stack(
            (
                (u - camera["cx"]) * depth / camera["fx"],
                (v - camera["cy"]) * depth / camera["fy"],
                depth,
            ),
            axis=-1,
        )
        @ pose[:3, :3].T
        + pose[:3, 3]
    )


def unique_surfaces(depth, camera, pose, surfaces):
    """Match noiseless rounded depth to exactly one physical surface; ambiguous refuses."""
    import numpy as np

    points = world_points(depth, camera, pose)
    result = np.full(depth.shape, -1, dtype=np.int16)
    tolerance = dropout.FACE_TOLERANCE_M
    for i, surface in enumerate(surfaces):
        hit = (
            (depth > 0)
            & (abs(points[..., surface.axis] - surface.position) <= tolerance)
            & (
                (points >= np.asarray(surface.lo) - tolerance)
                & (points <= np.asarray(surface.hi) + tolerance)
            ).all(axis=-1)
        )
        result[hit & (result != -1)] = -2
        result[hit & (result == -1)] = i
    return result


def face_surface_ids(definition, surfaces, faces):
    """Canonical long wall faces only; door jambs and lintels are not scored faces."""
    result = []
    for wall, group in enumerate(faces):
        for face, (a, b) in enumerate(group):
            axis = 0 if a[0] == b[0] else 2
            other = 1 if axis == 0 else 0
            ids = [
                i
                for i, s in enumerate(surfaces)
                if s.label == wall + 1
                and s.axis == axis
                and math.isclose(s.position, a[axis // 2], abs_tol=1e-8)
                and math.isclose(s.lo[other * 2], min(a[other], b[other]), abs_tol=1e-8)
                and math.isclose(s.hi[other * 2], max(a[other], b[other]), abs_tol=1e-8)
                and math.isclose(s.lo[1], 0, abs_tol=1e-8)
                and math.isclose(s.hi[1], definition["wall_height_m"], abs_tol=1e-8)
            ]
            if len(ids) != 1:
                raise ValueError(f"Canonical face has {len(ids)} physical matches: {wall}/{face}")
            result.append((wall, face, ids[0], (a, b)))
    return result


def accumulator(face, height):
    import numpy as np

    length = math.dist(*face)
    return dict(
        face=face,
        points=0,
        views=0,
        mean=np.zeros(2),
        second=np.zeros((2, 2)),
        occupied=np.zeros((math.ceil(length / ALONG_M), math.ceil(height / HEIGHT_M)), bool),
        height=height,
    )


def add_view(total, points):
    """One equally weighted moment per view; views are correlated, not iid samples."""
    import numpy as np

    if not len(points):
        return
    a, b = np.asarray(total["face"])
    direction = (b - a) / np.linalg.norm(b - a)
    xz = points[:, [0, 2]]
    total["points"] += len(points)
    total["views"] += 1
    total["mean"] += xz.mean(axis=0)
    total["second"] += xz.T @ xz / len(points)
    along = np.floor(((xz - a) @ direction) / ALONG_M).astype(int)
    height = np.floor(points[:, 1] / HEIGHT_M).astype(int)
    shape = total["occupied"].shape
    keep = (along >= 0) & (along < shape[0]) & (height >= 0) & (height < shape[1])
    total["occupied"][along[keep], height[keep]] = True


def upright_points(points, height):
    """Filter measured world heights, identically for strips and random controls."""
    return points[(points[:, 1] >= UPRIGHT_MARGIN_M) & (points[:, 1] <= height - UPRIGHT_MARGIN_M)]


def summarize(total):
    import numpy as np

    occupied = total["occupied"]
    row = dict(
        points=total["points"],
        views=total["views"],
        along_bins_fraction=float(occupied.any(axis=1).mean()),
        height_bins_fraction=float(occupied.any(axis=0).mean()),
        surface_bins_fraction=float(occupied.mean()),
        status="insufficient_views",
    )
    if total["views"] < 2 or total["points"] < 3:
        return row
    center = total["mean"] / total["views"]
    covariance = total["second"] / total["views"] - np.outer(center, center)
    eig, vectors = np.linalg.eigh(covariance)
    if eig[-1] <= 1e-10:
        return row | dict(status="degenerate")
    a, b = np.asarray(total["face"])
    direction = (b - a) / np.linalg.norm(b - a)
    true_normal = np.array([-direction[1], direction[0]])
    normal = vectors[:, 0]
    if normal @ true_normal < 0:
        normal = -normal
    distances = abs((np.stack((a, b)) - center) @ normal)
    row.update(
        status="oracle_fit",
        angular_error_deg=float(np.degrees(np.arccos(np.clip(normal @ true_normal, -1, 1)))),
        midpoint_offset_m=float(abs(((a + b) / 2 - center) @ normal)),
        max_endpoint_plane_distance_m=float(distances.max()),
        tangent_spread_m=float(np.sqrt(eig[-1])),
        minor_major_ratio=float(max(eig[0], 0) / eig[-1]),
    )
    return row


def evaluate(seed, original):
    import numpy as np

    original = Path(original)
    raw = original.read_bytes()
    if seed not in EXPECTED or hashlib.sha256(raw).hexdigest() != EXPECTED[seed]:
        raise ValueError("Original report does not match pinned #372 output")
    report = json.loads(raw)
    definition, selected, frames, sampling, hashes = dropout.measure(seed)
    if hashes != report["measurement_sha256"] or sampling != report["measurement_rows"]:
        raise ValueError("Reconstructed measurement source differs")
    layout = f"random-{seed}"
    keys = fixture.frame_poses(definition, "walking")
    surfaces = fixture.scene(True, layout=layout)
    faces = wall_faces.wall_faces(
        definition["walls_xz_m"], definition["outer_count"], fixture.thickness_for(layout, None)
    )
    mapping = face_surface_ids(definition, surfaces, faces)
    accum = {
        name: [accumulator(face, definition["wall_height_m"]) for _, _, _, face in mapping]
        for name in (*dropout.CONDITIONS, *(f"{name}_upright" for name in UPRIGHT_CONDITIONS))
    }
    ideal_hash = hashlib.sha256()
    ambiguous = 0
    for i, key in enumerate(keys):
        _, ideal = revisit_native_render.render_rgbd(
            *key, width=dropout.WIDTH, height=dropout.HEIGHT, layout=layout
        )
        ideal_hash.update(np.asarray(ideal, dtype="<u2").tobytes())
        _, camera, pose = frames["baseline"][i]
        membership = unique_surfaces(ideal.astype(float) / 1000, camera, pose, surfaces)
        ambiguous += int((membership == -2).sum())
        for name, source in frames.items():
            depth, camera, pose = source[i]
            points = world_points(depth, camera, pose)
            for idx, (_, _, surface, _) in enumerate(mapping):
                selected_points = points[(depth > 0) & (membership == surface)]
                add_view(accum[name][idx], selected_points)
                if name in UPRIGHT_CONDITIONS:
                    add_view(
                        accum[f"{name}_upright"][idx],
                        upright_points(selected_points, definition["wall_height_m"]),
                    )
    if ideal_hash.hexdigest() != hashes["ideal"]:
        raise ValueError("Second ideal depth differs")
    return dict(
        seed=seed,
        original_sha256=EXPECTED[seed],
        measurement_sha256=hashes,
        selected_wall_indices=selected,
        ambiguous_ideal_hits=ambiguous,
        upright_measured_height_margin_m=UPRIGHT_MARGIN_M,
        results={
            name: [
                dict(wall=wall, face=face, **summarize(total))
                for total, (wall, face, _, _) in zip(values, mapping, strict=True)
            ]
            for name, values in accum.items()
        },
        code_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        caveat="Truth-only association, exact pose, equal per-view moments. Upright subset uses measured height, so noise can move points across cutoff. Bins descriptive; no inferred wall extent, identity, doors, or calibrated uncertainty.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, choices=tuple(EXPECTED), required=True)
    parser.add_argument("--original", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(evaluate(args.seed, args.original), sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
