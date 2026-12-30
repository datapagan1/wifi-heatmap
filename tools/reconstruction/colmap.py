"""Write a COLMAP known-camera text model from neutral RGB replay; no fake tracks."""

import argparse
import hashlib
import json
import math
from pathlib import Path


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def quaternion(matrix):
    """Hamilton world-to-camera quaternion (w,x,y,z) from a proper rotation."""
    if len(matrix) != 4 or any(len(row) != 4 for row in matrix):
        raise ValueError("Expected 4x4 transform")
    if not all(math.isfinite(x) for row in matrix for x in row) or matrix[3] != [0, 0, 0, 1]:
        raise ValueError("Invalid transform")
    rows = [r[:3] for r in matrix[:3]]
    for i, a in enumerate(rows):
        for j, b in enumerate(rows):
            if abs(dot(a, b) - (i == j)) > 1e-5:
                raise ValueError("Non-rigid camera rotation")
    a, b, c = rows
    determinant = dot(
        a, (b[1] * c[2] - b[2] * c[1], b[2] * c[0] - b[0] * c[2], b[0] * c[1] - b[1] * c[0])
    )
    if abs(determinant - 1) > 1e-5:
        raise ValueError("Reflected camera rotation")
    # Largest-component branch avoids division by a near-zero quaternion component.
    trace = a[0] + b[1] + c[2]
    choices = (1 + trace, 1 + a[0] - b[1] - c[2], 1 - a[0] + b[1] - c[2], 1 - a[0] - b[1] + c[2])
    branch = max(range(4), key=choices.__getitem__)
    s = 2 * math.sqrt(choices[branch])
    if branch == 0:
        q = (s / 4, (c[1] - b[2]) / s, (a[2] - c[0]) / s, (b[0] - a[1]) / s)
    elif branch == 1:
        q = ((c[1] - b[2]) / s, s / 4, (a[1] + b[0]) / s, (a[2] + c[0]) / s)
    elif branch == 2:
        q = ((a[2] - c[0]) / s, (a[1] + b[0]) / s, s / 4, (b[2] + c[1]) / s)
    else:
        q = ((b[0] - a[1]) / s, (a[2] + c[0]) / s, (b[2] + c[1]) / s, s / 4)
    norm = math.sqrt(dot(q, q))
    return tuple(x / norm for x in q)


def check_inverse(a, b):
    # quaternion() validates both proper rigid rotations, including reflections.
    quaternion(a)
    quaternion(b)
    columns = list(zip(*b))
    for i, row in enumerate(a):
        for j, col in enumerate(columns):
            if abs(dot(row, col) - (i == j)) > 1e-5:
                raise ValueError("Camera transforms are not inverse")


def validated_image(directory, row, header, origin):
    name = row["file"]
    if (
        not isinstance(name, str)
        or Path(name).name != name
        or not name.startswith("image-")
        or not name.endswith(".ppm")
        or any(c.isspace() for c in name)
    ):
        raise ValueError("Invalid RGB image name")
    path = directory / name
    if not path.resolve().is_relative_to(directory.resolve()):
        raise ValueError("Image escapes replay directory")
    width, height = row["width"], row["height"]
    if (
        type(width) is not int
        or type(height) is not int
        or width <= 0
        or height <= 0
        or row["segment"] != header["segment"]
        or row["clip_id"] != header["clip_id"]
    ):
        raise ValueError("Invalid image dimensions or mixed segment/clip")
    with path.open("rb") as stream:
        if (
            stream.readline(100) != b"P6\n"
            or stream.readline(100) != f"{width} {height}\n".encode()
            or stream.readline(100) != b"255\n"
            or path.stat().st_size - stream.tell() != width * height * 3
        ):
            raise ValueError("Invalid coded RGB payload")
    fx, fy, cx, cy = (row["intrinsics"][k] for k in ("fx", "fy", "cx", "cy"))
    if not (fx > 0 and fy > 0 and all(math.isfinite(x) for x in (fx, fy, cx, cy))):
        raise ValueError("Invalid camera intrinsics")
    shift = 0.5 if origin == "pixel-center" else 0
    camera = (width, height, fx, fy, cx + shift, cy + shift)
    w2c, c2w = row["anchor_to_camera"], row["camera_to_anchor"]
    check_inverse(w2c, c2w)
    q = quaternion(w2c)
    translation = tuple(r[3] for r in w2c[:3])
    return name, camera, q, translation


def numbers(values):
    return " ".join(str(x) for x in values)


def export_model(replay, output, pixel_origin):
    if pixel_origin not in ("pixel-center", "pixel-corner"):
        raise ValueError("Select the source pixel origin explicitly")
    replay, output = Path(replay), Path(output)
    if output.resolve().is_relative_to(replay.resolve()):
        raise ValueError("Output must be outside replay directory")
    if output.exists():
        raise FileExistsError(output)
    index = replay / "images.jsonl"
    before = index.stat()
    with index.open("r", encoding="utf-8") as source:
        header = json.loads(source.readline())
        if (
            header.get("type") != "header"
            or header.get("schema_version") != 1
            or header.get("camera_axes") != "opencv_right_down_forward"
            or header.get("world_axes") != "observed_anchor_relative_metres"
            or header.get("pixel_layout") != "coded RGB, not display-rotated"
        ):
            raise ValueError("Not a calibrated RGB replay")
        output.mkdir(mode=0o700)
        files = [
            output / name for name in ("cameras.txt", "images.txt", "points3D.txt", "export.json")
        ]
        try:
            with (
                files[0].open("x", encoding="utf-8") as cameras,
                files[1].open("x", encoding="utf-8") as images,
            ):
                cameras.write("# PINHOLE cameras with explicit source pixel-origin conversion\n")
                images.write("# Known poses: IMAGE_ID QW QX QY QZ TX TY TZ CAMERA_ID NAME\n")
                cameras_by_params = {}
                seen = set()
                count = 0
                summary = None
                last_pts = None
                for line in source:
                    row = json.loads(line)
                    if summary is not None:
                        raise ValueError("Unexpected rows after replay summary")
                    if row["type"] == "summary":
                        summary = row
                        continue
                    if row["type"] != "image":
                        raise ValueError("Unexpected replay row")
                    pts = row["pts_us"]
                    if type(pts) is not int or (last_pts is not None and pts <= last_pts):
                        raise ValueError("Nonmonotonic or invalid replay PTS")
                    last_pts = pts
                    name, camera, q, translation = validated_image(
                        replay, row, header, pixel_origin
                    )
                    if type(row["id"]) is not int or name != f"image-{row['id']:09d}.ppm":
                        raise ValueError("Image name and replay ID disagree")
                    if name in seen:
                        raise ValueError("Duplicate replay image")
                    seen.add(name)
                    count += 1
                    if camera not in cameras_by_params:
                        camera_id = len(cameras_by_params) + 1
                        cameras_by_params[camera] = camera_id
                        cameras.write(f"{camera_id} PINHOLE {numbers(camera)}\n")
                    camera_id = cameras_by_params[camera]
                    images.write(
                        f"{count} {numbers(q)} {numbers(translation)} {camera_id} {name}\n\n"
                    )
                if (
                    not count
                    or summary is None
                    or summary.get("selected") != count
                    or summary.get("segment") != header["segment"]
                    or summary.get("clip_id") != header["clip_id"]
                ):
                    raise ValueError("Replay image count/summary mismatch")
            with files[2].open("x", encoding="utf-8") as points:
                points.write("# No feature correspondences or 3D points were invented.\n")
            with index.open("rb") as source_bytes:
                digest = hashlib.file_digest(source_bytes, "sha256").hexdigest()
            after = index.stat()
            if (before.st_size, before.st_mtime_ns, before.st_ino) != (
                after.st_size,
                after.st_mtime_ns,
                after.st_ino,
            ):
                raise ValueError("Replay index changed during export")
            info = dict(
                images=count,
                cameras=len(cameras_by_params),
                pixel_origin=pixel_origin,
                centre_shift_px=0.5 if pixel_origin == "pixel-center" else 0,
                clip_id=header["clip_id"],
                segment=header["segment"],
                replay_index_sha256=digest,
                points3D=0,
            )
            with files[3].open("x", encoding="utf-8") as out:
                json.dump(info, out, indent=2)
                out.write("\n")
        except BaseException:
            for path in files:
                path.unlink(missing_ok=True)
            try:
                output.rmdir()
            except OSError:
                pass
            raise
    return info


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("replay", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--pixel-origin", choices=("pixel-center", "pixel-corner"), required=True)
    args = parser.parse_args()
    print(json.dumps(export_model(args.replay, args.output, args.pixel_origin), indent=2))


if __name__ == "__main__":
    main()
