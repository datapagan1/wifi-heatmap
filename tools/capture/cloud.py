"""Export depth observations from one stable-anchor segment to binary PLY (not fused)."""

import argparse
from array import array
import csv
from contextlib import contextmanager
import itertools
import json
from pathlib import Path
import shutil
import struct

from tools.capture.reader import (
    DEPTH_FIELDS,
    MAX_LINE,
    POSE_FIELDS,
    frame_points,
    integer,
    pose_point,
    read_capture,
    require,
    rows,
    transform,
)


def frame_rows(directory, summary, kind, segment):
    records = rows(directory / "depth.csv", DEPTH_FIELDS, summary["complete"])
    return (
        row
        for row in itertools.islice(records, summary["depth_count"])
        if row["kind"] == kind and integer(row, "segment") == segment
    )


@contextmanager
def pose_lookup(directory, count):
    """Eight bytes per validated pose; fetch transforms only when needed."""
    if not count:
        yield lambda _: None
        return
    with (directory / "poses.csv").open("rb") as stream:
        stream.readline(MAX_LINE + 1)
        offsets = array("Q")
        for _ in range(count):
            offsets.append(stream.tell())
            line = stream.readline(MAX_LINE + 1)
            require(line.endswith(b"\n"), "Poses changed during export")

        def get(pose_id):
            if pose_id is None or pose_id >= len(offsets):
                return None
            stream.seek(offsets[pose_id])
            values = next(
                csv.reader([stream.readline(MAX_LINE + 1).decode().rstrip("\n")], strict=True)
            )
            require(len(values) == len(POSE_FIELDS), "Poses changed during export")
            row = dict(zip(POSE_FIELDS, values))
            require(integer(row, "id") == pose_id, "Poses changed during export")
            return row

        yield get


def frame_transforms(row, lookup):
    pose_id = integer(row, "pose_id", optional=True)
    if pose_id is None:
        return None, "excluded_no_pose"
    pose = lookup(pose_id)
    if pose is None:
        return None, "excluded_missing_pose"
    camera, anchor = transform(pose), transform(pose, "anchor_")
    require(
        camera is not None
        and pose["tracking"] == "TRACKING"
        and integer(pose, "segment") == integer(row, "segment")
        and integer(pose, "frame_ns", optional=True) == integer(row, "frame_ns"),
        "Associated pose changed during export",
    )
    if anchor is None:
        return None, "excluded_no_anchor"
    return (camera, anchor), None


def selected_points(
    directory, summary, kind, segment, stride, lookup, report, transform_points=True
):
    with (directory / "depth.bin").open("rb") as stream:
        for row in frame_rows(directory, summary, kind, segment):
            transforms, excluded = frame_transforms(row, lookup)
            if excluded:
                report[excluded] += 1
                continue
            report["selected_frames"] += 1
            camera, anchor = transforms
            # Explicit optional decimation of valid points in each frame, never a hidden cap.
            for x, y, z, confidence in itertools.islice(frame_points(stream, row), 0, None, stride):
                point = (
                    pose_point(anchor, pose_point(camera, (x, y, z)), inverse=True)
                    if transform_points
                    else (x, y, z)
                )
                yield (*point, confidence)


def report_counts():
    return dict(
        selected_frames=0, excluded_no_pose=0, excluded_missing_pose=0, excluded_no_anchor=0
    )


def source_signature(directory):
    """Detect ordinary concurrent modifications; callers must use inactive runs or immutable copies."""
    values = []
    for name in ("manifest.json", "complete.json", "poses.csv", "depth.csv", "depth.bin"):
        try:
            stat = (directory / name).stat()
            values.append((stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns))
        except FileNotFoundError:
            values.append(None)
    return values


def write_segment_cloud(directory, segment, kind, output, stride=1):
    """Use only the selected segment, source and valid observed anchor transforms.

    No frame/point quotas. Output never mutates the recording; remove partial output on error.
    Returned counts make exclusions, decimation and interrupted-capture status explicit.
    """
    require(type(segment) is int and segment >= 0, "Invalid segment")
    require(kind in ("RAW", "SMOOTHED"), "Select one depth source")
    require(type(stride) is int and stride >= 1, "Invalid point stride")
    directory, output = Path(directory), Path(output)
    require(
        not output.resolve().is_relative_to(directory.resolve()),
        "Output must be outside recording directory",
    )
    if output.exists():
        raise FileExistsError(output)
    signature = source_signature(directory)
    summary = read_capture(directory)
    report = report_counts()
    with pose_lookup(directory, summary["pose_count"]) as lookup:
        count = sum(
            1
            for _ in selected_points(
                directory, summary, kind, segment, stride, lookup, report, False
            )
        )
        require(
            report["selected_frames"] > 0,
            "No frames of selected kind with a valid anchor in this segment",
        )
        report.update(
            vertices=count,
            segment=segment,
            source=kind,
            point_stride=stride,
            capture_complete=summary["complete"],
        )
        confidence = kind == "RAW"
        record = struct.Struct("<fffB" if confidence else "<fff")
        header = (
            "ply\nformat binary_little_endian 1.0\n"
            f"comment anchor-relative metres; segment {segment}; {kind}; valid point stride {stride}; not fused\n"
            f"element vertex {count}\nproperty float x\nproperty float y\nproperty float z\n"
            + ("property uchar confidence\n" if confidence else "")
            + "end_header\n"
        ).encode("ascii")
        require(source_signature(directory) == signature, "Recording changed during export")
        require(
            shutil.disk_usage(output.parent).free >= len(header) + count * record.size,
            "Not enough storage for PLY export",
        )
        created = False
        written = 0
        second = report_counts()
        try:
            with output.open("xb") as ply:
                created = True
                ply.write(header)
                for x, y, z, quality in selected_points(
                    directory, summary, kind, segment, stride, lookup, second
                ):
                    require(written < count, "Recording changed during export")
                    ply.write(record.pack(x, y, z, quality) if confidence else record.pack(x, y, z))
                    written += 1
                require(
                    written == count
                    and all(report[k] == second[k] for k in second)
                    and source_signature(directory) == signature,
                    "Recording changed during export",
                )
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
    parser.add_argument("--kind", choices=("RAW", "SMOOTHED"), required=True)
    parser.add_argument(
        "--stride", type=int, default=1, help="Keep every Nth valid point per frame"
    )
    args = parser.parse_args()
    print(
        json.dumps(
            write_segment_cloud(args.directory, args.segment, args.kind, args.output, args.stride),
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
