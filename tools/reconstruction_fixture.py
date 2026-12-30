"""Generate a small, metric indoor geometry fixture; no real-world recording."""
import argparse
from dataclasses import dataclass
import json
import math
from pathlib import Path
import random
import struct


@dataclass(frozen=True)
class Surface:
    axis: int
    position: float
    lo: tuple
    hi: tuple
    color: tuple
    label: int


# World frame X/Z horizontal, Y up. Camera frame OpenCV right/down/forward.
WALLS = [
    ((-3, -3), (-3, 3)),
    ((4, -3), (4, 3)),
    ((-3, -3), (4, -3)),
    ((-3, 3), (4, 3)),
    ((0, -3), (0, .4)),
    ((0, 1.4), (0, 3)),
]
DOORS = [((0, .4), (0, 1.4))]
HEIGHT = 2.6
DOOR_HEIGHT = 2.1
PATH = [(-2, 1.5, .9), (-1, 1.5, .9), (0, 1.5, .9),
        (1.5, 1.5, .9), (3, 1.5, .9), (3, 1.5, 1.8)]
VIEWS = ((0, 0), (90, 0), (205, -12), (265, 10))


def walls():
    surfaces = []
    for i, (a, b) in enumerate(WALLS):
        x, z = a
        u, v = b
        axis = 0 if x == u else 2
        surfaces.append(Surface(axis, a[axis // 2], (min(x, u), 0, min(z, v)),
                                (max(x, u), HEIGHT, max(z, v)), (208, 201, 188), i + 1))
    surfaces.append(Surface(0, 0, (0, DOOR_HEIGHT, .4), (0, HEIGHT, 1.4),
                            (208, 201, 188), 10))
    for height, color, label in [(0, (123, 108, 91), 7), (HEIGHT, (229, 229, 224), 8)]:
        surfaces.append(Surface(1, height, (-3, height, -3), (4, height, 3), color, label))
    return surfaces


def scene(furnished, partition_thickness=0):
    if not math.isfinite(partition_thickness) or not 0 <= partition_thickness <= 1:
        raise ValueError("Synthetic partition thickness must be in [0, 1] m")
    surfaces = walls()
    if partition_thickness:
        half = partition_thickness/2
        result = []
        for s in surfaces:
            if s.label in (5, 6, 10):
                for x in (-half, half):
                    result.append(Surface(0, x, (x, s.lo[1], s.lo[2]),
                                          (x, s.hi[1], s.hi[2]), s.color, s.label))
            else:
                result.append(s)
        # Jambs and soffit make a physical opening through the partition.
        for z, label in ((.4, 5), (1.4, 6)):
            result.append(Surface(2, z, (-half, 0, z), (half, DOOR_HEIGHT, z),
                                  (208, 201, 188), label))
        result.append(Surface(1, DOOR_HEIGHT, (-half, DOOR_HEIGHT, .4),
                              (half, DOOR_HEIGHT, 1.4), (208, 201, 188), 10))
        surfaces = result
    if furnished:
        # A cabinet occludes a legitimate wall without changing its ground-truth label.
        lo, hi = (-2.85, 0, -2.2), (-1.9, 1.85, -.9)
        for axis in range(3):
            for position in (lo[axis], hi[axis]):
                surfaces.append(Surface(axis, position, lo, hi, (115, 82, 57), 9))
    return surfaces


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def pose(position, yaw, pitch=0):
    angle = math.radians(yaw)
    tilt = math.radians(pitch)
    forward = (math.sin(angle) * math.cos(tilt), math.sin(tilt),
               -math.cos(angle) * math.cos(tilt))
    right = (math.cos(angle), 0, math.sin(angle))
    down = (math.sin(angle) * math.sin(tilt), -math.cos(tilt),
            -math.cos(angle) * math.sin(tilt))
    columns = (right, down, forward)
    c2w = [[*r, t] for r, t in zip(zip(*columns), position)] + [[0, 0, 0, 1]]
    w2c = [[*r, -dot(r, position)] for r in columns] + [[0, 0, 0, 1]]
    return columns, c2w, w2c


def trace(surfaces, origin, ray):
    nearest = None
    for s in surfaces:
        denominator = ray[s.axis]
        if abs(denominator) < 1e-10:
            continue
        distance = (s.position - origin[s.axis]) / denominator
        if distance <= 1e-8 or (nearest and distance >= nearest[0]):
            continue
        point = tuple(a + distance * b for a, b in zip(origin, ray))
        if all(s.lo[i] - 1e-8 <= point[i] <= s.hi[i] + 1e-8 for i in range(3)):
            normal = tuple(-math.copysign(1, denominator) if i == s.axis else 0
                           for i in range(3))
            nearest = (distance, point, normal, s)
    return nearest


def intrinsics(width, height):
    # Horizontal FOV 90 degrees; pixel coordinates use integer pixel centers.
    return dict(fx=width / 2, fy=width / 2, cx=(width - 1) / 2, cy=(height - 1) / 2)


def render(position, yaw, width, height, furnished, textured, seed, *, pitch=0, flat=False, partition_thickness=0):
    calibration = intrinsics(width, height)
    columns, c2w, w2c = pose(position, yaw, pitch)
    surfaces = scene(furnished, partition_thickness)
    rng = random.Random(seed)
    frame_bias = rng.gauss(0, .035)
    rgb, depth, normals, labels, sparse, confidence = [], [], [], [], [], []
    for y in range(height):
        for x in range(width):
            camera_ray = ((x - calibration["cx"]) / calibration["fx"],
                          (y - calibration["cy"]) / calibration["fy"], 1)
            world_ray = tuple(dot(row[:3], camera_ray) for row in c2w[:3])
            hit = trace(surfaces, position, world_ray)
            if hit is None:
                rgb.extend((0, 0, 0))
                depth.append(0)
                normals.extend((0, 0, 0))
                labels.append(0)
                sparse.append(0)
                confidence.append(0)
                continue
            z, point, normal, s = hit
            depth.append(round(z * 1000))
            normals.extend(dot(c, normal) for c in columns)
            labels.append(s.label)
            checker = sum(math.floor(a * 5) for i, a in enumerate(point) if i != s.axis) % 2
            shade = .7 if textured and (s.label <= 6 or s.label == 10) and checker else 1
            # Directional ambient shading makes even plain corners observable.
            if not flat and s.axis != 1:
                shade *= (.84 if s.axis == 0 else .96) if normal[s.axis] > 0 else (
                    .68 if s.axis == 0 else 1.0)
            rgb.extend(round(c * shade) for c in s.color)
            # Controlled simulated sampling/noise, not an ARCore sensor-noise model.
            probability = .22 if textured or 7 <= s.label <= 9 else .06
            valid = rng.random() < probability
            noise = rng.gauss(0, .02)
            sparse.append(max(1, round(1000 * (z + frame_bias + noise))) if valid else 0)
            confidence.append(192 if valid else 0)
    return dict(calibration=calibration, camera_to_anchor=c2w, anchor_to_camera=w2c,
                rgb=bytes(rgb), depth=depth, normals=normals, labels=labels,
                sparse=sparse, confidence=bytes(confidence), frame_bias_m=frame_bias)


def write_fixture(output, width=128, height=96, furnished=True, textured=False, flat=False, partition_thickness=0):
    if not (8 <= width <= 1024 and 8 <= height <= 1024):
        raise ValueError("fixture dimensions must be in [8, 1024]")
    scene(furnished, partition_thickness)  # Validate before creating output.
    output = Path(output)
    output.mkdir()
    manifest = dict(schema_version=1, synthetic=True, furnished=furnished,
                    textured=textured, flat=flat, width=width, height=height, wall_height_m=HEIGHT,
                    door_height_m=DOOR_HEIGHT, partition_thickness_m=partition_thickness,
                    walls_xz_m=WALLS, doors_xz_m=DOORS, route_xyz_m=PATH,
                    axis_convention="anchor X/Z horizontal, Y up; camera OpenCV",
                    depth_encoding="uint16_le_axial_mm; zero invalid",
                    normal_encoding="float32_le_xyz_camera; toward camera",
                    labels="uint8: 0 invalid, 1-6 walls, 7 floor, 8 ceiling, 9 furniture, 10 lintel",
                    frames=[])
    for position in PATH:
        for yaw, pitch in VIEWS:
            frame_id = len(manifest["frames"])
            f = render(position, yaw, width, height, furnished, textured, 1000 + frame_id,
                       pitch=pitch, flat=flat, partition_thickness=partition_thickness)
            base = f"frame-{frame_id:03d}"
            files = {k: base + suffix for k, suffix in
                     [("rgb", ".ppm"), ("depth", ".depth"), ("normals", ".normal"),
                      ("labels", ".label"), ("sparse", ".sparse"), ("confidence", ".conf")]}
            (output / files["rgb"]).write_bytes(f"P6\n{width} {height}\n255\n".encode() + f["rgb"])
            for key, fmt in (("depth", "H"), ("sparse", "H"), ("normals", "f")):
                values = f[key]
                (output / files[key]).write_bytes(struct.pack(f"<{len(values)}{fmt}", *values))
            for key in ("labels", "confidence"):
                (output / files[key]).write_bytes(bytes(f[key]))
            manifest["frames"].append(dict(id=frame_id, segment=0, pose_id=frame_id,
                                           elapsed_ns=frame_id * 1_000_000_000,
                                           position_xyz_m=position, yaw_deg=yaw, pitch_deg=pitch, files=files,
                                           synthetic_frame_bias_m=f["frame_bias_m"],
                                           intrinsics=f["calibration"],
                                           camera_to_anchor=f["camera_to_anchor"],
                                           anchor_to_camera=f["anchor_to_camera"]))
    (output / "fixture.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--width", type=int, default=128)
    parser.add_argument("--height", type=int, default=96)
    parser.add_argument("--empty", action="store_true")
    parser.add_argument("--textured", action="store_true")
    parser.add_argument("--flat", action="store_true", help="Disable directional shading")
    parser.add_argument("--partition-thickness", type=float, default=0,
                        help="Internal wall thickness in metres; zero is stress case")
    args = parser.parse_args()
    info = write_fixture(args.output, args.width, args.height, not args.empty, args.textured, args.flat, args.partition_thickness)
    print(f"Generated {len(info['frames'])} synthetic calibrated views.")


if __name__ == "__main__":
    main()
