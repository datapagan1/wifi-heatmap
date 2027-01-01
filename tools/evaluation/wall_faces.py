"""Score drawn walls against the faces a camera can see, not against centre lines (#239).

A camera measures a wall's surface. Against the centre line of a 30 cm wall even a perfect
surface is 15 cm off. Here every drawn line is taken as one face: a line along the middle of
a thick wall is half a thickness wrong. Topology and doorways stay with plan_score.
Report every tolerance; choosing one after seeing results is not a test.
"""

import math

from tools.evaluation.plan_score import alignment, distance, samples, segment

TOLERANCES_M = (0.05, 0.10, 0.15)


def wall_faces(walls, outer_count, thickness):
    """Per wall its faces: one for the first outer_count walls, two for the others.

    The homes put outer walls with their inside on the line and centre partitions on it.
    Ends of partitions at doorways are not faces here.
    """
    if not 0 <= outer_count <= len(walls) or not (math.isfinite(thickness) and thickness >= 0):
        raise ValueError("Invalid walls")
    result = []
    for n, (a, b) in enumerate(segment(wall) for wall in walls):
        length = math.dist(a, b)
        across = (-(b[1] - a[1]) / length, (b[0] - a[0]) / length)
        offsets = (0,) if n < outer_count or not thickness else (-thickness / 2, thickness / 2)
        result.append(
            [tuple((x + k * across[0], z + k * across[1]) for x, z in (a, b)) for k in offsets]
        )
    return result


def _nearest(point, source, lines, cosine):
    return min((distance(point, x) for x in lines if alignment(source, x) >= cosine), default=None)


def face_report(faces, drawn, angle_deg=15, spacing=0.025):
    """Shares of length within each tolerance, and how far drawn walls are from a face.

    drawn_correct: drawn length near any face. walls_found: wall length with a drawn line near
    at least one of its faces, so one line per wall is enough. faces_found: every face by itself.
    """
    cosine = math.cos(math.radians(angle_deg))
    drawn = [segment(line) for line in drawn]
    every = [face for wall in faces for face in wall]
    found = [[(_nearest(p, f, drawn, cosine), w) for p, w in samples(f, spacing)] for f in every]
    off = [(_nearest(p, d, every, cosine), w) for d in drawn for p, w in samples(d, spacing)]
    rows, walls = iter(found), []
    for wall in faces:
        # Both faces of a wall are equally long, so their samples lie opposite each other.
        for opposite in zip(*(next(rows) for _ in wall)):
            near = [gap for gap, _ in opposite if gap is not None]
            walls.append((min(near, default=None), opposite[0][1]))

    def shares(gaps):
        total = sum(w for _, w in gaps)
        return {
            f"{100 * t:.0f}cm": sum(w for g, w in gaps if g is not None and g <= t + 1e-9) / total
            if total
            else None
            for t in TOLERANCES_M
        }

    known = sorted(g for g, _ in off if g is not None)
    return dict(
        drawn_correct=shares(off),
        walls_found=shares(walls),
        faces_found=shares([pair for row in found for pair in row]),
        # Lines with no face in their direction have no distance; drawn_correct counts them.
        drawn_distance_m=dict(
            median=known[len(known) // 2] if known else None,
            p95=known[int(0.95 * (len(known) - 1))] if known else None,
        ),
    )
