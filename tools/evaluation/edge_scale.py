"""Learned depth sized by measured depth near wall edges, on used homes (#239).

The network sees only pictures and the exact path. One factor per picture, the
median of measured over learned depth near edges, then sizes its depth. The
measured depth is synthetic: an assumption about phones, not a phone value.
Development only, no app result and no acceptance.
"""

import argparse
import hashlib
import json
from contextlib import ExitStack
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

from tools.evaluation import fixture, revisit_native_render, revisit_walls, wall_faces
from tools.evaluation import wall_depth_dropout as dropout
from tools.reconstruction import learned_recording

PAINTS = ("pattern", "plain", "white")
EDGES = ("all", "upright")
WHITE = (232, 232, 228)
PICTURE_NOISE = 2  # grey levels
MIN_POINTS = 200  # measured points near edges, else the picture is left out


def painted(paint):
    """Walls and ceiling without stains and grain; `white` also gives them one colour."""
    import numpy as np

    material, scene = revisit_native_render.material, fixture.scene
    stack = ExitStack()

    def even(points, surface, seed):
        if surface.role in ("floor", "furniture"):
            return material(points, surface, seed)
        return np.where((points[1] < 0.075) & (surface.role == "wall"), 0.68, 0.97)

    def white(*args, **kwargs):
        return [
            s if s.role in ("floor", "furniture") else replace(s, color=WHITE)
            for s in scene(*args, **kwargs)
        ]

    if paint not in PAINTS:
        raise ValueError("Unknown paint")
    if paint != "pattern":
        stack.enter_context(patch.object(revisit_native_render, "material", even))
    if paint == "white":
        stack.enter_context(patch.object(fixture, "scene", white))
    return stack


def near_edges(depth_m, camera, pose, surfaces, edges):
    """Pixels within 15 cm of a wall face's bounds; `upright` only beside its two ends."""
    import numpy as np

    if edges == "all":
        blocked = dropout.blocked_masks(depth_m, camera, pose, surfaces, set())
        return (depth_m > 0) & ~blocked["edge_all"]
    v, u = np.indices(depth_m.shape)
    rays = [(u - camera["cx"]) / camera["fx"], (v - camera["cy"]) / camera["fy"], np.ones(u.shape)]
    points = (np.stack(rays, -1) * depth_m[..., None]) @ pose[:3, :3].T + pose[:3, 3]
    keep = np.zeros(depth_m.shape, bool)
    for surface in surfaces:
        if surface.role != "wall" or surface.axis not in (0, 2):
            continue
        lo, hi = (np.array(x) for x in (surface.lo, surface.hi))
        gap = dropout.FACE_TOLERANCE_M
        along = points[..., 2 - surface.axis]
        ends = lo[2 - surface.axis], hi[2 - surface.axis]
        keep |= (
            (abs(points[..., surface.axis] - surface.position) < gap)
            & ((points >= lo - gap) & (points <= hi + gap)).all(-1)
            & (np.minimum(along - ends[0], ends[1] - along) <= dropout.EDGE_STRIP_M)
        )
    return keep & (depth_m > 0)


def measured(depth_m, seed, frame):
    """The same noisy 22% sample for every paint and kind of edge; 0 is unknown."""
    import numpy as np

    rng = np.random.default_rng([seed, frame, 1])
    bias = rng.normal(0, dropout.FRAME_SIGMA_M)
    noisy = depth_m + bias + rng.normal(0, dropout.DEPTH_SIGMA_M, depth_m.shape)
    return np.where((rng.random(depth_m.shape) < dropout.FRACTION) & (depth_m > 0), noisy, 0)


def size_from(depth, camera, points, source):
    """Factor for the learned depth, or None with too few measured points in its view."""
    import numpy as np

    y, x = np.nonzero(points)
    u = np.rint((x - source["cx"]) / source["fx"] * camera["fx"] + camera["cx"]).astype(int)
    v = np.rint((y - source["cy"]) / source["fy"] * camera["fy"] + camera["cy"]).astype(int)
    seen = (u >= 0) & (u < depth.shape[1]) & (v >= 0) & (v < depth.shape[0])
    learned = depth[v[seen], u[seen]]
    used = learned > 0
    if used.sum() < MIN_POINTS:
        return None
    return float(np.median(points[y, x][seen][used] / learned[used]))


def predict(seed, paint, networks):
    """Pictures, ideal depth and the network's depth, before any truth is used to size it."""
    import numpy as np

    if seed not in dropout.SEEDS:
        raise ValueError("Only the used development homes")
    layout = f"random-{seed}"
    source = fixture.intrinsics(dropout.WIDTH, dropout.HEIGHT)
    keys = fixture.frame_poses(fixture.layout_definition(layout), "walking")
    poses = np.array([fixture.pose(*key)[1] for key in keys])
    images, cameras, ideal = [], [], []
    with painted(paint):
        for i, key in enumerate(keys):
            rgb, depth = revisit_native_render.render_rgbd(*key, layout=layout)
            noise = np.random.default_rng([seed, i]).normal(0, PICTURE_NOISE, rgb.shape)
            rgb = np.clip(np.rint(rgb + noise), 0, 255).astype(np.uint8)
            image, camera = learned_recording.fitted(rgb, source)
            images.append(image)
            cameras.append(camera)
            ideal.append(depth / 1000)
    size = learned_recording.network_size(dropout.WIDTH, dropout.HEIGHT)
    files = learned_recording.network_files(networks, size)
    learned, _ = learned_recording.learned_depth(
        files, images, cameras, poses, [0] * len(images), learned_recording.LIMIT, 4
    )
    return images, np.array(learned, np.float32), cameras, poses, ideal


def score(seed, learned, cameras, poses, factors):
    layout = f"random-{seed}"
    definition = fixture.layout_definition(layout)
    faces = wall_faces.wall_faces(
        definition["walls_xz_m"], definition["outer_count"], fixture.thickness_for(layout, None)
    )
    frames = [
        (depth * factor, camera, pose)
        for depth, camera, pose, factor in zip(learned, cameras, poses, factors, strict=True)
        if factor is not None
    ]
    result = revisit_walls._score(definition["walls_xz_m"], definition["doors_xz_m"], frames, 0.0)
    report = wall_faces.face_report(faces, result["walls_xz_m"])
    return dict(pictures=len(frames), factors=factors, walls=result, faces=report)


def evaluate(seed, paint, networks, output):
    import numpy as np

    images, learned, cameras, poses, ideal = predict(seed, paint, networks)
    hashes = {
        name: hashlib.sha256(np.ascontiguousarray(values).tobytes()).hexdigest()
        for name, values in dict(images=np.array(images), learned=learned, poses=poses).items()
    }
    surfaces = fixture.scene(True, layout=f"random-{seed}")
    source = fixture.intrinsics(dropout.WIDTH, dropout.HEIGHT)
    factors = dict(path=[1.0] * len(learned))
    arrays = {}
    for edges in EDGES:
        points = [
            measured(z, seed, i) * near_edges(z, source, pose, surfaces, edges)
            for i, (z, pose) in enumerate(zip(ideal, poses, strict=True))
        ]
        arrays[edges] = np.rint(np.array(points) * 1000).astype(np.uint16)
        factors[edges] = [
            size_from(z, camera, p, source)
            for z, camera, p in zip(learned, cameras, points, strict=True)
        ]
        # the network alone on the pictures that got a size: is leaving some out the whole gain?
        factors[f"path_as_{edges}"] = [f and 1.0 for f in factors[edges]]
    np.savez_compressed(
        output / f"{seed}-{paint}.npz",
        learned=learned,
        poses=poses,
        cameras=np.array([[c[k] for k in ("fx", "fy", "cx", "cy")] for c in cameras]),
        **{f"edges_{k}_mm": v for k, v in arrays.items()},
    )
    return dict(
        seed=seed,
        paint=paint,
        sha256=hashes,
        scores={k: score(seed, learned, cameras, poses, f) for k, f in factors.items()},
        code_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        numpy_version=np.__version__,
        caveat="Synthetic pictures and measured depth, exact path, used homes. Not a phone result.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, choices=dropout.SEEDS, required=True)
    parser.add_argument("--paint", choices=PAINTS, required=True)
    parser.add_argument("--networks", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="existing folder for arrays")
    args = parser.parse_args()
    result = evaluate(args.seed, args.paint, args.networks, args.output)
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
