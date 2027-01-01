"""Experimental place recognition for the revisit benchmark (#239). Proposes, never corrects.

Reads pictures, measured depth and a loop-free chain, never a reference path. Pictures
cannot tell two equal rooms apart, so every match must also fit the distance walked.
All limits are provisional until they are frozen on development data.
"""

import argparse
import hashlib
import json
import re
from pathlib import Path

from tools.reconstruction import rgbd_chain, rgbd_export
from tools.reconstruction.rgbd_odometry import weak_spread
from tools.reconstruction.stereo_vo import mutual_ratio, project, relative_pose, rigid

LIMITS = dict(
    gap_ns=20_000_000_000,
    sift_contrast=0.02,
    depth_range_m=(0.6, 6.0),
    depth_step_m=0.10,
    ray_px=0.25,
    neighbour_m=0.08,
    neighbour_deg=4.0,
    min_inliers=30,
    weak_spread=0.03,
    depth_error_m=0.15,
    jump_share=0.10,
    jump_m=1.5,
    turn_deg_per_m=3.0,
    turn_deg=20.0,
    group_m=0.25,
    group_deg=6.0,
)


def difference(a, b):
    """Metres and degrees between two rigid transforms."""
    import numpy as np

    e = np.linalg.inv(a) @ b
    cosine = np.clip((np.trace(e[:3, :3]) - 1) / 2, -1, 1)
    return float(np.linalg.norm(e[:3, 3])), float(np.degrees(np.arccos(cosine)))


def frame(gray, depth_m, k, distortion=None):
    """SIFT on the original picture; only point coordinates are undistorted.

    Depth is the median of the measured pixels within 2 px, not the exact pixel as in the
    dense odometry: sparse depth rarely has a value exactly at a feature. A depth step or
    a value out of range gives no depth.
    """
    import cv2
    import numpy as np

    sift = cv2.SIFT_create(2000, contrastThreshold=LIMITS["sift_contrast"])
    keys, descriptors = sift.detectAndCompute(gray, None)
    raw = np.array([key.pt for key in keys], dtype=float).reshape(-1, 2)
    k = np.asarray(k, dtype=float)
    size = gray.shape[::-1]
    if descriptors is None:
        return dict(pixels=raw, points=np.empty((0, 3)), descriptors=[], k=k, size=size)
    rays = cv2.undistortPoints(raw[:, None], k, distortion)[:, 0]
    rays = np.column_stack((rays, np.ones(len(rays))))
    back = cv2.projectPoints(rays, np.zeros(3), np.zeros(3), k, distortion)[0][:, 0]
    good = np.linalg.norm(back - raw, axis=1) <= LIMITS["ray_px"]
    raw, rays, descriptors = raw[good], rays[good], descriptors[good]
    low, high = LIMITS["depth_range_m"]
    z = np.full(len(raw), np.nan)
    for n, (u, v) in enumerate(np.floor(raw + 0.5).astype(int)):
        near = depth_m[max(0, v - 2) : v + 3, max(0, u - 2) : u + 3]
        near = near[near > 0]
        if len(near) >= 3 and np.ptp(near) <= LIMITS["depth_step_m"]:
            if low <= near.min() and near.max() <= high:
                z[n] = np.median(near)
    return dict(
        pixels=project(rays, k), points=rays * z[:, None], descriptors=descriptors, k=k, size=size
    )


def match(a, b):
    """Pose of camera b in camera a, in metres from a's measured depth, or a refusal."""
    import numpy as np

    pairs = [
        (i, j)
        for i, j in mutual_ratio(a["descriptors"], b["descriptors"])
        if np.isfinite(a["points"][i]).all()
    ]
    if not pairs:
        return None, dict(matches=0, inliers=0, reason="too_few_matches")
    i, j = np.array(pairs).T
    transform, info = relative_pose(a["points"][i], b["pixels"][j], b["k"])
    if transform is None:
        return None, info
    moved = a["points"][i] @ transform[:3, :3].T + transform[:3, 3]
    error = np.linalg.norm(project(moved, b["k"]) - b["pixels"][j], axis=1)
    good = (moved[:, 2] > 0) & (error < 2)
    info["weak_spread"] = min(
        weak_spread(a["pixels"][i][good], *a["size"]), weak_spread(b["pixels"][j][good], *b["size"])
    )
    if info["inliers"] < LIMITS["min_inliers"]:
        return None, dict(info, reason="too_few_inliers")
    if info["weak_spread"] < LIMITS["weak_spread"]:
        return None, dict(info, reason="concentrated_support")
    # The later picture measured depth as well. It has to see the points where they land.
    depth_error = np.abs(moved[good, 2] - b["points"][j][good, 2])
    depth_error = depth_error[np.isfinite(depth_error)]
    info["depth_checked"] = len(depth_error)
    info["depth_error_m"] = float(np.median(depth_error)) if len(depth_error) else None
    if not len(depth_error) or info["depth_error_m"] > LIMITS["depth_error_m"]:
        return None, dict(info, reason="depth_disagrees")
    return np.linalg.inv(transform), dict(info, reason=None)


def group(rows, disagreement, walked):
    """One group per connected piece of evidence; a contradiction refuses the whole group.

    Two matches agree if the chain between them explains their difference as ordinary
    drift. Matches that use the same or a neighbouring picture, in either role, are never
    independent, so they share a group. All matches of a group must agree.
    """

    def agree(a, b):
        walk = sum(abs(walked[a[key]] - walked[b[key]]) for key in ("earlier", "later"))
        metres, degrees = disagreement(a, b)
        drift_m = min(LIMITS["jump_m"], LIMITS["jump_share"] * walk)
        drift_deg = min(LIMITS["turn_deg"], LIMITS["turn_deg_per_m"] * walk)
        return metres <= LIMITS["group_m"] + drift_m and degrees <= LIMITS["group_deg"] + drift_deg

    def linked(a, b):
        ends = [[row["earlier"], row["later"]] for row in (a, b)]
        return min(abs(m - n) for m in ends[0] for n in ends[1]) <= 1

    left, count = list(rows), 0
    while left:
        members = [left.pop(0)]
        for a in members:
            joined = [b for b in left if linked(a, b) or agree(a, b)]
            left = [b for b in left if b not in joined]
            members += joined
        consistent = all(agree(a, b) for a in members for b in members)
        for row in members:
            row.update(group=count) if consistent else row.update(reason="conflicting_matches")
        count += consistent
    return count


def recognize(frames, times_ns, poses):
    """All pairs of key pictures far enough apart, also those that cannot be matched.

    `frames` holds a frame or the reason why there is none, `times_ns` the picture time or
    the scheduled time of a missing one, `poses` the loop-free chain or None.
    """
    import numpy as np

    if not len(frames) == len(times_ns) == len(poses):
        raise ValueError("Frames, times and chain poses must have the same length")
    rgbd_chain.timestamps(times_ns)
    poses = [None if p is None else rigid(p) for p in poses]
    known = [i for i, p in enumerate(poses) if p is not None]
    walked = dict.fromkeys(known[:1], 0.0)
    for a, b in zip(known, known[1:]):
        walked[b] = walked[a] + difference(poses[a], poses[b])[0]
    found, rows = {}, []
    for j, later in enumerate(times_ns):
        for i in range(j):
            if later - times_ns[i] < LIMITS["gap_ns"]:
                break
            row = dict(earlier=i, later=j)
            rows.append(row)
            missing = next((frames[n] for n in (i, j) if isinstance(frames[n], str)), None)
            if missing or i not in walked or j not in walked:
                row.update(reason=missing or "no_chain_pose")
                continue
            transform, info = match(frames[i], frames[j])
            row.update(info)
            if transform is not None:
                found[i, j] = transform
                row.update(later_in_earlier=transform.tolist(), metric_scale=True)

    def relative(a, b):
        return np.linalg.inv(poses[a]) @ poses[b]

    def disagreement(row, other):
        """Compare two matches through the chain between their pictures."""
        (i, j), (a, b) = ((r["earlier"], r["later"]) for r in (row, other))
        return difference(found[i, j], relative(i, a) @ found[a, b] @ relative(b, j))

    def neighbour_agrees(row):
        for a in range(row["earlier"] - 1, row["earlier"] + 2):
            for b in range(row["later"] - 1, row["later"] + 2):
                if (a, b) != (row["earlier"], row["later"]) and (a, b) in found:
                    metres, degrees = disagreement(row, dict(earlier=a, later=b))
                    if metres < LIMITS["neighbour_m"] and degrees < LIMITS["neighbour_deg"]:
                        return True
        return False

    accepted = []
    for row in rows:
        i, j = row["earlier"], row["later"]
        if (i, j) not in found:
            continue
        jump, turn = difference(relative(i, j), found[i, j])
        row.update(jump_m=jump, turn_deg=turn, walked_m=walked[j] - walked[i])
        if not neighbour_agrees(row):
            row["reason"] = "no_neighbour_agrees"
        elif jump > min(LIMITS["jump_m"], LIMITS["jump_share"] * row["walked_m"]):
            row["reason"] = "conflict_with_walk"
        elif turn > min(LIMITS["turn_deg"], LIMITS["turn_deg_per_m"] * row["walked_m"]):
            row["reason"] = "turn_conflicts_with_walk"
        else:
            accepted.append(row)

    return dict(limits=LIMITS, groups=group(accepted, disagreement, walked), pairs=rows)


def checked_bytes(path, expected):
    payload = Path(path).read_bytes()
    if hashlib.sha256(payload).hexdigest() != expected:
        raise ValueError(f"Changed export file: {Path(path).name}")
    return payload


def check_chain(native, keyframes, manifest=None):
    """Rebuild schedule, pairing and both chain levels; refuse whatever differs."""
    import numpy as np

    # Every nearest depth picture is used by some native row, so these times suffice.
    times = [[row[key] for row in native if row[key]] for key in ("rgb_ns", "depth_ns")]
    gap_ns = rgbd_chain.GAP_NS
    if manifest is not None and "timing_policy" in manifest:
        policy = manifest["timing_policy"]
        if not re.fullmatch(r"[a-f0-9]{64}", manifest.get("source_lock_sha256", "")):
            raise ValueError("V3 timing policy requires a pinned source lock")
        expected_policy = rgbd_chain.v3_a_timing(
            manifest["sequence"], policy["rgb_ns"], policy["depth_ns"]
        )
        if policy != expected_policy:
            raise ValueError("V3 timing provenance differs from audited schedule")
        times = [policy["rgb_ns"][policy["prefix_rgb_rows"] :], policy["depth_ns"]]
        gap_ns = policy["max_native_gap_ns"]
    for rows, scheduled in ((native, False), (keyframes, True)):
        expected = rgbd_chain.pairs(*times, keyframes=scheduled)
        if [{key: row[key] for key in expected[0]} for row in rows] != expected:
            raise ValueError("Pictures do not follow the fixed schedule")
    files = {}
    for row in native + keyframes:
        for kind in ("rgb", "depth"):
            t, name, sha = (row[f"{kind}_{field}"] for field in ("ns", "file", "sha256"))
            if t is None:
                continue
            stem = re.fullmatch(kind + r"/([0-9]+)\.([0-9]{1,9})\.png", name)
            if not stem or int(stem[1]) * 10**9 + int(stem[2].ljust(9, "0")) != t:
                raise ValueError("Picture file does not belong to its time")
            if files.setdefault((kind, t), (name, sha)) != (name, sha):
                raise ValueError("Key picture differs from the native picture")

    steps = {row["rgb_ns"]: row["source_to_destination"] for row in native}

    def step(_, row):
        return None if steps[row["rgb_ns"]] is None else np.array(steps[row["rgb_ns"]])

    for old, new in zip(native, rgbd_chain.compose_chain(native, step, gap_ns=gap_ns), strict=True):
        a, b = old["camera_to_anchor"], new["camera_to_anchor"]
        same = a == b if a is None or b is None else np.allclose(a, b, rtol=0, atol=1e-9)
        if not same or any(old[key] != new[key] for key in ("factor", "segment")):
            raise ValueError("Native chain does not follow from its steps")
    if rgbd_chain.keyframe_chain(native, keyframes) != keyframes:
        raise ValueError("Key pictures do not follow from the native chain")


def read_export(directory, manifest_sha256):
    """Every key picture written by rgbd_export, checked; the export holds no reference."""
    import cv2
    import numpy as np

    directory = Path(directory)
    manifest = json.loads(checked_bytes(directory / "manifest.json", manifest_sha256))
    calibration, digest = rgbd_chain.calibration(manifest["sequence"])
    if (manifest["calibration"], manifest["calibration_sha256"]) != (calibration, digest):
        raise ValueError("Unknown calibration")
    native = json.loads(checked_bytes(directory / "native.json", manifest["native_report_sha256"]))
    rows = manifest["keyframes"]
    check_chain(native, rows, manifest)
    fx, fy, cx, cy = calibration["intrinsics_fx_fy_cx_cy"]
    k = [[fx, 0, cx], [0, fy, cy], [0, 0, 1]]
    distortion = np.array(calibration["distortion_k1_k2_p1_p2_k3"])

    def picture(row, kind, flags, dtype):
        data = checked_bytes(directory / row[f"{kind}_file"], row[f"{kind}_sha256"])
        image = cv2.imdecode(np.frombuffer(data, np.uint8), flags)
        if image is None or image.dtype != dtype or image.shape != tuple(calibration["size"][::-1]):
            raise ValueError("Expected registered original pictures")
        return image

    frames = []
    for row in rows:
        if row["pose_refusal"] is not None:
            frames.append(row["pose_refusal"])
            continue
        gray = picture(row, "rgb", cv2.IMREAD_GRAYSCALE, np.uint8)
        depth = picture(row, "depth", cv2.IMREAD_UNCHANGED, np.uint16)
        frames.append(frame(gray, depth * calibration["depth_unit_m"], k, distortion))
    times = [row["target_ns"] if row["rgb_ns"] is None else row["rgb_ns"] for row in rows]
    source = dict(
        manifest_sha256=manifest_sha256,
        native_report_sha256=manifest["native_report_sha256"],
        calibration_sha256=digest,
        opencv_version=cv2.__version__,
        numpy_version=np.__version__,
        implementation_sha256=rgbd_export.digest(__file__),
        pictures=[
            {key: row[key] for key in ("target_ns", "rgb_ns", "depth_ns", "pose_refusal")}
            for row in rows
        ],
    )
    return frames, times, [row["camera_to_anchor"] for row in rows], source


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path, help="Directory written by rgbd_export")
    parser.add_argument("manifest_sha256", help="Published hash of its manifest.json")
    parser.add_argument("output", type=Path, help="New JSON file")
    args = parser.parse_args()
    revision = rgbd_export.tools_revision(__file__)
    frames, times, poses, source = read_export(args.export, args.manifest_sha256)
    result = recognize(frames, times, poses)
    result.update(source=dict(source, tools_commit=revision))
    with args.output.open("x") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
    reasons = [row["reason"] or "accepted" for row in result["pairs"]]
    counts = {reason: reasons.count(reason) for reason in sorted(set(reasons))}
    print(json.dumps(counts | {"groups": result["groups"]}))


if __name__ == "__main__":
    main()
