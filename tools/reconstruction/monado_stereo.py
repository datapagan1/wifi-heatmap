"""Camera-only Monado Odyssey+ adapter using pre-calibrated native timestamps.

No pose reference is read by this estimator. The separate strict scorer uses
the published first-pose initialization and sensor noise, never future truth.
"""

import argparse
import json
from functools import partial
from pathlib import Path

from tools.evaluation.tumvi_drift_shape import drift_shape, prediction_only
from tools.reconstruction.stereo_vo import (
    DESCRIPTOR_RATIO,
    EPIPOLAR_DISTANCE_PX,
    camera_index,
    estimate_edges,
    features,
    rigid,
)
from tools.reconstruction.tumvi import IMU_HEADER, POSE_HEADER, identity, read_csv
from tools.reconstruction.tumvi_relative import (
    initialize,
    pose_interpolator,
    predict,
    verify_intervals,
)


def selected_grid(left, right, *, start_seconds=5, duration_seconds=120):
    """4Hz nearest camera timestamp on the native synchronized 30Hz timeline."""
    import numpy as np

    if list(left) != list(right) or not left:
        raise ValueError("Native stereo timestamps differ or are empty")
    if (
        type(start_seconds) is not int
        or type(duration_seconds) is not int
        or start_seconds < 0
        or duration_seconds <= 0
    ):
        raise ValueError("Invalid window")
    times = np.array(list(left), dtype=np.int64)
    first = int(times[0]) + start_seconds * 1_000_000_000
    if first > int(times[-1]):
        raise ValueError("Incomplete stereo window")
    origin = int(times[np.searchsorted(times, first)])
    end = origin + duration_seconds * 1_000_000_000
    if end > int(times[-1]):
        raise ValueError("Incomplete stereo window")
    lo = int(np.searchsorted(times, origin))
    hi = int(np.searchsorted(times, end, side="left"))
    steps = np.diff(times[lo : hi + 1])
    if not np.all((steps > 25_000_000) & (steps < 40_000_000)):
        raise ValueError("Discontinuous 30Hz stereo timeline")
    chosen = []
    for target in range(origin, end + 1, 250_000_000):
        i = int(np.searchsorted(times, target))
        candidates = [int(times[i - 1]), int(times[i])] if i else [int(times[i])]
        chosen.append(min(candidates, key=lambda x: (abs(x - target), x)))
    if len(set(chosen)) != len(chosen):
        raise ValueError("Repeated selected timestamp")
    return chosen


def calibration(path):
    import numpy as np
    from scipy.spatial.transform import Rotation

    raw = json.loads(Path(path).read_text())["value0"]
    if (
        raw["resolution"] != [[640, 480], [640, 480]]
        or raw["cam_time_offset_ns"] != 0
        or raw["imu_update_rate"] != 1000
    ):
        raise ValueError("Expected calibrated Odyssey+ stereo+IMU parameters")
    for key in ("calib_accel_bias", "calib_gyro_bias"):
        v = np.asarray(raw[key], dtype=float)
        if v.ndim != 1 or not v.size or np.any(v != 0):
            raise ValueError("Require pre-calibrated IMU without remaining correction")
    cameras = []
    for transform, intr in zip(raw["T_imu_cam"], raw["intrinsics"], strict=True):
        if intr["camera_type"] != "pinhole-radtan8":
            raise ValueError("Require published radtan8 model")
        v = intr["intrinsics"]
        if v.get("rpmax", 0) != 0:
            raise ValueError("Nonzero publisher rpmax requires explicit lens-domain support")
        k = np.array([[v["fx"], 0, v["cx"]], [0, v["fy"], v["cy"]], [0, 0, 1.0]])
        d = np.array([v[n] for n in ("k1", "k2", "p1", "p2", "k3", "k4", "k5", "k6")])
        q = np.array([transform[n] for n in ("qx", "qy", "qz", "qw")])
        p = np.array([transform[n] for n in ("px", "py", "pz")])
        if not (
            np.isfinite(k).all()
            and np.isfinite(d).all()
            and min(v["fx"], v["fy"]) > 0
            and np.isfinite(q).all()
            and np.isfinite(p).all()
            and abs(np.linalg.norm(q) - 1) < 1e-5
        ):
            raise ValueError("Invalid publisher calibration")
        camera_to_imu = np.eye(4)
        camera_to_imu[:3, :3] = Rotation.from_quat(q).as_matrix()
        camera_to_imu[:3, 3] = p
        cameras.append((k, d, rigid(np.linalg.inv(camera_to_imu))))
    if len(cameras) != 2:
        raise ValueError("Expected two cameras")
    noise = []
    for key in ("accel_noise_std", "gyro_noise_std", "accel_bias_std", "gyro_bias_std"):
        v = np.asarray(raw[key], dtype=float)
        if v.shape != (3,) or not np.isfinite(v).all() or np.any(v <= 0) or not np.all(v == v[0]):
            raise ValueError("Require positive isotropic published IMU noise")
        noise.append(float(v[0]))
    return cameras, rigid(cameras[1][2] @ np.linalg.inv(cameras[0][2])), noise


def radial_limit(d):
    """First positive undistorted radius where rational radial map ceases one-to-one."""
    import numpy as np
    from numpy.polynomial import Polynomial

    k1, k2, _, _, k3, k4, k5, k6 = d
    n = Polynomial([1, k1, k2, k3])
    den = Polynomial([1, k4, k5, k6])
    s = Polynomial([0, 1])
    # d/dr (r N(r²)/D(r²)) = [N D + 2s(N'D - ND')]/D².
    slope = n * den + 2 * s * (n.deriv() * den - n * den.deriv())
    roots = [
        float(z.real)
        for poly in (den, slope)
        for z in poly.roots()
        if z.real > 0 and abs(z.imag) <= 1e-8 * max(1, abs(z.real))
    ]
    return float(np.sqrt(min(roots))) if roots else float("inf")


def virtual_camera(camera):
    import cv2
    import numpy as np

    k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
    mx, my = cv2.initUndistortRectifyMap(
        camera[0], camera[1], np.eye(3), k, (512, 512), cv2.CV_32FC1
    )
    yy, xx = np.ogrid[:512, :512]
    radius2 = ((xx - 255.5) / 190.0) ** 2 + ((yy - 255.5) / 190.0) ** 2
    valid = (
        (mx >= 2) & (mx < 638) & (my >= 2) & (my < 478) & (radius2 < radial_limit(camera[1]) ** 2)
    ).astype(np.uint8) * 255
    return k, mx, my, valid


def estimate(
    root,
    calib_path,
    *,
    filename_offset_ns,
    start_seconds=5,
    duration_seconds=120,
    guided_stereo=False,
):
    import cv2
    import numpy as np

    root = Path(root)
    index_paths = [root / "mav0" / name / "data.csv" for name in ("cam0", "cam1")]
    hashes = {str(p.relative_to(root)): identity(p) for p in index_paths}
    calib_hash = identity(calib_path)
    indices = [camera_index(p, filename_offset_ns=filename_offset_ns) for p in index_paths]
    times = selected_grid(*indices, start_seconds=start_seconds, duration_seconds=duration_seconds)
    cameras, t, noise = calibration(calib_path)
    maps = [virtual_camera(c) for c in cameras]
    edges = estimate_edges(
        root,
        indices,
        times,
        maps,
        t,
        hashes,
        load_features=partial(features, native_size=(640, 480), native_bits=8),
        guided_stereo=guided_stereo,
    )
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
        imu_noise_density=noise,
        window=dict(
            start_seconds=start_seconds,
            duration_seconds=duration_seconds,
            grid_hz=4,
            filename_offset_ns=filename_offset_ns,
        ),
        caveat="Monado calibrated Odyssey+ stereo, relative edges share images; no absolute pose observations.",
    )
    if guided_stereo:
        result["stereo_matching"] = dict(
            method="epipolar_guided_mutual_ratio",
            max_symmetric_point_line_distance_px=EPIPOLAR_DISTANCE_PX,
            ratio=DESCRIPTOR_RATIO,
        )
    return result


def evaluate(estimate_path, imu_path, mocap_path, calib_path):
    files = [Path(p) for p in (estimate_path, imu_path, mocap_path, calib_path)]
    hashes = [identity(p) for p in files]
    estimate = json.loads(files[0].read_text())
    _, _, noise = calibration(files[3])
    if estimate["calibration_sha256"] != hashes[3] or estimate["imu_noise_density"] != noise:
        raise ValueError("Calibration changed")
    imu_times, imu = read_csv(files[1], IMU_HEADER)
    mocap_times, mocap = read_csv(files[2], POSE_HEADER)
    times = estimate["timestamps_ns"]
    first = times[0]
    prefix = mocap_times <= first
    initial = initialize(
        imu_times, imu, mocap_times[prefix], mocap[prefix], first, noise_density=noise
    )
    events = {}
    predictions, counters = predict(estimate, imu_times, imu, initial, update_events=events)
    verify_intervals(mocap_times, times[0], times[-1])
    truth_p, truth_r = pose_interpolator(mocap_times, mocap, first)(times)
    reports = {
        name: drift_shape(times, poses, truth_p, truth_r, -initial["gravity"])
        for name, poses in predictions.items()
    }
    if [identity(p) for p in files] != hashes:
        raise ValueError("Source changed during replay")
    return dict(
        source_sha256=dict(zip(("visual_estimate", "imu", "mocap", "calibration"), hashes)),
        timestamps_ns=times,
        updates=counters,
        update_events=events,
        prediction_only={name: prediction_only(times, e) for name, e in events.items()},
        drift=reports,
        caveat="Strict external-controller Lighthouse reference on one headset sequence. Not phone accuracy or calibrated camera covariance.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    cmd = parser.add_subparsers(dest="action", required=True)
    a = cmd.add_parser("estimate")
    a.add_argument("sequence", type=Path)
    a.add_argument("calibration", type=Path)
    a.add_argument("output", type=Path)
    a.add_argument("--filename-offset-ns", type=int, required=True)
    a.add_argument("--start-seconds", type=int, default=5)
    a.add_argument("--duration-seconds", type=int, default=120)
    a.add_argument("--epipolar-guided-stereo", action="store_true")
    b = cmd.add_parser("score")
    b.add_argument("estimate", type=Path)
    b.add_argument("imu", type=Path)
    b.add_argument("mocap", type=Path)
    b.add_argument("calibration", type=Path)
    b.add_argument("output", type=Path)
    args = parser.parse_args()
    result = (
        estimate(
            args.sequence,
            args.calibration,
            filename_offset_ns=args.filename_offset_ns,
            start_seconds=args.start_seconds,
            duration_seconds=args.duration_seconds,
            guided_stereo=args.epipolar_guided_stereo,
        )
        if args.action == "estimate"
        else evaluate(args.estimate, args.imu, args.mocap, args.calibration)
    )
    with args.output.open("x") as f:
        json.dump(result, f, indent=2, allow_nan=False)
        f.write("\n")


if __name__ == "__main__":
    main()
