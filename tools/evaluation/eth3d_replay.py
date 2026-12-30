"""Local ETH3D original-image/laser-depth adapter for research evaluation."""

import argparse
import hashlib
import json
import math
from pathlib import Path, PurePosixPath


def safe_file(root, name):
    relative = PurePosixPath(name)
    if (
        not name
        or relative.is_absolute()
        or ".." in relative.parts
        or relative.as_posix() != name
        or "\\" in name
    ):
        raise ValueError("Unsafe ETH3D path")
    path = root.joinpath(*relative.parts)
    if not path.resolve().is_relative_to(root.resolve()) or not path.is_file():
        raise ValueError("Missing or external ETH3D file")
    return path


def file_identity(path):
    before = path.stat()
    with path.open("rb") as stream:
        sha = hashlib.file_digest(stream, "sha256").hexdigest()
    after = path.stat()
    if (before.st_size, before.st_mtime_ns, before.st_ino) != (
        after.st_size,
        after.st_mtime_ns,
        after.st_ino,
    ):
        raise ValueError("ETH3D input changed during hashing")
    return dict(bytes=before.st_size, sha256=sha)


def read_cameras(path):
    cameras = {}
    for line in path.read_text().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        row = line.split()
        if len(row) != 16 or row[1] != "THIN_PRISM_FISHEYE":
            raise ValueError("Expected ETH3D original distorted-camera calibration")
        i, w, h = int(row[0]), int(row[2]), int(row[3])
        params = [float(x) for x in row[4:]]
        if (
            i < 0
            or i in cameras
            or w <= 0
            or h <= 0
            or min(params[:2]) <= 0
            or not all(math.isfinite(x) for x in params)
        ):
            raise ValueError("Invalid/duplicate ETH3D camera")
        cameras[i] = dict(width=w, height=h, params=params)
    if not cameras:
        raise ValueError("No cameras")
    return cameras


def pose_matrices(q, t):
    norm = math.sqrt(sum(x * x for x in q))
    if abs(norm - 1) > 0.01 or not all(math.isfinite(x) for x in (*q, *t)):
        raise ValueError("Invalid ETH3D rigid pose")
    w, x, y, z = (v / norm for v in q)
    r = [
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ]
    w2c = [[*row, b] for row, b in zip(r, t)] + [[0, 0, 0, 1]]
    c2w = [[*col, -sum(a * b for a, b in zip(col, t))] for col in zip(*r)] + [[0, 0, 0, 1]]
    return w2c, c2w


def read_images(path, cameras):
    result = []
    seen = set()
    names = set()
    lines = iter(path.open(encoding="utf-8"))
    try:
        for line in lines:
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            row = line.split(maxsplit=9)
            if len(row) != 10:
                raise ValueError("Invalid ETH3D image extrinsics")
            i, cam = int(row[0]), int(row[8])
            name = row[9].strip()
            if i < 0 or i in seen or name in names or cam not in cameras:
                raise ValueError("Duplicate or unknown ETH3D image/camera")
            w2c, c2w = pose_matrices(tuple(map(float, row[1:5])), tuple(map(float, row[5:8])))
            observation = next(lines, None)
            if (
                observation is None
                or observation.lstrip().startswith("#")
                or len(observation.split()) % 3
            ):
                raise ValueError("Missing or malformed COLMAP observation row")
            # Feature observations are not reference depth; never import them as measured points.
            result.append(
                dict(id=i, camera_id=cam, name=name, world_to_camera=w2c, camera_to_world=c2w)
            )
            seen.add(i)
            names.add(name)
    finally:
        lines.close()
    if not result:
        raise ValueError("No calibrated images")
    return sorted(result, key=lambda f: f["id"])


def remap_pair(camera, image_path, depth_path, width, height):
    import numpy as np
    import pycolmap
    from PIL import Image

    sw, sh = camera["width"], camera["height"]
    if depth_path.stat().st_size != sw * sh * 4:
        raise ValueError("Depth byte count does not match original camera")
    with Image.open(image_path) as image:
        if image.size != (sw, sh):
            raise ValueError("RGB dimensions do not match original camera")
        rgb = np.asarray(image.convert("RGB"))
    source = np.memmap(depth_path, dtype="<f4", mode="r", shape=(sh, sw))
    sx, sy = width / sw, height / sh
    fx, fy, cx, cy = camera["params"][:4]
    # ETH3D/COLMAP are corner-origin. Target stores integer-center intrinsics.
    k = dict(fx=fx * sx, fy=fy * sy, cx=cx * sx - 0.5, cy=cy * sy - 0.5)
    xx, yy = np.meshgrid(np.arange(width), np.arange(height))
    rays = np.column_stack(
        (
            (xx.ravel() - k["cx"]) / k["fx"],
            (yy.ravel() - k["cy"]) / k["fy"],
            np.ones(width * height),
        )
    )
    model = pycolmap.Camera(
        model="THIN_PRISM_FISHEYE", width=sw, height=sh, params=np.array(camera["params"])
    )
    projected = model.img_from_cam(rays)
    u, v = projected[:, 0], projected[:, 1]
    inside = np.isfinite(u) & np.isfinite(v) & (u >= 0) & (u < sw) & (v >= 0) & (v < sh)
    u = np.where(inside, u, 0.0)
    v = np.where(inside, v, 0.0)
    # Depth is nearest original pixel (corner-origin floor), no filling/interpolation.
    z = np.asarray(source[np.floor(v).astype(int), np.floor(u).astype(int)])
    valid = inside & np.isfinite(z) & (z > 0)
    depth = np.where(valid, z, 0).astype("<f4")
    # Bilinear RGB, sampled along the same target ray. Clip only source-center
    # coordinates inside the original image bounds; outside rays remain black.
    x = np.clip(u - 0.5, 0, sw - 1)
    y = np.clip(v - 0.5, 0, sh - 1)
    x0, y0 = np.floor(x).astype(int), np.floor(y).astype(int)
    x1, y1 = np.minimum(x0 + 1, sw - 1), np.minimum(y0 + 1, sh - 1)
    dx, dy = (x - x0)[:, None], (y - y0)[:, None]
    color = (
        rgb[y0, x0] * (1 - dx) * (1 - dy)
        + rgb[y0, x1] * dx * (1 - dy)
        + rgb[y1, x0] * (1 - dx) * dy
        + rgb[y1, x1] * dx * dy
    )
    color = np.where(inside[:, None], np.rint(color), 0).astype(np.uint8)
    return k, color.tobytes(), depth.tobytes(), valid.astype(np.uint8).tobytes(), int(valid.sum())


def convert_scene(scene, depth_root, output, width=448, height=None, ids=()):
    scene, depth_root, output = Path(scene), Path(depth_root), Path(output)
    if output.exists():
        raise FileExistsError(output)
    if any(output.resolve().is_relative_to(p.resolve()) for p in (scene, depth_root)):
        raise ValueError("Output must be outside source directories")
    if (
        type(width) is not int
        or width <= 0
        or (height is not None and (type(height) is not int or height <= 0))
    ):
        raise ValueError("Positive integer target dimensions required")
    calibration = scene / "dslr_calibration_jpg"
    cameras_path = safe_file(calibration, "cameras.txt")
    images_path = safe_file(calibration, "images.txt")
    calibration_files = {
        "cameras.txt": file_identity(cameras_path),
        "images.txt": file_identity(images_path),
    }
    cameras = read_cameras(cameras_path)
    frames = read_images(images_path, cameras)
    if ids:
        requested = set(ids)
        if len(requested) != len(ids) or not requested <= {f["id"] for f in frames}:
            raise ValueError("Unknown or duplicate selected image ID")
        frames = [f for f in frames if f["id"] in requested]
    output.mkdir(mode=0o700)
    created = []
    try:
        index = output / "images.jsonl"
        with index.open("x", encoding="utf-8") as out:
            created.append(index)

            def emit(row):
                out.write(json.dumps(row, allow_nan=False, separators=(",", ":")) + "\n")

            emit(
                dict(
                    type="header",
                    schema_version=1,
                    dataset="ETH3D",
                    source_scene=scene.name,
                    license="CC BY-NC-SA 4.0",
                    source="https://www.eth3d.net/",
                    camera_axes="opencv_right_down_forward",
                    world_axes="ETH3D dataset arbitrary global metres",
                    pixel_origin="integer_center",
                    depth_encoding="float32_le_axial_metres_zero_invalid",
                    calibration_files={
                        "cameras.txt": file_identity(cameras_path),
                        "images.txt": file_identity(images_path),
                    },
                )
            )
            total = 0
            for f in frames:
                camera = cameras[f["camera_id"]]
                target_height = (
                    height
                    if height is not None
                    else max(1, round(width * camera["height"] / camera["width"]))
                )
                image_path = safe_file(scene / "images", f["name"])
                depth_path = safe_file(depth_root, f["name"])
                sources = {"rgb": file_identity(image_path), "depth": file_identity(depth_path)}
                k, rgb, depth, mask, valid = remap_pair(
                    camera, image_path, depth_path, width, target_height
                )
                if (
                    file_identity(image_path) != sources["rgb"]
                    or file_identity(depth_path) != sources["depth"]
                ):
                    raise ValueError("ETH3D image/depth changed during conversion")
                prefix = f"image-{f['id']:05d}"
                files = {
                    "rgb": prefix + ".ppm",
                    "depth": prefix + ".depth",
                    "mask": prefix + ".mask",
                }
                for kind, payload in (
                    ("rgb", f"P6\n{width} {target_height}\n255\n".encode() + rgb),
                    ("depth", depth),
                    ("mask", mask),
                ):
                    path = output / files[kind]
                    with path.open("xb") as stream:
                        created.append(path)
                        stream.write(payload)
                total += valid
                emit(
                    dict(
                        type="image",
                        id=f["id"],
                        original_name=f["name"],
                        camera_id=f["camera_id"],
                        width=width,
                        height=target_height,
                        intrinsics=k,
                        camera_to_world=f["camera_to_world"],
                        world_to_camera=f["world_to_camera"],
                        files=files,
                        source_files=sources,
                        valid_depth_pixels=valid,
                    )
                )
            emit(dict(type="summary", images=len(frames), valid_depth_pixels=total))
        if {
            "cameras.txt": file_identity(cameras_path),
            "images.txt": file_identity(images_path),
        } != calibration_files:
            raise ValueError("ETH3D calibration changed during conversion")
        return dict(images=len(frames), valid_depth_pixels=total)
    except BaseException:
        for path in created:
            path.unlink(missing_ok=True)
        try:
            output.rmdir()
        except OSError:
            pass
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scene", type=Path, help="Extracted original distorted JPG scene")
    parser.add_argument("depth_root", type=Path, help="Extracted ground_truth_depth directory")
    parser.add_argument("output", type=Path, help="New local output directory")
    parser.add_argument("--width", type=int, default=448)
    parser.add_argument("--height", type=int)
    parser.add_argument("--image-id", type=int, action="append", default=[])
    args = parser.parse_args()
    print(
        json.dumps(
            convert_scene(
                args.scene, args.depth_root, args.output, args.width, args.height, args.image_id
            ),
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
