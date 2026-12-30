"""Secondary gravity-aligned rigid shape diagnostic, never a reconstruction correction."""

import argparse
import json
import math
from pathlib import Path

from tools.evaluation.plan_score import plan_report
from tools.evaluation.pose import (
    angle_error,
    load_overrides,
    metric,
    multiply,
    pose_report,
    position,
)
from tools.evaluation.surface_score import read_ply
from tools.evaluation.surface_score import report as surface_report


def apply(matrix, point):
    return tuple(sum(a * b for a, b in zip(row, (*point, 1))) for row in matrix[:3])


def fit_rigid_yaw(estimated, truth):
    """Fixed-scale, proper yaw/translation from paired independent metric anchors."""
    if len(estimated) != len(truth) or len(truth) < 2:
        raise ValueError("At least two matched anchor positions required")
    if not all(
        len(p) == 3 and all(math.isfinite(x) for x in p) for p in list(estimated) + list(truth)
    ):
        raise ValueError("Invalid matched positions")
    e = tuple(sum(p[i] for p in estimated) / len(estimated) for i in range(3))
    t = tuple(sum(p[i] for p in truth) / len(truth) for i in range(3))
    a = [(p[0] - e[0], p[2] - e[2]) for p in estimated]
    b = [(p[0] - t[0], p[2] - t[2]) for p in truth]
    if min(sum(x * x + z * z for x, z in a), sum(x * x + z * z for x, z in b)) < 0.01:
        raise ValueError("Alignment anchors have insufficient horizontal spread")
    cross = sum(x * v - z * u for (x, z), (u, v) in zip(a, b))
    dot = sum(x * u + z * v for (x, z), (u, v) in zip(a, b))
    if math.hypot(cross, dot) < 1e-8:
        raise ValueError("Degenerate rigid yaw fit")
    angle = math.atan2(cross, dot)
    c, s = math.cos(angle), math.sin(angle)
    # Gravity is unchanged. The horizontal rotation has determinant +1.
    matrix = [[c, 0, -s, 0], [0, 1, 0, 0], [s, 0, c, 0], [0, 0, 0, 1]]
    moved = apply(matrix, e)
    for i in range(3):
        matrix[i][3] = t[i] - moved[i]
    return matrix


def fit_from_poses(manifest, estimates, pose_ids):
    if len(pose_ids) < 2 or len(set(pose_ids)) != len(pose_ids):
        raise ValueError("Select distinct independent alignment pose IDs")
    frames = {f["pose_id"]: f for f in manifest["frames"]}
    if len(frames) != len(manifest["frames"]) or len({f["segment"] for f in frames.values()}) != 1:
        raise ValueError("One anchor segment required")
    pairs = []
    for i in pose_ids:
        if i not in frames:
            raise ValueError("Unknown fitting pose ID")
        f = frames[i]
        e = estimates.get((f["segment"], i))
        if e is None:
            raise ValueError("Missing estimated fitting pose")
        pairs.append((position(e["camera_to_anchor"]), position(f["camera_to_anchor"])))
    return fit_rigid_yaw([a for a, _ in pairs], [b for _, b in pairs])


def pose_subset(manifest, estimates, fit_ids, matrix):
    absolute, aligned, absolute_angle, aligned_angle = [], [], [], []
    wifi_absolute, wifi_aligned = [], []
    previous = None
    expected = 0
    expected_wifi = 0
    for f in manifest["frames"]:
        wifi_link = previous is None or f["position_xyz_m"] != previous
        previous = f["position_xyz_m"]
        if f["pose_id"] in fit_ids:
            continue
        expected += 1
        expected_wifi += wifi_link
        e = estimates.get((f["segment"], f["pose_id"]))
        if e is None:
            continue
        truth = f["camera_to_anchor"]
        predicted = e["camera_to_anchor"]
        shifted = multiply(matrix, predicted)
        absolute.append(math.dist(position(truth), position(predicted)))
        aligned.append(math.dist(position(truth), position(shifted)))
        absolute_angle.append(angle_error(truth, predicted))
        aligned_angle.append(angle_error(truth, shifted))
        if wifi_link:
            x, _, z = position(truth)
            px, _, pz = position(predicted)
            ax, _, az = position(shifted)
            wifi_absolute.append(math.hypot(x - px, z - pz))
            wifi_aligned.append(math.hypot(x - ax, z - az))
    return dict(
        expected_nonfit_poses=expected,
        expected_nonfit_wifi_links=expected_wifi,
        absolute_translation_m=metric(absolute),
        aligned_translation_m=metric(aligned),
        absolute_rotation_deg=metric(absolute_angle),
        aligned_rotation_deg=metric(aligned_angle),
        absolute_wifi_horizontal_m=metric(wifi_absolute),
        aligned_wifi_horizontal_m=metric(wifi_aligned),
    )


def compare(fixture, overrides, fit_ids, *, surface=None, plan=None, thresholds=(0.1, 0.2)):
    manifest, estimates = load_overrides(fixture, overrides)
    matrix = fit_from_poses(manifest, estimates, fit_ids)
    if len(fit_ids) >= len(manifest["frames"]):
        raise ValueError("Reserve non-fitting poses for secondary comparison")
    result = dict(
        interpretation="secondary gravity-aligned shape diagnostic only; not a pose correction",
        fit_pose_ids=fit_ids,
        estimated_to_truth_matrix=matrix,
        absolute_pose_all=pose_report(fixture, overrides),
        nonfit_pose_comparison=pose_subset(manifest, estimates, set(fit_ids), matrix),
    )
    if surface is not None:
        points = read_ply(surface)
        result["absolute_surface"] = dict(
            alignment="none", **surface_report(fixture, points, thresholds)
        )
        result["aligned_surface"] = dict(
            alignment="secondary_gravity_rigid",
            **surface_report(fixture, [apply(matrix, p) for p in points], thresholds),
        )
    if plan is not None:
        data = json.loads(Path(plan).read_text())
        route = [(x, z) for x, _, z in manifest["route_xyz_m"]]

        def shifted(lines):
            return [
                tuple((a[0], a[2]) for a in (apply(matrix, (x, 0, z)) for x, z in line))
                for line in lines
            ]

        truth = (manifest["walls_xz_m"], manifest["doors_xz_m"], route)
        result["absolute_plan"] = dict(
            alignment="none", **plan_report(*truth, data["walls_xz_m"], data["doors_xz_m"])
        )
        result["aligned_plan"] = dict(
            alignment="secondary_gravity_rigid",
            **plan_report(*truth, shifted(data["walls_xz_m"]), shifted(data["doors_xz_m"])),
        )
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("overrides", type=Path)
    parser.add_argument("--fit-pose", type=int, action="append", required=True)
    parser.add_argument("--surface", type=Path)
    parser.add_argument("--plan", type=Path)
    args = parser.parse_args()
    print(
        json.dumps(
            compare(
                args.fixture, args.overrides, args.fit_pose, surface=args.surface, plan=args.plan
            ),
            indent=2,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
