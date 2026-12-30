"""Validate a WiFi Heatmap v1 capture, or reconstruct one recorded depth frame as PLY.

The capture is local, personal data. The CLI reports aggregate diagnostics, not raw identifiers or positions.
"""

import argparse
import csv
import json
import math
import struct
from array import array
from collections import defaultdict
from pathlib import Path

MAX_JSON = 16_384
MAX_LINE = 4096
POSE_FIELDS = "id,elapsed_ns,frame_ns,segment,tracking,x,y,z,qx,qy,qz,qw,anchor_x,anchor_y,anchor_z,anchor_qx,anchor_qy,anchor_qz,anchor_qw,ground_y_m,plan_tx_m,plan_ty_m,plan_cos,plan_sin".split(
    ","
)
WIFI_FIELDS = "id,elapsed_ns,wall_ms,pose_id,pose_age_ns,network,rssi_dbm,frequency_mhz,link_mbps,unchanged_ms,ap_identity_available,ping_ms,loss_pct,down_mbps,up_mbps,ping_outcome,ping_start_ns,ping_end_ns,speed_start_ns,speed_end_ns,plan_x_m,plan_y_m,height_m".split(
    ","
)
DEPTH_FIELDS = "id,elapsed_ns,frame_ns,depth_ns,pose_id,segment,kind,width,height,fx,fy,cx,cy,offset,depth_bytes,confidence_bytes".split(
    ","
)
TRANSFORM = ("x", "y", "z", "qx", "qy", "qz", "qw")


class TimingRange:
    """Fixed-memory extrema and file-order differences, not a resampled clock."""

    def __init__(self):
        self.count = self.decreases = self.repeats = 0
        self.low = self.high = self.previous = None

    def add(self, value):
        if value is None:
            return
        if self.previous is not None:
            self.decreases += value < self.previous
            self.repeats += value == self.previous
        self.low = value if self.low is None else min(self.low, value)
        self.high = value if self.high is None else max(self.high, value)
        self.previous = value
        self.count += 1

    def summary(self):
        return {
            "count": self.count,
            "span": None if self.low is None else self.high - self.low,
            "file_order_decreases": self.decreases,
            "adjacent_repeats": self.repeats,
        }


class CaptureTiming:
    """Observe only rows already accepted by the reader. Never retain identifiers or poses."""

    def __init__(self, start):
        self.start = start
        self.elapsed = defaultdict(TimingRange)
        self.native = defaultdict(lambda: defaultdict(TimingRange))
        self.links = {}
        self.wifi_age = TimingRange()

    def observe(self, stream, elapsed, *, native=None, link=None, age=None):
        self.elapsed[stream].add(elapsed)
        for name, value in (native or {}).items():
            self.native[stream][name].add(value)
        if link is not None:
            counts = self.links.setdefault(stream, {"resolved": 0, "absent": 0, "unresolved": 0})
            counts[link] += 1
        self.wifi_age.add(age)

    def report(self, streams, end):
        result = {}
        for key in streams:
            elapsed = self.elapsed.get(key, TimingRange())
            result[key] = {
                "count": elapsed.count,
                "first_offset_ns": None if elapsed.low is None else elapsed.low - self.start,
                "last_offset_ns": None if elapsed.high is None else elapsed.high - self.start,
                "span_ns": None if elapsed.low is None else elapsed.high - elapsed.low,
                "file_order_decreases": elapsed.decreases,
                "adjacent_repeats": elapsed.repeats,
                "native": {
                    name: values.summary() for name, values in self.native.get(key, {}).items()
                },
            }
            if key in ("wifi", "raw_depth", "smoothed_depth", "feature_points", "planes", "video"):
                result[key]["pose_links"] = self.links.get(
                    key, {"resolved": 0, "absent": 0, "unresolved": 0}
                )
        return {
            "run_duration_ns": None if end is None else end - self.start,
            "streams": result,
            "resolved_wifi_pose_age_ns": {
                "count": self.wifi_age.count,
                "min": self.wifi_age.low,
                "max": self.wifi_age.high,
            },
        }


def link_state(pose_id, pose):
    return "absent" if pose_id is None else "unresolved" if pose is None else "resolved"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read_json(path):
    with path.open("rb") as stream:
        raw = stream.read(MAX_JSON + 1)
    require(len(raw) <= MAX_JSON, f"{path.name}: metadata too large")
    result = json.loads(raw)
    require(isinstance(result, dict), f"{path.name}: expected object")
    return result


def rows(path, fields, complete):
    """Only newline-terminated rows are records. A torn last row is recoverable if incomplete."""
    with path.open("rb") as stream:
        expected = ",".join(fields).encode() + b"\n"
        require(stream.readline(MAX_LINE + 1) == expected, f"{path.name}: invalid header")
        sequence = 0
        while raw := stream.readline(MAX_LINE + 1):
            require(len(raw) <= MAX_LINE, f"{path.name}: row too large")
            require(raw.endswith(b"\n"), f"{path.name}: truncated row")
            values = next(csv.reader([raw.decode("utf-8").rstrip("\n")], strict=True))
            require(len(values) == len(fields), f"{path.name}: wrong field count")
            row = dict(zip(fields, values))
            require(integer(row, "id") == sequence, f"{path.name}: non-contiguous IDs")
            sequence += 1
            yield row


def recover_records(records, complete, cut, key):
    """Stop at a damaged record only for interrupted captures; never skip ahead."""
    try:
        yield from records
    except (ValueError, csv.Error, FileNotFoundError, RecursionError, OverflowError):
        if complete:
            raise
        cut.add(key)


def integer(row, key, optional=False):
    value = row[key]
    if value == "" and optional:
        return None
    require(value.isascii() and value.isdecimal(), f"{key}: expected non-negative integer")
    result = int(value)
    require(result <= 2**63 - 1, f"{key}: out of range")
    return result


def number(row, key, optional=False):
    value = row[key]
    if value == "" and optional:
        return None
    n = float(value)
    require(math.isfinite(n), f"{key}: nonfinite")
    return n


def transform(row, prefix=""):
    fields = [number(row, prefix + k, optional=True) for k in TRANSFORM]
    if all(v is None for v in fields):
        return None
    require(all(v is not None for v in fields), "Partial transform")
    return tuple(fields)


class PoseIndex:
    """Compact numeric index; no arbitrary recording-wide limit."""

    def __init__(self):
        self.elapsed = array("q")
        self.frame = array("q")
        self.tracked = bytearray()
        self.segment = array("q")

    def append(self, item):
        elapsed, frame, tracked, segment = item
        self.elapsed.append(elapsed)
        self.frame.append(-1 if frame is None else frame)
        self.tracked.append(tracked)
        self.segment.append(segment)

    def __len__(self):
        return len(self.elapsed)

    def __getitem__(self, index):
        frame = self.frame[index]
        return (
            self.elapsed[index],
            None if frame < 0 else frame,
            bool(self.tracked[index]),
            self.segment[index],
        )


def pose_records(directory, complete, start, state):
    for row in rows(directory / "poses.csv", POSE_FIELDS, complete):
        elapsed = integer(row, "elapsed_ns")
        frame = integer(row, "frame_ns", optional=True)
        segment = integer(row, "segment")
        require(elapsed >= start, "Pose predates run")
        require(row["tracking"] in ("TRACKING", "PAUSED", "STOPPED"), "Unknown tracking state")
        camera = transform(row)
        anchor = transform(row, "anchor_")
        number(row, "ground_y_m", optional=True)
        alignment = [
            number(row, k, optional=True)
            for k in ("plan_tx_m", "plan_ty_m", "plan_cos", "plan_sin")
        ]
        require(
            all(v is None for v in alignment) or all(v is not None for v in alignment),
            "Partial plan registration",
        )
        require((camera is not None) == (row["tracking"] == "TRACKING"), "Tracking/pose mismatch")
        require(camera is not None or anchor is None, "Anchor without camera pose")
        require(state == "ENABLED", "Pose rows in inactive source")
        yield elapsed, frame, camera is not None, segment


def resolved_pose(poses, pose_id, complete, pose_state, message):
    if pose_id is None:
        return None
    if pose_id >= len(poses) and not complete and pose_state == "ENABLED":
        return None
    require(pose_id < len(poses) and poses[pose_id][2], message)
    return poses[pose_id]


def wifi_records(directory, complete, start, poses, streams, timing=None):
    for row in rows(directory / "wifi.csv", WIFI_FIELDS, complete):
        elapsed = integer(row, "elapsed_ns")
        integer(row, "wall_ms")
        require(elapsed >= start, "Wi-Fi event predates run")
        require(
            row["network"] in ("VERIFIED", "UNVERIFIED", "CHANGED", "UNAVAILABLE"),
            "Unknown network state",
        )
        pose_id = integer(row, "pose_id", optional=True)
        age = integer(row, "pose_age_ns", optional=True)
        require((pose_id is None) == (age is None), "Incomplete Wi-Fi pose association")
        pose = resolved_pose(
            poses, pose_id, complete, streams["poses"], "Invalid Wi-Fi pose reference"
        )
        if pose is not None:
            require(elapsed - pose[0] == age, "Wrong Wi-Fi pose age")
        for key in (
            "rssi_dbm",
            "frequency_mhz",
            "link_mbps",
            "ping_ms",
            "loss_pct",
            "down_mbps",
            "up_mbps",
            "plan_x_m",
            "plan_y_m",
            "height_m",
        ):
            number(row, key, optional=True)
        integer(row, "unchanged_ms", optional=True)
        require(row["ap_identity_available"] in ("", "true", "false"), "Invalid identity state")
        require(
            row["ping_outcome"] in ("", "Unavailable", "ConnectionChanged", "Measured"),
            "Invalid ping outcome",
        )
        require(bool(row["plan_x_m"]) == bool(row["plan_y_m"]), "Incomplete plan position")
        latest = elapsed
        for first, last in (("ping_start_ns", "ping_end_ns"), ("speed_start_ns", "speed_end_ns")):
            began = integer(row, first, optional=True)
            ended = integer(row, last, optional=True)
            require(began is None or began >= elapsed, "Probe predates measurement")
            require(ended is None or began is not None and ended >= began, "Invalid probe range")
            latest = max(latest, ended or elapsed)
        require(streams["wifi"] == "ENABLED", "Wi-Fi rows in inactive source")
        if timing is not None:
            timing.observe(
                "wifi",
                elapsed,
                link=link_state(pose_id, pose),
                age=age if pose is not None else None,
            )
        yield latest, pose_id is not None and pose is None


def depth_records(directory, complete, start, poses, streams, timing=None):
    size = (directory / "depth.bin").stat().st_size
    offset = 0
    for row in rows(directory / "depth.csv", DEPTH_FIELDS, complete):
        width, height = integer(row, "width"), integer(row, "height")
        pixels = width * height
        require(width > 0 and height > 0, "Invalid depth dimensions")
        require(row["kind"] in ("RAW", "SMOOTHED"), "Unknown depth source")
        depth, confidence = integer(row, "depth_bytes"), integer(row, "confidence_bytes")
        require(depth == 2 * pixels, "Invalid depth length")
        require(confidence == (pixels if row["kind"] == "RAW" else 0), "Invalid confidence length")
        require(integer(row, "offset") == offset, "Non-contiguous depth offset")
        end = offset + depth + confidence
        require(end <= size, "Truncated depth payload")
        elapsed = integer(row, "elapsed_ns")
        frame = integer(row, "frame_ns")
        depth_ns = integer(row, "depth_ns")
        require(elapsed >= start, "Depth predates run")
        segment = integer(row, "segment")
        pose_id = integer(row, "pose_id", optional=True)
        pose = resolved_pose(
            poses, pose_id, complete, streams["poses"], "Invalid depth pose reference"
        )
        if pose is not None:
            require(pose[1] == frame, "Depth and associated pose frame differ")
            require(pose[3] == segment, "Depth and associated pose segment differ")
        require(number(row, "fx") > 0 and number(row, "fy") > 0, "Invalid focal length")
        number(row, "cx")
        number(row, "cy")
        key = "raw_depth" if row["kind"] == "RAW" else "smoothed_depth"
        require(streams[key] == "ENABLED", "Depth row in inactive source")
        if timing is not None:
            timing.observe(
                key,
                elapsed,
                native={"frame_ns": frame, "depth_ns": depth_ns},
                link=link_state(pose_id, pose),
            )
        yield row, end, pose_id is not None and pose is None
        offset = end
    require(offset == size, "Unindexed depth bytes")


UNCALIBRATED_STREAMS = {
    "accelerometer_uncalibrated",
    "gyroscope_uncalibrated",
    "magnetometer_uncalibrated",
}
MOTION_STREAMS = {"accelerometer", "gyroscope", "magnetometer", "barometer"} | UNCALIBRATED_STREAMS
AUXILIARY_STREAMS = MOTION_STREAMS | {
    "connected_identity",
    "wifi_scan",
    "tracking",
    "light",
    "camera_intrinsics",
}
MAX_AUX_RECORD_BYTES = 16_384


def nonnegative_integer(value):
    return type(value) is int and 0 <= value <= 2**63 - 1


def finite_number(value):
    if type(value) not in (int, float):
        return False
    try:
        return math.isfinite(value)
    except OverflowError:
        return False


def validate_aux(row, key):
    """Fixed small observation schemas; do not expose raw values in errors."""
    if key in MOTION_STREAMS:
        values = row.get("values")
        require(nonnegative_integer(row.get("sensor_ns")), "Invalid sensor timestamp")
        require(
            isinstance(values, list)
            and len(values)
            == (1 if key == "barometer" else 6 if key in UNCALIBRATED_STREAMS else 3)
            and all(finite_number(v) for v in values),
            "Invalid motion values",
        )
        require(
            row.get("accuracy") is None or type(row["accuracy"]) is int, "Invalid sensor accuracy"
        )
    elif key in ("connected_identity", "wifi_scan"):
        for field in ("ssid", "bssid", "capabilities"):
            require(
                row.get(field) is None or isinstance(row[field], str), "Invalid radio metadata text"
            )
        ssid, encoding = row.get("ssid"), row.get("ssid_encoding")
        require(
            (ssid is None and encoding is None)
            or (ssid is not None and encoding in ("TEXT", "HEX")),
            "Invalid SSID encoding",
        )
        if encoding == "HEX":
            require(
                bool(ssid)
                and len(ssid) % 2 == 0
                and all(c in "0123456789abcdefABCDEF" for c in ssid),
                "Invalid hexadecimal SSID",
            )
        for field in (
            "frequency_mhz",
            "rssi_dbm",
            "channel_width",
            "center_freq0_mhz",
            "center_freq1_mhz",
            "wifi_standard",
        ):
            require(
                row.get(field) is None or type(row[field]) is int, "Invalid radio metadata number"
            )
        if key == "connected_identity":
            require(
                row.get("state") in ("CONNECTED", "DISCONNECTED", "UNKNOWN"),
                "Invalid connection state",
            )
            require(
                row["state"] != "DISCONNECTED"
                or all(row.get(f) is None for f in ("ssid", "bssid", "frequency_mhz", "rssi_dbm")),
                "Disconnected identity has AP fields",
            )
        if key == "wifi_scan":
            require(nonnegative_integer(row.get("batch_id")), "Invalid scan batch")
            timestamp = row.get("observed_us")
            require(timestamp is None or nonnegative_integer(timestamp), "Invalid scan timestamp")
            require(
                timestamp is not None
                or all(
                    row.get(f) is None
                    for f in (
                        "ssid",
                        "bssid",
                        "frequency_mhz",
                        "rssi_dbm",
                        "capabilities",
                        "channel_width",
                        "center_freq0_mhz",
                        "center_freq1_mhz",
                        "wifi_standard",
                    )
                ),
                "Invalid empty scan",
            )
    else:
        require(
            nonnegative_integer(row.get("frame_ns")) and nonnegative_integer(row.get("segment")),
            "Invalid frame association",
        )
        if key == "tracking":
            require(
                row.get("tracking") in ("TRACKING", "PAUSED", "STOPPED"), "Invalid tracking state"
            )
            require(
                row.get("failure_reason") is None or isinstance(row["failure_reason"], str),
                "Invalid tracking reason",
            )
        elif key == "light":
            require(type(row.get("valid")) is bool, "Invalid light state")
            intensity, color = row.get("pixel_intensity"), row.get("color_correction")
            require(intensity is None or finite_number(intensity), "Invalid intensity")
            require(
                color is None
                or isinstance(color, list)
                and len(color) == 4
                and all(finite_number(v) for v in color),
                "Invalid light color",
            )
            require(
                row["valid"] or intensity is None and color is None, "Invalid light observation"
            )
        elif key == "camera_intrinsics":
            require(
                all(nonnegative_integer(row.get(f)) and row[f] > 0 for f in ("width", "height")),
                "Invalid camera dimensions",
            )
            require(
                all(finite_number(row.get(f)) for f in ("fx", "fy", "cx", "cy"))
                and row["fx"] > 0
                and row["fy"] > 0,
                "Invalid camera intrinsics",
            )


def auxiliary_records(directory, key, complete, start, state, timing=None):
    count = 0
    path = directory / (key + ".jsonl")
    with path.open("rb") as stream:
        while raw := stream.readline(MAX_AUX_RECORD_BYTES + 1):
            require(len(raw) <= MAX_AUX_RECORD_BYTES, "Invalid auxiliary metadata record length")
            require(raw.endswith(b"\n"), "Truncated auxiliary record")
            try:
                row = json.loads(raw)
            except (ValueError, UnicodeError):
                raise ValueError("Invalid auxiliary JSON") from None
            require(
                isinstance(row, dict) and nonnegative_integer(row.get("id")) and row["id"] == count,
                "Invalid auxiliary record ID",
            )
            require(state == "ENABLED", "Auxiliary record in inactive source")
            elapsed = row.get("elapsed_ns")
            require(
                nonnegative_integer(elapsed) and elapsed >= start, "Invalid auxiliary elapsed time"
            )
            validate_aux(row, key)
            if timing is not None:
                # Ignore unknown future fields; only these native timestamps were validated.
                if key in MOTION_STREAMS:
                    native = {"sensor_ns": row["sensor_ns"]}
                elif key == "wifi_scan":
                    native = {"observed_us": row.get("observed_us")}
                elif key in ("tracking", "light", "camera_intrinsics"):
                    native = {"frame_ns": row["frame_ns"]}
                else:
                    native = {}
                timing.observe(key, elapsed, native=native)
            yield elapsed
            count += 1


GEOMETRY_PREFIX = "id,elapsed_ns,frame_ns,segment,pose_id,"
POINT_FIELDS = (GEOMETRY_PREFIX + "point_ns,count,offset").split(",")
PLANE_FIELDS = (
    GEOMETRY_PREFIX
    + "plane_id,type,tracking,subsumed_by,x,y,z,qx,qy,qz,qw,extent_x,extent_z,count,offset"
).split(",")
GEOMETRY_STREAMS = {"feature_points": (POINT_FIELDS, "<4fi"), "planes": (PLANE_FIELDS, "<2f")}


def validate_geometry_metadata(row, key):
    if key == "feature_points":
        integer(row, "point_ns")
    else:
        plane = integer(row, "plane_id")
        parent = integer(row, "subsumed_by", optional=True)
        require(plane != parent, "Plane subsumes itself")
        require(
            row["type"] in ("HORIZONTAL_UPWARD_FACING", "HORIZONTAL_DOWNWARD_FACING", "VERTICAL"),
            "Invalid plane type",
        )
        require(row["tracking"] in ("TRACKING", "PAUSED", "STOPPED"), "Invalid plane tracking")
        center = transform(row)
        x, z = (number(row, k, optional=True) for k in ("extent_x", "extent_z"))
        require(
            (x is None) == (z is None) and (x is None or x >= 0 and z >= 0), "Invalid plane extents"
        )
        require(
            center is not None or x is None and integer(row, "count") == 0,
            "Plane geometry without center",
        )
        require(
            row["tracking"] != "TRACKING" or center is not None and x is not None,
            "Missing tracked plane geometry",
        )


def geometry_records(directory, key, complete, start, poses, streams, timing=None):
    fields, fmt = GEOMETRY_STREAMS[key]
    stride = struct.calcsize(fmt)
    offset = 0
    with (directory / (key + ".bin")).open("rb") as payload:
        size = (directory / (key + ".bin")).stat().st_size
        for row in rows(directory / (key + ".csv"), fields, complete):
            count = integer(row, "count")
            require(integer(row, "offset") == offset, "Non-contiguous geometry offset")
            end = offset + count * stride
            require(end <= size, "Truncated geometry payload")
            elapsed = integer(row, "elapsed_ns")
            frame, segment = integer(row, "frame_ns"), integer(row, "segment")
            require(
                elapsed >= start and streams[key] == "ENABLED", "Invalid geometry source or time"
            )
            pose_id = integer(row, "pose_id", optional=True)
            pose = resolved_pose(
                poses, pose_id, complete, streams["poses"], "Invalid geometry pose reference"
            )
            require(
                pose is None or pose[1] == frame and pose[3] == segment,
                "Wrong geometry pose association",
            )
            validate_geometry_metadata(row, key)
            # Fixed working buffers; we validate each whole frame, never load the whole run.
            for first in range(0, count, 4096):
                n = min(count - first, 4096)
                raw = payload.read(n * stride)
                require(len(raw) == n * stride, "Truncated geometry payload")
                for values in struct.iter_unpack(fmt, raw):
                    if key == "feature_points":
                        require(
                            all(math.isfinite(v) for v in values[:4]) and 0 <= values[3] <= 1,
                            "Invalid feature point",
                        )
                    else:
                        require(all(math.isfinite(v) for v in values), "Invalid plane polygon")
            if timing is not None:
                native = {"frame_ns": frame}
                if key == "feature_points":
                    native["point_ns"] = integer(row, "point_ns")
                timing.observe(key, elapsed, native=native, link=link_state(pose_id, pose))
            yield elapsed, end, pose_id is not None and pose is None
            offset = end
        require(offset == size, "Unindexed geometry bytes")


VIDEO_CLIP_FIELDS = "id,elapsed_ns,segment,codec,width,height,rotation_degrees,offset,bytes".split(
    ","
)
VIDEO_FIELDS = "id,clip_id,elapsed_ns,frame_ns,segment,pose_id,pts_us,key_frame,fx,fy,cx,cy,offset,bytes".split(
    ","
)


def video_payload(payload, row, offset, size):
    length = integer(row, "bytes")
    require(integer(row, "offset") == offset, "Non-contiguous video offset")
    end = offset + length
    require(end <= size, "Truncated video payload")
    payload.seek(offset)
    prefix = payload.read(min(length, 5))
    require(
        (length > 3 and prefix.startswith(b"\x00\x00\x01"))
        or (length > 4 and prefix.startswith(b"\x00\x00\x00\x01")),
        "Missing Annex B start code",
    )
    return end


def video_clips(directory, complete, start, state):
    offset, previous = 0, start
    path = directory / "video_config.bin"
    with path.open("rb") as payload:
        size = path.stat().st_size
        for row in rows(directory / "video_clips.csv", VIDEO_CLIP_FIELDS, complete):
            elapsed, segment = integer(row, "elapsed_ns"), integer(row, "segment")
            require(state == "ENABLED" and elapsed >= previous, "Invalid clip start or source")
            require(row["codec"] in ("H264", "H265"), "Invalid video codec")
            require(
                integer(row, "width") > 0 and integer(row, "height") > 0, "Invalid video dimensions"
            )
            require(integer(row, "rotation_degrees") in (0, 90, 180, 270), "Invalid video rotation")
            end = video_payload(payload, row, offset, size)
            yield elapsed, segment, end
            offset, previous = end, elapsed
        require(offset == size, "Unindexed video configuration bytes")


def video_records(
    directory, complete, start, poses, streams, clip_times, clip_segments, timing=None
):
    offset, last_clip = 0, -1
    path = directory / "video.bin"
    with path.open("rb") as payload:
        size = path.stat().st_size
        for row in rows(directory / "video.csv", VIDEO_FIELDS, complete):
            clip = integer(row, "clip_id")
            elapsed, frame, segment = (
                integer(row, k) for k in ("elapsed_ns", "frame_ns", "segment")
            )
            integer(row, "pts_us")
            require(
                streams["video"] == "ENABLED" and elapsed >= start, "Invalid video source or time"
            )
            require(last_clip <= clip < len(clip_times), "Invalid video clip reference")
            require(
                segment == clip_segments[clip]
                and elapsed >= clip_times[clip]
                and (clip == len(clip_times) - 1 or elapsed <= clip_times[clip + 1]),
                "Video frame outside clip",
            )
            require(row["key_frame"] in ("true", "false"), "Invalid keyframe flag")
            require(clip == last_clip or row["key_frame"] == "true", "Clip starts without keyframe")
            intrinsics = [number(row, k, optional=True) for k in ("fx", "fy", "cx", "cy")]
            require(
                all(v is None for v in intrinsics)
                or all(v is not None for v in intrinsics)
                and intrinsics[0] > 0
                and intrinsics[1] > 0,
                "Invalid video intrinsics",
            )
            pose_id = integer(row, "pose_id", optional=True)
            pose = resolved_pose(
                poses, pose_id, complete, streams["poses"], "Invalid video pose reference"
            )
            require(
                pose is None or pose[1] == frame and pose[3] == segment,
                "Wrong video pose association",
            )
            end = video_payload(payload, row, offset, size)
            if timing is not None:
                # The original encoder PTS belongs to its clip; don't aggregate it across clips.
                timing.observe(
                    "video", elapsed, native={"frame_ns": frame}, link=link_state(pose_id, pose)
                )
            yield elapsed, end, pose_id is not None and pose is None
            offset, last_clip = end, clip
        require(offset == size, "Unindexed video bytes")


def read_capture(directory, timing=False):
    directory = Path(directory)
    paths = [
        directory / name
        for name in ("manifest.json", "poses.csv", "wifi.csv", "depth.csv", "depth.bin")
    ]
    marker = directory / "complete.json"
    if marker.is_file():
        paths.append(marker)
    manifest = read_json(paths[0])
    require(manifest.get("schema_version") == 1, "Unsupported capture version")
    require(manifest.get("mode") in ("MANUAL", "STANDALONE", "ALIGNED"), "Unknown capture mode")
    streams = manifest.get("streams")
    known = {"poses", "wifi", "raw_depth", "smoothed_depth"} | AUXILIARY_STREAMS
    states = {"ENABLED", "DISABLED", "PERMISSION_DENIED", "UNAVAILABLE"}
    require(isinstance(streams, dict) and known <= set(streams), "Required capture streams missing")
    geometry_keys = set(GEOMETRY_STREAMS) & set(streams)
    known |= geometry_keys
    has_video = "video" in streams
    if has_video:
        known.add("video")
    require(
        all(isinstance(streams[k], str) and streams[k] in states for k in known),
        "Invalid stream status",
    )
    start = manifest.get("start_elapsed_ns")
    require(type(start) is int and start >= 0, "Invalid run start")
    complete = marker.is_file()
    stats = CaptureTiming(start) if timing else None
    cut = set()
    poses = PoseIndex()
    for pose in recover_records(
        pose_records(directory, complete, start, streams["poses"]), complete, cut, "poses"
    ):
        poses.append(pose)
        if stats is not None:
            stats.observe("poses", pose[0], native={"frame_ns": pose[1]})
    wifi, latest = 0, max(poses.elapsed, default=start)
    missing = {}
    for when, unresolved in recover_records(
        wifi_records(directory, complete, start, poses, streams, stats), complete, cut, "wifi"
    ):
        if unresolved:
            missing["wifi"] = missing.get("wifi", 0) + 1
        wifi += 1
        latest = max(latest, when)
    depth, indexed = 0, 0
    by_kind = {"raw_depth": 0, "smoothed_depth": 0}
    for row, indexed, unresolved in recover_records(
        depth_records(directory, complete, start, poses, streams, stats), complete, cut, "depth"
    ):
        if unresolved:
            missing["depth"] = missing.get("depth", 0) + 1
        latest = max(latest, integer(row, "elapsed_ns"))
        key = "raw_depth" if row["kind"] == "RAW" else "smoothed_depth"
        by_kind[key] += 1
        depth += 1
    auxiliary = {}
    for key in sorted(AUXILIARY_STREAMS):
        auxiliary[key] = 0
        for when in recover_records(
            auxiliary_records(directory, key, complete, start, streams[key], stats),
            complete,
            cut,
            key,
        ):
            auxiliary[key] += 1
            latest = max(latest, when)
    geometry, geometry_unindexed = {}, {}
    for key in sorted(geometry_keys):
        geometry[key], indexed_geometry = 0, 0
        for when, indexed_geometry, unresolved in recover_records(
            geometry_records(directory, key, complete, start, poses, streams, stats),
            complete,
            cut,
            key,
        ):
            geometry[key] += 1
            if unresolved:
                missing[key] = missing.get(key, 0) + 1
            latest = max(latest, when)
        payload = directory / (key + ".bin")
        geometry_unindexed[key] = (
            payload.stat().st_size if payload.exists() else 0
        ) - indexed_geometry
    video = {}
    if has_video:
        clip_times, clip_segments = array("q"), array("q")
        indexed_config, indexed_video = 0, 0
        for elapsed, segment, indexed_config in recover_records(
            video_clips(directory, complete, start, streams["video"]), complete, cut, "video_clips"
        ):
            clip_times.append(elapsed)
            clip_segments.append(segment)
            latest = max(latest, elapsed)
        video["video_clip_count"] = len(clip_times)
        video["video_count"] = 0
        for elapsed, indexed_video, unresolved in recover_records(
            video_records(
                directory, complete, start, poses, streams, clip_times, clip_segments, stats
            ),
            complete,
            cut,
            "video",
        ):
            video["video_count"] += 1
            if unresolved:
                missing["video"] = missing.get("video", 0) + 1
            latest = max(latest, elapsed)
        for name, indexed_bytes in (("video", indexed_video), ("video_config", indexed_config)):
            payload = directory / (name + ".bin")
            video["unindexed_" + name + "_bytes"] = (
                payload.stat().st_size if payload.exists() else 0
            ) - indexed_bytes
    result = {
        "complete": complete,
        **video,
        "pose_count": len(poses),
        "wifi_count": wifi,
        "depth_count": depth,
        "stream_status": {
            k: {"state": streams[k], "count": count}
            for k, count in {
                "poses": len(poses),
                "wifi": wifi,
                **by_kind,
                **auxiliary,
                **geometry,
            }.items()
        },
        "unindexed_depth_bytes": (paths[4].stat().st_size if paths[4].exists() else 0) - indexed,
    }
    if has_video:
        result["stream_status"]["video"] = {
            "state": streams["video"],
            "count": video["video_count"],
        }
    if geometry_unindexed:
        result["unindexed_geometry_bytes"] = geometry_unindexed
    if missing:
        result["unresolved_pose_links"] = missing
    if cut:
        result["cut_short_streams"] = sorted(cut)
    unknown = sorted(set(streams) - known)
    if unknown:
        result["unrecognized_streams"] = unknown
    if complete:
        final = read_json(marker)
        for k in ("pose_count", "wifi_count", "depth_count"):
            require(type(final.get(k)) is int and final[k] == result[k], f"Completion {k} mismatch")
        for k in (
            "dropped_poses",
            "dropped_wifi",
            "dropped_depth",
            "dropped_raw_depth",
            "dropped_smoothed_depth",
        ):
            require(type(final.get(k)) is int and final[k] >= 0, "Invalid drop count")
            result[k] = final[k]
        for name in ("aux_counts", "aux_drops"):
            values = final.get(name)
            require(
                isinstance(values, dict)
                and AUXILIARY_STREAMS <= set(values)
                and all(nonnegative_integer(values[k]) for k in AUXILIARY_STREAMS),
                "Invalid auxiliary completion counts",
            )
            if name == "aux_counts":
                require(
                    all(values[k] == auxiliary[k] for k in AUXILIARY_STREAMS),
                    "Auxiliary completion count mismatch",
                )
            else:
                result[name] = {k: values[k] for k in sorted(AUXILIARY_STREAMS)}
        if geometry_keys:
            for name in ("geometry_counts", "geometry_drops"):
                values = final.get(name)
                require(
                    isinstance(values, dict)
                    and geometry_keys <= set(values)
                    and all(nonnegative_integer(values[k]) for k in geometry_keys),
                    "Invalid geometry completion counts",
                )
                if name == "geometry_counts":
                    require(
                        all(values[k] == geometry[k] for k in geometry_keys),
                        "Geometry completion count mismatch",
                    )
                else:
                    result[name] = {k: values[k] for k in sorted(geometry_keys)}
        if has_video:
            for name in ("video_clip_count", "video_count"):
                require(
                    type(final.get(name)) is int and final[name] == result[name],
                    "Video completion count mismatch",
                )
            require(nonnegative_integer(final.get("dropped_video")), "Invalid video drop count")
            result["dropped_video"] = final["dropped_video"]
        require(
            result["dropped_depth"]
            == result["dropped_raw_depth"] + result["dropped_smoothed_depth"],
            "Depth drop counts mismatch",
        )
        require(
            type(final.get("end_elapsed_ns")) is int and final["end_elapsed_ns"] >= latest,
            "Invalid run end",
        )
        require(final.get("reason") in ("STOPPED", "STORAGE_FULL"), "Unknown completion reason")
        result["reason"] = final["reason"]
    if stats is not None:
        result["timing"] = stats.report(
            result["stream_status"], final["end_elapsed_ns"] if complete else None
        )
        result["timing"]["tracked_pose_count"] = sum(poses.tracked)
    return result


def _camera_point(i, millimetres, quality, width, fx, fy, cx, cy):
    if millimetres == 0 or quality == 0:
        return None
    x, y = i % width, i // width
    z = millimetres / 1000
    return ((x - cx) * z / fx, -(y - cy) * z / fy, -z, quality)


def camera_points(depth, confidence, width, height, fx, fy, cx, cy):
    """Reconstruct valid samples in the recorded camera frame: right, up, backwards, metres."""
    require(len(depth) == width * height * 2, "Wrong depth payload length")
    require(not confidence or len(confidence) == width * height, "Wrong confidence payload length")
    for i, (millimetres,) in enumerate(struct.iter_unpack("<H", depth)):
        point = _camera_point(
            i, millimetres, confidence[i] if confidence else None, width, fx, fy, cx, cy
        )
        if point is not None:
            yield point


def frame_points(stream, row):
    """Read large payloads in fixed working buffers; dimensions have no artificial format cap."""
    width, height = integer(row, "width"), integer(row, "height")
    total = width * height
    offset = integer(row, "offset")
    depth_size, confidence_size = integer(row, "depth_bytes"), integer(row, "confidence_bytes")
    fx, fy, cx, cy = [number(row, k) for k in ("fx", "fy", "cx", "cy")]
    for start in range(0, total, 32768):
        n = min(total - start, 32768)
        stream.seek(offset + 2 * start)
        raw = stream.read(2 * n)
        require(len(raw) == 2 * n, "Depth changed during reconstruction")
        quality = b""
        if confidence_size:
            stream.seek(offset + depth_size + start)
            quality = stream.read(n)
            require(len(quality) == n, "Confidence changed during reconstruction")
        for i, (millimetres,) in enumerate(struct.iter_unpack("<H", raw)):
            point = _camera_point(
                start + i, millimetres, quality[i] if quality else None, width, fx, fy, cx, cy
            )
            if point is not None:
                yield point


def rotate(q, point):
    """Rotate a vector by an observed xyzw quaternion, normalized for computation only."""
    norm = math.sqrt(sum(v * v for v in q))
    require(math.isfinite(norm) and norm > 0, "Invalid quaternion")
    x, y, z, w = (v / norm for v in q)
    px, py, pz = point
    tx, ty, tz = 2 * (y * pz - z * py), 2 * (z * px - x * pz), 2 * (x * py - y * px)
    return (
        px + w * tx + y * tz - z * ty,
        py + w * ty + z * tx - x * tz,
        pz + w * tz + x * ty - y * tx,
    )


def pose_point(observed, point, inverse=False):
    translation, q = observed[:3], observed[3:]
    if inverse:
        centered = tuple(p - t for p, t in zip(point, translation))
        return rotate((-q[0], -q[1], -q[2], q[3]), centered)
    return tuple(p + t for p, t in zip(rotate(q, point), translation))


def write_frame_ply(directory, frame_id, output, space="camera"):
    """Export a single frame in camera, frame-world or valid anchor-relative coordinates."""
    require(space in ("camera", "world", "anchor"), "Unknown coordinate space")
    summary = read_capture(directory)
    require(0 <= frame_id < summary["depth_count"], "Frame not present")
    directory = Path(directory)
    row = next(
        r
        for r in rows(directory / "depth.csv", DEPTH_FIELDS, summary["complete"])
        if integer(r, "id") == frame_id
    )
    pose_id = integer(row, "pose_id", optional=True)
    require(space == "camera" or pose_id is not None, "Frame has no associated pose")
    require(
        space == "camera" or pose_id < summary["pose_count"],
        "Frame has no recoverable associated pose",
    )
    # Camera-only reconstruction does not require the pose file at all.
    pose = None
    if space != "camera":
        pose = next(
            (
                r
                for r in recover_records(
                    rows(directory / "poses.csv", POSE_FIELDS, summary["complete"]),
                    summary["complete"],
                    set(),
                    "poses",
                )
                if integer(r, "id") == pose_id
            ),
            None,
        )
        require(pose is not None, "Frame has no recoverable associated pose")
    camera, anchor = (transform(pose), transform(pose, "anchor_")) if pose else (None, None)
    require(space != "anchor" or anchor is not None, "Frame has no valid anchor transform")
    confidence = integer(row, "confidence_bytes") > 0

    def points():
        with (directory / "depth.bin").open("rb") as stream:
            for x, y, z, quality in frame_points(stream, row):
                point = (x, y, z)
                if space != "camera":
                    point = pose_point(camera, point)
                if space == "anchor":
                    point = pose_point(anchor, point, inverse=True)
                yield (*point, quality)

    count = sum(1 for _ in points())
    with Path(output).open("x", encoding="ascii") as ply:
        ply.write("ply\nformat ascii 1.0\n")
        ply.write(
            f"comment {space} frame metres; capture segment {row['segment']}; not globally aligned\n"
        )
        ply.write(f"element vertex {count}\nproperty float x\nproperty float y\nproperty float z\n")
        if confidence:
            ply.write("property uchar confidence\n")
        ply.write("end_header\n")
        for x, y, z, quality in points():
            ply.write(
                f"{x:.8g} {y:.8g} {z:.8g}" + (f" {quality}" if quality is not None else "") + "\n"
            )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument(
        "--timing",
        action="store_true",
        help="Include aggregate acquisition coverage and pose association diagnostics",
    )
    parser.add_argument("--depth-frame", type=int)
    parser.add_argument("--ply-out", type=Path)
    parser.add_argument("--space", choices=("camera", "world", "anchor"), default="camera")
    args = parser.parse_args()
    require((args.depth_frame is None) == (args.ply_out is None), "Specify both PLY arguments")
    if args.ply_out:
        write_frame_ply(args.directory, args.depth_frame, args.ply_out, args.space)
    print(json.dumps(read_capture(args.directory, timing=args.timing), indent=2))


if __name__ == "__main__":
    main()
