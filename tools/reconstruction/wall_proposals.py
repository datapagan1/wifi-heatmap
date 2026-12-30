"""Conservative offline wall-face proposals from fused XYZ; no inferred room/door closure."""

import argparse
import json
import math
import random
from collections import defaultdict
from pathlib import Path

from tools.evaluation.plan_score import crosses
from tools.evaluation.surface_score import read_ply


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def project_support(points, floor_y, low, high, spacing, band_height):
    """Deduplicate by horizontal cell and height band, retaining distinct vertical evidence."""
    bins = defaultdict(lambda: [0.0, 0.0, 0])
    for x, y, z in points:
        relative = y - floor_y
        if not low <= relative <= high:
            continue
        key = (math.floor(x / spacing), math.floor(z / spacing), math.floor(relative / band_height))
        values = bins[key]
        values[0] += x
        values[1] += z
        values[2] += 1
    return [(v[0] / v[2], v[1] / v[2], key[2]) for key, v in sorted(bins.items())]


def line_through(a, b):
    dx, dz = b[0] - a[0], b[1] - a[1]
    length = math.hypot(dx, dz)
    if length <= 1e-8:
        return None
    d = (dx / length, dz / length)
    n = (-d[1], d[0])
    return d, n, dot(a[:2], n)


def fit_line(points):
    """Orthogonal least-squares line through supported horizontal observations."""
    cx = sum(p[0] for p in points) / len(points)
    cz = sum(p[1] for p in points) / len(points)
    xx = sum((p[0] - cx) ** 2 for p in points)
    zz = sum((p[1] - cz) ** 2 for p in points)
    xz = sum((p[0] - cx) * (p[1] - cz) for p in points)
    angle = 0.5 * math.atan2(2 * xz, xx - zz)
    d = (math.cos(angle), math.sin(angle))
    n = (-d[1], d[0])
    return d, n, dot((cx, cz), n)


def inliers(points, n, offset, tolerance):
    return [p for p in points if abs(dot(p[:2], n) - offset) <= tolerance]


def best_line(points, rng, tolerance, min_length, trials):
    best = None
    for _ in range(trials):
        a, b = rng.sample(points, 2)
        if math.dist(a[:2], b[:2]) < min_length:
            continue
        d, n, offset = line_through(a, b)
        supported = inliers(points, n, offset, tolerance)
        if best is None or len(supported) > len(best):
            best = supported
    if best is None or len(best) < 3:
        return None
    d, n, offset = fit_line(best)
    refined = inliers(points, n, offset, tolerance)
    return d, n, offset, refined


def fragments(support, d, n, offset, min_length, max_gap, min_bands):
    ordered = sorted((dot(p[:2], d), p[2]) for p in support)
    if not ordered:
        return
    groups = [[]]
    for t, b in ordered:
        if groups[-1] and t - groups[-1][-1][0] > max_gap:
            groups.append([])
        groups[-1].append((t, b))
    for group in groups:
        length = group[-1][0] - group[0][0]
        bands = len({b for _, b in group})
        if length < min_length or bands < min_bands:
            continue
        ends = tuple(
            (d[0] * t + n[0] * offset, d[1] * t + n[1] * offset)
            for t in (group[0][0], group[-1][0])
        )
        yield dict(segment=ends, length_m=length, support_cells=len(group), height_bands=bands)


def proposals(
    points,
    *,
    floor_y,
    low=0.25,
    high=1.85,
    spacing=0.08,
    band_height=0.25,
    tolerance=0.09,
    min_length=0.5,
    max_gap=0.25,
    min_bands=3,
    trials=256,
    route=(),
    route_segments=(),
):
    if not (
        all(
            math.isfinite(x)
            for x in (floor_y, low, high, spacing, band_height, tolerance, min_length, max_gap)
        )
        and 0 <= low < high
        and min(spacing, band_height, tolerance, min_length, max_gap) > 0
        and min_bands >= 2
        and trials >= 1
    ):
        raise ValueError("Invalid wall proposal settings")
    if route and route_segments:
        raise ValueError("Provide route points or explicit route segments, not both")
    edges = list(route_segments) if route_segments else list(zip(route, route[1:]))
    if any(len(p) != 2 or not all(math.isfinite(v) for v in p) for p in route) or any(
        len(edge) != 2 or any(len(p) != 2 or not all(math.isfinite(v) for v in p) for p in edge)
        for edge in edges
    ):
        raise ValueError("Invalid observed route")
    pool = project_support(points, floor_y, low, high, spacing, band_height)
    count = len(pool)
    rng = random.Random(721)
    output = []
    rejected = 0
    route_segments = [(a, b) for a, b in edges if a != b]
    # Each iteration consumes distinct evidence; no artificial wall-count limit.
    while len(pool) >= 3:
        result = best_line(pool, rng, tolerance, min_length, trials)
        if result is None:
            break
        d, n, offset, support = result
        if len(support) < 3:
            break
        for f in fragments(support, d, n, offset, min_length, max_gap, min_bands):
            if any(crosses(f["segment"], r) for r in route_segments):
                rejected += 1
            else:
                output.append(f)
        used = set(support)
        pool = [p for p in pool if p not in used]
    return dict(
        walls_xz_m=[x["segment"] for x in output],
        doors_xz_m=[],
        proposals=output,
        semantics="estimated wall faces, not a closed floor plan",
        support_cells=count,
        route_rejected=rejected,
        remaining_support_cells=len(pool),
        settings=dict(
            floor_y_m=floor_y,
            low_m=low,
            high_m=high,
            horizontal_spacing_m=spacing,
            height_band_m=band_height,
            inlier_tolerance_m=tolerance,
            min_length_m=min_length,
            max_support_gap_m=max_gap,
            min_height_bands=min_bands,
            trials=trials,
        ),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("surface", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--floor-y", type=float, required=True)
    parser.add_argument("--low", type=float, default=0.25)
    parser.add_argument("--high", type=float, default=1.85)
    parser.add_argument("--spacing", type=float, default=0.08)
    parser.add_argument("--band-height", type=float, default=0.25)
    parser.add_argument("--tolerance", type=float, default=0.09)
    parser.add_argument("--min-length", type=float, default=0.5)
    parser.add_argument("--max-gap", type=float, default=0.25)
    parser.add_argument("--min-bands", type=int, default=3)
    parser.add_argument("--trials", type=int, default=256)
    parser.add_argument("--route", type=Path, help="Explicit observed route JSON: route_xyz_m")
    args = parser.parse_args()
    route = []
    if args.route:
        route = [(x, z) for x, _, z in json.loads(args.route.read_text())["route_xyz_m"]]
    result = proposals(
        read_ply(args.surface),
        floor_y=args.floor_y,
        low=args.low,
        high=args.high,
        spacing=args.spacing,
        band_height=args.band_height,
        tolerance=args.tolerance,
        min_length=args.min_length,
        max_gap=args.max_gap,
        min_bands=args.min_bands,
        trials=args.trials,
        route=route,
    )
    with args.output.open("x", encoding="utf-8") as out:
        json.dump(result, out, indent=2)
        out.write("\n")
    print(
        json.dumps(
            dict(
                walls=len(result["walls_xz_m"]),
                route_rejected=result["route_rejected"],
                support_cells=result["support_cells"],
            )
        )
    )


if __name__ == "__main__":
    main()
