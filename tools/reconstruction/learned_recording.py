"""Wall candidates from a recording's camera video, with a learned depth network.

The pictures and their recorded poses go through the two files that export_da3.py
makes, and the depth through observed_walls. One clip, landscape, at most 64
pictures. Needs NumPy, PyAV and ONNX Runtime. A candidate only, never a plan.
"""

import argparse
import itertools
import json
import math
import shutil
import tempfile
from pathlib import Path

from tools.capture.reader import read_capture
from tools.capture.rgb_replay import decode_rgb
from tools.reconstruction.artifact import create_manifest, source_identity, verify_manifest
from tools.reconstruction.export_da3 import FEATURES, RESULTS, SIZE, WEIGHTS, sha256
from tools.reconstruction.observed_walls import observed_walls
from tools.reconstruction.recording import capture_reasons

# A new picture after this much movement, the spacing the network was tested with.
STEP_M = 0.2
TURN_DEGREES = 15
LIMIT = 64  # pictures the exported network takes at once, not a limit on recordings
MIN_SPREAD_M = 0.1  # without movement the depth has no size
# The colour scaling the network was trained with.
MEAN = (0.485, 0.456, 0.406)
DEVIATION = (0.229, 0.224, 0.225)


def by_movement():
    """Accepts the first picture and each one that moved or turned enough since the last."""
    last, count = None, 0

    def choose(entry):
        nonlocal last, count
        pose = entry["camera_to_anchor"]
        if last is not None:
            moved = math.dist([row[3] for row in pose[:3]], [row[3] for row in last[:3]])
            same = sum(pose[i][j] * last[i][j] for i, j in itertools.product(range(3), repeat=2))
            if moved < STEP_M and (same - 1) / 2 > math.cos(math.radians(TURN_DEGREES)):
                return False
        if count == LIMIT:
            raise ValueError(
                f"This clip needs more than {LIMIT} pictures, which is not supported yet. "
                "The recording itself is fine."
            )
        last, count = pose, count + 1
        return True

    return choose


def upright(image, camera, pose, degrees):
    """Turn a picture clockwise together with its intrinsics and camera-to-world pose."""
    import numpy as np

    pose = np.array(pose, float)
    for _ in range(degrees // 90):
        camera = dict(
            fx=camera["fy"],
            fy=camera["fx"],
            cx=image.shape[0] - 1 - camera["cy"],
            cy=camera["cx"],
        )
        image = np.rot90(image, -1)
        pose[:, 0], pose[:, 1] = -pose[:, 1], pose[:, 0].copy()
    return image, camera, pose


def fitted(image, camera):
    """Crop the centre to the network's shape and shrink it. Pixel centres are whole numbers."""
    import av
    import numpy as np

    (height, width), (rows, columns) = image.shape[:2], SIZE
    if height > width:
        raise ValueError("Upright pictures are not supported yet, only landscape")
    high = min(height, round(width * rows / columns))
    wide = min(width, round(height * columns / rows))
    top, left = (height - high) // 2, (width - wide) // 2
    part = np.ascontiguousarray(image[top : top + high, left : left + wide])
    small = av.VideoFrame.from_ndarray(part, format="rgb24").reformat(
        columns, rows, interpolation="AREA"
    )
    x, y = columns / wide, rows / high
    return small.to_ndarray(), dict(
        fx=camera["fx"] * x,
        fy=camera["fy"] * y,
        cx=(camera["cx"] + 0.5 - left) * x - 0.5,
        cy=(camera["cy"] + 0.5 - top) * y - 0.5,
    )


def size_ratio(found, metric):
    """Size of the camera path `found` relative to the `metric` one, at the best fit."""
    import numpy as np

    found, metric = found - found.mean(0), metric - metric.mean(0)
    u, d, v = np.linalg.svd(found.T @ metric)
    d[2] *= np.sign(np.linalg.det(u) * np.linalg.det(v))
    return d.sum() / (metric**2).sum()


def network_files(folder):
    files = {part: Path(folder) / name for part, (name, _, _) in RESULTS.items()}
    for part, path in files.items():
        if sha256(path) != RESULTS[part][2]:
            raise ValueError(f"{path.name} is not the expected network file")
    return files


def learned_depth(files, images, cameras, poses):
    """Depth in metres for upright pictures of the network's size, and the path size ratio."""
    import numpy as np
    import onnxruntime

    to_camera = np.linalg.inv(poses)
    relative = to_camera @ poses[0]
    centres = poses[:, :3, 3]
    if np.linalg.norm(centres - centres.mean(0), axis=1).max() < MIN_SPREAD_M:
        raise ValueError("The camera hardly moved, so the depth would have no size")
    distance = np.sort(np.linalg.norm(centres - centres[0], axis=1))[(len(poses) - 1) // 2]
    relative[:, :3, 3] /= max(distance, 0.1)
    intrinsics = [
        [[c["fx"], 0, c["cx"] + 0.5], [0, c["fy"], c["cy"] + 0.5], [0, 0, 1]] for c in cameras
    ]
    pictures = (np.stack(images) / 255 - MEAN) / DEVIATION
    inputs = dict(
        image=pictures.transpose(0, 3, 1, 2), extrinsics=relative, intrinsics=np.array(intrinsics)
    )
    options = onnxruntime.SessionOptions()
    options.enable_mem_pattern = options.enable_cpu_mem_arena = False

    def session(part):
        return onnxruntime.InferenceSession(
            files[part], options, providers=["CPUExecutionProvider"]
        )

    *features, pose = session("back").run(
        [*FEATURES, "pose"], {k: v[None].astype(np.float32) for k, v in inputs.items()}
    )
    head = session("head")
    depth = [
        head.run(["depth"], {n: f[:, i : i + 1] for n, f in zip(FEATURES, features)})[0]
        for i in range(len(images))
    ]
    pose = pose[0].astype(float)
    found = -(pose[:, :3, :3].transpose(0, 2, 1) @ pose[:, :3, 3:])[..., 0]
    ratio = size_ratio(found, centres)
    if not math.isfinite(ratio) or ratio <= 0:
        raise ValueError("The network's camera path does not fit the recorded one")
    depth = np.concatenate(depth).reshape(len(images), *SIZE) / ratio
    return np.where(np.isfinite(depth) & (depth > 0), depth, 0), ratio


def pictures(folder):
    """The chosen pictures upright and in the network's size, with intrinsics and poses."""
    import av
    import numpy as np

    with (folder / "images.jsonl").open() as stream:
        header, *entries, _ = map(json.loads, stream)
    images, cameras, poses = [], [], []
    for entry in entries:
        with av.open(str(folder / entry["file"])) as picture:
            image = next(picture.decode(video=0)).to_ndarray(format="rgb24")
        image, camera, pose = upright(
            image, entry["intrinsics"], entry["camera_to_anchor"], entry["rotation_degrees"]
        )
        image, camera = fitted(image, camera)
        images.append(image)
        cameras.append(camera)
        poses.append(pose)
    return header, entries, (images, cameras, np.array(poses))


def reconstruct(source, output, network, *, clip, floor_y):
    source, output = Path(source), Path(output)
    if output.exists():
        raise FileExistsError(output)
    if not math.isfinite(floor_y):
        raise ValueError("Give the floor height in metres")
    files = network_files(network)
    with tempfile.TemporaryDirectory() as folder:
        report = decode_rgb(source, clip, Path(folder) / "pictures", by_movement())
        header, entries, prepared = pictures(Path(folder) / "pictures")
    identity = source_identity(source, report["segment"], ["video"])
    if any(identity["files"][name] != value for name, value in header["source_files"].items()):
        raise ValueError("Source recording changed during reconstruction")
    depth, ratio = learned_depth(files, *prepared)
    walls = observed_walls(list(zip(depth, *prepared[1:])), floor_y)
    reasons, drops = capture_reasons(read_capture(source), ("dropped_poses", "dropped_video"))
    if any(report[key] for key in report if key.startswith("excluded_")):
        reasons.append("unregistered_pictures")
    if not walls:
        reasons.append("no_wall_candidates")
    settings = dict(
        clip=clip,
        floor_y_m=floor_y,
        step_m=STEP_M,
        turn_degrees=TURN_DEGREES,
        picture_limit=LIMIT,
        picture_ids=[entry["id"] for entry in entries],
        coded_size=[entries[0]["width"], entries[0]["height"]],
        rotation_degrees=entries[0]["rotation_degrees"],
        network_size=[SIZE[1], SIZE[0]],
        network_sha256={part: expected for part, (_, _, expected) in RESULTS.items()},
        path_size_ratio=ratio,
        unusable_depth_pixels=int((depth == 0).sum()),
        rgb_replay=report,
        decoder=header["decoder"],
        capture_global_drops=drops,
        partial_reasons=reasons,
    )
    output.mkdir(mode=0o700)
    try:
        (output / "plan.json").write_text(
            json.dumps(dict(walls_xz_m=walls, doors_xz_m=[]), indent=2, allow_nan=False) + "\n"
        )
        model = dict(name="Depth Anything 3 BASE", weights_sha256=WEIGHTS["model.safetensors"])
        create_manifest(
            source,
            output,
            report["segment"],
            ["video"],
            "learned-depth-observed-walls",
            "reference-1",
            settings,
            "partial" if reasons else "complete",
            "recorded",
            [
                dict(
                    kind="wall_proposals",
                    path="plan.json",
                    evidence="learned_assisted",
                    models=[model],
                )
            ],
        )
        if json.loads((output / "reconstruction.json").read_text())["source"] != identity:
            raise ValueError("Source recording changed during reconstruction")
        return dict(
            **verify_manifest(source, output),
            pictures=len(entries),
            wall_candidates=len(walls),
            partial_reasons=reasons,
        )
    except BaseException:
        shutil.rmtree(output)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path, help="new folder outside the recording")
    parser.add_argument(
        "--network", type=Path, required=True, help="folder with the files from export_da3.py"
    )
    parser.add_argument("--clip", type=int, required=True)
    parser.add_argument("--floor-y", type=float, required=True, help="metres, in anchor axes")
    args = parser.parse_args()
    result = reconstruct(
        args.source, args.output, args.network, clip=args.clip, floor_y=args.floor_y
    )
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
