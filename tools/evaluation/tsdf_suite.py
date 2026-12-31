"""Reproduce the fixed synthetic CPU TSDF and wall-proposal cost benchmark on Linux."""

import argparse
import json
import os
import platform
import subprocess
import sys
from pathlib import Path

from tools.evaluation.homes import DEVELOPMENT_SEEDS, HELDOUT_SEEDS
from tools.evaluation.suite_summary import summarize

BOUNDS = (-5, -0.4, -5, 7, 3.4, 7)
SETTINGS = ("--voxel", ".15", "--truncation", ".30", "--min-weight", ".7")
CONDITIONS = ("truth", "drift")

# Each module gets a fresh interpreter, so the process peak is not cumulative across homes.
TIMED = """
import json, resource, runpy, sys, time
path, mod = sys.argv[1:3]
sys.argv = [mod, *sys.argv[3:]]
start = time.monotonic()
runpy.run_module(mod, run_name="__main__")
with open(path, "x") as f:
    json.dump(dict(seconds=time.monotonic()-start,
                   peak_rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss),f)
"""


def load(path):
    return json.loads(path.read_text())


def observed_route(poses):
    route = []
    for pose in poses:
        position = [row[3] for row in pose["camera_to_anchor"][:3]]
        if not route or position != route[-1]:
            route.append(position)
    return route


def stage(home, name, module, *args):
    log = home / f"{name}.stdout"
    cost = home / f"{name}-cost.json"
    with log.open("x") as output:
        subprocess.run(
            [sys.executable, "-c", TIMED, str(cost), module, *map(str, args)],
            stdout=output,
            check=True,
            env={**os.environ, "PYTHONHASHSEED": "0"},
        )
    return load(cost)


def home_run(home, seed):
    home.mkdir()
    fixture = home / "fixture"
    stage(
        home,
        "fixture",
        "tools.evaluation.fixture",
        fixture,
        "--layout",
        f"random-{seed}",
        "--empty",
        "--width",
        "64",
        "--height",
        "48",
    )
    manifest = load(fixture / "fixture.json")
    drift = home / "drift.json"
    stage(
        home,
        "inject",
        "tools.evaluation.pose",
        "inject",
        fixture,
        drift,
        "--translation-m",
        ".5",
        "--yaw-deg",
        "6",
    )
    stage(home, "pose-score-drift", "tools.evaluation.pose", "score", fixture, drift)
    results = {}
    for name in CONDITIONS:
        poses = manifest["frames"] if name == "truth" else load(drift)["poses"]
        route = home / f"route-{name}.json"
        route.write_text(json.dumps({"route_xyz_m": observed_route(poses)}))
        ply, plan = home / f"surface-{name}.ply", home / f"plan-{name}.json"
        tsdf_cost = stage(
            home,
            f"tsdf-{name}",
            "tools.reconstruction.tsdf",
            fixture,
            ply,
            "--bounds",
            *BOUNDS,
            *SETTINGS,
            *(["--pose-overrides", drift] if name == "drift" else []),
        )
        wall_cost = stage(
            home,
            f"walls-{name}",
            "tools.reconstruction.wall_proposals",
            ply,
            plan,
            "--floor-y",
            0,
            "--route",
            route,
        )
        stage(home, f"surface-score-{name}", "tools.evaluation.surface_score", fixture, ply)
        stage(home, f"plan-score-{name}", "tools.evaluation.plan_score", fixture, plan)
        results[name] = dict(
            tsdf=tsdf_cost,
            walls=wall_cost,
            surface_bytes=ply.stat().st_size,
            plan_bytes=plan.stat().st_size,
            pose_error=load(home / "pose-score-drift.stdout") if name == "drift" else None,
            surface=load(home / f"surface-score-{name}.stdout"),
            plan=load(home / f"plan-score-{name}.stdout"),
        )
        print(f"{seed} {name}: {tsdf_cost}, {wall_cost}", flush=True)
    return results


def run(output):
    if sys.platform != "linux":
        raise ValueError("This benchmark reports Linux ru_maxrss in KiB")
    output = Path(output).resolve()
    output.mkdir()
    homes = {
        seed: home_run(output / str(seed), seed) for seed in (*DEVELOPMENT_SEEDS, *HELDOUT_SEEDS)
    }
    summaries = {
        split: {
            name: summarize(
                split,
                [homes[seed][name]["surface"] for seed in seeds],
                [homes[seed][name]["plan"] for seed in seeds],
            )
            for name in CONDITIONS
        }
        for split, seeds in (("development", DEVELOPMENT_SEEDS), ("heldout", HELDOUT_SEEDS))
    }
    with (output / "summary.json").open("x") as f:
        json.dump(
            dict(
                system=platform.platform(),
                python=platform.python_version(),
                bounds_m=BOUNDS,
                tsdf_settings=SETTINGS,
                note="Truth poses have zero error by construction; null is not an estimated pose score. "
                "Costs exclude interpreter startup, include module imports, and are not phone metrics.",
                homes=homes,
                summaries=summaries,
            ),
            f,
            indent=2,
            allow_nan=False,
        )
        f.write("\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="New directory for all 12 homes and summary")
    run(parser.parse_args().output)


if __name__ == "__main__":
    main()
