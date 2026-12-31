"""Wall candidates from posed depth: a wall must fill the height that was seen.

Rays that pass a line count against it. Unseen height counts neither way.
Needs NumPy. World Y is up. Only the main room direction and its perpendicular
are searched, so walls at other angles are missed and tall cupboards may pass.
"""

from itertools import groupby

CELL = 0.05  # metres, plan grid
BAND = 0.1  # metres, height bands above LOW
BANDS = 20
LOW = 0.2
FILLED = 0.6  # filled share of the observed bands
MIN_BANDS = 5
TALL = 1.2  # something must be hit above this height, if it was seen
MAX_GAP = 0.3
MIN_LENGTH = 0.4
SOLID = 0.6  # supported share of a wall's length
THICKNESS = 5  # cells on each side that belong to one wall
TOO_FAR = "The depth or the camera path reaches too far for this step, so it is probably wrong"
MAX_CELLS = 20_000_000  # working memory, about 50 x 50 m of plan and 0.7 GB
MAX_STEPS = 20_000  # along one ray, 1 km
OPEN = range(3, 7)  # cells in front of a wall that must be mostly seen through


def _world(depth, camera, pose, step):
    import numpy as np

    v, u = np.mgrid[0 : depth.shape[0] : step, 0 : depth.shape[1] : step]
    z = depth[::step, ::step]
    points = np.stack(
        [(u - camera["cx"]) / camera["fx"] * z, (v - camera["cy"]) / camera["fy"] * z, z], -1
    )
    return points @ pose[:3, :3].T + pose[:3, 3], z > 0


def _headings(points, valid):
    """Angles modulo 90 degrees of the surfaces that stand upright."""
    import numpy as np

    normal = np.cross(points[2:-2, 4:] - points[2:-2, :-4], points[4:, 2:-2] - points[:-4, 2:-2])
    size = np.linalg.norm(normal, axis=-1)
    normal /= size[..., None] + 1e-9
    upright = (
        valid[2:-2, 2:-2]
        & valid[2:-2, 4:]
        & valid[2:-2, :-4]
        & valid[4:, 2:-2]
        & valid[:-4, 2:-2]
        & (size > 1e-9)
        & (abs(normal[..., 1]) < 0.2)
    )
    return np.degrees(np.arctan2(normal[upright][:, 2], normal[upright][:, 0])) % 90


def _widened(seen, axis):
    """One picture's hits, one cell wider on both sides. Still one vote per cell."""
    import numpy as np

    seen = np.moveaxis(seen, axis, 0)
    wide = seen.copy()
    wide[1:] |= seen[:-1]
    wide[:-1] |= seen[1:]
    return np.moveaxis(wide, 0, axis)


def _votes(frames, floor_y, step):
    """Per plan cell and height band: how many pictures hit it, hit it or a cell beside
    it (across each axis), and saw past it."""
    import numpy as np

    clouds, histogram = [], np.zeros(900, int)
    for depth, camera, pose in frames:
        depth, pose = np.asarray(depth, float), np.asarray(pose, float)
        if not (np.isfinite(depth).all() and np.isfinite(pose).all() and (depth >= 0).all()):
            raise ValueError("Depth and poses must be finite, depth zero where unknown")
        points, valid = _world(depth, camera, pose, step)
        histogram += np.histogram(_headings(points, valid), 900, (0, 90))[0]
        if valid.any():
            clouds.append((points[valid], pose[:3, 3]))
    if not histogram.any():
        return None
    smooth = sum(np.roll(histogram, shift) for shift in range(-15, 16))
    peak, near = smooth.argmax(), np.arange(-50, 51)  # tenths of a degree
    centre = peak + 0.5 + np.average(near, weights=histogram[(peak + near) % 900])
    angle = np.radians(centre / 10)
    turn = np.array([[np.cos(angle), np.sin(angle)], [-np.sin(angle), np.cos(angle)]])

    def grid(points):
        return np.column_stack([points[:, [0, 2]] @ turn.T, points[:, 1] - floor_y - LOW])

    clouds = [(grid(points), grid(eye[None])) for points, eye in clouds]
    plan = np.concatenate([points[:, :2] for points, _ in clouds])
    low = np.r_[np.quantile(plan, 0.002, 0) - 0.3, 0]
    cells = np.ceil((np.quantile(plan, 0.998, 0) + 0.3 - low[:2]) / CELL)
    if not cells.prod() * BANDS <= MAX_CELLS:  # also refuses values that are not finite
        raise ValueError(TOO_FAR)
    shape = (*cells.astype(int).tolist(), BANDS)
    high = low + np.array(shape) * [CELL, CELL, BAND]
    hits, passes = np.zeros(shape, int), np.zeros(shape, int)
    wide = np.zeros((2, *shape), int)

    def mark(points):
        seen = np.zeros(shape, bool)
        place = (points - low) / [CELL, CELL, BAND]
        inside = ((place >= 0) & (place < shape)).all(1)
        seen[tuple(place[inside].astype(int).T)] = True
        return seen

    for points, eye in clouds:
        hit = mark(points)
        hits += hit
        for axis in (0, 1):
            wide[axis] += _widened(hit, axis)
        rays = points[::3] - eye
        length = np.linalg.norm(rays, axis=1)
        seen = np.zeros(shape, bool)
        # Nothing past the farthest corner can mark the grid.
        corner = np.linalg.norm(np.maximum(abs(eye - low), abs(eye - high)))
        reach = min(length.max(), corner)
        if not reach <= MAX_STEPS * CELL:
            raise ValueError(TOO_FAR)
        for distance in np.arange(0.2, reach, CELL):
            clear = length - 0.2 > distance
            seen |= mark(eye + rays[clear] * (distance / length[clear])[:, None])
        passes += seen
    return hits, passes, wide, low[:2], turn


def _runs(good):
    """Stretches of supported cells, long and solid enough to be a wall."""
    import numpy as np

    cells = np.flatnonzero(good)
    splits = np.r_[0, np.cumsum(np.diff(cells) > round(MAX_GAP / CELL))]
    for _, group in groupby(zip(splits, cells), key=lambda item: item[0]):
        run = [int(cell) for _, cell in group]
        length = run[-1] - run[0] + 1
        if length >= round(MIN_LENGTH / CELL) and len(run) >= SOLID * length:
            yield run[0], run[-1] + 1


def _supported(hits, wide, passes):
    import numpy as np

    filled = (wide > 0) & (wide >= passes)
    empty = (passes > 0) & ~filled
    count, seen = filled.sum(2), (filled | empty).sum(2)
    upper = round((TALL - LOW) / BAND)
    tall = filled[..., upper:].any(2) | ~empty[..., upper:].any(2)
    clear = np.pad((passes > hits).sum(2) > (hits > 0).sum(2), ((OPEN[-1],) * 2, (0, 0)))
    n, middle = len(hits), OPEN[-1]
    front, back = (
        sum(clear[middle + side * d : middle + side * d + n].astype(int) for d in OPEN)
        for side in (1, -1)
    )
    return (
        (count >= MIN_BANDS)
        & (count >= FILLED * np.maximum(seen, 1))
        & tall
        & (np.maximum(front, back) >= 2)
    )


def observed_walls(frames, floor_y, step=2):
    """Wall candidates as ((x, z), (x, z)) pairs in metres, strongest first per direction.

    Each frame is (axial depth in metres with 0 for unknown, intrinsics, 4x4
    OpenCV camera-to-world pose).
    """
    import numpy as np

    votes = _votes(frames, floor_y, step)
    if votes is None:
        return []
    *grids, low, turn = votes
    walls = []
    for axis in (0, 1):
        order = (0, 1, 2) if axis == 0 else (1, 0, 2)
        hits, passes, wide = (grid.transpose(order) for grid in (*grids[:2], grids[2][axis]))
        good = _supported(hits, wide, passes)
        strength = hits.sum(2) * good
        taken = np.zeros(good.shape, bool)
        found = [
            (int(strength[row, a:b].sum()), row, a, b)
            for row in range(len(good))
            for a, b in _runs(good[row])
        ]
        for _, row, a, b in sorted(found, reverse=True):
            for start, end in _runs(good[row, a:b] & ~taken[row, a:b]):
                start, end = start + a, end + a
                taken[max(0, row - THICKNESS) : row + THICKNESS + 1, start:end] = True
                near = np.arange(max(0, row - 1), min(len(good), row + 2))
                weight = hits[near, start:end].sum((1, 2))
                across = low[axis] + ((near + 0.5) * weight).sum() / weight.sum() * CELL
                along = (low[1 - axis] + cell * CELL for cell in (start, end))
                ends = [(across, t) if axis == 0 else (t, across) for t in along]
                walls.append(tuple(tuple((np.array(p) @ turn).tolist()) for p in ends))
    return walls
