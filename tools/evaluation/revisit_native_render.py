"""Vectorized RGB/axial-depth rendering of the signed development revisit walk.

Development home 11000 is the default. No reference poses are written with the estimator input. The original fixture
scene, directional light and material formula are retained.
"""

import argparse
import hashlib
import json
import tempfile
from concurrent.futures import ProcessPoolExecutor
from dataclasses import replace
from pathlib import Path

from tools.evaluation import fixture, homes
from tools.reconstruction import rgbd_chain, rgbd_export

LAYOUT = "random-11000"
CAMERA = "walking-revisit"
FPS = 30


def sequence(layout):
    return "synthetic-" + layout.removeprefix("random-")


def schedule(layout=LAYOUT, camera=CAMERA):
    """Insert native samples between existing exact one-second keyframes."""
    keys = fixture.frame_poses(fixture.layout_definition(layout), camera)
    for i, (a, b) in enumerate(zip(keys, keys[1:])):
        p, yaw, pitch = a
        q, next_yaw, next_pitch = b
        turn = (next_yaw - yaw + 180) % 360 - 180
        for j in range(FPS):
            t = j / FPS
            yield (
                10**9 + (i * FPS + j) * 10**9 // FPS,
                tuple(x + (y - x) * t for x, y in zip(p, q)),
                (yaw + turn * t) % 360,
                pitch + (next_pitch - pitch) * t,
            )
    yield 10**9 + (len(keys) - 1) * 10**9, *keys[-1]


def variation(x, y, seed):
    import numpy as np

    n = (x.astype(np.int64) * 0x9E3779B1 ^ y.astype(np.int64) * 0x85EBCA77 ^ seed) & 0xFFFFFFFF
    n = ((n ^ (n >> 16)) * 0x7FEB352D) & 0xFFFFFFFF
    n = ((n ^ (n >> 15)) * 0x846CA68B) & 0xFFFFFFFF
    return ((n ^ (n >> 16)) / 0xFFFFFFFF) * 2 - 1


def material(points, surface, seed):
    import numpy as np

    u, v = (points[i] for i in range(3) if i != surface.axis)
    key = (
        seed
        ^ (surface.label * 0x27D4EB2D)
        ^ (round(surface.position * 1000) * 0x45D9F3B)
        ^ surface.axis
    )
    U, V = u / 0.43, v / 0.37
    x, y = np.floor(U), np.floor(V)
    a, b = U - x, V - y
    a, b = a * a * (3 - 2 * a), b * b * (3 - 2 * b)
    low = (1 - a) * variation(x, y, key) + a * variation(x + 1, y, key)
    high = (1 - a) * variation(x, y + 1, key) + a * variation(x + 1, y + 1, key)
    coarse = (1 - b) * low + b * high
    detail = variation(np.floor(u / 0.031), np.floor(v / 0.027), key ^ 0x51AC)
    if surface.role == "floor":
        grout = (u % 0.55 < 0.012) | (v % 0.37 < 0.012)
        return np.where(grout, 0.70, 0.94 + 0.12 * coarse) + 0.035 * detail
    if surface.role == "furniture":
        grain = variation(np.floor(u / 0.12), np.floor(v / 0.009), key ^ 0x16D1)
        return 0.93 + 0.12 * coarse + 0.09 * grain + 0.03 * detail
    if surface.role == "wall":
        patch = variation(np.floor(u / 0.19), np.floor(v / 0.24), key ^ 0x742B)
        repair = np.where(patch > 0.89, 0.12, 0)
        return np.where(
            points[1] < 0.075, 0.68 + 0.03 * detail, 0.97 + 0.15 * coarse + 0.04 * detail - repair
        )
    return 0.98 + 0.035 * coarse + 0.02 * detail


def shaded(points, away, surface, definition):
    """Material shade; the two rooms of a twin home get the same one (fixture.lookalike)."""
    import numpy as np

    seed = definition["appearance_seed"]
    if "period_m" not in definition:
        return material(points, surface, seed)
    normal = np.where(away, -1, 1) if surface.axis == 0 else 0
    right = points[0] + 1e-6 * normal >= 0
    shade = np.empty(points.shape[1])
    for side in (False, True):
        shift = definition["period_m"] if side else 0
        position = surface.position - shift if surface.axis == 0 else surface.position
        moved = points[:, right == side] - np.array([[shift], [0], [0]])
        shade[right == side] = material(moved, replace(surface, position=position, label=0), seed)
    return shade


def render_rgbd(position, yaw, pitch, width=640, height=480, layout=LAYOUT):
    """Same nearest-face and material math as fixture.render, without unused channels."""
    import numpy as np

    definition = fixture.layout_definition(layout)
    surfaces = fixture.scene(True, layout=layout)
    c = fixture.intrinsics(width, height)
    _, c2w, _ = fixture.pose(position, yaw, pitch)
    y, x = np.indices((height, width), dtype=float)
    u, v = (x - c["cx"]) / c["fx"], (y - c["cy"]) / c["fy"]
    rays = np.array([r[0] * u + r[1] * v + r[2] for r in c2w[:3]])
    nearest = np.full((height, width), np.inf)
    winner = np.full((height, width), -1, dtype=np.int16)
    for i, surface in enumerate(surfaces):
        axis = surface.axis
        denominator = rays[axis]
        z = np.full_like(nearest, np.inf)
        np.divide(
            surface.position - position[axis],
            denominator,
            out=z,
            where=np.abs(denominator) >= 1e-10,
        )
        good = (z > 1e-8) & (z < nearest)
        ids = np.flatnonzero(good)
        if not len(ids):
            continue
        dist = z.flat[ids]
        # At a valid hit the other two coordinates must lie inside the face.
        for j in range(3):
            point = position[j] + dist * rays[j].flat[ids]
            valid = (point >= surface.lo[j] - 1e-8) & (point <= surface.hi[j] + 1e-8)
            ids, dist = ids[valid], dist[valid]
        nearest.flat[ids] = dist
        winner.flat[ids] = i
    rgb = np.zeros((height, width, 3), dtype=np.uint8)
    depth = np.zeros((height, width), dtype=np.uint16)
    hit = winner >= 0
    depth[hit] = np.rint(nearest[hit] * 1000).astype(np.uint16)
    for i, surface in enumerate(surfaces):
        mask = winner == i
        if not mask.any():
            continue
        z = nearest[mask]
        points = np.array([p + z * ray[mask] for p, ray in zip(position, rays)])
        away = rays[surface.axis][mask] > 0  # the normal points against the ray
        shade = shaded(points, away, surface, definition)
        if surface.axis != 1:
            ix = (0 if surface.axis == 0 else 2) + away.astype(int)
            shade *= np.asarray(definition["lighting"])[ix]
        rgb[mask] = np.clip(np.rint(shade[:, None] * surface.color), 0, 255).astype(np.uint8)
    return rgb, depth


def name(kind, stamp):
    return f"{kind}/{stamp // 10**9}.{stamp % 10**9:09d}.png"


def write_frame(job):
    import cv2

    output, layout, (stamp, position, yaw, pitch) = job
    cv2.setNumThreads(1)
    rgb, depth = render_rgbd(position, yaw, pitch, layout=layout)
    row = dict(timestamp_ns=stamp)
    for kind, array in (("rgb", cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)), ("depth", depth)):
        filename = name(kind, stamp)
        ok, data = cv2.imencode(".png", array, [cv2.IMWRITE_PNG_COMPRESSION, 1])
        if not ok:
            raise RuntimeError("Cannot encode native image")
        payload = data.tobytes()
        (output / filename).write_bytes(payload)
        row.update(
            {f"{kind}_file": filename, f"{kind}_sha256": hashlib.sha256(payload).hexdigest()}
        )
    return row


def write_input(output, workers=1, layout=LAYOUT, camera=CAMERA):
    import cv2
    import numpy as np

    if not 1 <= workers <= 8:
        raise ValueError("Expected 1–8 render workers")
    output = Path(output)
    if output.exists():
        raise FileExistsError("Render output already exists")
    output.parent.mkdir(parents=True, exist_ok=True)
    revision = rgbd_export.tools_revision(__file__, fixture.__file__, homes.__file__)
    calibration, calibration_sha = rgbd_chain.calibration(sequence(layout))
    with tempfile.TemporaryDirectory(prefix=".native-render-", dir=output.parent) as stage:
        publish = Path(stage) / "result"
        publish.mkdir()
        for kind in ("rgb", "depth"):
            (publish / kind).mkdir()
        jobs = ((publish, layout, pose) for pose in schedule(layout, camera))
        if workers == 1:
            rows = list(map(write_frame, jobs))
        else:
            with ProcessPoolExecutor(max_workers=workers) as pool:
                rows = list(pool.map(write_frame, jobs, chunksize=4))
        result = dict(
            schema_version=1,
            sequence=sequence(layout),
            fps=FPS,
            calibration=calibration,
            calibration_sha256=calibration_sha,
            frames=rows,
            tools_commit=revision,
            implementation_sha256={
                Path(m.__file__).name: rgbd_export.digest(m.__file__)
                for m in (fixture, homes, rgbd_chain)
            },
            renderer_sha256=rgbd_export.digest(__file__),
            numpy_version=np.__version__,
            opencv_version=cv2.__version__,
        )
        (publish / "source.json").write_text(json.dumps(result, indent=2, allow_nan=False) + "\n")
        if output.exists():
            raise FileExistsError("Render output appeared during processing")
        publish.rename(output)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--workers", type=int, default=1)
    args = parser.parse_args()
    result = write_input(args.output, args.workers)
    print(len(result["frames"]), rgbd_export.digest(args.output / "source.json"))


if __name__ == "__main__":
    main()
