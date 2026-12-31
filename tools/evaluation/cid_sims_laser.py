"""Private local CID-SIMS apartment1 GeoSLAM LAS reference scorer; no alignment fitting."""

import argparse
import hashlib
import json
import math
import struct
from pathlib import Path

# Publisher V6 apartment1 pointcloud.las. Data are not included or redistributed.
REFERENCE_BYTES = 1_002_733_361
REFERENCE_POINTS = 27_853_686
REFERENCE_MD5 = "831ee4c4c5fc06a2e38ca030a3c5198e"
REVERSE_STRIDE = 32
THRESHOLDS_M = (0.05, 0.1, 0.2)


def signature(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected a regular local file")
    stat = path.stat()
    return stat.st_size, stat.st_mtime_ns, stat.st_ino


def digests(path):
    before = signature(path)
    md5, sha = hashlib.md5(), hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            md5.update(chunk)
            sha.update(chunk)
    if signature(path) != before:
        raise ValueError("File changed during hashing")
    return dict(bytes=before[0], md5=md5.hexdigest(), sha256=sha.hexdigest())


def parse_las_header(header, size):
    """Only uncompressed LAS 1.2 point format 0; extra point record bytes ignored."""
    if len(header) < 227 or header[:4] != b"LASF" or header[24:26] != b"\x01\x02":
        raise ValueError("Expected LAS 1.2 reference header")
    header_size, offset = struct.unpack_from("<HI", header, 94)
    point_format, stride, count = struct.unpack_from("<BHI", header, 104)
    if not (
        227 <= header_size <= offset
        and point_format == 0
        and stride >= 20
        and count > 0
        and offset + stride * count == size
    ):
        raise ValueError("Unexpected LAS format, offset, stride or file size")
    scales = struct.unpack_from("<3d", header, 131)
    offsets = struct.unpack_from("<3d", header, 155)
    bounds = struct.unpack_from("<6d", header, 179)  # maxX/minX, maxY/minY, maxZ/minZ
    if not (
        all(math.isfinite(x) and x > 0 for x in scales)
        and all(math.isfinite(x) for x in (*offsets, *bounds))
        and all(bounds[i] >= bounds[i + 1] for i in (0, 2, 4))
    ):
        raise ValueError("Invalid LAS calibration or bounds")
    return dict(
        offset=offset, stride=stride, count=count, scales=scales, offsets=offsets, bounds=bounds
    )


def read_las_points(path, metadata):
    """Decode signed integer XYZ using the publisher scale and offset; no filtering."""
    import numpy as np

    dtype = np.dtype(
        dict(
            names=["x", "y", "z"],
            formats=["<i4"] * 3,
            offsets=[0, 4, 8],
            itemsize=metadata["stride"],
        )
    )
    records = np.memmap(
        path, dtype=dtype, mode="r", offset=metadata["offset"], shape=(metadata["count"],)
    )
    points = np.empty((len(records), 3), dtype=np.float64)
    for i, axis in enumerate(("x", "y", "z")):
        points[:, i] = records[axis] * metadata["scales"][i] + metadata["offsets"][i]
    if not np.isfinite(points).all():
        raise ValueError("Nonfinite decoded LAS coordinates")
    return points


def checked_reference(path):
    """Full publisher checksum before any nearest-neighbour score."""
    path = Path(path)
    before = signature(path)
    if before[0] != REFERENCE_BYTES:
        raise ValueError("Wrong publisher LAS size")
    identity = digests(path)
    if identity["md5"] != REFERENCE_MD5:
        raise ValueError("Publisher LAS MD5 mismatch")
    with path.open("rb") as stream:
        metadata = parse_las_header(stream.read(227), identity["bytes"])
    if metadata["count"] != REFERENCE_POINTS:
        raise ValueError("Wrong publisher LAS point count")
    points = read_las_points(path, metadata)
    if signature(path) != before:
        raise ValueError("Reference changed during reading")
    return points, dict(**identity, **metadata)


def distance_summary(distances):
    import numpy as np

    if not len(distances):
        return dict(
            count=0,
            median_m=None,
            p90_m=None,
            p95_m=None,
            within={str(t): None for t in THRESHOLDS_M},
        )
    if not np.isfinite(distances).all():
        raise ValueError("Nonfinite nearest distances")
    median, p90, p95 = np.quantile(distances, (0.5, 0.9, 0.95))
    return dict(
        count=len(distances),
        median_m=float(median),
        p90_m=float(p90),
        p95_m=float(p95),
        within={str(t): float(np.mean(distances <= t)) for t in THRESHOLDS_M},
    )


def strict_points(points):
    import numpy as np

    if (
        not isinstance(points, np.ndarray)
        or points.ndim != 2
        or points.shape[1] != 3
        or points.dtype.kind not in "fiu"
    ):
        raise ValueError("Expected finite real Nx3 XYZ coordinates")
    points = np.asarray(points, dtype=np.float64, order="C")
    if not np.isfinite(points).all():
        raise ValueError("Nonfinite point coordinates")
    return points


def score_surface(reference, prediction, reference_tree=None):
    """All reference points for forward NN; deterministic row stride for reverse NN."""
    import numpy as np
    from scipy.spatial import cKDTree

    reference, prediction = strict_points(reference), strict_points(prediction)
    if not len(reference):
        raise ValueError("Empty reference")
    if reference_tree is None:
        reference_tree = cKDTree(reference)
    reverse = reference[::REVERSE_STRIDE]
    if not len(prediction):
        return dict(
            forward=distance_summary(np.empty(0)),
            reverse=dict(
                count=len(reverse),
                median_m=None,
                p90_m=None,
                p95_m=None,
                within={str(t): 0.0 for t in THRESHOLDS_M},
            ),
        )
    forward = reference_tree.query(prediction, k=1, workers=1)[0]
    backward = cKDTree(prediction).query(reverse, k=1, workers=1)[0]
    return dict(forward=distance_summary(forward), reverse=distance_summary(backward))


def report(reference_path, candidates):
    import numpy as np
    from scipy.spatial import cKDTree

    reference_path = Path(reference_path)
    before = signature(reference_path)
    reference, identity = checked_reference(reference_path)
    tree = cKDTree(reference)
    result = {}
    for label, file in candidates.items():
        path = Path(file)
        state = signature(path)
        fingerprint = digests(path)
        values = strict_points(np.load(path, allow_pickle=False, mmap_mode="r"))
        score = score_surface(reference, values, tree)
        if signature(path) != state:
            raise ValueError("Candidate changed during scoring")
        result[label] = dict(input=fingerprint, **score)
    if signature(reference_path) != before:
        raise ValueError("Reference changed during scoring")
    return dict(
        dataset="CID-SIMS V6 apartment1",
        reference=identity,
        reverse_stride=REVERSE_STRIDE,
        thresholds_m=list(THRESHOLDS_M),
        alignment="none; inputs must already be in the publisher metric world frame",
        reverse_basis="deterministic reference rows, not surface area or room completeness",
        candidates=result,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument(
        "--candidate", nargs=2, action="append", metavar=("LABEL", "XYZ_NPY"), required=True
    )
    args = parser.parse_args()
    candidates = dict(args.candidate)
    if len(candidates) != len(args.candidate) or args.output.exists() or args.output.is_symlink():
        parser.error("Use distinct candidate labels and a new output file")
    if args.output.resolve() in [
        args.reference.resolve(),
        *(Path(p).resolve() for p in candidates.values()),
    ]:
        parser.error("Output must not be a source file")
    result = report(args.reference, candidates)
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, allow_nan=False, sort_keys=True, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
