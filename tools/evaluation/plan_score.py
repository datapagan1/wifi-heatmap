"""Measure metric floor-plan walls, declared openings and false path crossings."""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.evaluation.fixture import fixture_condition, validate_geometry


def segment(raw):
    if (
        len(raw) != 2
        or any(len(p) != 2 for p in raw)
        or not all(isinstance(v, (int, float)) and math.isfinite(v) for p in raw for v in p)
    ):
        raise ValueError("Expected finite 2D endpoints")
    a, b = tuple(raw[0]), tuple(raw[1])
    if a == b:
        raise ValueError("Zero-length segment")
    return tuple(sorted((a, b)))


def add(a, b):
    return tuple(x + y for x, y in zip(a, b))


def sub(a, b):
    return tuple(x - y for x, y in zip(a, b))


def scale(a, k):
    return tuple(x * k for x in a)


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def cross(a, b):
    return a[0] * b[1] - a[1] * b[0]


def distance(point, line):
    a, b = line
    direction = sub(b, a)
    t = min(1.0, max(0.0, dot(sub(point, a), direction) / dot(direction, direction)))
    return math.dist(point, add(a, scale(direction, t)))


def samples(line, spacing):
    """Midpoint quadrature, each sample has an exact represented length."""
    a, b = line
    length = math.dist(a, b)
    count = max(1, math.ceil(length / spacing))
    direction = sub(b, a)
    for i in range(count):
        yield add(a, scale(direction, (i + 0.5) / count)), length / count


def alignment(a, b):
    d1, d2 = sub(a[1], a[0]), sub(b[1], b[0])
    return abs(dot(d1, d2)) / (math.hypot(*d1) * math.hypot(*d2))


def score_length(source, target, tolerance, angle_deg, spacing):
    """Length-weighted match to a finite near-parallel target, not an infinite line."""
    found = total = 0.0
    cosine = math.cos(math.radians(angle_deg))
    for line in source:
        candidates = [other for other in target if alignment(line, other) >= cosine]
        for point, length in samples(line, spacing):
            total += length
            if any(distance(point, other) <= tolerance for other in candidates):
                found += length
    return dict(total_m=total, matched_m=found, fraction=found / total if total else None)


# Fixed diagnostic thresholds; do not choose a cutoff after inspecting results.
WALL_TOLERANCES_M = (0.05, 0.10, 0.15, 0.20, 0.30)


def wall_distance_profile(source, target, angle_deg, spacing):
    """Directed length-weighted nearest finite, angle-compatible wall distances.

    The 30 cm matched-distance summary is conditional on the represented length
    within that radius. Unmatched length remains in every coverage denominator.
    """
    totals = [0.0] * len(WALL_TOLERANCES_M)
    total = eligible = weighted = matched_weighted = 0.0
    per_wall = []
    cosine = math.cos(math.radians(angle_deg))
    for line in source:
        candidates = [other for other in target if alignment(line, other) >= cosine]
        length = supported = distance_sum = matched = matched_sum = 0.0
        for point, weight in samples(line, spacing):
            length += weight
            total += weight
            if not candidates:
                continue
            nearest = min(distance(point, other) for other in candidates)
            supported += weight
            distance_sum += weight * nearest
            for i, tolerance in enumerate(WALL_TOLERANCES_M):
                if nearest <= tolerance:
                    totals[i] += weight
            if nearest <= WALL_TOLERANCES_M[-1]:
                matched += weight
                matched_sum += weight * nearest
        eligible += supported
        weighted += distance_sum
        matched_weighted += matched_sum
        per_wall.append(
            dict(
                wall=line,
                total_m=length,
                angle_eligible_m=supported,
                mean_nearest_distance_m=distance_sum / supported if supported else None,
                matched_within_30cm_m=matched,
                mean_matched_distance_m=matched_sum / matched if matched else None,
            )
        )
    return dict(
        thresholds=[
            dict(
                tolerance_m=tolerance,
                total_m=total,
                matched_m=found,
                fraction=found / total if total else None,
            )
            for tolerance, found in zip(WALL_TOLERANCES_M, totals)
        ],
        total_m=total,
        angle_eligible_m=eligible,
        mean_nearest_distance_m=weighted / eligible if eligible else None,
        matched_within_30cm_m=totals[-1],
        mean_matched_distance_m=matched_weighted / totals[-1] if totals[-1] else None,
        walls=per_wall,
    )


def door_error(a, b):
    return min(
        max(math.dist(a[0], b[0]), math.dist(a[1], b[1])),
        max(math.dist(a[0], b[1]), math.dist(a[1], b[0])),
    )


def door_matches(predicted, truth, tolerance):
    # Maximum one-to-one bipartite matching for threshold-compatible endpoints.
    pairs = [[j for j, t in enumerate(truth) if door_error(p, t) <= tolerance] for p in predicted]
    matched = {}

    def augment(i, seen):
        for j in pairs[i]:
            if j in seen:
                continue
            seen.add(j)
            if j not in matched or augment(matched[j], seen):
                matched[j] = i
                return True
        return False

    count = sum(augment(i, set()) for i in range(len(predicted)))
    return dict(
        predicted=len(predicted),
        truth=len(truth),
        matched=count,
        precision=count / len(predicted) if predicted else None,
        recall=count / len(truth) if truth else None,
    )


def crosses(a, b):
    """Finite closed-segment intersection, including collinear overlap and endpoints."""
    p, q = a[0], b[0]
    r, s = sub(a[1], p), sub(b[1], q)
    den = cross(r, s)
    qp = sub(q, p)
    eps = 1e-10
    if abs(den) <= eps:
        if abs(cross(qp, r)) > eps:
            return False
        t1 = dot(qp, r) / dot(r, r)
        t2 = dot(sub(b[1], p), r) / dot(r, r)
        return min(t1, t2) <= 1 + eps and max(t1, t2) >= -eps
    return -eps <= cross(qp, s) / den <= 1 + eps and -eps <= cross(qp, r) / den <= 1 + eps


def plan_report(
    truth_walls,
    truth_doors,
    route,
    predicted_walls,
    predicted_doors,
    tolerance=0.15,
    angle_deg=15,
    spacing=0.025,
    *,
    wall_profile=False,
):
    if not (
        math.isfinite(tolerance)
        and math.isfinite(angle_deg)
        and math.isfinite(spacing)
        and tolerance > 0
        and spacing > 0
        and 0 <= angle_deg <= 90
    ):
        raise ValueError("Invalid scoring settings")
    tw, td, pw, pd = (
        sorted({segment(v) for v in lines})
        for lines in (truth_walls, truth_doors, predicted_walls, predicted_doors)
    )
    route_segments = [segment((a, b)) for a, b in zip(route, route[1:]) if a != b]
    # Report wall occupancy of the interior opening, excluding endpoint tolerance
    # so correct wall jambs do not count as sealed.
    obstructed = []
    for line in td:
        a, b = line
        length = math.dist(a, b)
        margin = min(tolerance, length / 4)
        fraction = margin / length
        interior = (add(a, scale(sub(b, a), fraction)), add(b, scale(sub(a, b), fraction)))
        covered = score_length([interior], pw, tolerance, angle_deg, spacing)
        obstructed.append(
            dict(
                door=line,
                interior_covered_fraction=covered["fraction"],
                any_crossing=any(crosses(interior, wall) for wall in pw),
            )
        )
    crossings = [wall for wall in pw if any(crosses(wall, path) for path in route_segments)]
    predicted_length = sum(math.dist(*wall) for wall in pw)
    truth_length = sum(math.dist(*wall) for wall in tw)
    report = dict(
        tolerance_m=tolerance,
        angle_tolerance_deg=angle_deg,
        sample_spacing_m=spacing,
        predicted_to_truth_length_ratio=predicted_length / truth_length if truth_length else None,
        excess_wall_length_m=max(0, predicted_length - truth_length),
        wall_precision=score_length(pw, tw, tolerance, angle_deg, spacing),
        wall_recall=score_length(tw, pw, tolerance, angle_deg, spacing),
        doors=door_matches(pd, td, tolerance),
        opening_obstruction=obstructed,
        path_crossing_walls=len(crossings),
    )
    if wall_profile:
        report["wall_distance_profile"] = dict(
            precision=wall_distance_profile(pw, tw, angle_deg, spacing),
            recall=wall_distance_profile(tw, pw, angle_deg, spacing),
        )
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument(
        "plan",
        type=Path,
        help="JSON with walls_xz_m and doors_xz_m, solid segments already split at openings",
    )
    parser.add_argument("--tolerance", type=float, default=0.15)
    parser.add_argument("--angle", type=float, default=15)
    parser.add_argument(
        "--wall-profile", action="store_true", help="add fixed wall distance diagnostics"
    )
    args = parser.parse_args()
    payload = (args.fixture / "fixture.json").read_bytes()
    fixture = json.loads(payload)
    layout, thickness = validate_geometry(fixture)
    plan = json.loads(args.plan.read_text())
    route = [(x, z) for x, _, z in fixture["route_xyz_m"]]
    report = plan_report(
        fixture["walls_xz_m"],
        fixture["doors_xz_m"],
        route,
        plan["walls_xz_m"],
        plan["doors_xz_m"],
        args.tolerance,
        args.angle,
        wall_profile=args.wall_profile,
    )
    print(
        json.dumps(
            dict(
                layout=layout,
                partition_thickness_m=thickness,
                fixture_sha256=hashlib.sha256(payload).hexdigest(),
                condition=fixture_condition(fixture),
                **report,
            ),
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
