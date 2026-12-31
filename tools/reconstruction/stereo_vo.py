"""Camera-only stereo metric and monocular relative-pose baselines on TUM-VI.

The frontend never reads IMU or mocap. Adjacent edges share images; do not
treat the chained poses as independent absolute Kalman observations.
"""

import argparse
import csv
import json
from pathlib import Path

from tools.reconstruction.tumvi import POSE_HEADER, identity, read_csv


def rigid(value):
    import numpy as np

    t = np.asarray(value, dtype=float)
    if (
        t.shape != (4, 4)
        or not np.isfinite(t).all()
        or not np.allclose(t[3], [0, 0, 0, 1])
        or not np.allclose(t[:3, :3].T @ t[:3, :3], np.eye(3), atol=1e-6)
        or not np.isclose(np.linalg.det(t[:3, :3]), 1.0, atol=1e-6)
    ):
        raise ValueError("Invalid rigid calibration or pose")
    return t


def camera_index(path, *, filename_offset_ns=0):
    if type(filename_offset_ns) is not int:
        raise ValueError("Invalid filename timestamp offset")
    out = {}
    with Path(path).open(newline="", encoding="utf-8") as file:
        rows = csv.reader(file)
        if tuple(x.strip() for x in next(rows, [])) != ("#timestamp [ns]", "filename"):
            raise ValueError("Expected native camera CSV header")
        prev = 0
        for row in rows:
            if len(row) != 2 or not row[0].isascii() or not row[0].isdigit():
                raise ValueError("Invalid native camera row")
            t = int(row[0])
            if (
                not prev < t <= 2**63 - 1
                or not 0 < t + filename_offset_ns <= 2**63 - 1
                or row[1] != f"{t + filename_offset_ns}.png"
            ):
                raise ValueError("Invalid camera timestamp or filename")
            out[t] = row[1]
            prev = t
    if not out:
        raise ValueError("Empty camera index")
    return out


def selected_timestamps(left, right, *, start_seconds=5, duration_seconds=12):
    """Select a complete native time window, retaining each fifth frame."""
    import numpy as np

    if list(left) != list(right):
        raise ValueError("Native stereo timestamps differ; no nearest-time pairing")
    if (
        type(start_seconds) is not int
        or start_seconds < 0
        or type(duration_seconds) is not int
        or duration_seconds <= 0
        or not left
    ):
        raise ValueError("Require nonnegative integer start and positive integer duration")
    times = np.array(list(left), dtype=np.int64)
    first = int(times[0]) + start_seconds * 1_000_000_000
    if first > int(times[-1]):
        raise ValueError("Incomplete stereo evaluation window")
    start = int(np.searchsorted(times, first))
    final = int(times[start]) + duration_seconds * 1_000_000_000
    if final > int(times[-1]):
        raise ValueError("Incomplete stereo evaluation window")
    end = int(np.searchsorted(times, final, side="right"))
    if not np.all(
        (np.diff(times[start:end]) > 40_000_000) & (np.diff(times[start:end]) < 60_000_000)
    ):
        raise ValueError("Discontinuous native camera sequence")
    return [int(t) for t in times[start:end:5]]


def calibration(path):
    import numpy as np
    import yaml

    with Path(path).open(encoding="utf-8") as file:
        raw = yaml.safe_load(file)
    cameras = []
    for name in ("cam0", "cam1"):
        c = raw[name]
        if (c["camera_model"], c["distortion_model"], c["resolution"]) != (
            "pinhole",
            "equidistant",
            [512, 512],
        ):
            raise ValueError("Require published 512x512 pinhole/equidistant calibration")
        fx, fy, cx, cy = map(float, c["intrinsics"])
        k = np.array([[fx, 0, cx], [0, fy, cy], [0, 0, 1.0]])
        d = np.asarray(c["distortion_coeffs"], dtype=float)
        if (
            not np.isfinite(k).all()
            or min(fx, fy) <= 0
            or d.shape != (4,)
            or not np.isfinite(d).all()
        ):
            raise ValueError("Invalid fisheye intrinsics")
        cameras.append((k, d, rigid(c["T_cam_imu"])))
    t = rigid(raw["cam1"]["T_cn_cnm1"])
    if not np.allclose(t, cameras[1][2] @ np.linalg.inv(cameras[0][2]), atol=1e-5):
        raise ValueError("Inconsistent stereo and IMU extrinsics")
    return cameras, t


def virtual_camera(camera):
    import cv2
    import numpy as np

    k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
    mx, my = cv2.fisheye.initUndistortRectifyMap(
        camera[0], camera[1], np.eye(3), k, (512, 512), cv2.CV_32FC1
    )
    valid = ((mx >= 2) & (mx < 510) & (my >= 2) & (my < 510)).astype(np.uint8) * 255
    return k, mx, my, valid


def features(path, mapping, sift, *, native_size=(512, 512), native_bits=16):
    import cv2
    import numpy as np

    raw = cv2.imread(str(path), cv2.IMREAD_UNCHANGED)
    if native_bits not in (8, 16):
        raise ValueError("Expected 8 or 16-bit native image")
    dtype = np.uint16 if native_bits == 16 else np.uint8
    if raw is None or raw.shape != native_size[::-1] or raw.dtype != dtype:
        raise ValueError(f"Expected native {native_bits}-bit grayscale image: {path.name}")
    high = float(np.percentile(raw, 99.5))
    if high <= 0:
        return np.empty((0, 2)), np.empty((0, 128), dtype=np.float32)
    image = np.minimum(raw.astype(np.float32) * (255 / high), 255).astype(np.uint8)
    _, mx, my, mask = mapping
    remap = cv2.remap(image, mx, my, cv2.INTER_LINEAR)
    keys, desc = sift.detectAndCompute(remap, mask)
    if desc is None:
        return np.empty((0, 2)), np.empty((0, 128), dtype=np.float32)
    return np.array([key.pt for key in keys]), desc


EPIPOLAR_DISTANCE_PX = 2.0
DESCRIPTOR_RATIO = 0.75


def mutual_ratio(a, b, allowed=None):
    import cv2

    if len(a) < 2 or len(b) < 2:
        return []
    matcher = cv2.BFMatcher(cv2.NORM_L2)

    def one_direction(x, y, mask):
        groups = (
            matcher.knnMatch(x, y, k=2) if mask is None else matcher.knnMatch(x, y, k=2, mask=mask)
        )
        return {
            m.queryIdx: m.trainIdx
            for group in groups
            if len(group) == 2
            for m, n in [group]
            if m.distance < DESCRIPTOR_RATIO * n.distance
        }

    forward = one_direction(a, b, allowed)
    backward = one_direction(b, a, None if allowed is None else allowed.T.copy())
    return [(i, j) for i, j in forward.items() if backward.get(j) == i]


def epipolar_candidates(left, right, k, t):
    """Eligible descriptor pairs in shared virtual pinhole pixels, without any pose truth."""
    import numpy as np

    tx, ty, tz = t[:3, 3]
    cross = np.array([[0, -tz, ty], [tz, 0, -tx], [-ty, tx, 0]])
    inv = np.linalg.inv(k)
    f = inv.T @ cross @ t[:3, :3] @ inv
    magnitude = np.linalg.norm(f)
    if not np.isfinite(magnitude) or magnitude == 0:
        raise ValueError("Degenerate stereo geometry")
    f /= magnitude
    # SIFT is bounded by the existing feature budget. One dense mask is only
    # host-side scratch, not retained as part of the recording or estimate.
    a = np.column_stack((left, np.ones(len(left))))
    b = np.column_stack((right, np.ones(len(right))))
    right_line = a @ f.T
    left_line = b @ f
    error = np.abs(right_line @ b.T)
    right_norm = np.linalg.norm(right_line[:, :2], axis=1)[:, None]
    left_norm = np.linalg.norm(left_line[:, :2], axis=1)[None, :]
    # An epipole has no well-defined point-to-line distance. Do not waive
    # either direction or use a single eligible descriptor as a ratio match.
    return (
        (right_norm > 1e-12)
        & (left_norm > 1e-12)
        & (error <= EPIPOLAR_DISTANCE_PX * right_norm)
        & (error <= EPIPOLAR_DISTANCE_PX * left_norm)
    ).astype(np.uint8)


def project(points, k):
    import numpy as np

    with np.errstate(divide="ignore", invalid="ignore"):
        pix = points @ k.T
        return pix[:, :2] / pix[:, 2:]


def triangulate(left, right, k, t):
    """Metric points in previous left camera frame; no pose/reference input."""
    import cv2
    import numpy as np

    if len(left) == 0:
        return np.empty((0, 3)), np.empty(0, dtype=bool)
    hom = cv2.triangulatePoints(k @ np.eye(4)[:3], k @ t[:3], left.T, right.T).T
    with np.errstate(divide="ignore", invalid="ignore"):
        p = hom[:, :3] / hom[:, 3:]
        q = p @ t[:3, :3].T + t[:3, 3]
        center = -t[:3, :3].T @ t[:3, 3]
        cosine = np.sum(p * (p - center), axis=1) / (
            np.linalg.norm(p, axis=1) * np.linalg.norm(p - center, axis=1)
        )
        valid = (
            np.isfinite(p).all(axis=1)
            & (p[:, 2] > 0.2)
            & (p[:, 2] < 8)
            & (q[:, 2] > 0.2)
            & (q[:, 2] < 8)
            & (cosine < np.cos(np.deg2rad(1.0)))
            & (np.linalg.norm(project(p, k) - left, axis=1) < 1)
            & (np.linalg.norm(project(q, k) - right, axis=1) < 1)
        )
    return p[valid], valid


def relative_pose(points, pixels, k):
    """Robust current-from-previous camera transform, or explicit rejection."""
    import cv2
    import numpy as np

    if len(points) < 16:
        return None, dict(matches=len(points), inliers=0, reason="too_few_matches")
    points = np.ascontiguousarray(points, dtype=np.float64)
    pixels = np.ascontiguousarray(pixels, dtype=np.float64)
    try:
        success, rv, tv, inliers = cv2.solvePnPRansac(
            points,
            pixels,
            k,
            None,
            iterationsCount=1000,
            reprojectionError=2.0,
            confidence=0.999,
            flags=cv2.SOLVEPNP_EPNP,
        )
    except cv2.error:
        return None, dict(matches=len(points), inliers=0, reason="pnp_solver_failed")
    count = 0 if inliers is None else len(inliers)
    if not success or count < 16 or count / len(points) < 0.35:
        return None, dict(matches=len(points), inliers=count, reason="ransac_rejected")
    ids = inliers[:, 0]
    try:
        success, rv, tv = cv2.solvePnP(
            points[ids], pixels[ids], k, None, rv, tv, True, cv2.SOLVEPNP_ITERATIVE
        )
    except cv2.error:
        return None, dict(matches=len(points), inliers=count, reason="refit_solver_failed")
    if not success:
        return None, dict(matches=len(points), inliers=count, reason="refit_failed")
    r = cv2.Rodrigues(rv)[0]
    q = points @ r.T + tv.ravel()
    errors = np.linalg.norm(project(q, k) - pixels, axis=1)
    valid = (q[:, 2] > 0) & (errors < 2.0)
    count = int(valid.sum())
    if count < 16 or count / len(points) < 0.35:
        return None, dict(matches=len(points), inliers=count, reason="refit_rejected")
    t = np.eye(4)
    t[:3, :3] = r
    t[:3, 3] = tv.ravel()
    return rigid(t), dict(
        matches=len(points), inliers=count, median_inlier_error_px=float(np.median(errors[valid]))
    )


def monocular_relative(previous, current, k):
    """Rotation and unit translation direction only; no metric-scale estimate."""
    import cv2
    import numpy as np

    if len(previous) < 16:
        return None, dict(matches=len(previous), inliers=0, reason="too_few_matches")
    try:
        e, mask = cv2.findEssentialMat(
            previous, current, k, method=cv2.RANSAC, prob=0.999, threshold=1.5, maxIters=1000
        )
        if e is None or e.shape != (3, 3) or mask is None:
            return None, dict(matches=len(previous), inliers=0, reason="ambiguous_essential")
        count, r, t, _ = cv2.recoverPose(e, previous, current, k, mask=mask)
    except cv2.error:
        return None, dict(matches=len(previous), inliers=0, reason="essential_solver_failed")
    if count < 16 or count / len(previous) < 0.35:
        return None, dict(matches=len(previous), inliers=int(count), reason="cheirality_rejected")
    transform = np.eye(4)
    transform[:3, :3] = r
    transform[:3, 3] = t.ravel() / np.linalg.norm(t)
    return rigid(transform), dict(matches=len(previous), inliers=int(count))


def estimate_edges(
    root, indices, times, maps, t, hashes, *, load_features=features, guided_stereo=False
):
    """Fixed camera-only matching/gating shared across calibrated stereo inputs."""
    import cv2
    import numpy as np

    k = maps[0][0]
    if guided_stereo and not np.array_equal(k, maps[1][0]):
        raise ValueError("Guided matching requires shared virtual camera intrinsics")
    cv2.setNumThreads(1)
    cv2.setRNGSeed(20261230)
    sift = cv2.SIFT_create(nfeatures=2000)
    previous = None
    edges = []
    for time in times:
        fs = []
        for i, mp in enumerate(maps):
            rel = Path("mav0") / f"cam{i}" / "data" / indices[i][time]
            p = root / rel
            hashes[str(rel)] = identity(p)
            fs.append(load_features(p, mp, sift))
        (left, ld), (right, rd) = fs
        stereo = (
            mutual_ratio(ld, rd, epipolar_candidates(left, right, k, t))
            if guided_stereo
            else mutual_ratio(ld, rd)
        )
        if stereo:
            i, j = np.array(stereo).T
            xyz, valid = triangulate(left[i], right[j], k, t)
            idx = i[valid]
        else:
            xyz = np.empty((0, 3))
            idx = np.empty(0, dtype=int)
        if previous is not None:
            pt, px, desc, prev_pixels, prev_desc = previous
            temporal = mutual_ratio(desc, ld)
            ii, jj = np.array(temporal, dtype=int).reshape((-1, 2)).T
            transform, details = relative_pose(px[ii], left[jj], k)
            mono_matches = mutual_ratio(prev_desc, ld)
            mi, mj = np.array(mono_matches, dtype=int).reshape((-1, 2)).T
            mono, mono_details = monocular_relative(prev_pixels[mi], left[mj], k)
            edges.append(
                dict(
                    previous_ns=pt,
                    current_ns=time,
                    previous_stereo_points=len(px),
                    transform_current_from_previous=None
                    if transform is None
                    else transform.tolist(),
                    monocular=dict(
                        transform_rotation_and_unit_direction=None
                        if mono is None
                        else mono.tolist(),
                        **mono_details,
                    ),
                    **details,
                )
            )
        previous = (time, xyz, ld[idx], left, ld)
    return edges


def estimate(root, calib_path, *, start_seconds=5, duration_seconds=12):
    import cv2
    import numpy as np

    root = Path(root)
    index_paths = [root / "mav0" / name / "data.csv" for name in ("cam0", "cam1")]
    hashes = {str(p.relative_to(root)): identity(p) for p in index_paths}
    calib_hash = identity(calib_path)
    indices = [camera_index(p) for p in index_paths]
    times = selected_timestamps(
        *indices, start_seconds=start_seconds, duration_seconds=duration_seconds
    )
    cameras, t = calibration(calib_path)
    maps = [virtual_camera(c) for c in cameras]
    edges = estimate_edges(root, indices, times, maps, t, hashes)
    if calib_hash != identity(calib_path) or any(
        identity(root / p) != sha for p, sha in hashes.items()
    ):
        raise ValueError("Source changed during camera-only replay")
    result = dict(
        schema_version=1,
        coordinate_frame="left camera",
        calibration_sha256=calib_hash,
        camera_to_imu=np.linalg.inv(cameras[0][2]).tolist(),
        timestamps_ns=times,
        edges=edges,
        camera_source_sha256=hashes,
        opencv=cv2.__version__,
        baseline_m=float(np.linalg.norm(t[:3, 3])),
        caveat="Relative visual edges share frames. No calibrated covariance or absolute pose observation.",
    )
    if (start_seconds, duration_seconds) != (5, 12):
        result["window"] = dict(
            start_seconds=start_seconds, duration_seconds=duration_seconds, frame_stride=5
        )
    return result


def score(estimate, mocap):
    """Mocap is accessed only after the camera-only estimate is frozen."""
    import numpy as np
    from scipy.spatial.transform import Rotation, Slerp

    if (
        estimate.get("schema_version") != 1
        or estimate.get("coordinate_frame") != "left camera"
        or any(type(t) is not int or not 0 < t <= 2**63 - 1 for t in estimate["timestamps_ns"])
    ):
        raise ValueError("Invalid camera-only estimate")
    times = np.array(estimate["timestamps_ns"], dtype=np.int64)
    if len(times) < 2 or not np.all(np.diff(times) > 0):
        raise ValueError("Invalid camera timestamps")
    source_hash = identity(mocap)
    gt, pose = read_csv(mocap, POSE_HEADER)
    if (
        times[0] < gt[0]
        or times[-1] > gt[-1]
        or np.max(np.abs(np.linalg.norm(pose[:, 3:], axis=1) - 1)) > 0.01
    ):
        raise ValueError("Missing or invalid mocap interval")
    lo = np.searchsorted(gt, times[0], side="right") - 1
    hi = np.searchsorted(gt, times[-1], side="left")
    if np.max(np.diff(gt[lo : hi + 1])) >= 50_000_000:
        raise ValueError("Discontinuous mocap ground truth")
    origin = times[0]
    ti = (times - origin) / 1e9
    tg = (gt - origin) / 1e9
    rotations = Slerp(tg, Rotation.from_quat(pose[:, [4, 5, 6, 3]]))(ti).as_matrix()
    camera_to_imu = rigid(estimate["camera_to_imu"])
    truth = []
    for i, r in enumerate(rotations):
        world_from_imu = np.eye(4)
        world_from_imu[:3, :3] = r
        world_from_imu[:3, 3] = [np.interp(ti[i], tg, pose[:, j]) for j in range(3)]
        truth.append(world_from_imu @ camera_to_imu)

    def errors(pred, actual):
        return (
            float(np.linalg.norm(pred[:3, 3] - actual[:3, 3])),
            float(np.rad2deg(Rotation.from_matrix(actual[:3, :3].T @ pred[:3, :3]).magnitude())),
        )

    def describe(v):
        return dict(
            rmse=float(np.sqrt(np.mean(np.square(v)))) if v else None,
            median=float(np.median(v)) if v else None,
            maximum=float(np.max(v)) if v else None,
        )

    if len(estimate["edges"]) != len(times) - 1:
        raise ValueError("Invalid edge coverage")
    translations, angles = [], []
    mono_angles, mono_directions = [], []
    mono_direction_eligible = 0
    chain = [truth[0]]
    contiguous = True
    for i, e in enumerate(estimate["edges"]):
        if (e["previous_ns"], e["current_ns"]) != (times[i], times[i + 1]):
            raise ValueError("Invalid edge timestamp alignment")
        expected = np.linalg.inv(truth[i + 1]) @ truth[i]
        mono = e.get("monocular", {}).get("transform_rotation_and_unit_direction")
        norm = float(np.linalg.norm(expected[:3, 3]))
        if norm >= 0.03:
            mono_direction_eligible += 1
        if mono is not None:
            m = rigid(mono)
            mono_angles.append(errors(m, expected)[1])
            direction = m[:3, 3]
            if not np.isclose(np.linalg.norm(direction), 1.0, atol=1e-6):
                raise ValueError("Invalid monocular unit direction")
            if norm >= 0.03:
                cosine = float(np.clip(direction @ expected[:3, 3] / norm, -1, 1))
                mono_directions.append(float(np.rad2deg(np.arccos(cosine))))
        transform = e["transform_current_from_previous"]
        if transform is None:
            contiguous = False
            continue
        relative = rigid(transform)
        tr, rot = errors(relative, expected)
        translations.append(tr)
        angles.append(rot)
        if contiguous:
            chain.append(chain[-1] @ np.linalg.inv(relative))
    chain_errors = [errors(p, t) for p, t in zip(chain[1:], truth[1:])]
    if identity(mocap) != source_hash:
        raise ValueError("Mocap source changed during scoring")
    return dict(
        edges=len(times) - 1,
        accepted=len(translations),
        relative_translation_m=describe(translations),
        relative_rotation_deg=describe(angles),
        monocular_rotation_accepted=len(mono_angles),
        monocular_rotation_deg=describe(mono_angles),
        monocular_direction_eligible=mono_direction_eligible,
        monocular_direction_accepted=len(mono_directions),
        monocular_direction_deg=describe(mono_directions),
        initial_aligned_contiguous_edges=len(chain_errors),
        chain_translation_m=describe([t for t, _ in chain_errors]),
        chain_rotation_deg=describe([r for _, r in chain_errors]),
        chain_endpoint_translation_m=chain_errors[-1][0] if chain_errors else None,
        alignment="one initial mocap pose only; no fitted scale or future alignment",
        mocap_sha256=source_hash,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    a = commands.add_parser("estimate")
    a.add_argument("sequence", type=Path)
    a.add_argument("calibration", type=Path)
    a.add_argument("output", type=Path)
    a.add_argument("--start-seconds", type=int, default=5)
    a.add_argument("--duration-seconds", type=int, default=12)
    b = commands.add_parser("score")
    b.add_argument("estimate", type=Path)
    b.add_argument("mocap", type=Path)
    args = parser.parse_args()
    if args.action == "estimate":
        result = estimate(
            args.sequence,
            args.calibration,
            start_seconds=args.start_seconds,
            duration_seconds=args.duration_seconds,
        )
        with args.output.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, indent=2, allow_nan=False)
            stream.write("\n")
    else:
        print(
            json.dumps(
                score(json.loads(args.estimate.read_text()), args.mocap), indent=2, allow_nan=False
            )
        )


if __name__ == "__main__":
    main()
