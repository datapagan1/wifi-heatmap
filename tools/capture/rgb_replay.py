"""Decode one recorded camera clip using original access-unit PTS and tracked poses."""

import argparse
import hashlib
import itertools
import json
from fractions import Fraction
from pathlib import Path

from tools.capture.cloud import frame_transforms, pose_lookup
from tools.capture.depth_replay import pinhole_transforms
from tools.capture.reader import VIDEO_CLIP_FIELDS, integer, number, read_capture, require, rows
from tools.capture.video import SOURCE_FILES, selected_rows, source_signature

TIME_BASE = Fraction(1, 1_000_000)


def file_digests(directory):
    result = {}
    for name in SOURCE_FILES:
        path = directory / name
        if path.exists():
            with path.open("rb") as stream:
                result[name] = dict(
                    bytes=path.stat().st_size,
                    sha256=hashlib.file_digest(stream, "sha256").hexdigest(),
                )
    return result


def read_range(stream, offset, count):
    stream.seek(offset)
    data = stream.read(count)
    require(len(data) == count, "Camera payload changed")
    return data


class PTSLinks:
    """Track unique original PTS through decoder reordering; never guess by frame index."""

    def __init__(self):
        self.seen = set()
        self.pending = {}
        self.last = None

    def submit(self, row):
        pts = integer(row, "pts_us")
        require(pts not in self.seen, "Duplicate access-unit PTS")
        self.seen.add(pts)
        self.pending[pts] = row
        return pts

    def resolve(self, pts, time_base):
        require(pts is not None, "Decoded image has no PTS")
        # PyAV's delayed flush frames can carry unset/zero time_base, while the
        # codec's packet PTS still uses the explicitly supplied packet timebase.
        if time_base and time_base != TIME_BASE:
            scaled = pts * time_base / TIME_BASE
            require(scaled.denominator == 1, "Decoded PTS cannot map exactly")
            pts = int(scaled)
        require(pts in self.pending, "Decoded image PTS has no unique submitted unit")
        require(self.last is None or pts > self.last, "Decoded presentation PTS not increasing")
        self.last = pts
        return self.pending.pop(pts)

    def finish(self):
        require(not self.pending, "Decoder did not emit all submitted access units")


def descriptor(row, clip, lookup):
    transforms, excluded = frame_transforms(row, lookup)
    if excluded:
        return None, excluded
    k = {key: number(row, key, optional=True) for key in ("fx", "fy", "cx", "cy")}
    if any(v is None for v in k.values()):
        return None, "excluded_no_intrinsics"
    c2a, a2c = pinhole_transforms(*transforms)
    return dict(
        id=integer(row, "id"),
        clip_id=integer(row, "clip_id"),
        segment=integer(row, "segment"),
        pose_id=integer(row, "pose_id"),
        pts_us=integer(row, "pts_us"),
        elapsed_ns=integer(row, "elapsed_ns"),
        frame_ns=integer(row, "frame_ns"),
        width=integer(clip, "width"),
        height=integer(clip, "height"),
        rotation_degrees=integer(clip, "rotation_degrees"),
        intrinsics=k,
        camera_to_anchor=c2a,
        anchor_to_camera=a2c,
    ), None


def write_ppm(frame, path):
    rgb = frame.to_rgb()
    require(rgb.width == frame.width and rgb.height == frame.height, "Unexpected RGB resize")
    plane = rgb.planes[0]
    row_bytes = frame.width * 3
    require(plane.line_size >= row_bytes, "Invalid decoded RGB stride")
    data = memoryview(plane)
    with path.open("xb") as out:
        out.write(f"P6\n{frame.width} {frame.height}\n255\n".encode("ascii"))
        for y in range(frame.height):
            start = y * plane.line_size
            out.write(data[start : start + row_bytes])


def decode_rgb(recording, clip_id, destination, choose=None):
    """Write calibrated tracked pictures in display order, all or those that `choose` accepts."""
    try:
        import av
    except ImportError as error:
        raise RuntimeError("Optional PyAV is required for RGB replay") from error
    require(type(clip_id) is int and clip_id >= 0, "Invalid clip ID")
    recording, destination = Path(recording), Path(destination)
    require(
        not destination.resolve().is_relative_to(recording.resolve()),
        "Output must be outside recording directory",
    )
    if destination.exists():
        raise FileExistsError(destination)
    signature = source_signature(recording)
    summary = read_capture(recording)
    require(clip_id < summary.get("video_clip_count", 0), "Video clip not present")
    clips = rows(recording / "video_clips.csv", VIDEO_CLIP_FIELDS, summary["complete"])
    clip = next(itertools.islice(clips, clip_id, clip_id + 1), None)
    require(clip is not None and integer(clip, "id") == clip_id, "Video clip changed")
    hashes = file_digests(recording)
    require(source_signature(recording) == signature, "Recording changed during hashing")
    codec = "h264" if clip["codec"] == "H264" else "hevc"
    decoder = av.CodecContext.create(codec, "r")
    decoder.thread_count = 1
    decoder.options = {"err_detect": "explode"}
    links = PTSLinks()
    report = dict(
        clip_id=clip_id,
        segment=integer(clip, "segment"),
        available=0,
        decoded=0,
        selected=0,
        excluded_no_pose=0,
        excluded_missing_pose=0,
        excluded_no_anchor=0,
        excluded_no_intrinsics=0,
        capture_complete=summary["complete"],
    )
    width, height = integer(clip, "width"), integer(clip, "height")
    destination.mkdir(mode=0o700)
    try:
        index = destination / "images.jsonl"
        with (
            index.open("x", encoding="utf-8") as out,
            (recording / "video_config.bin").open("rb") as config,
            (recording / "video.bin").open("rb") as payload,
            pose_lookup(recording, summary["pose_count"]) as lookup,
        ):

            def emit(entry):
                out.write(json.dumps(entry, allow_nan=False, separators=(",", ":")) + "\n")

            emit(
                dict(
                    type="header",
                    schema_version=1,
                    codec=clip["codec"],
                    clip_id=clip_id,
                    segment=report["segment"],
                    source_files=hashes,
                    camera_axes="opencv_right_down_forward",
                    world_axes="observed_anchor_relative_metres",
                    matrix_layout="row_major_4x4",
                    pixel_layout="coded RGB, not display-rotated",
                    decoder=f"PyAV {av.__version__}",
                    capture_complete=summary["complete"],
                )
            )

            def accept(frames):
                for frame in frames:
                    require(
                        not frame.is_corrupt and (frame.width, frame.height) == (width, height),
                        "Corrupt or dimension-changing decoded image",
                    )
                    row = links.resolve(frame.pts, frame.time_base)
                    report["decoded"] += 1
                    entry, excluded = descriptor(row, clip, lookup)
                    if excluded:
                        report[excluded] += 1
                        continue
                    if choose is not None and not choose(entry):
                        report["not_chosen"] = report.get("not_chosen", 0) + 1
                        continue
                    filename = f"image-{entry['id']:09d}.ppm"
                    write_ppm(frame, destination / filename)
                    emit(dict(type="image", file=filename, **entry))
                    report["selected"] += 1

            configuration = read_range(config, integer(clip, "offset"), integer(clip, "bytes"))
            for row in selected_rows(recording, summary, clip_id):
                data = read_range(payload, integer(row, "offset"), integer(row, "bytes"))
                packet = av.Packet((configuration if report["available"] == 0 else b"") + data)
                packet.pts = links.submit(row)
                packet.time_base = TIME_BASE  # No invented decode timestamp or duration.
                report["available"] += 1
                accept(decoder.decode(packet))
            require(report["available"] > 0, "No complete camera access units")
            accept(decoder.decode(None))
            links.finish()
            require(report["decoded"] == report["available"], "Decoded image count mismatch")
            require(report["selected"] > 0, "No eligible calibrated tracked camera images")
            emit(dict(type="summary", **report))
        require(source_signature(recording) == signature, "Recording changed during RGB replay")
    except BaseException:
        # Only remove files our fresh private directory can have created.
        for path in destination.iterdir():
            if path.name == "images.jsonl" or (
                path.name.startswith("image-") and path.suffix == ".ppm"
            ):
                path.unlink(missing_ok=True)
        try:
            destination.rmdir()
        except OSError:
            pass
        raise
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("recording", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--clip", type=int, required=True)
    args = parser.parse_args()
    print(json.dumps(decode_rgb(args.recording, args.clip, args.output), indent=2))


if __name__ == "__main__":
    main()
