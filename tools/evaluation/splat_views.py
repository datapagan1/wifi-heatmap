"""Draw a saved Gaussian splat at the held-out pictures of the trial home and score it.

A small independent check of files written by Brush (trial/README.md), not Brush's own renderer:
splats are drawn one by one, nearest first, with their full view-dependent colour.
Pictures and cameras are the ones bundled with the trial app.
"""

import argparse
import hashlib
from pathlib import Path

import numpy as np
from scipy.ndimage import gaussian_filter
from scipy.spatial.transform import Rotation

ASSETS = Path(__file__).parents[2] / "trial/src/main/assets"
EVERY = 7  # the same pictures Brush holds out
NEAR_M = 0.1
SIGMAS = 3
BLUR_PX2 = 0.1  # added to both axes of each splat's footprint


def read_ply(path):
    data = Path(path).read_bytes()
    start = data.index(b"end_header\n") + len(b"end_header\n")
    lines = [line.split() for line in data[:start].decode().splitlines()]
    count = next(int(x[2]) for x in lines if x[:2] == ["element", "vertex"])
    names = [x[2] for x in lines if x[:2] == ["property", "float"]]
    values = np.frombuffer(data[start:], "<f4").reshape(count, len(names)).astype(float)
    if not np.isfinite(values).all():
        raise ValueError("Splat has values that are not finite")
    return dict(zip(names, values.T, strict=True))


def columns(splat, *names):
    return np.stack([splat[name] for name in names], 1)


def colours(splat, direction):
    x, y, z = direction.T
    basis = np.stack(
        [
            np.full(len(x), 0.28209479),
            -0.48860251 * y,
            0.48860251 * z,
            -0.48860251 * x,
            1.09254843 * x * y,
            -1.09254843 * y * z,
            0.31539157 * (2 * z * z - x * x - y * y),
            -1.09254843 * x * z,
            0.54627422 * (x * x - y * y),
            -0.59004359 * y * (3 * x * x - y * y),
            2.89061144 * x * y * z,
            -0.45704580 * y * (4 * z * z - x * x - y * y),
            0.37317633 * z * (2 * z * z - 3 * x * x - 3 * y * y),
            -0.45704580 * x * (4 * z * z - x * x - y * y),
            1.44530572 * z * (x * x - y * y),
            -0.59004359 * x * (x * x - 3 * y * y),
        ],
        1,
    )
    parts = [
        columns(splat, f"f_dc_{c}", *(f"f_rest_{c * 15 + j}" for j in range(15))) for c in range(3)
    ]
    return np.stack([0.5 + (basis * part).sum(1) for part in parts], 1).clip(0)


def draw(splat, camera, rotation, translation):
    """Picture of [splat]; camera is (width, height, fx, fy, cx, cy), the pose world to camera."""
    width, height, fx, fy, cx, cy = camera
    world = columns(splat, "x", "y", "z")
    points = world @ rotation.T + translation
    direction = world + rotation.T @ translation
    colour = colours(splat, direction / np.linalg.norm(direction, axis=1, keepdims=True))
    turns = Rotation.from_quat(columns(splat, "rot_1", "rot_2", "rot_3", "rot_0")).as_matrix()
    axes = rotation @ turns * np.exp(columns(splat, "scale_0", "scale_1", "scale_2"))[:, None]
    opacity = 1 / (1 + np.exp(-splat["opacity"]))
    picture, left = np.zeros((height, width, 3)), np.ones((height, width))
    for i in np.argsort(points[:, 2]):
        x, y, z = points[i]
        if z < NEAR_M:
            continue
        flat = np.array([[fx / z, 0, -fx * x / z**2], [0, fy / z, -fy * y / z**2]]) @ axes[i]
        spread = flat @ flat.T + np.eye(2) * BLUR_PX2
        u, v = fx * x / z + cx, fy * y / z + cy
        du, dv = SIGMAS * np.sqrt(np.diag(spread))
        across = np.arange(max(0, int(u - du)), min(width, int(u + du) + 2))
        down = np.arange(max(0, int(v - dv)), min(height, int(v + dv) + 2))
        if not len(across) or not len(down):
            continue
        a, (b, c) = np.linalg.inv(spread)[0], np.linalg.inv(spread)[1]
        px, py = across + 0.5 - u, (down + 0.5 - v)[:, None]
        share = opacity[i] * np.exp(-(a[0] * px**2 + (a[1] + b) * px * py + c * py**2) / 2)
        box = np.s_[down[0] : down[-1] + 1, across[0] : across[-1] + 1]
        share = share * left[box]
        picture[box] += share[..., None] * colour[i]
        left[box] -= share
    return np.round(picture * 255) / 255


def scores(picture, truth):
    """PSNR in dB and SSIM (Gaussian window, sigma 1.5, 11 pixels), colours from 0 to 1."""

    def mean(x):
        return gaussian_filter(x, (1.5, 1.5, 0), radius=(5, 5, 0))

    a, b = mean(picture), mean(truth)
    va, vb = mean(picture**2) - a * a, mean(truth**2) - b * b
    both = mean(picture * truth) - a * b
    ssim = (2 * a * b + 1e-4) * (2 * both + 9e-4) / ((a * a + b * b + 1e-4) * (va + vb + 9e-4))
    return -10 * np.log10(((picture - truth) ** 2).mean()), ssim.mean()


def main():
    import cv2

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("splats", nargs="+", type=Path)
    args = parser.parse_args()
    _, _, width, height, *lens = (ASSETS / "sparse/cameras.txt").read_text().split()
    camera = (int(width), int(height), *map(float, lens))
    poses = [x.split() for x in (ASSETS / "sparse/images.txt").read_text().splitlines()]
    poses = sorted((x for x in poses if len(x) == 10), key=lambda x: x[9])
    pictures = cv2.imread(str(ASSETS / "pictures.png"))[..., ::-1] / 255
    for path in args.splats:
        splat, found = read_ply(path), []
        print(path.name, hashlib.sha256(path.read_bytes()).hexdigest(), len(splat["x"]), "splats")
        for i in range(0, len(poses), EVERY):
            w, x, y, z, *move = map(float, poses[i][1:8])
            turn = Rotation.from_quat([x, y, z, w]).as_matrix()
            truth = pictures[i * camera[1] : (i + 1) * camera[1]]
            found.append(scores(draw(splat, camera, turn, np.array(move)), truth))
            print(f"  {poses[i][9]}: {found[-1][0]:.1f} dB, SSIM {found[-1][1]:.3f}")
        print("  mean: {:.1f} dB, SSIM {:.3f}".format(*np.mean(found, 0)))


if __name__ == "__main__":
    main()
