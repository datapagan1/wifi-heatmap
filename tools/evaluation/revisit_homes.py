"""Walls and doorways before and after revisit correction in rendered homes (#239).

Each home gets several copies of its true path with drift as measured once on the TUM
development recording. Recognizer, graph and wall step see only pictures, measured depth
and the drifted path. The truth makes the drift, places the plan and scores.
"""

import argparse
import hashlib
import json
from concurrent.futures import ProcessPoolExecutor
from functools import partial
from pathlib import Path

from tools.evaluation import fixture, plan_score, revisit_verdict, revisit_walls
from tools.reconstruction import observed_walls, revisit, revisit_graph, rgbd_export
from tools.reconstruction.stereo_vo import rigid

SCALES = revisit_graph.Scales(
    0.02976214674531222, 0.0216400535163002, 0.05, 0.03490658503988659, 16.8
)
# The part of the drift that always points the same way, per second: metres, then radians.
MEAN = (0.00792, -0.0013, 0.00134, -0.00447, -0.0036, -0.00613)
GAP_NS = 1_000_000_000
FIRST_SEED = 1000


def drift(truth, seed):
    """Camera-to-first path whose one-second steps have the measured mean and RMS error."""
    import numpy as np

    mean = np.array(MEAN)
    rms = np.repeat([SCALES.local_translation_m, SCALES.local_rotation_rad], 3)
    rng = np.random.default_rng(seed)
    path = [np.eye(4)]
    for a, b in zip(truth, truth[1:]):
        error = mean + rng.normal(0, np.sqrt(rms**2 - mean**2))
        path.append(path[-1] @ np.linalg.inv(a) @ b @ revisit_graph.exp_se3(-error))
    return [pose.tolist() for pose in path]


def read_home(directory):
    """Manifest, gray pictures, measured depth in metres and one hash over all of them."""
    import cv2
    import numpy as np

    directory, digest = Path(directory), hashlib.sha256()

    def load(name):
        data = (directory / name).read_bytes()
        digest.update(data)
        return data

    home = json.loads(load("fixture.json"))
    if [row["elapsed_ns"] for row in home["frames"]] != [
        n * GAP_NS for n in range(len(home["frames"]))
    ]:
        raise ValueError("Expected one picture per second")
    pictures = []
    for row in home["frames"]:
        gray = cv2.imdecode(np.frombuffer(load(row["files"]["rgb"]), np.uint8), 0)
        depth = np.frombuffer(load(row["files"]["sparse"]), "<u2").reshape(gray.shape) / 1000
        pictures.append((gray, depth, row["intrinsics"]))
    return home, pictures, digest.hexdigest()


def walk_verdict(revisits, walls, unchanged, stress):
    """A stress home has no true return, so nothing may be applied there."""
    false = revisits["accepted"]["false"]
    return dict(
        false_accepted=false,
        applied=sum(revisits["applied"].values()),
        unchanged=unchanged,
        passed=not false and (unchanged if stress else walls["harm_passed"]),
    )


def evaluate(directory, seeds):
    """One row per drift seed for one home."""
    import cv2

    cv2.setNumThreads(1)
    home, pictures, digest = read_home(directory)
    world = [rigid(row["camera_to_anchor"]) for row in home["frames"]]
    times = [GAP_NS * (n + 1) for n in range(len(world))]
    keys = [dict(target_ns=t, rgb_ns=t) for t in times]
    frames = [
        revisit.frame(g, z, [[c["fx"], 0, c["cx"]], [0, c["fy"], c["cy"]], [0, 0, 1]])
        for g, z, c in pictures
    ]
    stress, rows = home["camera_profile"] != "walking-revisit", []
    for seed in range(FIRST_SEED, FIRST_SEED + seeds):
        path = drift(world, [home["geometry_seed"], seed])
        found = revisit.recognize(frames, times, path)
        graph = revisit_graph.solve_graph(path, times, found["pairs"], SCALES)
        revisits = revisit_verdict.score_revisits(
            keys, found["pairs"], dict(zip(times, world)).get, graph["selected"]
        )
        walls = revisit_walls.compare(
            home["walls_xz_m"],
            home["doors_xz_m"],
            [(z, c) for _, z, c in pictures],
            path,
            graph["poses"],
            world[0],
        )
        rows.append(
            dict(
                layout=home["layout"],
                stress=stress,
                seed=seed,
                input_sha256=digest,
                status=graph["status"],
                accepted=revisits["accepted"],
                applied=revisits["applied"],
                walls=walls,
                baseline=path,
                candidate=graph["poses"],
                verdict=walk_verdict(revisits, walls, graph["poses"] == path, stress),
            )
        )
    return rows


def summary(rows):
    """Declared before the held-out run: see protocol version 3, Test B, on #239."""
    ordinary = [r for r in rows if not r["stress"]]
    stress = [r for r in rows if r["stress"]]
    if not ordinary or not stress:
        raise ValueError("Expected ordinary and stress homes")
    harmed = [r for r in ordinary if max(r["walls"]["harm"].values()) > 0.05]
    sealed = [r for r in ordinary if r["walls"]["newly_closed_doors"]]
    gain = -sum(r["walls"]["harm"]["recall"] for r in ordinary) / len(ordinary)
    false = sum(r["verdict"]["false_accepted"] for r in rows)
    moved = [r for r in stress if not r["verdict"]["unchanged"]]

    def name(found):
        return [f"{r['layout']} seed {r['seed']}" for r in found]

    return dict(
        ordinary=len(ordinary),
        stress=len(stress),
        corrected=sum(not r["verdict"]["unchanged"] for r in ordinary),
        mean_recall_gain=gain,
        harmed=name(harmed),
        newly_closed_doorway=name(sealed),
        false_accepted=false,
        stress_changed=name(moved),
        passed=len(harmed) * 10 <= len(ordinary)
        and not sealed
        and gain >= 0.1
        and not false
        and not moved,
    )


def main():
    import cv2
    import numpy as np
    import scipy

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("homes", type=Path, nargs="+")
    parser.add_argument("--seeds", type=int, default=5)
    parser.add_argument("--workers", type=int, default=1)
    args = parser.parse_args()
    modules = (
        fixture,
        plan_score,
        revisit_verdict,
        revisit_walls,
        observed_walls,
        revisit,
        revisit_graph,
    )
    revision = rgbd_export.tools_revision(__file__, *(m.__file__ for m in modules))
    with args.output.open("x", encoding="utf-8") as stream:
        with ProcessPoolExecutor(args.workers) as pool:
            homes = list(pool.map(partial(evaluate, seeds=args.seeds), args.homes))
        rows = [row for home in homes for row in home]
        result = dict(
            schema_version=1,
            tools_commit=revision,
            opencv_version=cv2.__version__,
            numpy_version=np.__version__,
            scipy_version=scipy.__version__,
            summary=summary(rows),
            walks=rows,
        )
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")
    print(json.dumps(result["summary"], indent=2))


if __name__ == "__main__":
    main()
