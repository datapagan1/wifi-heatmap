"""Conservative axial reference bounds for a taped planar Depth trial (#239).

ARCore depth is camera-axis z, not ray range:
https://developers.google.com/ar/develop/java/depth/developer-guide
No ARCore pose or plane fit is used as reference. These are geometric bounds,
not calibrated uncertainty or a claim that the phone/operator meets them.
"""

import argparse
import json
import math


def axial_bounds(distance_m, placement_error_m, max_ray_radius, max_normal_angle_deg):
    """Bound z for every pixel on a known plane under declared physical limits.

    The plane is D metres from the lens center along its normal n, and the
    native-depth normalized ray is r=(x,y,1). Its axial intersection is D/(n·r).
    All rays satisfy hypot(x,y)<=max_ray_radius, all normals are within the
    stated angle of camera forward. The placement error must include tape,
    lens-center offset, and departure from the parallel guide. These assumptions
    must be independently bounded by the setup, not estimated by ARCore.
    """
    if not all(
        math.isfinite(x)
        for x in (distance_m, placement_error_m, max_ray_radius, max_normal_angle_deg)
    ):
        raise ValueError("Nonfinite reference")
    if not (
        0 <= placement_error_m < distance_m
        and max_ray_radius >= 0
        and 0 <= max_normal_angle_deg < 90
    ):
        raise ValueError("Invalid distance, placement, ray or angular bound")
    angle = math.radians(max_normal_angle_deg)
    radius = max_ray_radius
    low_dot = math.cos(angle) - radius * math.sin(angle)
    if low_dot <= 0:
        raise ValueError("Some rays may not intersect the forward plane")
    high_dot = (
        math.hypot(radius, 1)
        if math.atan(radius) <= angle
        else math.cos(angle) + radius * math.sin(angle)
    )
    return (distance_m - placement_error_m) / high_dot, (distance_m + placement_error_m) / low_dot


def relative_error_bounds(measured_axial_m, reference):
    """Bound (reported / true - 1), including sign; not a confidence interval."""
    low, high = reference
    if not (
        math.isfinite(measured_axial_m)
        and measured_axial_m > 0
        and math.isfinite(low)
        and math.isfinite(high)
        and 0 < low <= high
    ):
        raise ValueError("Expected finite positive measurement and ordered reference")
    return measured_axial_m / high - 1, measured_axial_m / low - 1


def relative_to_path(measured_axial_m, reference, measured_travel_m, taped_travel_m, tape_error_m):
    """Bound relative depth/path scale for a single uninterrupted physical leg.

    measured_travel_m is endpoint displacement, not integrated path length.
    Reference and tape intervals must both be independently obtained. A common
    scale error can cancel here but still gives wrong metric dimensions.
    """
    if not (
        math.isfinite(taped_travel_m)
        and math.isfinite(tape_error_m)
        and 0 <= tape_error_m < taped_travel_m
    ):
        raise ValueError("Invalid taped travel or endpoint uncertainty")
    depth_error = relative_error_bounds(measured_axial_m, reference)
    path_error = relative_error_bounds(
        measured_travel_m, (taped_travel_m - tape_error_m, taped_travel_m + tape_error_m)
    )
    below, above = (1 + x for x in depth_error)
    path_below, path_above = (1 + x for x in path_error)
    if min(below, path_below) <= 0:
        raise ValueError("Nonpositive scale")
    relative = below / path_above - 1, above / path_below - 1
    return dict(depth_error=depth_error, path_error=path_error, relative_depth_path_error=relative)


def classify(interval, tolerance):
    """Within, disjoint or overlapping a declared signed tolerance window.

    Within means compatible with this bound, not that the sensor has passed a
    calibrated statistical test. Overlap is inconclusive, never acceptance.
    """
    low, high = interval
    if not (
        math.isfinite(low)
        and math.isfinite(high)
        and low <= high
        and math.isfinite(tolerance)
        and 0 <= tolerance < 1
    ):
        raise ValueError("Invalid interval or tolerance")
    if low >= -tolerance and high <= tolerance:
        return "within"
    if high < -tolerance or low > tolerance:
        return "disjoint"
    return "inconclusive"


def constant_overlap(intervals):
    """Set of shared signed scales compatible with all reported leg bounds.

    A nonempty intersection says only that a common scale is not excluded.
    A single leg gives no evidence about constancy.
    """
    intervals = list(intervals)
    if len(intervals) < 2:
        raise ValueError("Need at least two eligible legs")
    for interval in intervals:
        classify(interval, 0)
    low = max(a for a, _ in intervals)
    high = min(b for _, b in intervals)
    return (low, high) if low <= high else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--distance-m", type=float, required=True)
    parser.add_argument("--placement-error-m", type=float, required=True)
    parser.add_argument("--max-ray-radius", type=float, required=True)
    parser.add_argument("--max-normal-angle-deg", type=float, required=True)
    parser.add_argument(
        "--measured-m", type=float, help="Optional ROI median of valid axial samples"
    )
    parser.add_argument(
        "--measured-travel-m", type=float, help="ARCore endpoint displacement for this leg"
    )
    parser.add_argument("--taped-travel-m", type=float, help="Independent lens-to-lens travel")
    parser.add_argument("--travel-error-m", type=float, help="Independent tape and endpoint bound")
    args = parser.parse_args()
    bounds = axial_bounds(
        args.distance_m, args.placement_error_m, args.max_ray_radius, args.max_normal_angle_deg
    )
    result = dict(reference_axial_m=bounds, assumed=vars(args))
    if args.measured_m is not None:
        result["signed_relative_error_bounds"] = relative_error_bounds(args.measured_m, bounds)
    travel = (args.measured_travel_m, args.taped_travel_m, args.travel_error_m)
    if any(v is not None for v in travel):
        if any(v is None for v in travel) or args.measured_m is None:
            parser.error("Provide all travel parameters and measured axial depth together")
        relation = relative_to_path(args.measured_m, bounds, *travel)
        relative = relation["relative_depth_path_error"]
        result["leg"] = relation | dict(
            within_3pct=classify(relative, 0.03), within_5pct=classify(relative, 0.05)
        )
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
