"""Locked synthetic endpoint-factor comparison (#239); no alignment or phone default."""

import argparse
import json
import platform
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

from tools.evaluation.fixture import pose
from tools.evaluation.pose import load_fixture, metric, pose_report
from tools.evaluation.tsdf_suite import BOUNDS, SETTINGS, load, observed_route, stage
from tools.reconstruction.loop_position import smooth_loop

SEEDS = tuple(range(42000, 42006))
SHAPES = ("truth", "linear", "nonlinear", "step", "heading")


def inject(frames, shape):
    truth = np.array([f["position_xyz_m"] for f in frames], dtype=float)
    steps = np.diff(truth, axis=0)
    distance = np.r_[0.0, np.cumsum(np.linalg.norm(steps, axis=1))]
    fraction = distance / distance[-1]
    positions = truth.copy()
    yaw_error = np.zeros(len(truth))
    if shape in ("linear", "nonlinear"):
        positions += fraction[:, None] * np.array([0.4, 0, -0.3])
        yaw_error = 6 * fraction
        if shape == "nonlinear":
            positions[:, 0] += 0.2 * np.sin(2 * np.pi * fraction)
            positions[:, 2] += 0.15 * np.sin(np.pi * fraction)
    elif shape == "step":
        positions[fraction >= 0.35, 0] += 0.5
    elif shape == "heading":
        yaw_error = 6 * fraction
        # Same yaw sign as fixture.pose: +yaw turns forward (-z) toward +x.
        yaw = np.deg2rad((yaw_error[:-1] + yaw_error[1:]) / 2)
        x, y, z = steps.T
        rotated = np.column_stack(
            (np.cos(yaw) * x - np.sin(yaw) * z, y, np.sin(yaw) * x + np.cos(yaw) * z)
        )
        positions[1:] = truth[0] + np.cumsum(rotated, axis=0)
    elif shape != "truth":
        raise ValueError("Unknown drift shape")
    return positions, yaw_error


def correct(positions, displacement, method):
    if method == "raw":
        return positions.copy()
    if method == "hard":
        # Synthetic walking frames are equally spaced in time.
        innovation = displacement - (positions[-1] - positions[0])
        return positions + np.linspace(0, 1, len(positions))[:, None] * innovation
    if method == "soft":
        step = np.maximum(np.linalg.norm(np.diff(positions, axis=0), axis=1), 0.001)
        q = np.tile((0.25 * step / step.sum())[:, None], (1, 3))
        return smooth_loop(positions, q, displacement, np.full(3, 0.01))["positions_m"]
    raise ValueError("Unknown correction")


def overrides(manifest, digest, positions, yaw_error):
    rows = []
    for frame, point, yaw in zip(manifest["frames"], positions, yaw_error, strict=True):
        _, c2a, a2c = pose(point.tolist(), frame["yaw_deg"] + float(yaw), frame["pitch_deg"])
        rows.append(
            dict(
                segment=frame["segment"],
                pose_id=frame["pose_id"],
                camera_to_anchor=c2a,
                anchor_to_camera=a2c,
            )
        )
    return dict(schema_version=1, fixture_sha256=digest, layout=manifest["layout"], poses=rows)


def case(folder, fixture, manifest, digest, positions, yaw, correction, displacement):
    folder.mkdir()
    corrected = correct(positions, displacement, correction)
    data = overrides(manifest, digest, corrected, yaw)
    path = folder / "poses.json"
    path.write_text(json.dumps(data))
    route = folder / "route.json"
    route.write_text(json.dumps({"route_xyz_m": observed_route(data["poses"])}))
    cloud, plan = folder / "surface.ply", folder / "plan.json"
    tsdf = stage(
        folder,
        "tsdf",
        "tools.reconstruction.tsdf",
        fixture,
        cloud,
        "--bounds",
        *BOUNDS,
        *SETTINGS,
        "--pose-overrides",
        path,
    )
    walls = stage(
        folder,
        "walls",
        "tools.reconstruction.wall_proposals",
        cloud,
        plan,
        "--floor-y",
        0,
        "--route",
        route,
    )
    stage(folder, "surface-score", "tools.evaluation.surface_score", fixture, cloud)
    stage(folder, "plan-score", "tools.evaluation.plan_score", fixture, plan)
    result = pose_report(fixture, path)
    errors = np.linalg.norm(
        corrected - np.array([f["position_xyz_m"] for f in manifest["frames"]]), axis=1
    )
    result.update(
        intermediate_translation_m=metric(errors[1:-1].tolist()),
        endpoint_translation_m=float(errors[-1]),
    )
    report = dict(
        pose=result,
        surface=load(folder / "surface-score.stdout"),
        plan=load(folder / "plan-score.stdout"),
        tsdf=tsdf,
        walls=walls,
    )
    (folder / "result.json").write_text(json.dumps(report, indent=2, allow_nan=False))
    return report


def home_run(output, seed):
    home = output / str(seed)
    home.mkdir()
    results = {}
    for profile in ("walking-return", "walking"):
        fixture = home / profile
        stage(
            home,
            profile,
            "tools.evaluation.fixture",
            fixture,
            "--layout",
            f"random-{seed}",
            "--width",
            64,
            "--height",
            48,
            "--camera",
            profile,
        )
        manifest, digest = load_fixture(fixture)
        for shape in SHAPES if profile == "walking-return" else ("truth",):
            positions, yaw = inject(manifest["frames"], shape)
            name = shape if profile == "walking-return" else "open-false-mark"
            for observation in ("zero", "wrong") if profile == "walking-return" else ("zero",):
                displacement = np.array([0.2 if observation == "wrong" else 0.0, 0.0, 0.0])
                for method in ("raw", "hard", "soft"):
                    if method == "raw" and observation == "wrong":
                        continue  # observation cannot affect raw.
                    key = f"{name}-{observation}-{method}"
                    results[key] = case(
                        home / key, fixture, manifest, digest, positions, yaw, method, displacement
                    )
                    print(seed, key, flush=True)
    (home / "results.json").write_text(json.dumps(results, indent=2, allow_nan=False))
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--workers", type=int, default=1)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir()
    with ProcessPoolExecutor(max_workers=args.workers) as executor:
        futures = {seed: executor.submit(home_run, output, seed) for seed in SEEDS}
        homes = {seed: future.result() for seed, future in futures.items()}
    (output / "summary.json").write_text(
        json.dumps(
            dict(
                system=platform.platform(),
                python=platform.python_version(),
                numpy=np.__version__,
                bounds_m=BOUNDS,
                tsdf_settings=SETTINGS,
                homes=homes,
            ),
            indent=2,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
