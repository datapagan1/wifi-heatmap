"""Controlled persistent wall-depth dropout on fresh true-pose walks (#239).

The mask uses synthetic truth only to remove observations (not to infer walls).
All conditions share a baseline noisy sample; the random control retains
exactly the same number per frame as structured dropout. Unknown depth stays
zero, never a free-space ray. No ARCore noise model, held-out or app verdict.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.evaluation import fixture, homes, revisit_native_render, revisit_walls, wall_faces
from tools.reconstruction import observed_walls

SEEDS = (56000, 56001, 56002)
WIDTH, HEIGHT = 640, 480
FRACTION = 0.22
DEPTH_SIGMA_M = 0.02
FRAME_SIGMA_M = 0.035
FACE_TOLERANCE_M = 0.002
EDGE_STRIP_M = 0.15  # illustrative surface-boundary band, not a phone value
DROPOUTS = ("blank_two", "edge_two", "edge_all")
CONDITIONS = ("baseline", *DROPOUTS, *(f"matched_{name}" for name in DROPOUTS))


def selected_walls(definition):
    """Geometry-only longest outer and internal, lower index breaks ties."""
    walls = definition["walls_xz_m"]
    outer = definition["outer_count"]
    if not 0 < outer < len(walls):
        raise ValueError("Expected exterior and interior walls")
    return [
        max(indices, key=lambda i: (math.dist(*walls[i]), -i))
        for indices in (range(outer), range(outer, len(walls)))
    ]


def blocked_masks(depth_m, camera, pose, surfaces, labels):
    """Approximate wall membership and remove interior beyond 15cm of face bounds.

    Vertical wall faces include lintels/jambs; horizontal floor/ceiling remain.
    Face boundaries approximate corners, doorway sides and floor/ceiling lines.
    """
    import numpy as np

    v, u = np.indices(depth_m.shape)
    points = (
        np.stack(
            (
                (u - camera["cx"]) * depth_m / camera["fx"],
                (v - camera["cy"]) * depth_m / camera["fy"],
                depth_m,
            ),
            axis=-1,
        )
        @ pose[:3, :3].T
        + pose[:3, 3]
    )
    blocked = {name: np.zeros(depth_m.shape, dtype=bool) for name in DROPOUTS}
    for surface in surfaces:
        if surface.role != "wall" or surface.axis not in (0, 2):
            continue
        close = abs(points[..., surface.axis] - surface.position) <= FACE_TOLERANCE_M
        lo, hi = np.asarray(surface.lo), np.asarray(surface.hi)
        inside = ((points >= lo - FACE_TOLERANCE_M) & (points <= hi + FACE_TOLERANCE_M)).all(
            axis=-1
        )
        hit = close & inside & (depth_m > 0)
        # World-space rectangular face boundaries provide the synthetic strips.
        tangential = [i for i in range(3) if i != surface.axis]
        away = (
            (points[..., tangential] - lo[tangential] > EDGE_STRIP_M)
            & (hi[tangential] - points[..., tangential] > EDGE_STRIP_M)
        ).all(axis=-1)
        interior = hit & away
        blocked["edge_all"] |= interior
        if surface.label in labels:
            blocked["blank_two"] |= hit
            blocked["edge_two"] |= interior
    return blocked


def sampled_depth(depth_mm, blocked, seed):
    """Exactly paired noisy observations, including a count-matched random subset."""
    import numpy as np

    depth = np.asarray(depth_mm)
    if set(blocked) != set(DROPOUTS):
        raise ValueError("Expected all declared dropout masks")
    blocked = {name: np.asarray(mask, dtype=bool) for name, mask in blocked.items()}
    if (
        depth.ndim != 2
        or any(depth.shape != mask.shape for mask in blocked.values())
        or np.any(depth < 0)
    ):
        raise ValueError("Invalid depth/mask")
    rng = np.random.default_rng(seed)
    valid = np.flatnonzero(depth)
    chosen = rng.permutation(valid)[: round(FRACTION * len(valid))]
    bias = rng.normal(0, FRAME_SIGMA_M)
    noisy = np.clip(
        np.rint(depth.ravel()[chosen] + 1000 * (bias + rng.normal(0, DEPTH_SIGMA_M, len(chosen)))),
        1,
        65535,
    ).astype(np.uint16)
    baseline = np.zeros(depth.size, np.uint16)
    baseline[chosen] = noisy
    matched_order = rng.permutation(chosen)
    values = {"baseline": baseline.reshape(depth.shape)}
    counts = dict(valid=len(valid), baseline=len(chosen), frame_bias_m=float(bias))
    for name in DROPOUTS:
        kept = chosen[~blocked[name].ravel()[chosen]]
        matched = matched_order[: len(kept)]
        for condition, ids in ((name, kept), (f"matched_{name}", matched)):
            array = np.zeros_like(baseline)
            array[ids] = baseline[ids]
            values[condition] = array.reshape(depth.shape)
            counts[condition] = len(ids)
        counts[f"{name}_truth_hits_removed"] = int((blocked[name] & (depth > 0)).sum())
    return values, counts


def measure(seed):
    import numpy as np

    if type(seed) is not int or seed not in SEEDS:
        raise ValueError("Only declared fresh development seeds")
    layout = f"random-{seed}"
    definition = fixture.layout_definition(layout)
    selected = selected_walls(definition)
    surfaces = fixture.scene(True, layout=layout)
    keys = fixture.frame_poses(definition, "walking")
    camera = fixture.intrinsics(WIDTH, HEIGHT)
    frames = {name: [] for name in CONDITIONS}
    hashes = {
        name: hashlib.sha256()
        for name in ("ideal", *(f"mask_{name}" for name in DROPOUTS), *CONDITIONS)
    }
    rows = []
    for frame, key in enumerate(keys):
        _, ideal = revisit_native_render.render_rgbd(
            *key, width=WIDTH, height=HEIGHT, layout=layout
        )
        pose = np.asarray(fixture.pose(*key)[1])
        blocked = blocked_masks(
            ideal.astype(float) / 1000, camera, pose, surfaces, {i + 1 for i in selected}
        )
        values, count = sampled_depth(ideal, blocked, [seed, frame])
        hashes["ideal"].update(np.asarray(ideal, dtype="<u2").tobytes())
        for name, mask in blocked.items():
            hashes[f"mask_{name}"].update(np.packbits(mask).tobytes())
        for name, depth in values.items():
            hashes[name].update(np.asarray(depth, dtype="<u2").tobytes())
            frames[name].append((depth.astype(np.float32) / 1000, camera, pose))
        rows.append(dict(frame=frame, **count))
    return definition, selected, frames, rows, {name: h.hexdigest() for name, h in hashes.items()}


def evaluate(seed):
    import numpy as np

    definition, selected, frames, sampling, hashes = measure(seed)
    layout = f"random-{seed}"
    faces = wall_faces.wall_faces(
        definition["walls_xz_m"], definition["outer_count"], fixture.thickness_for(layout, None)
    )
    scores = {}
    for name, source in frames.items():
        score = revisit_walls._score(
            definition["walls_xz_m"], definition["doors_xz_m"], source, 0.0
        )
        drawn = score["walls_xz_m"]
        scores[name] = dict(
            wall_score=score,
            all_faces=wall_faces.face_report(faces, drawn),
            dropout_faces=wall_faces.face_report([faces[i] for i in selected], drawn),
            other_faces=wall_faces.face_report(
                [f for i, f in enumerate(faces) if i not in selected], drawn
            ),
        )
    return dict(
        seed=seed,
        layout=layout,
        selected_wall_indices=selected,
        measurement_rows=sampling,
        edge_strip_m=EDGE_STRIP_M,
        measurement_sha256=hashes,
        scores=scores,
        code_sha256={
            Path(m.__file__).name: hashlib.sha256(Path(m.__file__).read_bytes()).hexdigest()
            for m in (
                fixture,
                homes,
                revisit_native_render,
                revisit_walls,
                observed_walls,
                wall_faces,
            )
        }
        | {Path(__file__).name: hashlib.sha256(Path(__file__).read_bytes()).hexdigest()},
        numpy_version=np.__version__,
        caveat="True pose, synthetic noisy sampling, geometry-only persistent masks. 15cm strips on wall face boundaries are illustrative; no ARCore smoothed fill. Not calibrated phone depth, no pose or wall changes.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, choices=SEEDS, required=True)
    args = parser.parse_args()
    print(json.dumps(evaluate(args.seed), sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
