"""Versioned, predeclared synthetic benchmark split and parametric home geometry."""

import math
import random

DEVELOPMENT_SEEDS = tuple(range(11000, 11006))
HELDOUT_SEEDS = tuple(range(21000, 21006))
VERSION = 1
TOPOLOGIES = ("rectangle", "L", "corridor")


def split_for(seed):
    if seed in DEVELOPMENT_SEEDS:
        return "development"
    if seed in HELDOUT_SEEDS:
        return "heldout"
    return "custom"


def split_manifest():
    return dict(
        generator_version=VERSION,
        development=[
            dict(layout=f"random-{s}", seed=s, topology=TOPOLOGIES[s % 3])
            for s in DEVELOPMENT_SEEDS
        ],
        heldout=[
            dict(layout=f"random-{s}", seed=s, topology=TOPOLOGIES[s % 3]) for s in HELDOUT_SEEDS
        ],
    )


def d10(rng, lo, hi):
    return rng.randint(math.ceil(lo * 10 - 1e-8), math.floor(hi * 10 + 1e-8)) / 10


def midpoint(a, b):
    return (a + b) / 2


def opening(rng, lo, hi):
    width = d10(rng, 0.8, 1.1)
    start = d10(rng, lo + 0.6, hi - 0.6 - width)
    return start, round(start + width, 3)


def vertical_partition(rng, x, zlo, zhi):
    a, b = opening(rng, zlo, zhi)
    return [((x, zlo), (x, a)), ((x, b), (x, zhi))], ((x, a), (x, b))


def horizontal_partition(rng, z, xlo, xhi):
    a, b = opening(rng, xlo, xhi)
    return [((xlo, z), (a, z)), ((b, z), (xhi, z))], ((a, z), (b, z))


def rectangular_or_l(rng, topology, xlo, xhi, zlo, zhi):
    xp = d10(rng, xlo + 2.6, xhi - 2.6)
    join = d10(rng, zlo + 2.8, zhi - 2.4)
    notch = xhi if topology == "rectangle" else d10(rng, xp + 0.8, xhi - 0.8)
    outer = [
        ((xlo, zlo), (xhi, zlo)),
        ((xhi, zlo), (xhi, join)),
        ((notch, join), (notch, zhi)),
        ((notch, zhi), (xlo, zhi)),
        ((xlo, zhi), (xlo, zlo)),
    ]
    if topology == "rectangle":
        outer = [
            ((xlo, zlo), (xhi, zlo)),
            ((xhi, zlo), (xhi, zhi)),
            ((xhi, zhi), (xlo, zhi)),
            ((xlo, zhi), (xlo, zlo)),
        ]
    else:
        outer.insert(2, ((xhi, join), (notch, join)))
    walls1, door1 = vertical_partition(rng, xp, zlo, join)
    walls2, door2 = horizontal_partition(rng, join, xlo, notch if notch < xp else xp)
    # The second partition reaches the exterior, not just the first room.
    walls2[1] = (walls2[1][0], (notch, join))
    zdoor = midpoint(door1[0][1], door1[1][1])
    xdoor = midpoint(door2[0][0], door2[1][0])
    path = [
        (midpoint(xp, xhi), midpoint(zlo, join)),
        (xp + 0.55, zdoor),
        (xp - 0.55, zdoor),
        (xdoor, zdoor),
        (xdoor, join - 0.55),
        (xdoor, join + 0.55),
        (midpoint(xlo, notch), midpoint(join, zhi)),
    ]
    floors = [(xlo, zlo, xhi, join), (xlo, join, notch, zhi)]
    rooms = [(xp, zlo, xhi, join), (xlo, zlo, xp, join), (xlo, join, notch, zhi)]
    return outer, [walls1, walls2], [door1, door2], path, floors, rooms


def corridor(rng, xlo, xhi, zlo, zhi):
    left = d10(rng, xlo + 2.5, xhi - 3.8)
    right = round(left + d10(rng, 1.2, 1.8), 3)
    outer = [
        ((xlo, zlo), (xhi, zlo)),
        ((xhi, zlo), (xhi, zhi)),
        ((xhi, zhi), (xlo, zhi)),
        ((xlo, zhi), (xlo, zlo)),
    ]
    walls1, door1 = vertical_partition(rng, left, zlo, zhi)
    walls2, door2 = vertical_partition(rng, right, zlo, zhi)
    za = midpoint(door1[0][1], door1[1][1])
    zb = midpoint(door2[0][1], door2[1][1])
    center = midpoint(left, right)
    path = [
        (midpoint(xlo, left), midpoint(zlo, zhi)),
        (left - 0.55, za),
        (center, za),
        (center, midpoint(za, zb)),
        (center, zb),
        (right + 0.55, zb),
        (midpoint(right, xhi), midpoint(zlo, zhi)),
    ]
    floors = [(xlo, zlo, xhi, zhi)]
    rooms = [(xlo, zlo, left, zhi), (right, zlo, xhi, zhi)]
    return outer, [walls1, walls2], [door1, door2], path, floors, rooms


def pt_distance(point, a, b):
    dx, dz = b[0] - a[0], b[1] - a[1]
    denom = dx * dx + dz * dz
    t = max(0, min(1, ((point[0] - a[0]) * dx + (point[1] - a[1]) * dz) / denom)) if denom else 0
    return math.dist(point, (a[0] + t * dx, a[1] + t * dz))


def cabinet(rng, room, path, height):
    xlo, zlo, xhi, zhi = room
    width, depth = d10(rng, 0.5, 1.0), d10(rng, 0.35, 0.65)
    candidates = [
        (xlo + 0.25, zlo + 0.25),
        (xhi - width - 0.25, zlo + 0.25),
        (xlo + 0.25, zhi - depth - 0.25),
        (xhi - width - 0.25, zhi - depth - 0.25),
    ]
    rng.shuffle(candidates)
    for x, z in candidates:
        center = (x + width / 2, z + depth / 2)
        clearance = math.hypot(width, depth) / 2 + 0.35
        if all(pt_distance(center, a, b) > clearance for a, b in zip(path, path[1:])):
            return ((x, 0, z), (x + width, d10(rng, 0.9, min(height - 0.2, 2.1)), z + depth))
    return None  # Explicitly no cabinet if all candidate positions conflict with route.


def twins(rng):
    """Two rooms that look the same, side by side on one corridor."""
    w = d10(rng, 3.6, 4.5)
    zlo = d10(rng, -4, -3)
    z = round(zlo + d10(rng, 1.4, 1.8), 3)
    zhi = round(z + d10(rng, 3.2, 4.2), 3)
    outer = [
        ((-w, zlo), (w, zlo)),
        ((w, zlo), (w, zhi)),
        ((w, zhi), (-w, zhi)),
        ((-w, zhi), (-w, zlo)),
        ((0, z), (0, zhi)),
    ]

    def shifted(line):
        return tuple((round(x + w, 3), v) for x, v in line)

    walls, door = horizontal_partition(rng, z, -w, 0)
    xdoor, zc = midpoint(door[0][0], door[1][0]), midpoint(zlo, z)
    # In and out of the left room, then into the right one the same way.
    visit = [(xdoor, zc), (xdoor, z + 0.55), (-w / 2, midpoint(z, zhi))]
    path = [*visit, *visit[1::-1], *((x + w, v) for x, v in visit)]
    partitions = [walls, [shifted(wall) for wall in walls]]
    room = (-w, z, 0, zhi)
    return w, outer, partitions, [door, shifted(door)], path, [(-w, zlo, w, zhi)], room


def twin_definition(seed):
    """The right half (x >= 0) repeats the left one, period_m further on."""
    definition = random_definition(seed)
    rng = random.Random(seed)
    w, outer, partitions, doors, path, floors, room = twins(rng)
    height = definition["wall_height_m"]
    walls = outer + [wall for part in partitions for wall in part]
    box = cabinet(rng, room, path, height)
    furniture = [box, tuple((x + w, y, z) for x, y, z in box)] if box else []
    light = dict(
        definition["lights"][0],
        position_xyz_m=(-w / 2, height - 0.15, midpoint(room[1], room[3])),
    )
    eye = definition["route_xyz_m"][0][1]
    return definition | dict(
        walls_xz_m=walls,
        doors_xz_m=doors,
        route_xyz_m=[(x, eye, z) for x, z in path],
        topology="twins",
        outer_count=len(outer),
        partitions=partitions,
        floors=floors,
        furniture=furniture,
        colors=[definition["colors"][0]] * len(walls),
        lights=[light],
        period_m=w,
    )


def random_definition(seed):
    if type(seed) is not int or not 0 <= seed <= 2**31 - 1:
        raise ValueError("Home seed must be in [0, 2^31-1]")
    rng = random.Random(seed)
    appearance_seed = seed + 10000000
    noise_seed = seed + 20000000
    appearance = random.Random(appearance_seed)
    topology = TOPOLOGIES[seed % 3]
    xlo = d10(rng, -4.5, -3)
    zlo = d10(rng, -4, -3)
    xhi = round(xlo + d10(rng, 7.0 if topology != "corridor" else 7.8, 9.5), 3)
    zhi = round(zlo + d10(rng, 6.6, 8.5), 3)
    if topology == "corridor":
        outer, partitions, doors, path, floors, rooms = corridor(rng, xlo, xhi, zlo, zhi)
    else:
        outer, partitions, doors, path, floors, rooms = rectangular_or_l(
            rng, topology, xlo, xhi, zlo, zhi
        )
    height = d10(rng, 2.5, 3.0)
    door_height = d10(rng, 2.0, min(2.2, height - 0.3))
    thickness = d10(rng, 0.1, 0.3)
    walls = outer + [w for part in partitions for w in part]
    furniture = [box for room in rooms if (box := cabinet(rng, room, path, height)) is not None]
    palettes = (
        (207, 199, 186),
        (182, 200, 211),
        (224, 214, 199),
        (198, 210, 193),
        (209, 190, 195),
        (218, 219, 213),
    )
    colors = [palettes[appearance.randrange(len(palettes))] for _ in walls]
    lighting = [round(appearance.uniform(0.62, 1.0), 3) for _ in range(4)]
    # Separate lighting substream: default directional colors/views remain unchanged.
    light_rng = random.Random(appearance_seed + 30000000)
    light_rooms = list(rooms)
    if topology == "corridor":
        left, right = doors[0][0][0], doors[1][0][0]
        light_rooms.append((left, zlo, right, zhi))
    lights = []
    for xl, zl, xh, zh in light_rooms:
        lights.append(
            dict(
                position_xyz_m=(
                    midpoint(xl, xh) + light_rng.uniform(-0.2, 0.2),
                    height - 0.15,
                    midpoint(zl, zh) + light_rng.uniform(-0.2, 0.2),
                ),
                range_m=round(light_rng.uniform(1.7, 2.7), 3),
                intensity=round(light_rng.uniform(0.75, 1.0), 3),
            )
        )
    yaw_offset = rng.randint(-15, 15)
    views = tuple((yaw + yaw_offset, rng.randint(-14, 14)) for yaw in (0, 90, 195, 280))
    route = [(x, d10(rng, 1.4, 1.7), z) for x, z in path]
    return dict(
        walls_xz_m=walls,
        doors_xz_m=doors,
        route_xyz_m=route,
        wall_height_m=height,
        door_height_m=door_height,
        views=views,
        default_thickness_m=thickness,
        seed=noise_seed,
        geometry_seed=seed,
        appearance_seed=appearance_seed,
        topology=topology,
        split=split_for(seed),
        outer_count=len(outer),
        partitions=partitions,
        floors=floors,
        furniture=furniture,
        colors=colors,
        lighting=lighting,
        lights=lights,
        labels="uint8: 0 invalid, 1..wall count solid wall centerlines; lintels 100+, floor 200, ceiling 201, furniture 210+",
    )
