"""Learned depth sized by measured depth near wall edges, on used homes (#239).

The network sees only pictures and the exact path. One factor per picture, the
median of measured over learned depth there, then sizes its depth. The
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
EDGES = ("off_wall_middle", "upright")
CAMERA = ("fx", "fy", "cx", "cy")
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
    """`upright`: wall pixels within 15 cm of a face's two ends. `off_wall_middle`: everything
    but the middle of wall faces, so floor, ceiling and furniture too, as in `edge_all`."""
    import numpy as np

    if edges == "off_wall_middle":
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


def ratios(depth, camera, points, source):
    """Measured over learned depth for every valid pair in the learned picture's view."""
    import numpy as np

    y, x = np.nonzero(np.isfinite(points) & (points > 0))
    u = np.rint((x - source["cx"]) / source["fx"] * camera["fx"] + camera["cx"]).astype(int)
    v = np.rint((y - source["cy"]) / source["fy"] * camera["fy"] + camera["cy"]).astype(int)
    seen = (u >= 0) & (u < depth.shape[1]) & (v >= 0) & (v < depth.shape[0])
    learned = depth[v[seen], u[seen]]
    used = np.isfinite(learned) & (learned > 0)
    found = points[y, x][seen][used] / learned[used]
    return found[np.isfinite(found) & (found > 0)]


def size_from(depth, camera, points, source):
    """Factor for the learned depth, or None with too few valid pairs."""
    import numpy as np

    found = ratios(depth, camera, points, source)
    return float(np.median(found)) if len(found) >= MIN_POINTS else None


def views(seed, paint):
    """Network pictures with their cameras and poses, and the ideal depth."""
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
    return np.array(images), cameras, poses, ideal


def save(path, seed, learned, cameras, poses, ideal):
    """Everything the scores are computed from, without loss: metres, 0 is unknown."""
    import numpy as np

    surfaces = fixture.scene(True, layout=f"random-{seed}")
    source = fixture.intrinsics(dropout.WIDTH, dropout.HEIGHT)
    measured_m = {
        f"measured_{edges}_m": np.array(
            [
                measured(z, seed, i) * near_edges(z, source, pose, surfaces, edges)
                for i, (z, pose) in enumerate(zip(ideal, poses, strict=True))
            ]
        )
        for edges in EDGES
    }
    np.savez_compressed(
        path,
        learned=learned,
        poses=poses,
        cameras=np.array([[c[k] for k in CAMERA] for c in cameras]),
        source=np.array([source[k] for k in CAMERA], float),
        **measured_m,
    )


def load(path):
    import numpy as np

    with np.load(path, allow_pickle=False) as file:
        return dict(file)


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


def replay(seed, path):
    """Factors and scores from the saved arrays alone."""
    import numpy as np

    arrays = load(path)
    cameras = [dict(zip(CAMERA, row, strict=True)) for row in arrays["cameras"].tolist()]
    source = dict(zip(CAMERA, arrays["source"].tolist(), strict=True))
    learned = arrays["learned"]
    factors, pairs = dict(path=[1.0] * len(learned)), {}
    for edges in EDGES:
        points = arrays[f"measured_{edges}_m"]
        pictures = list(zip(learned, cameras, points, strict=True))
        pairs[edges] = [len(ratios(z, camera, p, source)) for z, camera, p in pictures]
        factors[edges] = [size_from(z, camera, p, source) for z, camera, p in pictures]
        # the network alone on the pictures that got a size: is leaving some out the whole gain?
        factors[f"path_as_{edges}"] = [None if f is None else 1.0 for f in factors[edges]]
    return dict(
        arrays={
            name: dict(
                dtype=value.dtype.str,
                shape=value.shape,
                sha256=hashlib.sha256(np.ascontiguousarray(value).tobytes()).hexdigest(),
            )
            for name, value in arrays.items()
        },
        valid_pairs=pairs,
        scores={k: score(seed, learned, cameras, arrays["poses"], f) for k, f in factors.items()},
    )


def evaluate(seed, paint, networks, output):
    import numpy as np

    images, cameras, poses, ideal = views(seed, paint)
    size = learned_recording.network_size(dropout.WIDTH, dropout.HEIGHT)
    files = learned_recording.network_files(networks, size)
    learned, _ = learned_recording.learned_depth(
        files, images, cameras, poses, [0] * len(images), learned_recording.LIMIT, 4
    )
    path = output / f"{seed}-{paint}.npz"
    save(path, seed, np.array(learned, np.float32), cameras, poses, ideal)
    return dict(
        seed=seed,
        paint=paint,
        images_sha256=hashlib.sha256(images.tobytes()).hexdigest(),
        networks_sha256={part: learned_recording.sha256(file) for part, file in files.items()},
        file_sha256=learned_recording.sha256(path),
        **replay(seed, path),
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
