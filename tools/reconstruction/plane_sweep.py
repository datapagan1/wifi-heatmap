"""Optional calibrated CPU RGB plane-sweep baseline; inference never reads truth depth."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import shutil

from tools.evaluation.eth3d_replay import safe_file
from tools.reconstruction.colmap import check_inverse


def read_index(root):
    root = Path(root)
    raw = safe_file(root, "images.jsonl").read_bytes()
    rows = [json.loads(line) for line in raw.splitlines()]
    if len(rows) < 3 or rows[0].get("type") != "header" or rows[-1].get("type") != "summary":
        raise ValueError("Invalid posed RGB index")
    if (
        rows[0].get("schema_version") != 1
        or rows[0].get("camera_axes") != "opencv_right_down_forward"
        or rows[0].get("pixel_origin") != "integer_center"
    ):
        raise ValueError("Pose replay must declare OpenCV axes and integer-center pinhole pixels")
    frames = {}
    for f in rows[1:-1]:
        if f.get("type") != "image" or type(f.get("id")) is not int or f["id"] in frames:
            raise ValueError("Invalid or duplicate posed image")
        a, b = f["camera_to_world"], f["world_to_camera"]
        name = f["files"]["rgb"]
        check_inverse(a, b)
        k = f["intrinsics"]
        if (
            type(f["width"]) is not int
            or type(f["height"]) is not int
            or f["width"] < 2
            or f["height"] < 2
            or min(k["fx"], k["fy"]) <= 0
            or not all(math.isfinite(k[x]) for x in ("fx", "fy", "cx", "cy"))
        ):
            raise ValueError("Invalid pinhole image calibration")
        frames[f["id"]] = dict(f, image=name, c2w=a, w2c=b)
    if rows[-1].get("images") != len(frames):
        raise ValueError("Posed image count mismatch")
    return frames, hashlib.sha256(raw).hexdigest()


def gray(root, f):
    import numpy as np
    from PIL import Image

    with Image.open(safe_file(root, f["image"])) as image:
        if image.size != (f["width"], f["height"]):
            raise ValueError("RGB dimensions mismatch")
        a = np.asarray(image.convert("RGB"), dtype=np.float32) / 255
    return a @ np.array([0.299, 0.587, 0.114], np.float32)


def warp(source, transform, rays, z, k, target_shape):
    import numpy as np

    p = (rays * z) @ transform[:3, :3].T + transform[:3, 3]
    q = p[:, 2]
    qsafe = np.where(q > 0, q, 1)
    u = k["fx"] * p[:, 0] / qsafe + k["cx"]
    v = k["fy"] * p[:, 1] / qsafe + k["cy"]
    h, w = source.shape
    valid = (q > 0) & (u >= 0) & (v >= 0) & (u < w - 1) & (v < h - 1)
    u, v = np.where(valid, u, 0), np.where(valid, v, 0)
    ix, iy = np.floor(u).astype(int), np.floor(v).astype(int)
    dx, dy = u - ix, v - iy
    sample = (
        source[iy, ix] * (1 - dx) * (1 - dy)
        + source[iy, ix + 1] * dx * (1 - dy)
        + source[iy + 1, ix] * (1 - dx) * dy
        + source[iy + 1, ix + 1] * dx * dy
    )
    return sample.reshape(target_shape).astype(np.float32), valid.reshape(target_shape)


def zncc(target, source, valid):
    import numpy as np
    from scipy.ndimage import uniform_filter

    v = valid.astype(np.float32)

    def mean(a):
        return uniform_filter(a, size=5, mode="constant")

    n = mean(v)
    safe = np.maximum(n, 1e-6)
    a, b = mean(target * v) / safe, mean(source * v) / safe
    va = np.maximum(mean(target * target * v) / safe - a * a, 0)
    vb = np.maximum(mean(source * source * v) / safe - b * b, 0)
    corr = (mean(target * source * v) / safe - a * b) / np.sqrt(np.maximum(va * vb, 1e-10))
    return np.where((n >= 0.8) & (va > 0.0004) & (vb > 0.0004), 1 - np.clip(corr, -1, 1), np.inf)


def select_views(frames, target_id):
    import numpy as np

    reference = np.array(frames[target_id]["c2w"])
    candidates = []
    for i, f in frames.items():
        if i == target_id:
            continue
        pose = np.array(f["c2w"])
        distance = np.linalg.norm(reference[:3, 3] - pose[:3, 3])
        direction = reference[:3, 2] @ pose[:3, 2]
        if 0.08 < distance < 3 and direction > 0.45:
            candidates.append((distance, i))
    return [i for _, i in sorted(candidates)[:4]]


def predict(root, frames, target_id, min_depth=0.4, max_depth=8.0, planes=64):
    import numpy as np

    if not (
        math.isfinite(min_depth)
        and math.isfinite(max_depth)
        and 0 < min_depth < max_depth
        and type(planes) is int
        and planes >= 6
    ):
        raise ValueError("Invalid explicit plane-sweep depth range")
    f = frames[target_id]
    target = gray(root, f)
    h, w = target.shape
    js = select_views(frames, target_id)
    if len(js) < 2:
        return np.zeros((h, w), dtype="<f4"), js
    k = f["intrinsics"]
    xx, yy = np.meshgrid(np.arange(w), np.arange(h))
    rays = np.column_stack(
        ((xx.ravel() - k["cx"]) / k["fx"], (yy.ravel() - k["cy"]) / k["fy"], np.ones(w * h))
    ).astype(np.float32)
    sources = [gray(root, frames[j]) for j in js]
    transforms = [(np.array(frames[j]["w2c"]) @ np.array(f["c2w"])).astype(np.float32) for j in js]
    depths = 1 / np.linspace(1 / max_depth, 1 / min_depth, planes)
    volume = []
    for z in depths:
        costs = []
        for j, source, T in zip(js, sources, transforms):
            warped, valid = warp(source, T, rays, z, frames[j]["intrinsics"], target.shape)
            costs.append(zncc(target, warped, valid))
        best_two = np.partition(np.stack(costs), 1, axis=0)[:2]
        volume.append(best_two.mean(0))
    vol = np.stack(volume)
    idx = vol.argmin(0)
    best = np.take_along_axis(vol, idx[None], axis=0)[0]
    second = np.min(
        np.where(np.abs(np.arange(planes)[:, None, None] - idx) > 2, vol, np.inf), axis=0
    )
    gap = np.zeros_like(best)
    np.subtract(second, best, out=gap, where=np.isfinite(best) & np.isfinite(second))
    valid = np.isfinite(best) & (best < 0.35) & (gap > 0.05)
    return np.where(valid, depths[idx], 0).astype("<f4"), js


def image_hashes(root, frames, ids):
    result = {}
    for i in sorted(ids):
        with safe_file(root, frames[i]["image"]).open("rb") as stream:
            result[str(i)] = hashlib.file_digest(stream, "sha256").hexdigest()
    return result


def predict_all(root, output, ids=(), min_depth=0.4, max_depth=8.0, planes=64):
    root, output = Path(root), Path(output)
    if output.exists():
        raise FileExistsError(output)
    if output.resolve().is_relative_to(root.resolve()):
        raise ValueError("Output must be outside posed RGB source")
    frames, digest = read_index(root)
    selected = list(ids) if ids else sorted(frames)
    if len(set(selected)) != len(selected) or not set(selected) <= set(frames):
        raise ValueError("Unknown or duplicate prediction ID")
    used = set(selected)
    for i in selected:
        used.update(select_views(frames, i))
    hashes = image_hashes(root, frames, used)
    output.mkdir(mode=0o700)
    try:
        count = 0
        with (output / "predictions.jsonl").open("x", encoding="utf-8") as index:

            def emit(row):
                index.write(json.dumps(row, allow_nan=False, separators=(",", ":")) + "\n")

            emit(
                dict(
                    type="header",
                    schema_version=1,
                    method="rgb_plane_sweep_v1",
                    source_index_sha256=digest,
                    source_rgb_sha256=hashes,
                    encoding="float32_le_axial_metres_zero_invalid",
                    settings=dict(min_depth=min_depth, max_depth=max_depth, planes=planes),
                )
            )
            for i in selected:
                depth, views = predict(root, frames, i, min_depth, max_depth, planes)
                name = f"image-{i:05d}.depth"
                with (output / name).open("xb") as stream:
                    stream.write(depth.tobytes())
                valid = int((depth > 0).sum())
                count += valid
                emit(
                    dict(
                        type="image",
                        id=i,
                        file=name,
                        width=frames[i]["width"],
                        height=frames[i]["height"],
                        source_views=views,
                        predicted_pixels=valid,
                    )
                )
            emit(dict(type="summary", images=len(selected), predicted_pixels=count))
        if read_index(root)[1] != digest or image_hashes(root, frames, used) != hashes:
            raise ValueError("Source RGB or calibration changed during prediction")
        return dict(images=len(selected), predicted_pixels=count)
    except BaseException:
        shutil.rmtree(output)
        raise


def metrics(truth, predicted, mask):
    import numpy as np

    if truth.shape != predicted.shape or truth.shape != mask.shape:
        raise ValueError("Depth and mask dimensions disagree")
    if (
        not np.isfinite(truth).all()
        or not np.isfinite(predicted).all()
        or np.any(truth < 0)
        or np.any(predicted < 0)
        or not np.isin(mask, [0, 1]).all()
        or not np.array_equal(mask == 1, truth > 0)
    ):
        raise ValueError("Invalid depth or inconsistent reference mask")
    overlap = (mask == 1) & (predicted > 0)
    n, m = int(mask.sum()), int(overlap.sum())
    values = dict(
        reference_pixels=n,
        overlap_pixels=m,
        coverage=m / n if n else None,
        median_m=None,
        p90_m=None,
        rmse_m=None,
        precision_10cm=None,
    )
    if m:
        error = np.abs(truth[overlap] - predicted[overlap])
        values.update(
            median_m=float(np.median(error)),
            p90_m=float(np.percentile(error, 90)),
            rmse_m=float(np.sqrt(np.mean(error**2))),
            precision_10cm=float(np.mean(error <= 0.1)),
        )
    return values


def score(root, output):
    import numpy as np

    root, output = Path(root), Path(output)
    frames, digest = read_index(root)
    rows = [
        json.loads(line) for line in safe_file(output, "predictions.jsonl").read_text().splitlines()
    ]
    if len(rows) < 3 or rows[0].get("type") != "header" or rows[-1].get("type") != "summary":
        raise ValueError("Invalid prediction index")
    header = rows[0]
    if (
        header.get("method") != "rgb_plane_sweep_v1"
        or header.get("schema_version") != 1
        or header.get("encoding") != "float32_le_axial_metres_zero_invalid"
        or header.get("source_index_sha256") != digest
    ):
        raise ValueError("Prediction source or format mismatch")
    selected = set()
    used = set()
    for row in rows[1:-1]:
        i = row["id"]
        if row.get("type") != "image" or type(i) is not int or i not in frames or i in selected:
            raise ValueError("Invalid or duplicate prediction ID")
        selected.add(i)
        used.add(i)
        views = select_views(frames, i)
        if row["source_views"] != views:
            raise ValueError("Prediction sources disagree")
        used.update(views)
    if (
        rows[-1].get("images") != len(selected)
        or image_hashes(root, frames, used) != header["source_rgb_sha256"]
    ):
        raise ValueError("Prediction source RGB mismatch")
    result = {}
    count = 0
    for row in rows[1:-1]:
        i = row["id"]
        f = frames[i]
        n = f["width"] * f["height"]
        if (row["width"], row["height"], row["file"]) != (
            f["width"],
            f["height"],
            f"image-{i:05d}.depth",
        ):
            raise ValueError("Prediction dimensions or filename disagree")

        def read(directory, name, dtype):
            path = safe_file(directory, name)
            if path.stat().st_size != n * np.dtype(dtype).itemsize:
                raise ValueError("Depth/mask byte count disagreement")
            return np.fromfile(path, dtype=dtype)

        truth = read(root, f["files"]["depth"], "<f4")
        mask = read(root, f["files"]["mask"], "u1")
        predicted = read(output, row["file"], "<f4")
        valid = int((predicted > 0).sum())
        if row["predicted_pixels"] != valid or f["valid_depth_pixels"] != int(mask.sum()):
            raise ValueError("Depth count disagreement")
        count += valid
        result[str(i)] = metrics(truth, predicted, mask)
    if rows[-1].get("predicted_pixels") != count:
        raise ValueError("Total prediction count disagreement")
    summary = {}
    for key in ("coverage", "median_m", "p90_m", "rmse_m", "precision_10cm"):
        values = [v[key] for v in result.values() if v[key] is not None]
        worst = min if key in ("coverage", "precision_10cm") else max
        summary[key] = dict(
            defined=len(values),
            undefined=len(result) - len(values),
            median=float(np.median(values)) if values else None,
            worst=worst(values) if values else None,
        )
    if (
        read_index(root)[1] != digest
        or image_hashes(root, frames, used) != header["source_rgb_sha256"]
    ):
        raise ValueError("Source changed during scoring")
    return dict(
        per_image=result,
        summary=summary,
        alignment="none",
        aggregation="per-image median and worst",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("predict")
    p.add_argument("source", type=Path)
    p.add_argument("output", type=Path)
    p.add_argument("--image-id", type=int, action="append", default=[])
    p.add_argument("--min-depth", type=float, default=0.4)
    p.add_argument("--max-depth", type=float, default=8.0)
    p.add_argument("--planes", type=int, default=64)
    s = sub.add_parser("score")
    s.add_argument("source", type=Path)
    s.add_argument("output", type=Path)
    args = parser.parse_args()
    result = (
        predict_all(
            args.source, args.output, args.image_id, args.min_depth, args.max_depth, args.planes
        )
        if args.command == "predict"
        else score(args.source, args.output)
    )
    print(json.dumps(result, allow_nan=False, indent=2))


if __name__ == "__main__":
    main()
