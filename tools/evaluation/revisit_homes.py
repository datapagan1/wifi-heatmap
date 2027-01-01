"""Walls and doorways before and after revisit correction in rendered homes (#239).

Each home gets ten copies of its true path with drift as measured once on the TUM
development recording. `lock` checks the rendered homes and writes one hash for each. `predict`
takes that file by its published hash and lets recognizer and graph see only pictures, measured
depth and the drifted path, and writes everything they return. `score` takes that file by
its published hash and only then compares it with the truth.
"""

import argparse
import hashlib
import json
import math
from concurrent.futures import ProcessPoolExecutor
from functools import partial
from pathlib import Path

from tools.evaluation import (
    fixture,
    homes,
    plan_score,
    revisit_score,
    revisit_verdict,
    revisit_walls,
    rgbd_dev_score,
)
from tools.reconstruction import observed_walls, revisit, revisit_graph, rgbd_export
from tools.reconstruction.stereo_vo import rigid

SCALES = revisit_graph.Scales(
    0.02976214674531222, 0.0216400535163002, 0.05, 0.03490658503988659, 16.8
)
# The part of the drift that always points the same way, per second: metres, then radians.
MEAN = (0.00792, -0.0013, 0.00134, -0.00447, -0.0036, -0.00613)
GAP_NS = 1_000_000_000
SEEDS = range(1000, 1010)
RENDERED = dict(
    width=640,
    height=480,
    furnished=True,
    textured=True,
    flat=False,
    texture_profile="material",
    illumination_profile="directional",
    sampling_profile="distributed",
)


def roster(split):
    """Every home of a split and whether it is a stress home, which has no true return."""
    ordinary, twins, random = {
        "development": (11000, 12000, 12100),
        "heldout": (47000, 48000, 48100),
    }[split]
    return (
        {f"random-{ordinary + n}": False for n in range(6)}
        | {f"twins-{twins + n}": True for n in range(3)}
        | {f"random-{random + n}": True for n in range(3)}
    )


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


def read_home(directory, stress, locked=None):
    """Manifest, gray pictures, measured depth in metres and one hash over all of them."""
    import cv2
    import numpy as np

    directory, digest = Path(directory), hashlib.sha256()

    def load(name):
        data = (directory / name).read_bytes()
        digest.update(data)
        return data

    home = json.loads(load("fixture.json"))
    expected = RENDERED | dict(
        layout=directory.name,
        camera_profile="walking" if stress else "walking-revisit",
        partition_thickness_m=fixture.thickness_for(directory.name, None),
    )
    if any(home[key] != value for key, value in expected.items()):
        raise ValueError("Home differs from the roster or the agreed rendering")
    fixture.validate_geometry(home)  # also every pose, time and camera
    pictures = []
    for n, row in enumerate(home["frames"]):
        if [row["files"][kind] for kind in ("rgb", "sparse")] != [
            f"frame-{n:03d}.ppm",
            f"frame-{n:03d}.sparse",
        ]:
            raise ValueError("Unexpected picture names")
        gray = cv2.imdecode(np.frombuffer(load(row["files"]["rgb"]), np.uint8), 0)
        if gray is None or gray.shape != (home["height"], home["width"]):
            raise ValueError("Unexpected picture size")
        depth = np.frombuffer(load(row["files"]["sparse"]), "<u2").reshape(gray.shape) / 1000
        pictures.append((gray, depth, row["intrinsics"]))
    if locked not in (None, digest.hexdigest()):
        raise ValueError("Home differs from the locked one")
    world = [rigid(row["camera_to_anchor"]) for row in home["frames"]]
    times = [GAP_NS * (n + 1) for n in range(len(world))]
    return home, pictures, world, times, digest.hexdigest()


def lock_home(root, item):
    return read_home(root / item[0], item[1])[-1]


def predict_home(root, inputs, item):
    """What recognizer and graph return for every drift seed of one home."""
    import cv2

    cv2.setNumThreads(1)
    layout, stress = item
    home, pictures, world, times, digest = read_home(root / layout, stress, inputs[layout])
    frames = [
        revisit.frame(g, z, [[c["fx"], 0, c["cx"]], [0, c["fy"], c["cy"]], [0, 0, 1]])
        for g, z, c in pictures
    ]
    rows = []
    for seed in SEEDS:
        path = drift(world, [home["geometry_seed"], seed])
        found = revisit.recognize(frames, times, path)
        graph = revisit_graph.solve_graph(path, times, found["pairs"], SCALES)
        rows.append(
            dict(
                layout=layout,
                seed=seed,
                input_sha256=digest,
                baseline=path,
                recognition=found,
                graph=graph,
            )
        )
    return rows


def limits(score, walls):
    """Every agreed limit, for RMS over the 2 m pieces and, stricter, for each piece."""
    harm, pieces = score["absolute_harm"], score["fixed_reference_arc_pieces"]
    position, endpoint = harm["position_m"] or {}, harm["endpoint"] or {}

    def within(value, limit):
        return value is not None and value <= limit

    accepted = score["revisit_verdict"]["accepted"]
    result = dict(
        no_false_match=accepted["false"] == accepted["unscored"] == 0,
        endpoint=within(endpoint.get("translation_m"), 0.05),
        rms=within(position.get("rms"), 0.02),
        p95=within(position.get("p95"), 0.05),
        maximum=within(position.get("maximum"), 0.05),
        walls_and_doors=walls["harm_passed"],
    )
    for name, key in (("pieces_rms", "rms_harm"), ("each_piece", "max_piece_harm")):
        result[name] = within(pieces["translation_m"][key], 0.01) and within(
            pieces["rotation_deg"][key], 0.5
        )
    return result


def score_home(root, inputs, rows, item):
    layout, stress = item
    home, pictures, world, times, digest = read_home(root / layout, stress, inputs[layout])
    keys, truth = [dict(target_ns=t, rgb_ns=t) for t in times], dict(zip(times, world))
    result = []
    for row in (r for r in rows if r["layout"] == layout):
        path, graph = row["baseline"], row["graph"]
        if row["input_sha256"] != digest or path != drift(
            world, [home["geometry_seed"], row["seed"]]
        ):
            raise ValueError("Prediction belongs to other pictures or another path")
        score = revisit_score.evaluate(
            times,
            keys,
            path,
            graph["poses"],
            row["recognition"]["pairs"],
            graph["selected"],
            truth.get,
        )
        walls = revisit_walls.compare(
            home["walls_xz_m"],
            home["doors_xz_m"],
            [(z, c) for _, z, c in pictures],
            path,
            graph["poses"],
            world[0],
        )
        result.append(
            dict(
                layout=layout,
                seed=row["seed"],
                status=graph["status"],
                unchanged=graph["poses"] == path,
                score=score,
                walls=walls,
                strict_limits=limits(score, walls),
            )
        )
    return result


def check_roster(rows, split, seeds=SEEDS):
    expected = [(layout, seed) for layout in roster(split) for seed in seeds]
    if [(row["layout"], row["seed"]) for row in rows] != expected:
        raise ValueError("Walks are missing, doubled or not in the agreed order")


def summary(rows, split):
    """Declared before the held-out run: see protocol version 3, Test B, on #239."""
    check_roster(rows, split)
    stress_homes = roster(split)
    ordinary = [r for r in rows if not stress_homes[r["layout"]]]
    stress = [r for r in rows if stress_homes[r["layout"]]]
    values = [v for r in rows for v in r["walls"]["harm"].values()]
    if not all(math.isfinite(v) for v in values):
        raise ValueError("Walls were not scored")

    def name(found):
        return [f"{r['layout']} seed {r['seed']}" for r in found]

    def wrong(row):
        accepted = row["score"]["revisit_verdict"]["accepted"]
        return accepted["false"] or accepted["unscored"]

    gain = -sum(r["walls"]["harm"]["recall"] for r in ordinary) / len(ordinary)
    failures = dict(
        harmed=name(r for r in ordinary if max(r["walls"]["harm"].values()) > 0.05),
        newly_closed_doorway=name(r for r in ordinary if r["walls"]["newly_closed_doors"]),
        false_or_unscored_match=name(r for r in rows if wrong(r)),
        stress_changed=name(
            r
            for r in stress
            if not r["unchanged"] or any(r["score"]["revisit_verdict"]["applied"].values())
        ),
    )
    return dict(
        split=split,
        ordinary=len(ordinary),
        stress=len(stress),
        corrected=sum(not r["unchanged"] for r in ordinary),
        mean_recall_gain=gain,
        **failures,
        passed=gain >= 0.1
        and len(failures["harmed"]) * 10 <= len(ordinary)
        and not any(found for rule, found in failures.items() if rule != "harmed"),
        # A separate reading of the stricter limits of version 2; no part of `passed`.
        strict_failures={
            f"{r['layout']} seed {r['seed']}": [k for k, ok in r["strict_limits"].items() if not ok]
            for r in rows
            if not all(r["strict_limits"].values())
        },
    )


def provenance(*extra):
    import cv2
    import numpy as np
    import scipy

    modules = (
        fixture,
        homes,
        plan_score,
        revisit_score,
        revisit_verdict,
        revisit_walls,
        rgbd_dev_score,
        observed_walls,
        revisit,
        revisit_graph,
        *extra,
    )
    return dict(
        schema_version=1,
        tools_commit=rgbd_export.tools_revision(__file__, *(m.__file__ for m in modules)),
        implementation_sha256={
            Path(file).name: rgbd_export.digest(file)
            for file in (__file__, *(m.__file__ for m in modules))
        },
        opencv_version=cv2.__version__,
        numpy_version=np.__version__,
        scipy_version=scipy.__version__,
    )


def main():
    run(__doc__, lock_home, predict_home, score_home, summary)


def run(about, lock_home, predict_home, score_home, summary, seeds=SEEDS, modules=()):
    """Three commands. The output hash of each is published before the next one starts."""
    parser = argparse.ArgumentParser(description=about)
    parser.add_argument("step", choices=("lock", "predict", "score"))
    parser.add_argument("homes", type=Path, help="Directory with one home per layout")
    parser.add_argument("output", type=Path, help="New JSON file")
    parser.add_argument("--split", choices=("development", "heldout"), default="development")
    parser.add_argument("--previous", type=Path, help="Output of the step before")
    parser.add_argument("--previous-sha256", help="Its published hash")
    parser.add_argument("--workers", type=int, default=1)
    args = parser.parse_args()
    if (args.step != "lock") != bool(args.previous and args.previous_sha256):
        parser.error("predict and score need --previous and --previous-sha256, lock neither")
    result, homes = provenance(*modules) | dict(split=args.split), roster(args.split)
    if args.step == "lock":
        work = partial(lock_home, args.homes)
    else:
        saved = json.loads(revisit.checked_bytes(args.previous, args.previous_sha256))
        if any(saved[key] != result[key] for key in result):
            raise ValueError("Step before used another split, tool or library version")
        if saved["step"] != {"predict": "lock", "score": "predict"}[args.step]:
            raise ValueError("Steps are out of order")
        if list(saved["inputs"]) != list(homes):
            raise ValueError("Homes are missing or not in the agreed order")
        result |= dict(previous_sha256=args.previous_sha256, inputs=saved["inputs"])
        work = partial(predict_home, args.homes, saved["inputs"])
        if args.step == "score":
            check_roster(saved["walks"], args.split, seeds)
            work = partial(score_home, args.homes, saved["inputs"], saved["walks"])
    result["step"] = args.step
    with args.output.open("x", encoding="utf-8") as stream:
        with ProcessPoolExecutor(args.workers) as pool:
            done = list(pool.map(work, homes.items()))
        if args.step == "lock":
            result["inputs"] = dict(zip(homes, done, strict=True))
        else:
            result["walks"] = [row for home in done for row in home]
            check_roster(result["walks"], args.split, seeds)
        if args.step == "score":
            result["summary"] = summary(result["walks"], args.split)
            print(json.dumps(result["summary"], indent=2))
        json.dump(result, stream, allow_nan=False)
        stream.write("\n")
    print(rgbd_export.digest(args.output))


if __name__ == "__main__":
    main()
