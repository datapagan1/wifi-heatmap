"""Wall candidates from a recording's camera video, with a learned depth network.

The pictures and their recorded poses go through the two files that export_da3.py
makes, in overlapping windows if there are many, and the depth through observed_walls.
One clip of any length.
Needs NumPy, PyAV and ONNX Runtime. A candidate only, never a plan.
"""

import argparse
import importlib.metadata
import itertools
import json
import math
import shutil
import tempfile
from pathlib import Path

from tools.capture.reader import VIDEO_CLIP_FIELDS, integer, read_capture, rows
from tools.capture.rgb_replay import decode_rgb
from tools.evaluation.plan_score import crosses
from tools.reconstruction import depth_windows
from tools.reconstruction.artifact import create_manifest, source_identity, verify_manifest
from tools.reconstruction.export_da3 import FEATURES, NETWORKS, SIZE, UPRIGHT, WEIGHTS, sha256
from tools.reconstruction.observed_walls import observed_walls
from tools.reconstruction.recording import (
    capture_reasons,
    observed_route_edges,
    refuse_tilt,
    tracked_stretches,
)

# A new picture after this much movement, the spacing the network was tested with.
STEP_M = 0.2
TURN_DEGREES = 15
THREADS = 4
LIMIT = 64  # most pictures the exported network takes at once, not a limit on recordings
OVERLAP = 4
# With less movement the recorded path does not give the depth its size. One of several
# windows can take it from its neighbours instead, so more is asked there.
MIN_SPREAD_M = 0.1
WINDOW_SPREAD_M = 0.5
# The colour scaling the network was trained with.
MEAN = (0.485, 0.456, 0.406)
DEVIATION = (0.229, 0.224, 0.225)


def by_movement():
    """Accepts the first picture and each one that moved or turned enough since the last."""
    last = None

    def choose(entry):
        nonlocal last
        pose = entry["camera_to_anchor"]
        if last is not None:
            moved = math.dist([row[3] for row in pose[:3]], [row[3] for row in last[:3]])
            same = sum(pose[i][j] * last[i][j] for i, j in itertools.product(range(3), repeat=2))
            if moved < STEP_M and (same - 1) / 2 > math.cos(math.radians(TURN_DEGREES)):
                return False
        last = pose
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


def network_size(width, height):
    return UPRIGHT if height > width else SIZE


def fitted(image, camera):
    """Crop the centre to the network's shape and shrink it. Pixel centres are whole numbers."""
    import av
    import numpy as np

    height, width = image.shape[:2]
    rows, columns = network_size(width, height)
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


def path_fit(found, metric):
    """Size of the camera path `found` relative to `metric` at the best fit, and what is left
    over: the typical distance between the two in metres."""
    import numpy as np

    found, metric = found - found.mean(0), metric - metric.mean(0)
    u, d, v = np.linalg.svd(found.T @ metric)
    d[2] *= np.sign(np.linalg.det(u) * np.linalg.det(v))
    ratio = d.sum() / (metric**2).sum()
    left = (found**2).sum() - ratio * d.sum()
    return ratio, math.sqrt(max(left, 0) / len(found)) / ratio if ratio > 0 else math.inf


def network_files(folder, size):
    files = {part: Path(folder) / name for part, (name, _, _) in NETWORKS[size].items()}
    for part, path in files.items():
        if sha256(path) != NETWORKS[size][part][2]:
            raise ValueError(f"{path.name} is not the expected network file")
    return files


def network_depth(files, images, cameras, poses):
    """Depth in the network's own size, 0 where unusable, and its camera positions."""
    import numpy as np
    import onnxruntime

    to_camera = np.linalg.inv(poses)
    relative = to_camera @ poses[0]
    centres = poses[:, :3, 3]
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
    options.intra_op_num_threads = THREADS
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
    depth = np.concatenate(depth).reshape(len(images), *images[0].shape[:2])
    return np.where(np.isfinite(depth) & (depth > 0), depth, 0), found


def learned_depth(files, images, cameras, poses, stretches, window, overlap):
    """Depth in metres for each upright picture of the network's size, None without a size,
    and how the sizes were found. No window reaches across two of the `stretches`, the number
    of the unbroken tracking each picture belongs to."""
    import numpy as np

    windows, count = [], 0
    for _, run in itertools.groupby(stretches):
        length = len(list(run))
        windows += depth_windows.spans(length, window, overlap, count)
        count += length
    least = MIN_SPREAD_M if len(windows) == 1 else WINDOW_SPREAD_M
    # ponytail: keeps all depth in memory, about 1 MB a picture. Write it to disk if needed.
    depths, paths, fits = [], [], []
    for span in windows:
        part = slice(span.start, span.stop)
        centres = poses[part, :3, 3]
        if len(span) > 1:
            depth, found = network_depth(files, images[part], cameras[part], poses[part])
        else:  # the network compares pictures
            depth, found = np.zeros((1, *images[0].shape[:2]), np.float32), centres
        spread = float(np.linalg.norm(centres - centres.mean(0), axis=1).max())
        ratio, left = path_fit(found, centres) if spread >= least else (0, math.inf)
        depths.append(depth)
        paths.append(math.log(ratio) if ratio > 0 and math.isfinite(left) else None)
        fits.append(
            dict(farthest_from_middle_m=spread, left_over_m=None if paths[-1] is None else left)
        )
    metric, report = depth_windows.combine(windows, depths, paths, len(images))
    if all(depth is None for depth in metric):
        raise ValueError("The camera moved too little or its path does not fit: no size for depth")
    for entry, fit in zip(report["windows"], fits):
        entry.update(fit)
    return metric, report


def runtime():
    return dict(
        name="ONNX Runtime",
        version=importlib.metadata.version("onnxruntime"),
        provider="CPUExecutionProvider",
        threads=THREADS,
    )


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


def clip_segment(source, clip):
    """The segment of a clip, whether it has more clips, and the network size for its pictures."""
    summary = read_capture(source)
    found = rows(source / "video_clips.csv", VIDEO_CLIP_FIELDS, summary["complete"])
    clips = [
        [integer(row, key) for key in ("segment", "width", "height", "rotation_degrees")]
        for row in itertools.islice(found, summary.get("video_clip_count", 0))
    ]
    if not 0 <= clip < len(clips):
        raise ValueError("Video clip not present")
    segment, width, height, degrees = clips[clip]
    shape = (height, width) if degrees % 180 else (width, height)
    return segment, sum(other[0] == segment for other in clips) > 1, network_size(*shape)


def reconstruct(source, output, network, *, clip, floor_y, window=LIMIT, overlap=OVERLAP):
    source, output = Path(source), Path(output)
    if output.exists():
        raise FileExistsError(output)
    if output.resolve().is_relative_to(source.resolve()):
        raise ValueError("Use a new result folder outside the recording")
    if not math.isfinite(floor_y):
        raise ValueError("Give the floor height in metres")
    if not 0 < overlap < window <= LIMIT:
        raise ValueError(f"Windows need 2 to {LIMIT} pictures and a smaller overlap")
    segment, more_clips, size = clip_segment(source, clip)
    files = network_files(network, size)
    identity = source_identity(source, segment, ["video"])
    summary = read_capture(source)
    refuse_tilt(source, segment, summary)
    with tempfile.TemporaryDirectory() as folder:
        report = decode_rgb(source, clip, Path(folder) / "pictures", by_movement())
        header, entries, prepared = pictures(Path(folder) / "pictures")
    unbroken = tracked_stretches(source, segment, summary)
    number = {pose: i for i, stretch in enumerate(unbroken) for pose, _ in stretch}
    # A picture with an unusable pose time stands alone.
    stretches = [number.get(e["pose_id"], -1 - i) for i, e in enumerate(entries)]
    depth, depth_size = learned_depth(files, *prepared, stretches, window, overlap)
    usable = [frame for frame in zip(depth, *prepared[1:]) if frame[0] is not None]
    found = observed_walls(usable, floor_y)
    route = observed_route_edges(source, segment, summary)
    walls = [wall for wall in found if not any(crosses(wall, edge) for edge in route)]
    network_files(network, size)
    reasons, drops = capture_reasons(summary, ("dropped_poses", "dropped_video"))
    if more_clips:
        reasons.append("other_clips_in_segment")
    if not route:
        reasons.append("no_route_evidence")
    if any(report[key] for key in report if key.startswith("excluded_")):
        reasons.append("unregistered_pictures")
    if len(usable) < len(entries):
        reasons.append("pictures_without_size")
    if not walls:
        reasons.append("no_wall_candidates")
    settings = dict(
        clip=clip,
        floor_y_m=floor_y,
        step_m=STEP_M,
        turn_degrees=TURN_DEGREES,
        window=window,
        overlap=overlap,
        minimum_spread_m=dict(one_window=MIN_SPREAD_M, several=WINDOW_SPREAD_M),
        tracked_stretches=len(set(stretches)),
        picture_ids=[entry["id"] for entry in entries],
        coded_size=[entries[0]["width"], entries[0]["height"]],
        rotation_degrees=entries[0]["rotation_degrees"],
        network_size=[size[1], size[0]],
        network_sha256={part: expected for part, (_, _, expected) in NETWORKS[size].items()},
        runtime=runtime(),
        depth_size=depth_size,
        pictures_without_size=len(entries) - len(usable),
        route_edges=len(route),
        walls_crossing_route_rejected=len(found) - len(walls),
        unusable_depth_pixels=sum(int((frame[0] == 0).sum()) for frame in usable),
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
            segment,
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
    parser.add_argument("--window", type=int, default=LIMIT, help="pictures at once, for memory")
    parser.add_argument("--overlap", type=int, default=OVERLAP, help="pictures windows share")
    args = parser.parse_args()
    result = reconstruct(
        args.source,
        args.output,
        args.network,
        clip=args.clip,
        floor_y=args.floor_y,
        window=args.window,
        overlap=args.overlap,
    )
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
