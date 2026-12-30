"""Extract one camera-only clip's Annex B bytes and exact observation metadata."""

import argparse
import csv
import io
import itertools
import json
from pathlib import Path
import shutil
import subprocess

from tools.capture.reader import (
    VIDEO_CLIP_FIELDS,
    VIDEO_FIELDS,
    integer,
    read_capture,
    require,
    rows,
)

COPY_CHUNK = 65536
SIDECAR_FIELDS = VIDEO_FIELDS + ["output_offset", "pose_link_state"]
SOURCE_FILES = (
    "manifest.json",
    "complete.json",
    "poses.csv",
    "video_clips.csv",
    "video_config.bin",
    "video.csv",
    "video.bin",
)


def source_signature(directory):
    """Catch ordinary changes; the caller must use an inactive recording or immutable copy."""
    signature = []
    for name in SOURCE_FILES:
        try:
            stat = (directory / name).stat()
            signature.append((stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns))
        except FileNotFoundError:
            signature.append(None)
    return signature


def selected_rows(directory, summary, clip_id):
    """Read only the prefix that the capture reader validated."""
    records = rows(directory / "video.csv", VIDEO_FIELDS, summary["complete"])
    for row in itertools.islice(records, summary["video_count"]):
        if integer(row, "clip_id") == clip_id:
            yield row


def csv_line(values):
    output = io.StringIO(newline="")
    csv.writer(output, lineterminator="\n").writerow(values)
    return output.getvalue().encode("utf-8")


def sidecar_row(row, output_offset, pose_count):
    pose = integer(row, "pose_id", optional=True)
    state = "ABSENT" if pose is None else "RESOLVED" if pose < pose_count else "UNRESOLVED"
    return csv_line([row[key] for key in VIDEO_FIELDS] + [output_offset, state]), state


def copy_range(source, output, offset, length):
    """Copy known complete payloads without allocating an access-unit-sized buffer."""
    source.seek(offset)
    remaining = length
    while remaining:
        data = source.read(min(remaining, COPY_CHUNK))
        require(bool(data), "Video payload changed during extraction")
        output.write(data)
        remaining -= len(data)


def extract_clip(recording, clip_id, destination):
    """Create a new private directory with one elementary stream, sidecar CSV and manifest.

    The output remains in recorded decode order. It is not a timed container and we do not
    synthesize frame durations, DTS, presentation order or synchronization.
    """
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
    require(
        clip is not None and integer(clip, "id") == clip_id, "Video clip changed during extraction"
    )
    filename = "clip.h264" if clip["codec"] == "H264" else "clip.h265"
    config_length = integer(clip, "bytes")
    output_bytes = config_length
    header = csv_line(SIDECAR_FIELDS)
    sidecar_bytes = len(header)
    count = unresolved = 0
    for row in selected_rows(recording, summary, clip_id):
        encoded, state = sidecar_row(row, output_bytes, summary["pose_count"])
        sidecar_bytes += len(encoded)
        output_bytes += integer(row, "bytes")
        count += 1
        unresolved += state == "UNRESOLVED"
    require(count > 0, "No complete access units in this clip")
    report = {
        "clip_id": clip_id,
        "codec": clip["codec"],
        "access_units": count,
        "bitstream_bytes": output_bytes,
        "unresolved_pose_links": unresolved,
        "capture_complete": summary["complete"],
        "run_video_cut_short": any(
            key in summary.get("cut_short_streams", ()) for key in ("video", "video_clips")
        ),
        "run_unindexed_video_bytes": summary["unindexed_video_bytes"],
        "run_unindexed_video_config_bytes": summary["unindexed_video_config_bytes"],
    }
    metadata = (
        json.dumps(
            {
                **report,
                "bitstream": filename,
                "sidecar": "access_units.csv",
                "original_clip_fields": clip,
                "config_output_offset": 0,
                "config_bytes": config_length,
                "timing": "Original encoder PTS_us and native/acquisition nanoseconds in access_units.csv; no DTS or duration inferred.",
            },
            indent=2,
        ).encode("utf-8")
        + b"\n"
    )
    require(source_signature(recording) == signature, "Recording changed during extraction")
    require(
        shutil.disk_usage(destination.parent).free >= output_bytes + sidecar_bytes + len(metadata),
        "Not enough storage for video extraction",
    )

    # Exclusively create a directory; never replace an existing export or its children.
    destination.mkdir(mode=0o700)
    created = []
    try:
        with (
            (recording / "video_config.bin").open("rb") as config,
            (recording / "video.bin").open("rb") as video,
            (destination / filename).open("xb") as bitstream,
        ):
            created.append(destination / filename)
            with (destination / "access_units.csv").open("xb") as sidecar:
                created.append(destination / "access_units.csv")
                copy_range(config, bitstream, integer(clip, "offset"), config_length)
                sidecar.write(header)
                written, side_written, seen, lost = config_length, len(header), 0, 0
                for row in selected_rows(recording, summary, clip_id):
                    encoded, state = sidecar_row(row, written, summary["pose_count"])
                    length = integer(row, "bytes")
                    require(
                        written + length <= output_bytes and seen < count,
                        "Video index changed during extraction",
                    )
                    copy_range(video, bitstream, integer(row, "offset"), length)
                    sidecar.write(encoded)
                    written += length
                    side_written += len(encoded)
                    seen += 1
                    lost += state == "UNRESOLVED"
                require(
                    (written, side_written, seen, lost)
                    == (output_bytes, sidecar_bytes, count, unresolved),
                    "Video index changed during extraction",
                )
        with (destination / "clip.json").open("xb") as out:
            created.append(destination / "clip.json")
            out.write(metadata)
        require(source_signature(recording) == signature, "Recording changed during extraction")
    except BaseException:
        for path in created:
            path.unlink(missing_ok=True)
        # Never recursively remove unexpected files in a destination.
        try:
            destination.rmdir()
        except OSError:
            pass
        raise
    return report


def decode_check(destination, report):
    """Optional real decoder check after extraction, never modifying the clip or sidecar."""
    expected = report["access_units"]
    result = {"status": "UNAVAILABLE", "expected_access_units": expected, "decoded_frames": None}
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is None:
        return result
    codec = "h264" if report["codec"] == "H264" else "hevc"
    filename = "clip.h264" if codec == "h264" else "clip.h265"
    path = (Path(destination) / filename).resolve()
    # Do not let the raw demuxer invent a comparison with recorded PTS: just decode all
    # selected frames in a local elementary stream, with no rate conversion or media output.
    command = [
        ffmpeg,
        "-nostdin",
        "-hide_banner",
        "-loglevel",
        "error",
        "-xerror",
        "-err_detect",
        "explode",
        "-protocol_whitelist",
        "file,pipe",
        "-f",
        codec,
        "-i",
        str(path),
        "-map",
        "0:v:0",
        "-an",
        "-sn",
        "-dn",
        "-fps_mode",
        "passthrough",
        "-progress",
        "pipe:1",
        "-nostats",
        "-f",
        "null",
        "-",
    ]
    try:
        # Consume progress a line at a time even for a long recording. No raw decoder
        # logs (which can include file names/codec metadata) are retained or printed.
        with subprocess.Popen(
            command,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        ) as process:
            finished = False
            for line in process.stdout:
                key, _, value = line.strip().partition("=")
                if key == "frame" and value.strip().isascii() and value.strip().isdecimal():
                    result["decoded_frames"] = int(value)
                if key == "progress":
                    finished = value == "end"
            succeeded = process.wait() == 0
    except OSError:
        return result
    if not succeeded or not finished or result["decoded_frames"] is None:
        result["status"] = "FAILED"
    elif result["decoded_frames"] != expected:
        result["status"] = "COUNT_MISMATCH"
    else:
        result["status"] = "PASSED"
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("recording", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--clip", type=int, required=True)
    parser.add_argument(
        "--decode-check",
        action="store_true",
        help="After extraction, check the decoded frame count with local FFmpeg",
    )
    args = parser.parse_args()
    report = extract_clip(args.recording, args.clip, args.destination)
    if args.decode_check:
        report["decode_check"] = decode_check(args.destination, report)
    print(json.dumps(report, indent=2))
    return int(args.decode_check and report["decode_check"]["status"] != "PASSED")


if __name__ == "__main__":
    raise SystemExit(main())
