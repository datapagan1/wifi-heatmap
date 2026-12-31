"""Sparse adjacent RGB-D factor for development of #239, not an app estimator.

KLT tracks original pixels (no resampling). Registered uint16 axial Z is read at the
original pixel; only source feature coordinates are undistorted. The transform maps
source optical-camera coordinates to destination. Source/target depth agreement and
2D spread are conservative checks, not independent observations or calibrated covariance.
"""

from tools.reconstruction.stereo_vo import rigid


def depth_at(depth, pixels, scale):
    """Sample nearest original pixel with valid, locally consistent 4-neighbours."""
    import numpy as np

    pixels = np.asarray(pixels, dtype=float).reshape(-1, 2)
    height, width = depth.shape
    inside = (
        np.isfinite(pixels).all(axis=1)
        & (pixels[:, 0] >= 0.5)
        & (pixels[:, 0] < width - 1.5)
        & (pixels[:, 1] >= 0.5)
        & (pixels[:, 1] < height - 1.5)
    )
    out = np.full(len(pixels), np.nan)
    ids = np.flatnonzero(inside)
    x, y = np.floor(pixels[ids] + 0.5).astype(int).T
    values = (
        np.column_stack(
            [depth[y, x], depth[y - 1, x], depth[y + 1, x], depth[y, x - 1], depth[y, x + 1]]
        ).astype(float)
        * scale
    )
    valid = ((values >= 0.6) & (values <= 6.0)).all(axis=1)
    valid &= np.ptp(values, axis=1) <= 0.10
    out[ids[valid]] = values[valid, 0]
    return out


def track_pixels(previous, current):
    """Bounded adjacent-frame KLT with a 1px forward/backward disagreement limit."""
    import cv2
    import numpy as np

    before = cv2.goodFeaturesToTrack(previous, maxCorners=1200, qualityLevel=0.01, minDistance=7)
    if before is None:
        return np.empty((0, 2)), np.empty((0, 2))
    args = dict(
        winSize=(21, 21),
        maxLevel=3,
        criteria=(cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 30, 0.01),
    )
    after, forward, _ = cv2.calcOpticalFlowPyrLK(previous, current, before, None, **args)
    if after is None or forward is None:
        return np.empty((0, 2)), np.empty((0, 2))
    valid = forward.reshape(-1).astype(bool) & np.isfinite(after.reshape(-1, 2)).all(axis=1)
    before, after = before[valid], after[valid]
    if not len(before):
        return np.empty((0, 2)), np.empty((0, 2))
    back, backward, _ = cv2.calcOpticalFlowPyrLK(current, previous, after, None, **args)
    if back is None or backward is None:
        return np.empty((0, 2)), np.empty((0, 2))
    valid = backward.reshape(-1).astype(bool) & (
        np.linalg.norm((back - before).reshape(-1, 2), axis=1) <= 1.0
    )
    return before[valid].reshape(-1, 2), after[valid].reshape(-1, 2)


def solve_factor(before, after, previous_depth, current_depth, calibration):
    """Estimate a proper rigid source→destination pose, or return an explicit refusal."""
    import cv2
    import numpy as np

    width, height = calibration["size"]
    fx, fy, cx, cy = calibration["intrinsics_fx_fy_cx_cy"]
    k = np.array([[fx, 0, cx], [0, fy, cy], [0, 0, 1.0]])
    distortion = np.asarray(calibration["distortion_k1_k2_p1_p2_k3"], dtype=float)
    scale = calibration["depth_unit_m"]
    if (
        previous_depth.shape != (height, width)
        or current_depth.shape != (height, width)
        or previous_depth.dtype != np.uint16
        or current_depth.dtype != np.uint16
        or not np.isfinite(k).all()
        or min(fx, fy, scale) <= 0
        or not np.isfinite(scale)
        or distortion.shape != (5,)
        or not np.isfinite(distortion).all()
        or calibration["depth_registered"] is not True
    ):
        raise ValueError("Invalid native registered RGB-D input or calibration")
    before = np.asarray(before, dtype=float).reshape(-1, 2)
    after = np.asarray(after, dtype=float).reshape(-1, 2)
    if before.shape != after.shape:
        raise ValueError("Inconsistent tracked pixel counts")
    z = depth_at(previous_depth, before, scale)
    target_z = depth_at(current_depth, after, scale)
    valid = np.isfinite(z) & np.isfinite(target_z)
    metrics = dict(tracks=len(before), paired_depth=int(valid.sum()), inliers=0)
    if valid.sum() < 16:
        return None, dict(metrics, reason="too_few_depth_tracks")
    source = before[valid]
    target = np.ascontiguousarray(after[valid], dtype=np.float64)
    rays = cv2.undistortPoints(source.reshape(-1, 1, 2), k, distortion).reshape(-1, 2)
    unit_rays = np.column_stack((rays, np.ones(len(rays))))
    # Inverse distortion can fail near the image boundary. Check the original pixel
    # rather than silently accepting a poorly inverted ray.
    projected_source = cv2.projectPoints(unit_rays, np.zeros(3), np.zeros(3), k, distortion)[
        0
    ].reshape(-1, 2)
    calibrated = np.isfinite(rays).all(axis=1) & (
        np.linalg.norm(projected_source - source, axis=1) <= 0.25
    )
    metrics["calibrated_tracks"] = int(calibrated.sum())
    if calibrated.sum() < 16:
        return None, dict(metrics, reason="too_few_calibrated_tracks")
    points = unit_rays[calibrated] * z[valid][calibrated, None]
    target = np.ascontiguousarray(target[calibrated])
    target_z = target_z[valid][calibrated]
    cv2.setRNGSeed(20261230)
    try:
        success, rv, tv, inliers = cv2.solvePnPRansac(
            points,
            target,
            k,
            distortion,
            iterationsCount=1000,
            reprojectionError=2.0,
            confidence=0.999,
            flags=cv2.SOLVEPNP_EPNP,
        )
        count = 0 if inliers is None else len(inliers)
        metrics["ransac_inliers"] = count
        if not success or count < 16 or count / len(points) < 0.35:
            return None, dict(metrics, reason="ransac_rejected")
        ids = inliers[:, 0]
        success, rv, tv = cv2.solvePnP(
            points[ids], target[ids], k, distortion, rv, tv, True, cv2.SOLVEPNP_ITERATIVE
        )
        if not success:
            return None, dict(metrics, reason="refit_failed")
        rotation = cv2.Rodrigues(rv)[0]
        transformed = points @ rotation.T + tv.ravel()
        projected = cv2.projectPoints(points, rv, tv, k, distortion)[0].reshape(-1, 2)
    except cv2.error:
        return None, dict(metrics, reason="pnp_solver_failed")
    error = np.linalg.norm(projected - target, axis=1)
    depth_error = np.abs(transformed[:, 2] - target_z)
    consistent = (transformed[:, 2] > 0) & (error < 2.0) & (depth_error <= 0.10)
    count = int(consistent.sum())
    metrics["inliers"] = count
    if count < 16 or count / len(points) < 0.35:
        return None, dict(metrics, reason="depth_reprojection_rejected")
    # Require visibly distributed support rather than a tiny textured patch.
    spread = np.ptp(target[consistent], axis=0)
    if spread[0] < 0.125 * width or spread[1] < 0.125 * height:
        return None, dict(metrics, reason="concentrated_support")
    transform = np.eye(4)
    transform[:3, :3] = rotation
    transform[:3, 3] = tv.ravel()
    return rigid(transform), dict(
        metrics,
        reason=None,
        median_reprojection_px=float(np.median(error[consistent])),
        median_depth_error_m=float(np.median(depth_error[consistent])),
    )


def adjacent_factor(previous, current, previous_depth, current_depth, calibration):
    """Native uint8 grayscale frames, registered uint16 depth, no nonlocal matching."""
    import cv2
    import numpy as np

    size = tuple(reversed(calibration["size"]))
    if (
        previous.shape != size
        or current.shape != size
        or previous.dtype != np.uint8
        or current.dtype != np.uint8
    ):
        raise ValueError("Expected unresampled native uint8 grayscale frames")
    cv2.setNumThreads(1)
    before, after = track_pixels(previous, current)
    return solve_factor(before, after, previous_depth, current_depth, calibration)
