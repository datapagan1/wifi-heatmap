"""Reproduce the locked CID-SIMS apartment1_2 native-depth metric baseline locally."""

import argparse
import bisect
import hashlib
import json
import re
from decimal import Decimal
from fractions import Fraction
from pathlib import Path

# Frozen source metadata from publisher V6, not reference-selected parameters.
HASHES = {
    "associations.txt": "23258309f94934c26acab66f8cf9d72e7473b0d8088ab1b7c2e80c8ed41f140c",
    "groundtruth.txt": "f3a22eb3624f50e99f45e7d9058b6e67d6e451b9461d2eeb031aa1605458e69c",
    "calibration.yaml": "cef4e6f780e3b70ebacd4db661ade18c5ace990c2908b71e7488e37aa0a82e66",
}
PICTURES = 44
EXCLUDED_BOUNDARY_NS = 1_000_000_000
VOXEL_M = 0.05
DEPTH_RANGE_M = (0.6, 6.0)
EXPECTED_FIRST = "1677483109.746512"
EXPECTED_LAST = "1677483313.777057"


def source_bytes(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected regular local source")
    before = path.stat()
    data = path.read_bytes()
    after = path.stat()
    if (before.st_size, before.st_mtime_ns, before.st_ino) != (
        after.st_size,
        after.st_mtime_ns,
        after.st_ino,
    ):
        raise ValueError("Source changed during reading")
    return data


def locked_metadata(root):
    result = {}
    for name, expected in HASHES.items():
        data = source_bytes(root / name)
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError(f"Unexpected publisher source: {name}")
        result[name] = data
    return result


def timestamp_ns(value):
    if not re.fullmatch(r"[0-9]+\.[0-9]{1,9}", value):
        raise ValueError("Expected decimal seconds timestamp")
    n = Decimal(value) * 1_000_000_000
    if not 0 < n <= 2**63 - 1 or n != int(n):
        raise ValueError("Invalid native timestamp")
    return int(n)


def associations(text):
    """Actual V6 pairs contain two decimal timestamps, not path or inferred times."""
    pairs, times = [], []
    for line in text.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        row = line.split()
        if len(row) != 2 or timestamp_ns(row[0]) != timestamp_ns(row[1]):
            raise ValueError("Expected exact paired native RGB/depth time")
        t = timestamp_ns(row[0])
        if times and t <= times[-1]:
            raise ValueError("Nonmonotonic paired camera times")
        times.append(t)
        pairs.append(tuple(row))
    if len(times) < 2:
        raise ValueError("Missing associations")
    return times, pairs


def select_frames(times, count=PICTURES, exclusion_ns=EXCLUDED_BOUNDARY_NS):
    """Uniform real-time targets, nearest native timestamp, earlier tie."""
    if (
        count < 2
        or exclusion_ns < 0
        or len(times) < count
        or any(b <= a for a, b in zip(times, times[1:]))
    ):
        raise ValueError("Invalid selection timeline or size")
    lo, hi = times[0] + exclusion_ns, times[-1] - exclusion_ns
    if hi <= lo:
        raise ValueError("No complete selected interval")
    selected = []
    for i in range(count):
        target = Fraction(lo * (count - 1) + (hi - lo) * i, count - 1)
        j = bisect.bisect_left(times, target)
        choices = [k for k in (j - 1, j) if 0 <= k < len(times)]
        selected.append(min(choices, key=lambda k: (abs(times[k] - target), times[k])))
    if len(set(selected)) != count:
        raise ValueError("Duplicate selected picture")
    return selected


def calibration(data):
    import numpy as np
    import yaml

    class OpenCvLoader(yaml.SafeLoader):
        pass

    OpenCvLoader.add_constructor(
        "tag:yaml.org,2002:opencv-matrix",
        lambda loader, node: loader.construct_mapping(node, deep=True),
    )
    text = data.decode().expandtabs(8)
    if text.startswith("%YAML:1.0"):
        text = text.split("\n", 1)[1]
    result = yaml.load(text, Loader=OpenCvLoader)

    def matrix(name, shape):
        m = result[name]
        if (m["rows"], m["cols"]) != shape or m["dt"] != "d":
            raise ValueError("Unexpected calibration matrix")
        a = np.asarray(m["data"], float).reshape(shape)
        if not np.isfinite(a).all():
            raise ValueError("Nonfinite calibration")
        return a

    k = matrix("cam_k", (4, 1)).ravel()
    d = matrix("cam_d", (4, 1)).ravel()
    if not (result["cam_width"], result["cam_height"], result["depth_factor"]) == (640, 480, 1000):
        raise ValueError("Expected native aligned D455 images and millimetre depth")
    if min(k[:2]) <= 0 or not np.array_equal(matrix("T_DtoC", (4, 4)), np.eye(4)):
        raise ValueError("Unexpected aligned depth calibration")
    return k, d


def native_rays(width, height, k, distortion):
    """Invert the published four-coefficient radial-tangential distortion."""
    import numpy as np

    fx, fy, cx, cy = k
    k1, k2, p1, p2 = distortion
    v, u = np.indices((height, width), dtype=float)
    xd, yd = (u - cx) / fx, (v - cy) / fy
    x, y = xd.copy(), yd.copy()

    def terms(x, y):
        r2 = x * x + y * y
        return (
            1 + k1 * r2 + k2 * r2 * r2,
            2 * p1 * x * y + p2 * (r2 + 2 * x * x),
            p1 * (r2 + 2 * y * y) + 2 * p2 * x * y,
        )

    for _ in range(20):
        radial, dx, dy = terms(x, y)
        x, y = (xd - dx) / radial, (yd - dy) / radial
    radial, dx, dy = terms(x, y)
    error = float(np.max(np.hypot((x * radial + dx - xd) * fx, (y * radial + dy - yd) * fy)))
    if not np.isfinite(error) or error > 1e-3:
        raise ValueError("Native ray inversion failed reprojection check")
    return np.stack((x, y, np.ones_like(x)), axis=-1), error


def read_poses(text):
    import numpy as np

    times, values = [], []
    for line in text.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        row = line.split()
        if len(row) != 8:
            raise ValueError("Unexpected camera-to-world pose format")
        t = timestamp_ns(row[0])
        if times and t <= times[-1]:
            raise ValueError("Nonmonotonic pose time")
        times.append(t)
        values.append([float(v) for v in row[1:]])
    samples = np.asarray(values, float)
    if (
        len(times) < 2
        or not np.isfinite(samples).all()
        or np.max(np.abs(np.linalg.norm(samples[:, 3:], axis=1) - 1)) > 0.01
    ):
        raise ValueError("Missing/nonfinite pose or invalid quaternion")
    return np.asarray(times, dtype=np.int64), samples


def interpolate_poses(times, values, selected):
    import numpy as np
    from scipy.spatial.transform import Rotation, Slerp

    selected = np.asarray(selected, dtype=np.int64)
    if selected.min() < times[0] or selected.max() > times[-1]:
        raise ValueError("Selected frame outside pose timeline")
    brackets = np.searchsorted(times, selected, side="left")
    gaps = times[brackets] - times[np.maximum(0, brackets - 1)]
    if np.max(gaps) > 50_000_000:
        raise ValueError("Discontinuous camera pose bracket")
    seconds = (times - times[0]) / 1e9
    targets = (selected - times[0]) / 1e9
    rotation = Slerp(seconds, Rotation.from_quat(values[:, 3:]))(targets).as_matrix()
    translation = np.vstack([np.interp(targets, seconds, values[:, i]) for i in range(3)]).T
    return rotation, translation


def read_depth(path):
    import io

    import numpy as np
    from PIL import Image

    raw = source_bytes(path)
    with Image.open(io.BytesIO(raw)) as image:
        depth = np.asarray(image)
        if image.format != "PNG" or depth.shape != (480, 640) or depth.dtype != np.uint16:
            raise ValueError("Expected native 640x480 uint16 depth PNG")
        depth = depth.copy()
    return depth, hashlib.sha256(raw).hexdigest()


def native_points(depth, rays, rotation, translation):

    z = depth.astype(float) / 1000
    valid = (z >= DEPTH_RANGE_M[0]) & (z <= DEPTH_RANGE_M[1])
    return (rays[valid] * z[valid, None]) @ rotation.T + translation


def voxel_centroids(points):
    import numpy as np

    if not len(points) or not np.isfinite(points).all():
        raise ValueError("No finite selected points")
    keys = np.floor(points / VOXEL_M).astype(np.int64)
    unique, inverse = np.unique(keys, axis=0, return_inverse=True)
    count = np.bincount(inverse, minlength=len(unique))
    return np.stack(
        [
            np.bincount(inverse, weights=points[:, i], minlength=len(unique)) / count
            for i in range(3)
        ],
        axis=1,
    )


def selection(metadata):
    times, pairs = associations(metadata["associations.txt"].decode())
    indexes = select_frames(times)
    if len(times) != 6179 or (pairs[indexes[0]][0], pairs[indexes[-1]][0]) != (
        EXPECTED_FIRST,
        EXPECTED_LAST,
    ):
        raise ValueError("Unexpected locked native frame selection")
    return [(times[i], *pairs[i]) for i in indexes]


def reconstruct(root, metadata, selected):
    import numpy as np

    k, d = calibration(metadata["calibration.yaml"])
    rays, error = native_rays(640, 480, k, d)
    times, poses = read_poses(metadata["groundtruth.txt"].decode())
    rotations, translations = interpolate_poses(times, poses, [x[0] for x in selected])
    raw, source_hashes, counts = [], {}, []
    for (_, _, depth_time), r, t in zip(selected, rotations, translations):
        name = f"depth/{depth_time}.png"
        depth, sha = read_depth(root / name)
        source_hashes[name] = sha
        points = native_points(depth, rays, r, t)
        raw.append(points)
        counts.append(len(points))
    points = voxel_centroids(np.concatenate(raw))
    result = dict(
        metadata_sha256=HASHES,
        selected=[list(x) for x in selected],
        depth_sha256=source_hashes,
        reprojection_max_px=error,
        depth_range_m=list(DEPTH_RANGE_M),
        voxel_m=VOXEL_M,
        valid_per_picture=counts,
        valid_total=sum(counts),
        retained_centroids=len(points),
        bounds_m=[points.min(axis=0).tolist(), points.max(axis=0).tolist()],
        pose_basis="publisher camera-to-world interpolation; no alignment/refit",
        pose_source="https://cid-sims.github.io/groundtruth/index.html",
    )
    return points, result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--selection-only", action="store_true")
    args = parser.parse_args()
    root, output = args.source, args.output
    if output.exists() or output.is_symlink() or output.resolve().is_relative_to(root.resolve()):
        parser.error("Choose a new private output outside the source")
    metadata = locked_metadata(root)
    selected = selection(metadata)
    if args.selection_only:
        with output.open("x", encoding="utf-8") as stream:
            json.dump(selected, stream, indent=2)
            stream.write("\n")
        return
    import numpy as np

    points, result = reconstruct(root, metadata, selected)
    if locked_metadata(root) != metadata:
        raise ValueError("Source metadata changed")
    output.mkdir()
    with (output / "native.npy").open("xb") as stream:
        np.save(stream, points, allow_pickle=False)
    with (output / "report.json").open("x", encoding="utf-8") as stream:
        json.dump(result, stream, sort_keys=True, allow_nan=False, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
