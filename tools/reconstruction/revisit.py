"""Experimental place recognition for the revisit benchmark (#239). Proposes, never corrects.

Reads pictures, measured depth and a loop-free chain, never a reference path. Pictures
cannot tell two equal rooms apart, so every match must also fit the distance walked.
All limits are provisional until they are frozen on development data.
"""

import argparse
import json
from pathlib import Path

from tools.reconstruction.rgbd_odometry import weak_spread
from tools.reconstruction.stereo_vo import mutual_ratio, project, relative_pose

LIMITS = dict(
    gap_ns=20_000_000_000,
    sift_contrast=0.02,
    neighbour_m=0.08,
    neighbour_deg=4.0,
    min_inliers=30,
    weak_spread=0.03,
    jump_share=0.15,
    jump_m=1.5,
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
    """SIFT on the original picture; only point coordinates are undistorted."""
    import cv2
    import numpy as np

    sift = cv2.SIFT_create(2000, contrastThreshold=LIMITS["sift_contrast"])
    keys, descriptors = sift.detectAndCompute(gray, None)
    raw = np.array([key.pt for key in keys], dtype=float).reshape(-1, 2)
    k = np.asarray(k, dtype=float)
    if descriptors is None:
        return dict(pixels=raw, points=np.empty((0, 3)), descriptors=[], k=k, size=gray.shape[::-1])
    pixels = cv2.undistortPoints(raw[:, None], k, distortion, P=k)[:, 0]
    z = np.full(len(raw), np.nan)
    for n, (u, v) in enumerate(np.floor(raw + 0.5).astype(int)):
        near = depth_m[max(0, v - 2) : v + 3, max(0, u - 2) : u + 3]
        near = near[near > 0]
        if len(near) >= 3 and np.ptp(near) < 0.25:
            z[n] = np.median(near)
    rays = np.column_stack((pixels, np.ones(len(pixels)))) @ np.linalg.inv(k).T
    return dict(
        pixels=pixels, points=rays * z[:, None], descriptors=descriptors, k=k, size=gray.shape[::-1]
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
    return np.linalg.inv(transform), dict(info, reason=None)


def recognize(frames, times_ns, poses):
    """All pairs far enough apart. `poses` is the loop-free chain; None where it has none."""
    import numpy as np

    if not len(frames) == len(times_ns) == len(poses):
        raise ValueError("Frames, times and chain poses must have the same length")
    poses = [None if p is None else np.asarray(p, dtype=float) for p in poses]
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
            if i not in walked or j not in walked:
                row.update(reason="no_chain_pose")
                continue
            transform, info = match(frames[i], frames[j])
            row.update(info)
            if transform is not None:
                found[i, j] = transform
                row.update(later_in_earlier=transform.tolist(), metric_scale=True)

    def relative(a, b):
        return np.linalg.inv(poses[a]) @ poses[b]

    def neighbour_agrees(i, j):
        for a in (i - 1, i, i + 1):
            for b in (j - 1, j, j + 1):
                if (a, b) != (i, j) and (a, b) in found:
                    metres, degrees = difference(
                        found[i, j], relative(i, a) @ found[a, b] @ relative(b, j)
                    )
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
        if not neighbour_agrees(i, j):
            row["reason"] = "no_neighbour_agrees"
        elif jump > min(LIMITS["jump_m"], LIMITS["jump_share"] * row["walked_m"]):
            row["reason"] = "conflict_with_walk"
        else:
            accepted.append(row)

    # Matches asking for the same correction are one piece of evidence, not many.
    groups = []
    for row in sorted(accepted, key=lambda r: -r["inliers"]):
        i, j = row["earlier"], row["later"]
        fix = poses[i] @ found[i, j] @ np.linalg.inv(poses[j])
        for n, group in enumerate(groups):
            metres = difference(fix @ poses[j], group @ poses[j])[0]
            if metres < LIMITS["group_m"] and difference(fix, group)[1] < LIMITS["group_deg"]:
                row["group"] = n
                break
        else:
            row["group"] = len(groups)
            groups.append(fix)
    return dict(limits=LIMITS, groups=len(groups), pairs=rows)


def read_export(directory):
    """Key pictures written by rgbd_export; no reference is part of that export."""
    import cv2
    import numpy as np

    directory = Path(directory)
    manifest = json.loads((directory / "manifest.json").read_text())
    calibration = manifest["calibration"]
    fx, fy, cx, cy = calibration["intrinsics_fx_fy_cx_cy"]
    k = [[fx, 0, cx], [0, fy, cy], [0, 0, 1]]
    distortion = np.array(calibration["distortion_k1_k2_p1_p2_k3"])
    rows = [row for row in manifest["keyframes"] if row["status"] == "paired"]
    frames = []
    for row in rows:
        gray = cv2.imread(str(directory / row["rgb_file"]), cv2.IMREAD_GRAYSCALE)
        depth = cv2.imread(str(directory / row["depth_file"]), cv2.IMREAD_UNCHANGED)
        if gray is None or depth is None or depth.dtype != np.uint16 or gray.shape != depth.shape:
            raise ValueError("Expected registered original colour and depth pictures")
        frames.append(frame(gray, depth * calibration["depth_unit_m"], k, distortion))
    return frames, [row["rgb_ns"] for row in rows], [row["camera_to_anchor"] for row in rows]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path, help="Directory written by rgbd_export")
    parser.add_argument("output", type=Path, help="New JSON file")
    args = parser.parse_args()
    frames, times, poses = read_export(args.export)
    result = dict(recognize(frames, times, poses), rgb_ns=times)
    with args.output.open("x") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
    reasons = [row["reason"] or "accepted" for row in result["pairs"]]
    print(
        json.dumps(
            {r: reasons.count(r) for r in sorted(set(reasons))} | {"groups": result["groups"]}
        )
    )


if __name__ == "__main__":
    main()
