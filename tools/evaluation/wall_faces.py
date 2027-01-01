"""Score drawn walls against the faces a camera can see, not against centre lines (#239).

A camera measures a wall's surface. Against the centre line of a 30 cm wall even a perfect
surface is 15 cm off. Here every drawn line is taken as one face: a line along the middle of
a thick wall is half a thickness wrong. Topology and doorways stay with plan_score.
Report every tolerance; choosing one after seeing results is not a test.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.evaluation.fixture import layout_definition, thickness_for
from tools.evaluation.plan_score import add, alignment, distance, samples, scale, segment, sub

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


def _quantile(gaps, share):
    """Distance that this share of the length stays within, however lines are split."""
    left = share * sum(w for _, w in gaps)
    for gap, length in sorted(gaps):
        left -= length
        if left <= 1e-9:
            return gap
    return None


def face_report(faces, drawn, angle_deg=15, spacing=0.025):
    """Shares of length within each tolerance, and how far drawn walls are from a face.

    drawn_correct: drawn length near any face. walls_found: wall length with a drawn line near
    at least one of its faces, so one line per wall is enough. faces_found: coverage of every
    modelled face, seen by a camera or not, corners included.
    """
    cosine = math.cos(math.radians(angle_deg))
    drawn = [segment(line) for line in drawn]
    every = [face for wall in faces for face in wall]
    off = [(_nearest(p, d, every, cosine), w) for d in drawn for p, w in samples(d, spacing)]
    found, walls = [], []
    for wall in faces:
        length = math.dist(*wall[0])
        # One grid for the whole wall, so points on its faces lie opposite each other.
        count = max(1, math.ceil(length / spacing))
        for i in range(count):
            at = (i + 0.5) / count
            gaps = [_nearest(add(a, scale(sub(b, a), at)), (a, b), drawn, cosine) for a, b in wall]
            found += [(gap, length / count) for gap in gaps]
            near = [gap for gap in gaps if gap is not None]
            walls.append((min(near, default=None), length / count))

    def shares(gaps):
        total = sum(w for _, w in gaps)
        return {
            f"{100 * t:.0f}cm": sum(w for g, w in gaps if g is not None and g <= t + 1e-9) / total
            if total
            else None
            for t in TOLERANCES_M
        }

    known = [(g, w) for g, w in off if g is not None]
    return dict(
        drawn_correct=shares(off),
        walls_found=shares(walls),
        faces_found=shares(found),
        # Only drawn length with a face in its direction has a distance, hence both lengths.
        drawn_distance_m=dict(
            median=_quantile(known, 0.5),
            p95=_quantile(known, 0.95),
            measured_length=sum(w for _, w in known),
            drawn_length=sum(w for _, w in off),
        ),
    )


def walks_report(walks):
    """Faces measured again for the corrected walks of a stored v3 wall score."""
    rows = []
    for walk in walks:
        if walk["unchanged"]:
            continue
        name = walk["layout"]
        definition = layout_definition(name)
        faces = wall_faces(
            definition["walls_xz_m"], definition["outer_count"], thickness_for(name, None)
        )
        rows.append(
            {key: walk[key] for key in ("layout", "seed") if key in walk}
            | {k: face_report(faces, walk["walls"][k]["walls_xz_m"]) for k in ("before", "after")}
        )
    return dict(walks=len(walks), corrected=len(rows), rows=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("score", type=Path, help="stored v3 wall score, development use only")
    raw = parser.parse_args().score.read_bytes()
    report = walks_report(json.loads(raw)["walks"])
    print(json.dumps(dict(input_sha256=hashlib.sha256(raw).hexdigest()) | report, indent=1))


if __name__ == "__main__":
    main()
