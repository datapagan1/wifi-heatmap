"""Build a local, calibrated depth replay index for post-capture reconstruction.

The index references the immutable capture's native binary payloads; it is not a
copy of the recording or a global reconstruction. A single chosen anchor segment
is used. No RGB/depth pixel-grid equivalence or unseen geometry is assumed.
"""

import argparse
from contextlib import contextmanager
import hashlib
import itertools
import json
import math
from pathlib import Path

from tools.capture.cloud import frame_transforms, pose_lookup, source_signature
from tools.capture.reader import DEPTH_FIELDS, integer, number, read_capture, require, rotate, rows

DEPTH_KINDS = ("RAW", "SMOOTHED")
INDEX_VERSION = 1
SOURCE_FILES = ("manifest.json", "complete.json", "poses.csv", "depth.csv", "depth.bin")


def pinhole_transforms(camera, anchor):
    """Row-major 4x4 transforms between OpenCV camera and the observed AR anchor.

    ARCore camera axes: right, up, backward. Pinhole images use right, down,
    forward, hence a proper 180-degree rotation about X. Translation stays in
    metres. Normalize the recorded quaternions only for this calculation.
    """
    inverse_anchor = tuple(-v for v in anchor[3:6]) + (anchor[6],)
    translation = rotate(inverse_anchor, tuple(c - a for c, a in zip(camera[:3], anchor[:3])))
    columns = [
        rotate(inverse_anchor, rotate(camera[3:], axis))
        for axis in ((1.0, 0.0, 0.0), (0.0, -1.0, 0.0), (0.0, 0.0, -1.0))
    ]
    rotation = list(zip(*columns))
    c2a = [[*r, t] for r, t in zip(rotation, translation)]
    a2c = [[*r, -sum(x * y for x, y in zip(r, translation))] for r in columns]
    for matrix in (c2a, a2c):
        require(
            all(math.isfinite(value) for row in matrix for value in row),
            "Nonfinite metric replay transform",
        )
        matrix.append([0.0, 0.0, 0.0, 1.0])
    return c2a, a2c


def frame_descriptor(row, transforms):
    camera, anchor = transforms
    camera_to_anchor, anchor_to_camera = pinhole_transforms(camera, anchor)
    offset = integer(row, "offset")
    depth_bytes = integer(row, "depth_bytes")
    confidence_bytes = integer(row, "confidence_bytes")
    return dict(
        id=integer(row, "id"),
        kind=row["kind"],
        segment=integer(row, "segment"),
        pose_id=integer(row, "pose_id"),
        elapsed_ns=integer(row, "elapsed_ns"),
        frame_ns=integer(row, "frame_ns"),
        depth_ns=integer(row, "depth_ns"),
        width=integer(row, "width"),
        height=integer(row, "height"),
        intrinsics={key: number(row, key) for key in ("fx", "fy", "cx", "cy")},
        camera_to_anchor=camera_to_anchor,
        anchor_to_camera=anchor_to_camera,
        depth_offset=offset,
        depth_bytes=depth_bytes,
        confidence_offset=offset + depth_bytes if confidence_bytes else None,
        confidence_bytes=confidence_bytes,
    )


def selected_frames(directory, summary, lookup, segment, kinds, report):
    records = rows(directory / "depth.csv", DEPTH_FIELDS, summary["complete"])
    last_depth = {}
    for row in itertools.islice(records, summary["depth_count"]):
        kind = row["kind"]
        if kind not in kinds or integer(row, "segment") != segment:
            continue
        counts = report["by_kind"][kind]
        counts["available"] += 1
        timestamp = integer(row, "depth_ns")
        if timestamp <= last_depth.get(kind, 0):
            counts["excluded_nonfresh"] += 1
            continue
        # A first-seen image without a pose is not new at its later reprojection.
        last_depth[kind] = timestamp
        transforms, excluded = frame_transforms(row, lookup)
        if excluded:
            counts[excluded] += 1
            continue
        descriptor = frame_descriptor(row, transforms)
        counts["selected"] += 1
        yield descriptor


@contextmanager
def depth_replay(directory, segment, kinds=DEPTH_KINDS):
    """Yield a single-pass frame iterator and mutable aggregate report.

    Consume within this context; native data stay in depth.bin. Each descriptor
    has a bounded-size matrix/calibration record, and no depth-sized allocation.
    Engines may read the respective ranges or memory-map them. Verify source
    immutability on successful exit. No implicit fusion of raw and smoothed
    observations (their provenance and correlation are different).
    """
    require(type(segment) is int and segment >= 0, "Invalid segment")
    kinds = tuple(kinds)
    require(
        kinds and len(set(kinds)) == len(kinds) and all(k in DEPTH_KINDS for k in kinds),
        "Select distinct depth sources",
    )
    directory = Path(directory)
    signature = source_signature(directory)
    summary = read_capture(directory)
    report = {
        "segment": segment,
        "capture_complete": summary["complete"],
        "by_kind": {
            kind: dict(
                available=0,
                selected=0,
                excluded_no_pose=0,
                excluded_missing_pose=0,
                excluded_no_anchor=0,
                excluded_nonfresh=0,
            )
            for kind in kinds
        },
    }
    with pose_lookup(directory, summary["pose_count"]) as lookup:
        yield selected_frames(directory, summary, lookup, segment, kinds, report), report
    require(source_signature(directory) == signature, "Recording changed during replay")


def source_digests(directory):
    """Bounded-buffer hashes of the exact source files (including recovered tails)."""
    digests = {}
    for name in SOURCE_FILES:
        path = directory / name
        if not path.exists():
            continue
        size = 0
        digest = hashlib.sha256()
        with path.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(chunk)
                size += len(chunk)
        digests[name] = {"bytes": size, "sha256": digest.hexdigest()}
    return digests


def write_index(directory, output, segment, kinds=DEPTH_KINDS):
    """Write JSON Lines metadata for an immutable local capture, never copy raw data."""
    directory, output = Path(directory), Path(output)
    require(
        not output.resolve().is_relative_to(directory.resolve()),
        "Output must be outside recording directory",
    )
    if output.exists():
        raise FileExistsError(output)
    signature = source_signature(directory)
    digests = source_digests(directory)
    require(source_signature(directory) == signature, "Recording changed during hashing")
    created = False
    try:
        with depth_replay(directory, segment, kinds) as (frames, report):
            with output.open("x", encoding="utf-8", newline="\n") as index:
                created = True

                def emit(entry):
                    index.write(json.dumps(entry, allow_nan=False, separators=(",", ":")) + "\n")

                emit(
                    {
                        "type": "header",
                        "schema_version": INDEX_VERSION,
                        "segment": segment,
                        "capture_complete": report["capture_complete"],
                        "source_files": digests,
                        "depth_payload": "depth.bin",
                        "depth_encoding": "uint16_le_axial_mm",
                        "confidence_encoding": "uint8_raw_only",
                        "camera_axes": "opencv_right_down_forward",
                        "world_axes": "observed_anchor_relative_metres",
                        "matrix_layout": "row_major_4x4",
                        "kinds": list(report["by_kind"]),
                    }
                )
                for frame in frames:
                    emit({"type": "frame", **frame})
                require(
                    sum(c["selected"] for c in report["by_kind"].values()) > 0,
                    "No eligible tracked depth frames in selected segment and sources",
                )
                emit({"type": "summary", **report})
        require(source_signature(directory) == signature, "Recording changed during indexing")
    except BaseException:
        if created:
            output.unlink(missing_ok=True)
        raise
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--segment", type=int, required=True)
    parser.add_argument("--kind", choices=(*DEPTH_KINDS, "BOTH"), default="BOTH")
    args = parser.parse_args()
    kinds = DEPTH_KINDS if args.kind == "BOTH" else (args.kind,)
    print(json.dumps(write_index(args.directory, args.output, args.segment, kinds), indent=2))


if __name__ == "__main__":
    main()
