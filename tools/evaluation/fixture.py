"""Generate a small, metric indoor geometry fixture; no real-world recording."""

import argparse
import json
import math
import random
import struct
from dataclasses import dataclass, replace
from functools import lru_cache
from pathlib import Path

from tools.evaluation.homes import VERSION as HOME_GENERATOR_VERSION
from tools.evaluation.homes import random_definition, split_manifest, twin_definition

FRAME_NS = 1_000_000_000
WALKS = ("walking", "walking-return", "walking-revisit")
HOMES = {"random-": random_definition, "twins-": twin_definition}


@dataclass(frozen=True)
class Surface:
    axis: int
    position: float
    lo: tuple
    hi: tuple
    color: tuple
    label: int
    role: str = "wall"


# World frame X/Z horizontal, Y up. Camera frame OpenCV right/down/forward.
WALLS = [
    ((-3, -3), (-3, 3)),
    ((4, -3), (4, 3)),
    ((-3, -3), (4, -3)),
    ((-3, 3), (4, 3)),
    ((0, -3), (0, 0.4)),
    ((0, 1.4), (0, 3)),
]
DOORS = [((0, 0.4), (0, 1.4))]
HEIGHT = 2.6
DOOR_HEIGHT = 2.1
PATH = [
    (-2, 1.5, 0.9),
    (-1, 1.5, 0.9),
    (0, 1.5, 0.9),
    (1.5, 1.5, 0.9),
    (3, 1.5, 0.9),
    (3, 1.5, 1.8),
]
VIEWS = ((0, 0), (90, 0), (205, -12), (265, 10))


# Second home: three rooms around an L-shaped footprint, two perpendicular
# openings, different viewing positions, camera elevations and random seed.
HELDOUT_WALLS = [
    ((-4, -3), (3, -3)),
    ((3, -3), (3, 1)),
    ((3, 1), (0, 1)),
    ((0, 1), (0, 4)),
    ((0, 4), (-4, 4)),
    ((-4, 4), (-4, -3)),
    ((-1, -3), (-1, -0.6)),
    ((-1, 0.4), (-1, 1)),
    ((-4, 1), (-3.2, 1)),
    ((-2.2, 1), (0, 1)),
]
HELDOUT_DOORS = [((-1, -0.6), (-1, 0.4)), ((-3.2, 1), (-2.2, 1))]
HELDOUT_HEIGHT = 2.8
HELDOUT_DOOR_HEIGHT = 2.05
HELDOUT_PATH = [
    (2, 1.55, -1.7),
    (0.25, 1.45, -0.1),
    (-1, 1.55, -0.1),
    (-2, 1.6, -0.1),
    (-2.7, 1.55, 0.65),
    (-2.7, 1.55, 1.4),
    (-2.5, 1.5, 2.4),
    (-1.3, 1.65, 3.2),
]
HELDOUT_VIEWS = ((20, -8), (110, 5), (195, 0), (290, 12))


def layout_definition(layout):
    if not isinstance(layout, str):
        raise ValueError("Invalid fixture layout")
    if layout == "development":
        return dict(
            walls_xz_m=WALLS,
            doors_xz_m=DOORS,
            route_xyz_m=PATH,
            wall_height_m=HEIGHT,
            door_height_m=DOOR_HEIGHT,
            views=VIEWS,
            default_thickness_m=0,
            seed=1000,
            labels="uint8: 0 invalid, 1-6 walls, 7 floor, 8 ceiling, 9 furniture, 10 lintel",
        )
    if layout == "heldout":
        return dict(
            walls_xz_m=HELDOUT_WALLS,
            doors_xz_m=HELDOUT_DOORS,
            route_xyz_m=HELDOUT_PATH,
            wall_height_m=HELDOUT_HEIGHT,
            door_height_m=HELDOUT_DOOR_HEIGHT,
            views=HELDOUT_VIEWS,
            default_thickness_m=0.15,
            seed=9000,
            labels="uint8: 0 invalid, 1-10 walls, 11-12 lintels, 13 floor, 14 ceiling, 15-16 furniture",
        )
    prefix, digits = (layout[: layout.find("-") + 1], layout[layout.find("-") + 1 :])
    if prefix in HOMES and digits.isascii() and digits.isdecimal():
        seed = int(digits)
        if layout != f"{prefix}{seed}":
            raise ValueError("Noncanonical random home ID")
        return HOMES[prefix](seed)
    raise ValueError("Unknown fixture layout")


def thickness_for(layout, thickness):
    definition = layout_definition(layout)
    if thickness is None:
        thickness = definition["default_thickness_m"]
    if not math.isfinite(thickness) or not 0 <= thickness <= 1:
        raise ValueError("Synthetic partition thickness must be in [0, 1] m")
    return thickness


def validate_geometry(manifest):
    layout = manifest.get("layout", "development")
    definition = layout_definition(layout)
    camera = manifest.get("camera_profile", "stations")
    if (
        not manifest.get("synthetic")
        or manifest.get("schema_version") != 1
        or any(
            manifest[key] != json.loads(json.dumps(definition[key]))
            for key in ("walls_xz_m", "doors_xz_m", "wall_height_m", "door_height_m")
        )
        or manifest["route_xyz_m"] != json.loads(json.dumps(fixture_route(definition, camera)))
        or manifest.get("random_seed_base", definition["seed"]) != definition["seed"]
        or (
            layout.startswith(tuple(HOMES))
            and (
                manifest.get("generator_version") != HOME_GENERATOR_VERSION
                or any(
                    manifest.get(key) != json.loads(json.dumps(definition[key]))
                    for key in (
                        "geometry_seed",
                        "appearance_seed",
                        "topology",
                        "split",
                        "colors",
                        "lighting",
                        "floors",
                        "furniture",
                        "views",
                    )
                )
            )
        )
    ):
        raise ValueError("Fixture geometry does not match this scoring revision")
    illumination = manifest.get("illumination_profile", "directional")
    if illumination not in ("directional", "gradient") or manifest.get(
        "sampling_profile", "distributed"
    ) not in ("distributed", "edges", "clustered"):
        raise ValueError("Invalid fixture condition")
    if illumination == "gradient":
        if (
            manifest["flat"]
            or not layout.startswith(tuple(HOMES))
            or manifest.get("lights") != json.loads(json.dumps(definition["lights"]))
        ):
            raise ValueError("Gradient light definition mismatch")
    texture = manifest.get("texture_profile", "checker")
    validate_profiles(camera, texture, manifest["textured"])
    if camera in WALKS:
        expected = frame_poses(definition, camera)
        if len(manifest["frames"]) != len(expected) or any(
            (f["position_xyz_m"], f["yaw_deg"], f["pitch_deg"]) != (list(pos), yaw, pitch)
            or (f["camera_to_anchor"], f["anchor_to_camera"]) != pose(pos, yaw, pitch)[1:]
            or (f["id"], f["pose_id"], f["elapsed_ns"]) != (i, i, i * FRAME_NS)
            or f["intrinsics"] != intrinsics(manifest["width"], manifest["height"])
            for i, (f, (pos, yaw, pitch)) in enumerate(zip(manifest["frames"], expected))
        ):
            raise ValueError("Walking fixture pose definition mismatch")
    return layout, thickness_for(layout, manifest.get("partition_thickness_m"))


def fixture_condition(manifest):
    """Fixed render/input condition for comparing a split, excluding layout seeds."""
    return {key: manifest[key] for key in ("width", "height", "furnished", "textured", "flat")} | {
        "generator_version": manifest.get("generator_version"),
        "split": manifest.get("split"),
        "sampling_profile": manifest.get("sampling_profile", "distributed"),
        "illumination_profile": manifest.get("illumination_profile", "directional"),
        "camera_profile": manifest.get("camera_profile", "stations"),
        "texture_profile": manifest.get("texture_profile", "checker"),
    }


def validate_profiles(camera, texture, textured):
    if camera not in ("stations", *WALKS) or texture not in (
        "checker",
        "material",
    ):
        raise ValueError("Invalid fixture camera or texture profile")
    if texture == "material" and not textured:
        raise ValueError("Material texture requires --textured")


# A revisit stops short of the start and looks a little past the first view.
REVISIT_SHORT_M = 0.3
REVISIT_TURN_DEG = 10


def fixture_route(definition, camera):
    """The return retraces the original route, never invents a shortcut."""
    route = definition["route_xyz_m"]
    if camera == "walking-return":
        return [*route, *reversed(route[:-1])]
    if camera == "walking-revisit":
        a, b = route[1], route[0]
        t = 1 - REVISIT_SHORT_M / math.dist(a, b)
        if t <= 0:
            raise ValueError("First route segment is too short for a revisit")
        return [*route, *reversed(route[1:-1]), tuple(x + (y - x) * t for x, y in zip(a, b))]
    return route


def frame_poses(definition, camera):
    """Fixed route keyframes; walking never shortcuts a route corner."""
    route = fixture_route(definition, camera)
    if camera == "stations":
        return [(p, yaw, pitch) for p in route for yaw, pitch in definition["views"]]
    if camera not in WALKS:
        raise ValueError("Unknown camera profile")
    positions = [route[0]]
    distances = [0.0]
    for a, b in zip(route, route[1:]):
        length = math.dist(a, b)
        if length < 1e-8:
            continue
        count = math.ceil(length / 0.30)
        for k in range(1, count + 1):
            positions.append(
                b if k == count else tuple(x + (y - x) * k / count for x, y in zip(a, b))
            )
            distances.append(distances[-1] + length / count)
    # Heading follows a local route tangent, not four rotations at one position.
    # A smooth 5m-period side-to-side look gives overlapping, oblique viewpoints.
    result = []
    for i, (p, distance) in enumerate(zip(positions, distances)):
        a, b = positions[max(0, i - 1)], positions[min(len(positions) - 1, i + 1)]
        dx, dz = b[0] - a[0], b[2] - a[2]
        if math.hypot(dx, dz) < 1e-8:
            a, b = (p, positions[i + 1]) if i + 1 < len(positions) else (positions[i - 1], p)
            dx, dz = b[0] - a[0], b[2] - a[2]
        heading = math.degrees(math.atan2(dx, -dz))
        yaw = (heading + 65 * math.sin(2 * math.pi * distance / 5)) % 360
        if result:
            previous = result[-1][1]
            change = (yaw - previous + 180) % 360 - 180
            yaw = (previous + max(-30, min(30, change))) % 360
        pitch = -8 + 12 * math.sin(2 * math.pi * distance / 3.7)
        result.append((p, yaw, pitch))
    if camera == "walking-revisit":
        p, yaw, pitch = result[-1]
        turn = (result[0][1] + REVISIT_TURN_DEG - yaw + 180) % 360 - 180
        steps = math.ceil(abs(turn) / 30)
        for k in range(1, steps + 1):
            share = k / steps
            result.append((p, (yaw + turn * share) % 360, pitch + (result[0][2] - pitch) * share))
    return result


def lookalike(point, normal, surface, period):
    """Where the left twin has this point, so that both rooms get the same pattern and light."""
    shift = period if point[0] + 1e-6 * normal[0] >= 0 else 0
    position = surface.position - shift if surface.axis == 0 else surface.position
    return (point[0] - shift, *point[1:]), replace(surface, position=position, label=0)


def wall_face(line, low, high, label, offset=0):
    a, b = line
    axis = 0 if a[0] == b[0] else 2
    xlo, xhi = sorted((a[0], b[0]))
    zlo, zhi = sorted((a[1], b[1]))
    if axis == 0:
        xlo += offset
        xhi += offset
    else:
        zlo += offset
        zhi += offset
    return Surface(
        axis, xlo if axis == 0 else zlo, (xlo, low, zlo), (xhi, high, zhi), (208, 201, 188), label
    )


def heldout_scene(furnished, thickness):
    surfaces = []
    half = thickness / 2
    offsets = (-half, half) if thickness else (0,)
    for i, line in enumerate(HELDOUT_WALLS, 1):
        for offset in offsets if i > 6 else (0,):
            surfaces.append(wall_face(line, 0, HELDOUT_HEIGHT, i, offset))
    for j, door in enumerate(HELDOUT_DOORS):
        a, b = door
        label = 11 + j
        for offset in offsets:
            surfaces.append(wall_face(door, HELDOUT_DOOR_HEIGHT, HELDOUT_HEIGHT, label, offset))
        if not thickness:
            continue
        vertical = a[0] == b[0]
        for end, wall_label in zip(door, (7 + 2 * j, 8 + 2 * j)):
            x, z = end
            lo, hi = (
                ((x - half, 0, z), (x + half, HELDOUT_DOOR_HEIGHT, z))
                if vertical
                else ((x, 0, z - half), (x, HELDOUT_DOOR_HEIGHT, z + half))
            )
            surfaces.append(
                Surface(
                    2 if vertical else 0, z if vertical else x, lo, hi, (208, 201, 188), wall_label
                )
            )
        y = HELDOUT_DOOR_HEIGHT
        lo, hi = (
            ((a[0] - half, y, a[1]), (b[0] + half, y, b[1]))
            if vertical
            else ((a[0], y, a[1] - half), (b[0], y, b[1] + half))
        )
        surfaces.append(Surface(1, y, lo, hi, (208, 201, 188), label))
    # Two rectangles form the L; the absent northeast quadrant is not floor.
    for xlo, zlo, xhi, zhi in ((-4, -3, 3, 1), (-4, 1, 0, 4)):
        for y, role, color, label in (
            (0, "floor", (115, 106, 96), 13),
            (HELDOUT_HEIGHT, "ceiling", (228, 229, 224), 14),
        ):
            surfaces.append(Surface(1, y, (xlo, y, zlo), (xhi, y, zhi), color, label, role))
    if furnished:
        for lo, hi, label in (
            ((1.7, 0, -2.9), (2.9, 1.4, -2.3), 15),
            ((-3.9, 0, 2.8), (-3.1, 2.05, 3.8), 16),
        ):
            for axis in range(3):
                for position in (lo[axis], hi[axis]):
                    surfaces.append(
                        Surface(axis, position, lo, hi, (105, 78, 64), label, "furniture")
                    )
    return surfaces


def random_scene(definition, furnished, thickness):
    walls = definition["walls_xz_m"]
    doors = definition["doors_xz_m"]
    colors = definition["colors"]
    height, dh = definition["wall_height_m"], definition["door_height_m"]
    half = thickness / 2
    offsets = (-half, half) if thickness else (0,)
    surfaces = []
    for i, line in enumerate(walls):
        for offset in (0,) if i < definition["outer_count"] else offsets:
            face = wall_face(line, 0, height, i + 1, offset)
            surfaces.append(Surface(face.axis, face.position, face.lo, face.hi, colors[i], i + 1))
    first = definition["outer_count"]
    for j, door in enumerate(doors):
        a, b = door
        label = 100 + j
        color = colors[first + 2 * j]
        for offset in offsets:
            face = wall_face(door, dh, height, label, offset)
            surfaces.append(Surface(face.axis, face.position, face.lo, face.hi, color, label))
        if not thickness:
            continue
        vertical = a[0] == b[0]
        for side, end in enumerate(door):
            x, z = end
            lo, hi = (
                ((x - half, 0, z), (x + half, dh, z))
                if vertical
                else ((x, 0, z - half), (x, dh, z + half))
            )
            wall_label = first + 2 * j + side + 1
            surfaces.append(
                Surface(
                    2 if vertical else 0,
                    z if vertical else x,
                    lo,
                    hi,
                    colors[wall_label - 1],
                    wall_label,
                )
            )
        lo, hi = (
            ((a[0] - half, dh, a[1]), (b[0] + half, dh, b[1]))
            if vertical
            else ((a[0], dh, a[1] - half), (b[0], dh, b[1] + half))
        )
        surfaces.append(Surface(1, dh, lo, hi, color, label))
    for xlo, zlo, xhi, zhi in definition["floors"]:
        for y, role, color, label in (
            (0, "floor", (123, 108, 91), 200),
            (height, "ceiling", (228, 229, 224), 201),
        ):
            surfaces.append(Surface(1, y, (xlo, y, zlo), (xhi, y, zhi), color, label, role))
    if furnished:
        for i, (lo, hi) in enumerate(definition["furniture"]):
            for axis in range(3):
                for position in (lo[axis], hi[axis]):
                    surfaces.append(
                        Surface(axis, position, lo, hi, (105, 78, 64), 210 + i, "furniture")
                    )
    return surfaces


def walls():
    surfaces = []
    for i, (a, b) in enumerate(WALLS):
        x, z = a
        u, v = b
        axis = 0 if x == u else 2
        surfaces.append(
            Surface(
                axis,
                a[axis // 2],
                (min(x, u), 0, min(z, v)),
                (max(x, u), HEIGHT, max(z, v)),
                (208, 201, 188),
                i + 1,
            )
        )
    surfaces.append(Surface(0, 0, (0, DOOR_HEIGHT, 0.4), (0, HEIGHT, 1.4), (208, 201, 188), 10))
    for height, color, label in [(0, (123, 108, 91), 7), (HEIGHT, (229, 229, 224), 8)]:
        surfaces.append(
            Surface(
                1,
                height,
                (-3, height, -3),
                (4, height, 3),
                color,
                label,
                "floor" if label == 7 else "ceiling",
            )
        )
    return surfaces


def scene(furnished, partition_thickness=None, layout="development"):
    partition_thickness = thickness_for(layout, partition_thickness)
    if layout == "heldout":
        return heldout_scene(furnished, partition_thickness)
    if layout.startswith(tuple(HOMES)):
        return random_scene(layout_definition(layout), furnished, partition_thickness)
    surfaces = walls()
    if partition_thickness:
        half = partition_thickness / 2
        result = []
        for s in surfaces:
            if s.label in (5, 6, 10):
                for x in (-half, half):
                    result.append(
                        Surface(
                            0, x, (x, s.lo[1], s.lo[2]), (x, s.hi[1], s.hi[2]), s.color, s.label
                        )
                    )
            else:
                result.append(s)
        # Jambs and soffit make a physical opening through the partition.
        for z, label in ((0.4, 5), (1.4, 6)):
            result.append(
                Surface(2, z, (-half, 0, z), (half, DOOR_HEIGHT, z), (208, 201, 188), label)
            )
        result.append(
            Surface(
                1,
                DOOR_HEIGHT,
                (-half, DOOR_HEIGHT, 0.4),
                (half, DOOR_HEIGHT, 1.4),
                (208, 201, 188),
                10,
            )
        )
        surfaces = result
    if furnished:
        # A cabinet occludes a legitimate wall without changing its ground-truth label.
        lo, hi = (-2.85, 0, -2.2), (-1.9, 1.85, -0.9)
        for axis in range(3):
            for position in (lo[axis], hi[axis]):
                surfaces.append(Surface(axis, position, lo, hi, (115, 82, 57), 9, "furniture"))
    return surfaces


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def pose(position, yaw, pitch=0):
    angle = math.radians(yaw)
    tilt = math.radians(pitch)
    forward = (math.sin(angle) * math.cos(tilt), math.sin(tilt), -math.cos(angle) * math.cos(tilt))
    right = (math.cos(angle), 0, math.sin(angle))
    down = (math.sin(angle) * math.sin(tilt), -math.cos(tilt), -math.cos(angle) * math.sin(tilt))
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
            normal = tuple(-math.copysign(1, denominator) if i == s.axis else 0 for i in range(3))
            nearest = (distance, point, normal, s)
    return nearest


def intrinsics(width, height):
    # Horizontal FOV 90 degrees; pixel coordinates use integer pixel centers.
    return dict(fx=width / 2, fy=width / 2, cx=(width - 1) / 2, cy=(height - 1) / 2)


def dilate_edges(mask, width, height, radius):
    """Square local dilation in two linear passes, independent of geometry labels."""
    horizontal = bytearray(width * height)
    for y in range(height):
        offset = y * width
        running = sum(mask[offset : offset + radius + 1])
        for x in range(width):
            horizontal[offset + x] = running > 0
            if x + radius + 1 < width:
                running += mask[offset + x + radius + 1]
            if x - radius >= 0:
                running -= mask[offset + x - radius]
    result = bytearray(width * height)
    for x in range(width):
        running = sum(horizontal[y * width + x] for y in range(min(height, radius + 1)))
        for y in range(height):
            result[y * width + x] = running > 0
            if y + radius + 1 < height:
                running += horizontal[(y + radius + 1) * width + x]
            if y - radius >= 0:
                running -= horizontal[(y - radius) * width + x]
    return result


def rgb_edge_mask(rgb, width, height):
    luma = [(77 * r + 150 * g + 29 * b) // 256 for r, g, b in zip(rgb[::3], rgb[1::3], rgb[2::3])]
    mask = bytearray(width * height)
    for y in range(height):
        for x in range(width):
            i = y * width + x
            if x + 1 < width and abs(luma[i] - luma[i + 1]) >= 8:
                mask[i] = mask[i + 1] = 1
            if y + 1 < height and abs(luma[i] - luma[i + width]) >= 8:
                mask[i] = mask[i + width] = 1
    return mask, dilate_edges(mask, width, height, max(1, round(min(width, height) * 0.015)))


def concentrated_samples(rgb, noisy, width, height, target, seed, profile):
    edges, near = rgb_edge_mask(rgb, width, height)
    rng = random.Random(seed ^ 0x73A5B91D)
    eligible = [i for i, v in enumerate(near) if v and noisy[i]]
    if profile == "clustered":
        centers = [i for i, v in enumerate(edges) if v and noisy[i]]
        centers = rng.sample(centers, min(4, len(centers)))
        radius = max(1, round(min(width, height) * 0.08))
        eligible = [
            i
            for i in eligible
            if any(
                (i % width - c % width) ** 2 + (i // width - c // width) ** 2 <= radius**2
                for c in centers
            )
        ]
    elif profile != "edges":
        raise ValueError("Unknown sampling profile")
    selected = set(rng.sample(eligible, min(target, len(eligible))))
    return [v if i in selected else 0 for i, v in enumerate(noisy)], bytes(
        192 if i in selected else 0 for i in range(len(noisy))
    )


def gradient_shade(point, normal, lights):
    """Schematic local diffuse falloff; deliberately no shadows/occlusion model."""
    strongest = 0.0
    for light in lights:
        delta = tuple(a - b for a, b in zip(light["position_xyz_m"], point))
        distance = math.sqrt(dot(delta, delta))
        if distance < 1e-8:
            continue
        facing = max(0.0, dot(delta, normal) / distance)
        strongest = max(
            strongest, light["intensity"] * facing / (1 + (distance / light["range_m"]) ** 2)
        )
    return 0.35 + 0.65 * strongest


@lru_cache(maxsize=32768)
def cell_variation(x, y, seed):
    """Stable integer hash; independent of camera, frame and pixel coordinates."""
    n = (x * 0x9E3779B1 ^ y * 0x85EBCA77 ^ seed) & 0xFFFFFFFF
    n = ((n ^ (n >> 16)) * 0x7FEB352D) & 0xFFFFFFFF
    n = ((n ^ (n >> 15)) * 0x846CA68B) & 0xFFFFFFFF
    return ((n ^ (n >> 16)) / 0xFFFFFFFF) * 2 - 1


def smooth_variation(u, v, seed):
    x, y = math.floor(u), math.floor(v)
    a, b = u - x, v - y
    a, b = a * a * (3 - 2 * a), b * b * (3 - 2 * b)
    low = (1 - a) * cell_variation(x, y, seed) + a * cell_variation(x + 1, y, seed)
    high = (1 - a) * cell_variation(x, y + 1, seed) + a * cell_variation(x + 1, y + 1, seed)
    return (1 - b) * low + b * high


def material_shade(point, surface, seed):
    """Multiscale procedural albedo, not a photorealistic lighting model."""
    u, v = (a for i, a in enumerate(point) if i != surface.axis)
    key = (
        seed
        ^ (surface.label * 0x27D4EB2D)
        ^ (round(surface.position * 1000) * 0x45D9F3B)
        ^ surface.axis
    )
    # In-plane values are stable on the same physical surface across views.
    coarse = smooth_variation(u / 0.43, v / 0.37, key)
    detail = cell_variation(math.floor(u / 0.031), math.floor(v / 0.027), key ^ 0x51AC)
    if surface.role == "floor":
        grout = u % 0.55 < 0.012 or v % 0.37 < 0.012
        return (0.70 if grout else 0.94 + 0.12 * coarse) + 0.035 * detail
    if surface.role == "furniture":
        grain = cell_variation(math.floor(u / 0.12), math.floor(v / 0.009), key ^ 0x16D1)
        return 0.93 + 0.12 * coarse + 0.09 * grain + 0.03 * detail
    if surface.role == "wall":
        if point[1] < 0.075:
            return 0.68 + 0.03 * detail
        # Irregular, nonperiodic broad paint variation and finer plaster detail.
        # Occasional nonperiodic small paint repairs; no geometric decals.
        patch = cell_variation(math.floor(u / 0.19), math.floor(v / 0.24), key ^ 0x742B)
        repair = 0.12 if patch > 0.89 else 0
        return 0.97 + 0.15 * coarse + 0.04 * detail - repair
    return 0.98 + 0.035 * coarse + 0.02 * detail


def render(
    position,
    yaw,
    width,
    height,
    furnished,
    textured,
    seed,
    *,
    pitch=0,
    flat=False,
    partition_thickness=None,
    layout="development",
    sampling="distributed",
    illumination="directional",
    texture="checker",
):
    validate_profiles("stations", texture, textured)
    calibration = intrinsics(width, height)
    columns, c2w, w2c = pose(position, yaw, pitch)
    surfaces = scene(furnished, partition_thickness, layout)
    definition = layout_definition(layout)
    lighting = definition.get("lighting") if layout.startswith(tuple(HOMES)) else None
    if illumination not in ("directional", "gradient") or (
        illumination == "gradient" and (flat or lighting is None)
    ):
        raise ValueError("Gradient illumination requires a non-flat randomized home")
    rng = random.Random(seed)
    frame_bias = rng.gauss(0, 0.035)
    rgb, depth, normals, labels, sparse, confidence, noisy = [], [], [], [], [], [], []
    for y in range(height):
        for x in range(width):
            camera_ray = (
                (x - calibration["cx"]) / calibration["fx"],
                (y - calibration["cy"]) / calibration["fy"],
                1,
            )
            world_ray = tuple(dot(row[:3], camera_ray) for row in c2w[:3])
            hit = trace(surfaces, position, world_ray)
            if hit is None:
                rgb.extend((0, 0, 0))
                depth.append(0)
                normals.extend((0, 0, 0))
                labels.append(0)
                sparse.append(0)
                confidence.append(0)
                noisy.append(0)
                continue
            z, point, normal, s = hit
            depth.append(round(z * 1000))
            normals.extend(dot(c, normal) for c in columns)
            labels.append(s.label)
            if "period_m" in definition:
                point, s = lookalike(point, normal, s, definition["period_m"])
            checker = sum(math.floor(a * 5) for i, a in enumerate(point) if i != s.axis) % 2
            shade = 0.7 if textured and s.role == "wall" and checker else 1
            if texture == "material":
                shade = material_shade(
                    point, s, definition.get("appearance_seed", definition["seed"])
                )
            # Directional ambient shading makes even plain corners observable.
            if not flat and s.axis != 1:
                if lighting is not None:
                    shade *= lighting[(0 if s.axis == 0 else 2) + (normal[s.axis] < 0)]
                else:
                    shade *= (
                        (0.84 if s.axis == 0 else 0.96)
                        if normal[s.axis] > 0
                        else (0.68 if s.axis == 0 else 1.0)
                    )
            if illumination == "gradient":
                shade *= gradient_shade(point, normal, definition["lights"])
            color = (
                (208, 201, 188) if flat and lighting is not None and s.role == "wall" else s.color
            )
            rgb.extend(min(255, max(0, round(c * shade))) for c in color)
            # Controlled simulated sampling/noise, not an ARCore sensor-noise model.
            probability = 0.22 if textured or s.role != "wall" else 0.06
            valid = rng.random() < probability
            noise = rng.gauss(0, 0.02)
            observed = max(1, round(1000 * (z + frame_bias + noise)))
            noisy.append(observed)
            sparse.append(observed if valid else 0)
            confidence.append(192 if valid else 0)
    target = sum(bool(v) for v in confidence)
    if sampling != "distributed":
        sparse, confidence = concentrated_samples(rgb, noisy, width, height, target, seed, sampling)
    return dict(
        calibration=calibration,
        camera_to_anchor=c2w,
        anchor_to_camera=w2c,
        rgb=bytes(rgb),
        depth=depth,
        normals=normals,
        labels=labels,
        sparse=sparse,
        confidence=bytes(confidence),
        frame_bias_m=frame_bias,
        measurement_target=target,
        measurement_retained=sum(bool(v) for v in confidence),
    )


def write_fixture(
    output,
    width=128,
    height=96,
    furnished=True,
    textured=False,
    flat=False,
    partition_thickness=None,
    layout="development",
    sampling="distributed",
    illumination="directional",
    camera="stations",
    texture="checker",
):
    validate_profiles(camera, texture, textured)
    if illumination not in ("directional", "gradient") or (
        illumination == "gradient" and (flat or not layout.startswith(tuple(HOMES)))
    ):
        raise ValueError("Gradient illumination requires a non-flat randomized home")
    if sampling not in ("distributed", "edges", "clustered"):
        raise ValueError("Unknown sampling profile")
    if not (8 <= width <= 1024 and 8 <= height <= 1024):
        raise ValueError("fixture dimensions must be in [8, 1024]")
    definition = layout_definition(layout)
    partition_thickness = thickness_for(layout, partition_thickness)
    scene(furnished, partition_thickness, layout)  # Validate before creating output.
    output = Path(output)
    output.mkdir()
    manifest = dict(
        schema_version=1,
        synthetic=True,
        layout=layout,
        sampling_profile=sampling,
        illumination_profile=illumination,
        furnished=furnished,
        textured=textured,
        flat=flat,
        width=width,
        height=height,
        wall_height_m=definition["wall_height_m"],
        door_height_m=definition["door_height_m"],
        partition_thickness_m=partition_thickness,
        walls_xz_m=definition["walls_xz_m"],
        doors_xz_m=definition["doors_xz_m"],
        route_xyz_m=fixture_route(definition, camera),
        random_seed_base=definition["seed"],
        axis_convention="anchor X/Z horizontal, Y up; camera OpenCV",
        depth_encoding="uint16_le_axial_mm; zero invalid",
        normal_encoding="float32_le_xyz_camera; toward camera",
        labels=definition["labels"],
        frames=[],
    )
    if layout.startswith(tuple(HOMES)):
        manifest.update(
            generator_version=HOME_GENERATOR_VERSION,
            **{
                key: definition[key]
                for key in (
                    "geometry_seed",
                    "appearance_seed",
                    "topology",
                    "split",
                    "colors",
                    "lighting",
                    "floors",
                    "furniture",
                    "views",
                )
            },
        )
        if illumination == "gradient":
            manifest["lights"] = definition["lights"]
        floors = definition["floors"]
        manifest["suggested_fixture_bounds_xyz_m"] = [
            min(f[0] for f in floors) - 0.5,
            -0.5,
            min(f[1] for f in floors) - 0.5,
            max(f[2] for f in floors) + 0.5,
            definition["wall_height_m"] + 0.5,
            max(f[3] for f in floors) + 0.5,
        ]
    if camera != "stations":
        manifest["camera_profile"] = camera
    if texture != "checker":
        manifest["texture_profile"] = texture
    for position, yaw, pitch in frame_poses(definition, camera):
        frame_id = len(manifest["frames"])
        f = render(
            position,
            yaw,
            width,
            height,
            furnished,
            textured,
            definition["seed"] + frame_id,
            pitch=pitch,
            flat=flat,
            partition_thickness=partition_thickness,
            layout=layout,
            sampling=sampling,
            illumination=illumination,
            texture=texture,
        )
        base = f"frame-{frame_id:03d}"
        files = {
            k: base + suffix
            for k, suffix in [
                ("rgb", ".ppm"),
                ("depth", ".depth"),
                ("normals", ".normal"),
                ("labels", ".label"),
                ("sparse", ".sparse"),
                ("confidence", ".conf"),
            ]
        }
        (output / files["rgb"]).write_bytes(f"P6\n{width} {height}\n255\n".encode() + f["rgb"])
        for key, fmt in (("depth", "H"), ("sparse", "H"), ("normals", "f")):
            values = f[key]
            (output / files[key]).write_bytes(struct.pack(f"<{len(values)}{fmt}", *values))
        for key in ("labels", "confidence"):
            (output / files[key]).write_bytes(bytes(f[key]))
        manifest["frames"].append(
            dict(
                id=frame_id,
                segment=0,
                pose_id=frame_id,
                elapsed_ns=frame_id * FRAME_NS,
                position_xyz_m=position,
                yaw_deg=yaw,
                pitch_deg=pitch,
                files=files,
                synthetic_frame_bias_m=f["frame_bias_m"],
                measurement_target=f["measurement_target"],
                measurement_retained=f["measurement_retained"],
                intrinsics=f["calibration"],
                camera_to_anchor=f["camera_to_anchor"],
                anchor_to_camera=f["anchor_to_camera"],
            )
        )
    (output / "fixture.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, nargs="?")
    parser.add_argument("--width", type=int, default=128)
    parser.add_argument("--height", type=int, default=96)
    parser.add_argument("--empty", action="store_true")
    parser.add_argument("--textured", action="store_true")
    parser.add_argument("--flat", action="store_true", help="Disable directional shading")
    parser.add_argument(
        "--partition-thickness",
        type=float,
        help="Internal wall thickness in metres; zero is stress case",
    )
    parser.add_argument(
        "--layout",
        default="development",
        help="development, heldout, random-SEED or twins-SEED (see --split-manifest)",
    )
    parser.add_argument("--split-manifest", action="store_true")
    parser.add_argument(
        "--sampling", choices=("distributed", "edges", "clustered"), default="distributed"
    )
    parser.add_argument(
        "--illumination", choices=("directional", "gradient"), default="directional"
    )
    parser.add_argument("--camera", choices=("stations", *WALKS), default="stations")
    parser.add_argument("--texture-profile", choices=("checker", "material"), default="checker")
    args = parser.parse_args()
    if args.split_manifest:
        if args.output is not None:
            parser.error("--split-manifest does not create fixture files")
        print(json.dumps(split_manifest(), indent=2))
        return
    if args.output is None:
        parser.error("output required")
    info = write_fixture(
        args.output,
        args.width,
        args.height,
        not args.empty,
        args.textured,
        args.flat,
        args.partition_thickness,
        args.layout,
        args.sampling,
        args.illumination,
        args.camera,
        args.texture_profile,
    )
    print(f"Generated {len(info['frames'])} synthetic calibrated views.")


if __name__ == "__main__":
    main()
