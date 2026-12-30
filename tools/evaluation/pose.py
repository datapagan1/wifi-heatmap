"""Inject and score synthetic metric trajectory drift without changing capture truth."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import statistics

from tools.reconstruction.colmap import check_inverse, quaternion
from tools.evaluation.fixture import dot, pose, validate_geometry


def load_fixture(directory):
    path = Path(directory) / "fixture.json"
    payload = path.read_bytes()
    manifest = json.loads(payload)
    validate_geometry(manifest)
    seen = set()
    for f in manifest["frames"]:
        key = (f["segment"], f["pose_id"])
        if key in seen:
            raise ValueError("Duplicate fixture pose identity")
        seen.add(key)
        check_inverse(f["camera_to_anchor"], f["anchor_to_camera"])
    return manifest, hashlib.sha256(payload).hexdigest()


def generate_drift(directory, output, translation_m, yaw_deg):
    if not (math.isfinite(translation_m) and translation_m >= 0 and math.isfinite(yaw_deg)):
        raise ValueError("Drift translation must be nonnegative and yaw finite")
    directory, output = Path(directory), Path(output)
    if output.resolve().is_relative_to(directory.resolve()):
        raise ValueError("Override output must be outside fixture")
    manifest, digest = load_fixture(directory)
    route = manifest["route_xyz_m"]
    total = sum(math.dist(a, b) for a, b in zip(route, route[1:]))
    if total <= 0:
        raise ValueError("No walked path for drift injection")
    estimates = []
    previous = None
    distance = 0.0
    for f in manifest["frames"]:
        position = f["position_xyz_m"]
        if previous is not None:
            distance += math.dist(previous, position)
        previous = position
        fraction = distance / total
        # A controlled world-space smoothly accumulating displacement, not
        # a claim about ARCore's drift distribution. Same for views at one point.
        displacement = (translation_m * 0.8 * fraction, 0, -translation_m * 0.6 * fraction)
        estimated = tuple(a + b for a, b in zip(position, displacement))
        _, c2a, a2c = pose(estimated, f["yaw_deg"] + yaw_deg * fraction, f["pitch_deg"])
        estimates.append(
            dict(
                segment=f["segment"],
                pose_id=f["pose_id"],
                camera_to_anchor=c2a,
                anchor_to_camera=a2c,
            )
        )
    data = dict(
        schema_version=1,
        fixture_sha256=digest,
        layout=manifest.get("layout", "development"),
        model="linear_walking_distance",
        final_translation_m=translation_m,
        final_yaw_deg=yaw_deg,
        poses=estimates,
    )
    with output.open("x", encoding="utf-8") as stream:
        json.dump(data, stream, indent=2)
        stream.write("\n")
    return dict(poses=len(estimates), final_translation_m=translation_m, final_yaw_deg=yaw_deg)


def load_overrides(directory, path):
    manifest, digest = load_fixture(directory)
    data = json.loads(Path(path).read_text())
    if (
        data.get("schema_version") != 1
        or data.get("fixture_sha256") != digest
        or data.get("layout") != manifest.get("layout", "development")
    ):
        raise ValueError("Override source fixture mismatch")
    keys = {(f["segment"], f["pose_id"]) for f in manifest["frames"]}
    estimates = {}
    for f in data["poses"]:
        key = (f["segment"], f["pose_id"])
        if key not in keys or key in estimates:
            raise ValueError("Unknown or duplicate estimated pose")
        check_inverse(f["camera_to_anchor"], f["anchor_to_camera"])
        estimates[key] = f
    return manifest, estimates


def metric(values):
    if not values:
        return dict(count=0, rmse=None, median=None, p90=None, max=None)
    values = sorted(values)
    return dict(
        count=len(values),
        rmse=math.sqrt(sum(v * v for v in values) / len(values)),
        median=statistics.median(values),
        p90=values[math.ceil(0.9 * len(values)) - 1],
        max=values[-1],
    )


def position(matrix):
    return tuple(row[3] for row in matrix[:3])


def angle_error(a, b):
    # q and -q represent the same proper rotation.
    return math.degrees(2 * math.acos(min(1.0, abs(dot(quaternion(a), quaternion(b))))))


def multiply(a, b):
    columns = list(zip(*b))
    return [[dot(row, col) for col in columns] for row in a]


def pose_report(directory, overrides):
    manifest, estimates = load_overrides(directory, overrides)
    ate, orientation, rpe, rpe_rotation, wifi_error = [], [], [], [], []
    previous = None
    previous_estimate = None
    wifi_samples = 0
    pair_count = 0
    for f in manifest["frames"]:
        key = (f["segment"], f["pose_id"])
        estimate = estimates.get(key)
        # One synthetic Wi-Fi sample at the phone position per route stop.
        # No invented signal measurements; this measures spatial association only.
        wifi_link = previous is None or f["position_xyz_m"] != previous["position_xyz_m"]
        if wifi_link:
            wifi_samples += 1
        if previous is not None and f["segment"] == previous["segment"]:
            pair_count += 1
        if estimate is not None:
            truth = f["camera_to_anchor"]
            predicted = estimate["camera_to_anchor"]
            ate.append(math.dist(position(truth), position(predicted)))
            orientation.append(angle_error(truth, predicted))
            if wifi_link:
                x, _, z = position(truth)
                px, _, pz = position(predicted)
                wifi_error.append(math.hypot(x - px, z - pz))
            # Never bridge missing poses or different anchor segments.
            if (
                previous is not None
                and previous_estimate is not None
                and f["segment"] == previous["segment"]
            ):
                relative_truth = multiply(previous["anchor_to_camera"], truth)
                relative_estimate = multiply(previous_estimate["anchor_to_camera"], predicted)
                rpe.append(math.dist(position(relative_truth), position(relative_estimate)))
                rpe_rotation.append(angle_error(relative_truth, relative_estimate))
        previous, previous_estimate = f, estimate
    return dict(
        layout=manifest.get("layout", "development"),
        expected_poses=len(manifest["frames"]),
        matched_poses=len(ate),
        absolute_translation_m=metric(ate),
        absolute_rotation_deg=metric(orientation),
        expected_consecutive_pairs=pair_count,
        consecutive_translation_m=metric(rpe),
        consecutive_rotation_deg=metric(rpe_rotation),
        expected_wifi_pose_links=wifi_samples,
        wifi_horizontal_projection_m=metric(wifi_error),
        alignment="none",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subs = parser.add_subparsers(dest="action", required=True)
    drift = subs.add_parser("inject")
    drift.add_argument("fixture", type=Path)
    drift.add_argument("output", type=Path)
    drift.add_argument("--translation-m", type=float, required=True)
    drift.add_argument("--yaw-deg", type=float, required=True)
    score = subs.add_parser("score")
    score.add_argument("fixture", type=Path)
    score.add_argument("overrides", type=Path)
    args = parser.parse_args()
    result = (
        generate_drift(args.fixture, args.output, args.translation_m, args.yaw_deg)
        if args.action == "inject"
        else pose_report(args.fixture, args.overrides)
    )
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
